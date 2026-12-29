package com.skyphone.overlay.ai

import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.Call
import org.json.JSONObject

/**
 * Anthropic (Claude) — нативный Messages API:
 * POST {base}/messages, заголовки x-api-key + anthropic-version,
 * system-сообщение выносится в отдельное поле, картинки — блоками image.
 */
class AnthropicClient(
    private val config: ProviderConfig,
    private val http: OkHttpClient = OpenAiCompatibleClient.defaultHttp(),
) : LlmClient {
    override val presetId: String get() = config.presetId

    override suspend fun chat(history: List<ChatMessage>): LlmReply {
        val error = config.validationError()
        if (error != null) throw LlmException(error)
        val base = config.baseUrl.trim().trimEnd('/')
        val url = if (base.endsWith("/messages")) base else "$base/messages"

        val (compactA, compactedA) = PromptBudget.compactHistory(history, PromptBudget.DEFAULT_MAX_PROMPT_CHARS)
        if (compactedA) {
            AppLog.i(AppLog.TAG_PROVIDER, "Промпт Anthropic: история сжата под бюджет ${PromptBudget.DEFAULT_MAX_PROMPT_CHARS} симв. (было ${PromptBudget.totalChars(history)})")
        }
        val system = compactA.firstOrNull { it.role == "system" }?.content.orEmpty()
        val messages = JSONArray()
        for (m in compactA) {
            if (m.role == "system") continue
            val role = if (m.role == "assistant") "assistant" else "user"
            val content = JSONArray()
            if (m.content.isNotBlank()) {
                content.put(JSONObject().put("type", "text").put("text", m.content))
            }
            m.imageBase64Png?.takeIf { it.isNotBlank() }?.let { img ->
                content.put(
                    JSONObject()
                        .put("type", "image")
                        .put("source", JSONObject()
                            .put("type", "base64")
                            .put("media_type", "image/png")
                            .put("data", img))
                )
            }
            if (content.length() == 0) content.put(JSONObject().put("type", "text").put("text", " "))
            messages.put(JSONObject().put("role", role).put("content", content))
        }

        val body = JSONObject()
            .put("model", config.model)
            .put("max_tokens", 1024)
            .put("temperature", config.temperature.toDouble())
            .put("messages", messages)
        if (system.isNotBlank()) body.put("system", system)

        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-api-key", config.apiKey.orEmpty())
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("User-Agent", OpenAiCompatibleClient.APP_USER_AGENT_ASCII)
            .post(body.toString().toRequestBody(OpenAiCompatibleClient.JSON_MEDIA))
            .build()

        val raw = execute(request)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LlmException("Anthropic вернул непонятный ответ")
        val sb = StringBuilder()
        val blocks = json.optJSONArray("content")
        if (blocks != null) {
            for (i in 0 until blocks.length()) {
                val block = blocks.optJSONObject(i) ?: continue
                if (block.optString("type") == "text") sb.append(block.optString("text"))
            }
        }
        val text = sb.toString()
        if (text.isBlank()) throw LlmException("Claude вернул пустой ответ")
        return ReplyParser.parse(text)
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val call: Call = http.newCall(request)
        val completion = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { runCatching { call.cancel() } }
        try { executeCall(call) } finally { completion?.dispose() }
    }
    private fun executeCall(call: Call): String {
        val request = call.request()
        try {
            val t0 = System.currentTimeMillis()
            AppLog.i(AppLog.TAG_PROVIDER, "Запрос Anthropic: POST ${request.url.scheme}://${request.url.host}${request.url.encodedPath}")
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - t0
                if (!response.isSuccessful) {
                    AppLog.w(AppLog.TAG_PROVIDER, "Ответ Anthropic: HTTP ${response.code} за ${ms}мс, тело=${text.take(300)}")
                    throw LlmException(OpenAiCompatibleClient.httpErrorMessage(response.code, text))
                }
                AppLog.i(AppLog.TAG_PROVIDER, "Ответ Anthropic: HTTP ${response.code} за ${ms}мс, длина=${text.length}")
                return text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            throw e
        } catch (e: Exception) {
            throw LlmException("Не удалось связаться с Anthropic. Проверьте интернет, адрес и ключ.", e)
        }
    }

    companion object {
        const val ANTHROPIC_VERSION = "2023-06-01"
    }
}

