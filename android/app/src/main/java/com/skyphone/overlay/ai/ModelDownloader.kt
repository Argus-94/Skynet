package com.skyphone.overlay.ai

import android.content.Context
import androidx.core.content.edit
import com.skyphone.overlay.AppLog
import com.skyphone.overlay.localai.LocalMediaPipeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest

/**
 * Скачивание офлайн-моделей из каталога в папку приложения.
 *
 * Скачивание идёт только по явному нажатию пользователя, отменяется через
 * отмену корутины (ensureActive между чанками), после загрузки сверяются
 * точный размер и SHA-256 из каталога. Файл сначала пишется в .part,
 * в финальное место попадает только после успешной проверки.
 */
object ModelDownloader {

    fun modelsDir(context: Context): File = File(context.filesDir, "local-models").apply { mkdirs() }

    fun targetFile(context: Context, model: CatalogModel): File = File(modelsDir(context), model.fileName)

    fun partFile(context: Context, model: CatalogModel): File = File(modelsDir(context), model.fileName + ".part")

    /**
     * Модель скачана (файл есть, размер совпал). При [verifyHash]=true дополнительно
     * сверяется SHA-256: полная проверка — в download()/activate(); быстрый
     * size-only вариант — для рендера каталога в UI (хэш гигабайтного файла на
     * главном потоке дорог).
     */
    fun isDownloaded(context: Context, model: CatalogModel, verifyHash: Boolean = false): Boolean {
        val f = targetFile(context, model)
        if (!f.exists() || f.length() != model.sizeBytes) return false
        if (!verifyHash) return true
        return runCatching { sha256Hex(f).equals(model.sha256, ignoreCase = true) }.getOrDefault(false)
    }

    /** Полная проверка скачанного файла: размер + SHA-256. */
    fun isVerified(context: Context, model: CatalogModel): Boolean = isDownloaded(context, model, verifyHash = true)

    /** Скачать модель. [onProgress] получает (скачано, всего); total может быть -1, если сервер не отдал размер. */
    suspend fun download(
        context: Context,
        model: CatalogModel,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Boolean = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val target = targetFile(context, model)
        val part = partFile(context, model)
        if (isDownloaded(context, model, verifyHash = true)) {
            AppLog.i("Download", "Модель уже скачана и проверена по SHA-256: ${model.fileName}")
            return@withContext true
        }
        AppLog.i("Download", "Скачивание модели ${model.fileName} (${model.sizeBytes} байт) с ${runCatching { java.net.URI(model.url).host }.getOrNull()}")
        part.parentFile?.mkdirs()
        val request = Request.Builder()
            .url(model.url)
            .header("User-Agent", "Skynet/0.3 (Android; model catalog)")
            .get()
            .build()
        val http = OpenAiCompatibleClient.defaultHttp()
        var downloaded = 0L
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Пустой ответ сервера")
                val total = if (body.contentLength() > 0) body.contentLength() else model.sizeBytes
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            runCatching { part.delete() }
            throw e
        } catch (e: UnknownHostException) {
            runCatching { part.delete() }
            throw DownloadException("Нет соединения с интернетом. Проверьте сеть и попробуйте ещё раз.")
        } catch (e: SocketTimeoutException) {
            runCatching { part.delete() }
            throw DownloadException("Превышено время ожидания загрузки. Попробуйте ещё раз.")
        } catch (e: IOException) {
            runCatching { part.delete() }
            val msg = e.message.orEmpty()
            if (msg.startsWith("HTTP ")) {
                throw DownloadException("Сервер вернул ошибку $msg. Попробуйте позже или выберите другую модель.")
            }
            throw DownloadException("Не удалось скачать модель. Проверьте интернет и свободное место, затем попробуйте ещё раз.")
        }
        // Проверка целостности: точный размер и SHA-256.
        if (part.length() != model.sizeBytes) {
            AppLog.w("Download", "Модель ${model.fileName}: размер ${part.length()} != ${model.sizeBytes}")
            runCatching { part.delete() }
            throw DownloadException(
                "Скачанный файл повреждён: размер ${part.length()} байт вместо ожидаемых ${model.sizeBytes}. Попробуйте скачать ещё раз."
            )
        }
        val actualSha = sha256Hex(part)
        if (!actualSha.equals(model.sha256, ignoreCase = true)) {
            AppLog.w("Download", "Модель ${model.fileName}: SHA-256 не совпал")
            runCatching { part.delete() }
            throw DownloadException("Контрольная сумма SHA-256 не совпала — файл повреждён. Попробуйте скачать ещё раз.")
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            AppLog.e("Download", "Модель ${model.fileName}: не удалось сохранить файл")
            runCatching { part.delete() }
            throw DownloadException("Не удалось сохранить файл модели на устройстве.")
        }
        AppLog.i("Download", "Модель ${model.fileName} скачана и проверена (размер+SHA-256 OK)")
        true
    }

    /** Сделать скачанную модель активной: путь в служебные prefs + пресет local в vault. */
    fun activate(context: Context, model: CatalogModel): Boolean {
        val f = targetFile(context, model)
        if (!f.exists()) return false
        // Активировать можно только целый файл: размер + SHA-256.
        if (!isDownloaded(context, model, verifyHash = true)) {
            AppLog.w("Download", "activate отклонён: файл ${model.fileName} отсутствует, повреждён или не совпал по SHA-256")
            return false
        }
        ApiKeyVault.plainPrefs(context).edit(commit = true) {
            putString("local_model_path", f.absolutePath)
            putString("local_model_name", model.fileName)
        }
        LocalMediaPipeClient.Companion.LocalAppContextHolder.context = context.applicationContext
        val vault = ApiKeyVault.create(context)
        val prev = vault.loadConfig()
        val cfg = ProviderConfig(
            presetId = ProviderPresets.ID_LOCAL,
            baseUrl = "",
            model = model.fileName,
            apiKey = null,
            systemPrompt = prev?.systemPrompt ?: ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU,
            temperature = prev?.temperature ?: 0.2f,
            maxSteps = prev?.maxSteps ?: 8,
        )
        return vault.saveConfig(cfg)
    }

    /** Удалить скачанную модель; если она была активной — почистить prefs. */
    fun delete(context: Context, model: CatalogModel) {
        val f = targetFile(context, model)
        runCatching { f.delete() }
        runCatching { partFile(context, model).delete() }
        val plain = ApiKeyVault.plainPrefs(context)
        if (plain.getString("local_model_path", null) == f.absolutePath) {
            plain.edit(commit = true) {
                remove("local_model_path")
                remove("local_model_name")
            }
            LocalMediaPipeClient.Companion.LocalAppContextHolder.context = null
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class DownloadException(message: String) : Exception(message)
