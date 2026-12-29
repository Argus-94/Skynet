package com.skyphone.overlay.ai

import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.AppLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.util.concurrent.TimeUnit

/**
 * Клиент для всех OpenAI-совместимых провайдеров:
 * OpenAI, DeepSeek, OpenRouter, Groq, Ollama и любой свой шлюз
 * Пресет Cue здесь не используется: у него нативный клиент Manus API (ManusClient).
 *
 * Ключ уходит только в заголовке Authorization провайдера и нигде не логируется
 * (OverlayLog сам редактирует Bearer-токены).
 */
class OpenAiCompatibleClient(
    private val config: ProviderConfig,
    private val http: OkHttpClient = defaultHttp(),
) : LlmClient {
    override val presetId: String get() = config.presetId

    override suspend fun chat(history: List<ChatMessage>): LlmReply {
        val error = config.validationError()
        if (error != null) throw LlmException(error)
        val request = buildRequest(history)
        val raw = execute(request)
        val content = parseContent(raw)
        return ReplyParser.parse(content)
    }

    /** Сформировать запрос провайдера. Все служебные заголовки — только ASCII. */
    internal fun buildRequest(history: List<ChatMessage>): Request {
        val url = config.chatCompletionsUrl()
        if (url.isBlank()) throw LlmException("Не указан адрес провайдера")
        val (compact, wasCompacted) = PromptBudget.compactHistory(history, PromptBudget.DEFAULT_MAX_PROMPT_CHARS)
        if (wasCompacted) {
            AppLog.i(AppLog.TAG_PROVIDER, "Промпт ${config.presetId}: история сжата под бюджет ${PromptBudget.DEFAULT_MAX_PROMPT_CHARS} симв. (было ${PromptBudget.totalChars(history)})")
        }
        val messages = JSONArray()
        for (m in compact) messages.put(m.toOpenAiJson())
        val body = JSONObject()
            .put("model", config.model)
            .put("messages", messages)
            .put("temperature", config.temperature.toDouble())
            .put("stream", false)
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("User-Agent", APP_USER_AGENT_ASCII)
            .post(body.toString().toRequestBody(JSON_MEDIA))
        config.apiKey?.takeIf { it.isNotBlank() }?.let {
            requestBuilder.header("Authorization", "Bearer $it")
        }
        if (config.presetId == ProviderPresets.ID_OPENROUTER) {
            // Значения заголовков — только ASCII (HTTP не принимает кириллицу):
            // отображаемое имя приложения остаётся «Skynet», в заголовке — латиница.
            requestBuilder.header("X-Title", APP_TITLE_ASCII)
            requestBuilder.header("HTTP-Referer", "https://github.com/qybaihe/skyphone")
        }
        return requestBuilder.build()
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val call: Call = http.newCall(request)
        // Отмена корутины обязана отменять сам HTTP-вызов, а не ждать таймаута.
        val completion = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion {
            runCatching { call.cancel() }
        }
        try {
            executeCall(call)
        } finally {
            completion?.dispose()
        }
    }

    private fun executeCall(call: Call): String {
        val request = call.request()
        val url = request.url
        val promptChars = runCatching { request.body?.contentLength() ?: -1L }.getOrDefault(-1L)
        AppLog.i(AppLog.TAG_PROVIDER, "Запрос ${config.presetId}: POST ${url.scheme}://${url.host}${url.encodedPath} модель=${config.model} размерТела=$promptChars")
        val t0 = System.currentTimeMillis()
        try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - t0
                if (!response.isSuccessful) {
                    AppLog.w(AppLog.TAG_PROVIDER, "Ответ ${config.presetId}: HTTP ${response.code} за ${ms}мс, тело=${text.take(300)}")
                    throw LlmException(httpErrorMessage(response.code, text))
                }
                AppLog.i(AppLog.TAG_PROVIDER, "Ответ ${config.presetId}: HTTP ${response.code} за ${ms}мс, длина=${text.length}")
                return text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            throw e
        } catch (e: Exception) {
            throw LlmException(
                "Не удалось связаться с провайдером ${config.preset?.titleRu ?: config.presetId}. " +
                    "Проверьте интернет, адрес и ключ.",
                e,
            )
        }
    }

    private fun parseContent(raw: String): String {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LlmException("Провайдер вернул непонятный ответ")
        json.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").ifBlank { "ошибка провайдера" }
            throw LlmException("Провайдер отклонил запрос: $msg")
        }
        val choices = json.optJSONArray("choices")
        val first = choices?.optJSONObject(0)
            ?: throw LlmException("Провайдер вернул пустой ответ")
        val message = first.optJSONObject("message")
        val content = message?.opt("content")
        return when (content) {
            is String -> content
            is JSONArray -> {
                // Некоторые провайдеры отдают content частями {type:text,text:...}
                val sb = StringBuilder()
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    sb.append(part.optString("text"))
                }
                sb.toString()
            }
            else -> first.optString("text")
        }.ifBlank { throw LlmException("Модель вернула пустой текст") }
    }

    companion object {
        /** ASCII-значение X-Title для OpenRouter (HTTP-заголовки не принимают кириллицу). */
        const val APP_TITLE_ASCII = "Skynet"
        const val APP_USER_AGENT_ASCII = "Skynet/0.3 (Android)"

        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        fun httpErrorMessage(code: Int, body: String): String {
            val snippet = runCatching {
                JSONObject(body).optJSONObject("error")?.optString("message")
            }.getOrNull().orEmpty()
            return when (code) {
                401, 403 -> "Ключ отклонён (HTTP $code). Проверьте API-ключ. $snippet".trim()
                404 -> "Адрес или модель не найдены (HTTP 404). Проверьте базовый URL и модель. $snippet".trim()
                429 -> "Превышен лимит запросов (HTTP 429). Подождите минуту. $snippet".trim()
                in 500..599 -> "Сервер провайдера недоступен (HTTP $code). $snippet".trim()
                else -> "Ошибка HTTP $code. $snippet".trim()
            }
        }
    }
}