/**
 * Google Gemini — generateContent API:
 * POST {base}/models/{model}:generateContent?key=…
 * systemInstruction выносится отдельно, картинки — inline_data.
 */
class GeminiClient(
    private val config: ProviderConfig,
    private val http: OkHttpClient = OpenAiCompatibleClient.defaultHttp(),
) : LlmClient {
    override val presetId: String get() = config.presetId

    override suspend fun chat(history: List<ChatMessage>): LlmReply {
        val error = config.validationError()
        if (error != null) throw LlmException(error)
        val base = config.baseUrl.trim().trimEnd('/')
        val model = config.model.trim().removePrefix("models/")
        val key = config.apiKey.orEmpty()
        // Ключ — в заголовке x-goog-api-key (актуальная REST-документация Google),
        // а не в query-параметре URL: так ключ не попадает в логи прокси и историю URL.
        val url = "$base/models/$model:generateContent"

        val (compactG, compactedG) = PromptBudget.compactHistory(history, PromptBudget.DEFAULT_MAX_PROMPT_CHARS)
        if (compactedG) {
            AppLog.i(AppLog.TAG_PROVIDER, "Промпт Gemini: история сжата под бюджет ${PromptBudget.DEFAULT_MAX_PROMPT_CHARS} симв. (было ${PromptBudget.totalChars(history)})")
        }
        val system = compactG.firstOrNull { it.role == "system" }?.content.orEmpty()
        val contents = JSONArray()
        for (m in compactG) {
            if (m.role == "system") continue
            val role = if (m.role == "assistant") "model" else "user"
            val parts = JSONArray()
            if (m.content.isNotBlank()) parts.put(JSONObject().put("text", m.content))
            m.imageBase64Png?.takeIf { it.isNotBlank() }?.let { img ->
                parts.put(
                    JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "image/png")
                        .put("data", img))
                )
            }
            if (parts.length() == 0) parts.put(JSONObject().put("text", " "))
            contents.put(JSONObject().put("role", role).put("parts", parts))
        }

        val body = JSONObject().put("contents", contents)
        if (system.isNotBlank()) {
            body.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        }
        body.put("generationConfig", JSONObject()
            .put("temperature", config.temperature.toDouble())
            .put("maxOutputTokens", 1024))

        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", key)
            .header("User-Agent", OpenAiCompatibleClient.APP_USER_AGENT_ASCII)
            .post(body.toString().toRequestBody(OpenAiCompatibleClient.JSON_MEDIA))
            .build()

        val raw = execute(request)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LlmException("Gemini вернул непонятный ответ")
        val candidates = json.optJSONArray("candidates")
        val first = candidates?.optJSONObject(0)
        val parts = first?.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        val text = sb.toString()
        if (text.isBlank()) throw LlmException("Gemini вернул пустой ответ")
        return ReplyParser.parse(text)
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val call: Call = http.newCall(request)
        val completion = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { runCatching { call.cancel() } }
        try { executeCall(call) } finally { completion?.dispose() }
    }
    private fun executeCall(call: Call): String {
        val request = call.request()
        try {
            val t0 = System.currentTimeMillis()
            AppLog.i(AppLog.TAG_PROVIDER, "Запрос Gemini: POST ${request.url.scheme}://${request.url.host}${request.url.encodedPath}")
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - t0
                if (!response.isSuccessful) {
                    AppLog.w(AppLog.TAG_PROVIDER, "Ответ Gemini: HTTP ${response.code} за ${ms}мс, тело=${text.take(300)}")
                    throw LlmException(OpenAiCompatibleClient.httpErrorMessage(response.code, text))
                }
                AppLog.i(AppLog.TAG_PROVIDER, "Ответ Gemini: HTTP ${response.code} за ${ms}мс, длина=${text.length}")
                return text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            throw e
        } catch (e: Exception) {
            throw LlmException("Не удалось связаться с Gemini. Проверьте интернет, адрес и ключ.", e)
        }
    }
}
