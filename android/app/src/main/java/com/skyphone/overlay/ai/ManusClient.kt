package com.skyphone.overlay.ai

import com.skyphone.overlay.BuildConfig
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Нативный клиент Manus API v2 (документация: open.manus.ai/docs/v2).
 *
 * Пресет Cue ходит НЕ по OpenAI Chat Completions, а по настоящему Manus API v2:
 *  - проверка подключения: GET /v2/user.me с заголовком x-manus-api-key —
 *    задача не создаётся, кредиты не тратятся;
 *  - шаг агента: POST /v2/task.create {message:{content}, agent_profile}
 *    создаёт асинхронную задачу и возвращает task_id, затем
 *    GET /v2/task.listMessages?task_id=...&order=desc опрашивает события
 *    (assistant_message/status_update/error_message), пока агент не остановится
 *    (agent_status=stopped) или не ошибётся (agent_status=error).
 *    Первый 404 «task not found» на опросе повторяется коротко (страховка от
 *    гонки регистрации задачи), бесконечного цикла нет. Общий таймаут ожидания —
 *    [TIMEOUT_MS], опрос отменяется вместе с корутиной (остановка сессии).
 *
 * Профиль агента берётся из поля «Профиль агента» пресета Cue (config.model):
 * manus-1.6 (по умолчанию) и т.п.; в v2 поле называется agent_profile.
 *
 * Базовый адрес — константа сборки BuildConfig.CUE_GATEWAY_BASE_URL
 * (по умолчанию https://api.manus.ai); пользователю в интерфейсе не показывается.
 * Старые сохранённые конфиги с адресом api.manus.im и моделью «cue» сюда не
 * попадают: нормализация в ApiKeyVault.loadConfig и base() ниже всегда ведут
 * на актуальный нативный адрес.
 */
class ManusClient(
    private val config: ProviderConfig,
    private val http: OkHttpClient = OpenAiCompatibleClient.defaultHttp(),
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val onTaskStage: ((String) -> Unit)? = null,
) : LlmClient {

    override val presetId: String get() = config.presetId

    private fun base(): String {
        val saved = config.baseUrl.trim().trimEnd('/')
        val legacy = saved.contains("api.manus.im") || saved.endsWith("/v1") && saved.contains("manus")
        val raw = if (legacy || saved.isBlank()) BuildConfig.CUE_GATEWAY_BASE_URL else saved
        return raw.trim().trimEnd('/')
    }

    private fun agentProfile(): String {
        val raw = config.model.trim()
        return if (raw.isBlank() || raw == "cue") DEFAULT_PROFILE else raw
    }

    private fun apiKey(): String = config.apiKey.orEmpty().trim()

    private fun stage(text: String) { onTaskStage?.invoke(text) }

    /** Проверка подключения без создания задачи: GET /v2/user.me. */
    override suspend fun ping(): Boolean = try {
        checkConnection()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** Выполнить проверку и вернуть человекочитаемый результат (или бросить LlmException). */
    suspend fun checkConnection(): String = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val key = apiKey()
        if (key.isBlank()) throw LlmException("Не указан API-ключ Manus. Вставьте ключ в поле «API-ключ».")
        val request = Request.Builder()
            .url("${base()}/v2/user.me")
            .header("x-manus-api-key", key)
            .header("accept", "application/json")
            .header("User-Agent", OpenAiCompatibleClient.APP_USER_AGENT_ASCII)
            .get()
            .build()
        val raw = execute(request)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LlmException("Manus вернул непонятный ответ")
        if (!json.optBoolean("ok", true)) {
            throw LlmException(httpErrorMessage(400, raw))
        }
        "Подключение работает: ключ принят, сервер Manus отвечает."
    }

    override suspend fun chat(history: List<ChatMessage>): LlmReply {
        val key = apiKey()
        if (key.isBlank()) throw LlmException("Не указан API-ключ Manus. Вставьте ключ в поле «API-ключ».")
        val prompt = buildPrompt(history)
        AppLog.i(AppLog.TAG_PROVIDER, "Manus: создаю задачу, размер промпта=${prompt.length} симв., профиль=${agentProfile()}")
        stage("Создал задачу Manus…")
        val chatT0 = System.currentTimeMillis()
        val taskId = createTask(prompt)
        AppLog.i(AppLog.TAG_PROVIDER, "Manus: задача создана id=$taskId, опрашиваю listMessages")
        stage("Жду результат Manus…")
        val finalText = awaitTaskText(taskId)
        AppLog.i(AppLog.TAG_PROVIDER, "Manus: задача завершена, длина ответа=${finalText.length}, round-trip=${System.currentTimeMillis() - chatT0}мс")
        if (finalText.isBlank()) throw LlmException("Manus завершил задачу без текстового ответа")
        return ReplyParser.parse(finalText)
    }

    /**
     * Соберите один промпт из истории агента: системная инструкция,
     * задача пользователя и контекст экрана (последнее user-сообщение движка),
     * а также промежуточные ответы/результаты — как единый текст задачи Manus.
     * Картинки Manus v2 в message.content не принимает, поэтому агент опирается на
     * текстовый список элементов экрана (как локальная модель).
     */
    internal fun buildPrompt(history: List<ChatMessage>): String {
        val sb = StringBuilder()
        val system = history.firstOrNull { it.role == "system" }?.content.orEmpty()
        if (system.isNotBlank()) {
            sb.append(system).append("\n\n")
        }
        for (msg in history) {
            if (msg.role == "system") continue
            when (msg.role) {
                "assistant" -> sb.append("Предыдущий ответ модели: ").append(msg.content).append("\n\n")
                else -> sb.append(msg.content).append("\n\n")
            }
        }
        sb.append(
            "Ответь ТОЛЬКО одним JSON-объектом вида " +
                "{\"say\":\"короткий текст пользователю по-русски\",\"commands\":[...]} " +
                "без пояснений вокруг JSON."
        )
        val full = sb.toString().trim()
        if (full.length <= MAX_PROMPT_CHARS) return full
        // Потолок промпта: system + последнее наблюдение целиком, середину
        // режем; хвост (последнее user-сообщение) сохраняем полностью.
        val tail = history.lastOrNull { it.role == "user" }?.content.orEmpty()
        val headBudget = (MAX_PROMPT_CHARS - tail.length - 64).coerceAtLeast(0)
        val head = if (system.isNotBlank() && system.length <= headBudget) {
            system + "\n\n[промежуточная история сокращена под лимит Manus]\n\n"
        } else {
            "[история сокращена под лимит Manus]\n\n"
        }
        AppLog.w(AppLog.TAG_PROVIDER, "Manus: промпт обрезан с ${full.length} до ${MAX_PROMPT_CHARS} симв. (лимит 5000 estimated tokens)")
        return (head + tail).take(MAX_PROMPT_CHARS).trim()
    }

    /** Тело запроса создания задачи v2 (для юнит-тестов и единообразия). */
    internal fun createTaskBody(prompt: String): JSONObject = JSONObject()
        .put("message", JSONObject().put("content", prompt))
        .put("agent_profile", agentProfile())

    internal fun createTaskUrl(): String = "${base()}/v2/task.create"

    internal fun taskUrl(taskId: String): String =
        "${base()}/v2/task.listMessages?task_id=${java.net.URLEncoder.encode(taskId, "UTF-8")}&order=desc&limit=50"

    internal fun listTasksUrl(): String = "${base()}/v2/user.me"

    private suspend fun createTask(prompt: String): String {
        val request = Request.Builder()
            .url(createTaskUrl())
            .header("x-manus-api-key", apiKey())
            .header("accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", OpenAiCompatibleClient.APP_USER_AGENT_ASCII)
            .post(createTaskBody(prompt).toString().toRequestBody(OpenAiCompatibleClient.JSON_MEDIA))
            .build()
        val raw = execute(request)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LlmException("Manus вернул непонятный ответ при создании задачи")
        if (!json.optBoolean("ok", true)) {
            throw LlmException(httpErrorMessage(400, raw))
        }
        val id = json.optString("task_id").ifBlank { json.optString("id") }
        if (id.isBlank()) throw LlmException("Manus не вернул идентификатор задачи")
        OverlayLog.i("[manus] task created id=$id profile=${agentProfile()}")
        return id
    }

    private suspend fun awaitTaskText(taskId: String): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var notFoundRetries = 0
        var polls = 0
        // Тестовый интервал (pollIntervalMs != дефолт) используем как есть;
        // в проде — адаптивный pollDelayMs.
        fun nextDelay(): Long =
            if (pollIntervalMs == POLL_INTERVAL_MS) pollDelayMs(polls) else pollIntervalMs
        while (true) {
            currentCoroutineContext().ensureActive()
            polls++
            val poll = try {
                fetchTask(taskId)
            } catch (e: TaskNotFoundException) {
                // Страховка от гонки регистрации: первый 404 повторяем коротко,
                // но не бесконечно (NOT_FOUND_RETRIES раз с паузой опроса).
                AppLog.w(AppLog.TAG_PROVIDER, "Manus: опрос вернул 404 (задача ещё не видна), повтор ${notFoundRetries + 1}/$NOT_FOUND_RETRIES")
                if (notFoundRetries >= NOT_FOUND_RETRIES) {
                    throw LlmException(
                        "Задача Manus не найдена на сервере. Попробуйте ещё раз чуть позже."
                    )
                }
                notFoundRetries++
                if (System.currentTimeMillis() >= deadline) {
                    throw LlmException("Задача Manus не завершилась за отведённое время")
                }
                delay(if (pollIntervalMs == POLL_INTERVAL_MS) 1_000L else pollIntervalMs)
                continue
            }
            when (poll.status.lowercase()) {
                "stopped", "completed" -> return poll.text
                "error", "failed" -> throw LlmException(
                    "Задача Manus завершилась с ошибкой${if (poll.error.isNotBlank()) ": ${poll.error}" else ""}. " +
                        "Проверьте ключ, лимит кредитов и попробуйте ещё раз."
                )
                "waiting" -> {
                    // Агент ждёт подтверждения/ответа внутри своей задачи Manus;
                    // для управления телефоном это тупик — честно сообщаем и выходим
                    // по общему таймауту, если не дождался.
                    if (System.currentTimeMillis() >= deadline) {
                        throw LlmException(
                            "Задача Manus ждёт подтверждения в приложении Manus и не завершилась за отведённое время."
                        )
                    }
                    delay(nextDelay())
                }
                "running", "pending", "" -> {
                    if (System.currentTimeMillis() >= deadline) {
                        throw LlmException(
                            "Задача Manus выполняется дольше ${timeoutMs / 60000} мин и не завершилась. " +
                                "Она может продолжаться на сервере; проверьте её в приложении Manus."
                        )
                    }
                    delay(nextDelay())
                }
                else -> {
                    if (System.currentTimeMillis() >= deadline) {
                        throw LlmException("Задача Manus не завершилась за отведённое время (статус: ${poll.status})")
                    }
                    delay(nextDelay())
                }
            }
        }
    }

    data class PollResult(val status: String, val text: String, val error: String)

    private class TaskNotFoundException : Exception("task not found")

    private class HttpStatusException(val code: Int, message: String) : Exception(message)

    /** Прочитать события задачи один раз: статус агента, последний текст ассистента, текст ошибки. */
    private suspend fun fetchTask(taskId: String): PollResult {
        val request = Request.Builder()
            .url(taskUrl(taskId))
            .header("x-manus-api-key", apiKey())
            .header("accept", "application/json")
            .header("User-Agent", OpenAiCompatibleClient.APP_USER_AGENT_ASCII)
            .get()
            .build()
        val raw = try {
            execute(request, keepStatus = true)
        } catch (e: HttpStatusException) {
            if (e.code == 404) throw TaskNotFoundException()
            throw LlmException(e.message.orEmpty())
        } catch (e: LlmException) {
            throw e
        }
        return parseListMessages(raw)
    }

    private suspend fun execute(request: Request, keepStatus: Boolean = false): String = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val call: Call = http.newCall(request)
        val completion = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { runCatching { call.cancel() } }
        try {
            executeCall(call, keepStatus)
        } finally {
            completion?.dispose()
        }
    }

    private fun executeCall(call: Call, keepStatus: Boolean = false): String {
        val request = call.request()
        val t0 = System.currentTimeMillis()
        try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - t0
                if (!response.isSuccessful) {
                    AppLog.w(AppLog.TAG_PROVIDER, "Manus HTTP ${response.code} за ${ms}мс ${request.url.encodedPath}, тело=${text.take(300)}")
                    throw HttpStatusException(response.code, httpErrorMessage(response.code, text))
                }
                AppLog.i(AppLog.TAG_PROVIDER, "Manus HTTP ${response.code} за ${ms}мс ${request.url.encodedPath}, длина=${text.length}")
                return text
            }
        } catch (e: HttpStatusException) {
            if (keepStatus) throw e
            throw LlmException(e.message.orEmpty())
        } catch (e: LlmException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LlmException(
                "Не удалось связаться с Manus. Проверьте интернет и ключ.",
                e,
            )
        }
    }

    companion object {
        const val DEFAULT_PROFILE = "manus-1.6"
        const val POLL_INTERVAL_MS = 5_000L
        /** Потолок промпта Manus: 8000 симв. (лимит сервера 5000 estimated tokens; 11958 симв. на устройстве дал HTTP 400). */
        const val MAX_PROMPT_CHARS = PromptBudget.MANUS_MAX_PROMPT_CHARS

        /**
         * Адаптивная пауза опроса: первый опрос сразу, затем 1с/2с/3с —
         * вместо фиксированных 5с на каждый опрос (логи 21:10: медиана
         * интервала 5.3с, 2-5 опросов на задачу — главный вклад в
         * «медленно думает» вместе с create ~2.9с).
         */
        fun pollDelayMs(pollIndex: Int): Long = when (pollIndex) {
            0 -> 1_000L
            1 -> 2_000L
            else -> 3_000L
        }
        const val TIMEOUT_MS = 600_000L
        const val NOT_FOUND_RETRIES = 6

        fun httpErrorMessage(code: Int, body: String): String {
            val snippet = extractErrorSnippet(body)
            return when (code) {
                401, 403 -> "Ключ Manus отклонён (HTTP $code). Проверьте API-ключ: он берётся на manus.im/app/developers. $snippet".trim()
                404 -> "Задача Manus не найдена на сервере. Попробуйте ещё раз чуть позже.".trim()
                429 -> "Превышен лимит запросов к Manus (HTTP 429). Подождите минуту. $snippet".trim()
                in 500..599 -> "Сервер Manus недоступен (HTTP $code). Попробуйте позже. $snippet".trim()
                else -> "Ошибка Manus HTTP $code. $snippet".trim()
            }
        }

        private fun extractErrorSnippet(body: String): String {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return ""
            val err = json.optJSONObject("error")
            val msg = err?.optString("message").orEmpty()
                .ifBlank { err?.optString("code").orEmpty() }
                .ifBlank { json.optString("message") }
                .ifBlank { json.optString("error_msg") }
            // Сырой серверный текст вида «task not found» пользователю не показываем.
            if (msg.equals("task not found", ignoreCase = true)) return ""
            return msg.take(160)
        }

        /**
         * Разобрать ответ GET /v2/task.listMessages:
         * события messages[]; статус — из последнего status_update.agent_status,
         * финальный текст — последний assistant_message.assistant_message.content,
         * ошибка — error_message.error_message.content.
         * Совместимость: если пришёл старый формат v1 (status+output), читаем и его.
         */
        fun parseListMessages(raw: String): PollResult {
            val json = runCatching { JSONObject(raw) }.getOrNull()
                ?: throw LlmException("Manus вернул непонятный ответ")
            if (!json.optBoolean("ok", true)) {
                throw LlmException(httpErrorMessage(400, raw))
            }
            var status = ""
            var lastAssistantText = ""
            var errorText = ""
            val messages = json.optJSONArray("messages")
            if (messages != null) {
                // order=desc: новые события первыми. Для финального текста нужен
                // последний по времени assistant_message — при desc это первый
                // встречный с непустым content, при asc — последний; берём
                // непустой с максимальным порядком обхода после разворота логики:
                // собираем все и выбираем последний в хронологии (по timestamp, затем по порядку).
                data class Cand(val ts: Long, val idx: Int, val text: String)
                val cands = mutableListOf<Cand>()
                for (i in 0 until messages.length()) {
                    val ev = messages.optJSONObject(i) ?: continue
                    val type = ev.optString("type")
                    val ts = ev.optLong("timestamp", 0L)
                    when (type) {
                        "status_update" -> {
                            val upd = ev.optJSONObject("status_update")
                            val agentStatus = upd?.optString("agent_status").orEmpty()
                            if (agentStatus.isNotBlank() && status.isBlank()) status = agentStatus
                        }
                        "assistant_message" -> {
                            val payload = ev.optJSONObject("assistant_message")
                            val content = payload?.optString("content").orEmpty()
                            if (content.isNotBlank()) cands.add(Cand(ts, i, content))
                        }
                        "error_message" -> {
                            val payload = ev.optJSONObject("error_message")
                            val content = payload?.optString("content").orEmpty()
                            if (content.isNotBlank() && errorText.isBlank()) errorText = content
                        }
                    }
                }
                if (cands.isNotEmpty()) {
                    // desc: меньший idx = новее. asc: больший idx = новее.
                    // Без знания порядка выбираем крайний по timestamp; при равном
                    // timestamp в desc-потоке новее меньший idx, что совпадает с
                    // первым встречным — поэтому при равенстве ts берём меньший idx,
                    // только если поток desc (первый элемент новее последнего).
                    val maxTs = cands.maxOf { it.ts }
                    val atMax = cands.filter { it.ts == maxTs }
                    lastAssistantText = if (atMax.size > 1) {
                        val firstIdx = messages.optJSONObject(0)?.optLong("timestamp", -1L) ?: -1L
                        val lastIdx = messages.optJSONObject(messages.length() - 1)?.optLong("timestamp", -1L) ?: -1L
                        if (firstIdx >= lastIdx) atMax.minByOrNull { it.idx }!!.text else atMax.maxByOrNull { it.idx }!!.text
                    } else atMax.first().text
                }
            }
            // Совместимость со старым форматом v1 (status + output) — только если
            // событий v2 нет.
            if (messages == null) {
                val legacy = parseTask(raw)
                return PollResult(legacy.first, legacy.second, legacy.third)
            }
            if (status.isBlank()) {
                status = when {
                    errorText.isNotBlank() -> "error"
                    lastAssistantText.isNotBlank() -> "stopped"
                    else -> "running"
                }
            }
            return PollResult(status, lastAssistantText, errorText)
        }

        /**
         * Разобрать старый ответ GET /v1/tasks/{id} (совместимость):
         * status, последний текст ассистента из output[].content[].text
         * (type=output_text), текст ошибки из error/incomplete_details.
         */
        fun parseTask(raw: String): Triple<String, String, String> {
            val json = runCatching { JSONObject(raw) }.getOrNull()
                ?: throw LlmException("Manus вернул непонятный ответ")
            val status = json.optString("status")
            val error = json.optString("error").ifBlank { json.optString("incomplete_details") }
            var lastAssistantText = ""
            val output = json.optJSONArray("output")
            if (output != null) {
                for (i in 0 until output.length()) {
                    val message = output.optJSONObject(i) ?: continue
                    if (!message.optString("role").equals("assistant", ignoreCase = true)) continue
                    val content = message.optJSONArray("content") ?: continue
                    val sb = StringBuilder()
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j) ?: continue
                        if (part.optString("type") == "output_text") {
                            sb.append(part.optString("text"))
                        }
                    }
                    if (sb.isNotBlank()) lastAssistantText = sb.toString()
                }
            }
            return Triple(status, lastAssistantText, error)
        }
    }
}
