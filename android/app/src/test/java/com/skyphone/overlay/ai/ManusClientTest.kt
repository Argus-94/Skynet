package com.skyphone.overlay.ai

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class ManusClientTest {

    private fun config(
        baseUrl: String,
        model: String = "manus-1.6",
        apiKey: String? = "test-key-123",
    ) = ProviderConfig(
        presetId = ProviderPresets.ID_CUE,
        baseUrl = baseUrl,
        model = model,
        apiKey = apiKey,
    )

    private fun http() = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Test fun createTaskRequestUsesV2TaskCreateUrlAndBody() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"task-42","task_title":"t","task_url":"https://manus.im/app/x"}"""))
        server.start()
        try {
            val client = ManusClient(config(server.url("/").toString()), http = http())
            val body = client.createTaskBody("привет")
            assertEquals("привет", body.optJSONObject("message").optString("content"))
            assertEquals("manus-1.6", body.optString("agent_profile"))
            assertTrue(client.createTaskUrl().endsWith("/v2/task.create"))
            assertEquals("${server.url("/").toString().trimEnd('/')}/v2/task.create", client.createTaskUrl())
            assertTrue(client.taskUrl("task-42").contains("/v2/task.listMessages"))
            assertTrue(client.taskUrl("task-42").contains("task_id=task-42"))
            assertTrue(client.listTasksUrl().contains("/v2/user.me"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun checkConnectionHitsListTasksWithApiKeyHeaderAndCreatesNothing() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"request_id":"r1","user_id":"u-1"}"""))
        server.start()
        try {
            val client = ManusClient(config(server.url("/").toString()), http = http())
            val msg = client.checkConnection()
            assertTrue(msg.contains("Подключение работает"))
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertTrue(recorded.path.orEmpty().startsWith("/v2/user.me"))
            assertEquals("test-key-123", recorded.getHeader("x-manus-api-key"))
            // Никакой задачи не создано: единственный запрос — GET списка.
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun checkConnection401GivesHumanMessage() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"invalid api key"}}"""))
        server.start()
        try {
            val client = ManusClient(config(server.url("/").toString()), http = http())
            val ex = assertThrows(LlmException::class.java) {
                runBlocking { client.checkConnection() }
            }
            assertTrue(ex.message.orEmpty().contains("Ключ Manus отклонён"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun chatCreatesTaskPollsAndParsesFinalJson() = runBlocking {
        val server = MockWebServer()
        // 1) POST /v2/task.create -> {ok, task_id}
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"task_id":"task-9"}"""))
        // 2) GET /v2/task.listMessages -> running
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"ok":true,"task_id":"task-9","messages":[{"id":"e1","type":"status_update","status_update":{"agent_status":"running"}}]}"""
        ))
        // 3) GET /v2/task.listMessages -> stopped + assistant_message с JSON-действием
        val finalText = """{"say":"Открыл настройки","commands":[{"type":"computer.click","x":0.5,"y":0.25}]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            JSONObject()
                .put("ok", true)
                .put("task_id", "task-9")
                .put("messages", org.json.JSONArray()
                    .put(JSONObject().put("id", "e3").put("type", "status_update")
                        .put("status_update", JSONObject().put("agent_status", "stopped")))
                    .put(JSONObject().put("id", "e2").put("type", "assistant_message")
                        .put("assistant_message", JSONObject().put("content", finalText))))
                .toString()
        ))
        server.start()
        try {
            val client = ManusClient(
                config(server.url("/").toString()),
                http = http(),
                pollIntervalMs = 1,
                timeoutMs = 10_000,
            )
            val history = listOf(
                ChatMessage("system", "Ты агент."),
                ChatMessage("user", "Задача пользователя: открой настройки"),
            )
            val reply = client.chat(history)
            assertEquals("Открыл настройки", reply.text)
            assertEquals(1, reply.commands.size)
            // Проверяем запросы: POST создания с API_KEY и prompt, затем два GET опроса.
            val createReq = server.takeRequest()
            assertEquals("POST", createReq.method)
            assertTrue(createReq.path.orEmpty().startsWith("/v2/task.create"))
            assertEquals("test-key-123", createReq.getHeader("x-manus-api-key"))
            val sentBody = JSONObject(createReq.body.readUtf8())
            assertEquals("manus-1.6", sentBody.optString("agent_profile"))
            assertTrue(sentBody.optJSONObject("message").optString("content").contains("открой настройки"))
            val poll1 = server.takeRequest()
            assertEquals("GET", poll1.method)
            assertTrue(poll1.path.orEmpty().contains("/v2/task.listMessages"))
            assertTrue(poll1.path.orEmpty().contains("task_id=task-9"))
            assertEquals("test-key-123", poll1.getHeader("x-manus-api-key"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun parseTaskExtractsLastAssistantTextAndError() {
        fun msg(role: String, vararg parts: JSONObject): JSONObject {
            val content = org.json.JSONArray()
            for (part in parts) content.put(part)
            return JSONObject().put("role", role).put("content", content)
        }
        val output = org.json.JSONArray()
            .put(msg("user", JSONObject().put("type", "output_text").put("text", "вопрос")))
            .put(
                msg(
                    "assistant",
                    JSONObject().put("type", "output_text").put("text", "первый"),
                    JSONObject().put("type", "output_file").put("fileUrl", "https://example.com/f.png"),
                )
            )
            .put(msg("assistant", JSONObject().put("type", "output_text").put("text", "второй финальный")))
        val raw = JSONObject()
            .put("status", "failed")
            .put("error", "credit limit")
            .put("output", output)
            .toString()
        val parsed = ManusClient.parseTask(raw)
        assertEquals("failed", parsed.first)
        assertEquals("второй финальный", parsed.second)
        assertEquals("credit limit", parsed.third)
    }

    @Test fun buildPromptIncludesSystemTaskAndJsonInstruction() {
        val client = ManusClient(config("https://api.manus.ai"), http = http())
        val prompt = client.buildPrompt(listOf(
            ChatMessage("system", "Системная инструкция агента."),
            ChatMessage("user", "Задача пользователя: включи тёмную тему"),
            ChatMessage("assistant", """{"say":"ладно","commands":[]}"""),
            ChatMessage("user", "Результат команд шага 1: ok"),
        ))
        assertTrue(prompt.contains("Системная инструкция агента."))
        assertTrue(prompt.contains("включи тёмную тему"))
        assertTrue(prompt.contains("Результат команд шага 1"))
        assertTrue(prompt.contains("JSON"))
    }

    @Test fun agentProfileDefaultsAndLegacyCueModelMapsToDefault() {
        val a = ManusClient(config("https://api.manus.ai", model = ""), http = http())
        assertEquals("manus-1.6", a.createTaskBody("x").optString("agent_profile"))
        val b = ManusClient(config("https://api.manus.ai", model = "cue"), http = http())
        assertEquals("manus-1.6", b.createTaskBody("x").optString("agent_profile"))
        val c = ManusClient(config("https://api.manus.ai", model = "manus-1.6-max"), http = http())
        assertEquals("manus-1.6-max", c.createTaskBody("x").optString("agent_profile"))
        assertFalse(a.createTaskUrl().contains("example.com"))
    }

    @Test fun parseListMessagesExtractsStatusTextAndError() {
        val raw = """{"ok":true,"task_id":"t9","messages":[""" +
            """{"id":"e3","type":"status_update","timestamp":300,"status_update":{"agent_status":"error"}},""" +
            """{"id":"e2","type":"error_message","timestamp":200,"error_message":{"content":"credit limit"}},""" +
            """{"id":"e1","type":"assistant_message","timestamp":100,"assistant_message":{"content":"текст"}}]}"""
        val poll = ManusClient.parseListMessages(raw)
        assertEquals("error", poll.status)
        assertEquals("текст", poll.text)
        assertEquals("credit limit", poll.error)
    }

    @Test fun http404MessageIsHumanWithoutRawTaskNotFound() {
        val msg = ManusClient.httpErrorMessage(404, """{"ok":false,"error":{"code":"not_found","message":"task not found"}}""")
        assertFalse(msg.contains("task not found"))
        assertTrue(msg.contains("не найдена"))
    }

    @Test fun factoryRoutesCuePresetToManusClient() {
        val client = LlmClientFactory.create(config("https://api.manus.ai"))
        assertTrue(client is ManusClient)
        assertEquals(ProviderPresets.ID_CUE, client.presetId)
    }

    // --- 0.3.13: адаптивный опрос и потолок промпта ---

    @Test fun pollDelayIsAdaptiveAndBounded() {
        assertEquals(1_000L, ManusClient.pollDelayMs(0))
        assertEquals(2_000L, ManusClient.pollDelayMs(1))
        assertEquals(3_000L, ManusClient.pollDelayMs(2))
        assertEquals(3_000L, ManusClient.pollDelayMs(50))
    }

    @Test fun buildPromptIsCappedUnderManusLimit() {
        val client = ManusClient(ProviderConfig.defaultsFor(ProviderPresets.ID_CUE, apiKey = "test-key"))
        // Последнее user-сообщение длинное, но влезает в бюджет вместе с
        // system: контракт потолка — system целиком + хвост последнего
        // наблюдения целиком, середина истории сокращается.
        val longText = "наблюдение экрана ".repeat(400)
        val history = listOf(
            ChatMessage("system", "системная инструкция"),
            ChatMessage("user", "задача"),
            ChatMessage("assistant", longText),
            ChatMessage("user", longText),
        )
        val prompt = client.buildPrompt(history)
        assertTrue("длина промпта ${prompt.length}", prompt.length <= ManusClient.MAX_PROMPT_CHARS)
        assertTrue(prompt.contains("системная инструкция"))
        assertTrue(prompt.contains(longText.trim()))
    }
}
