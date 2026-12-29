package com.skyphone.overlay.ai

import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.InputBackend
import com.skyphone.overlay.input.InputStatus
import com.skyphone.overlay.input.ScreenBounds
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Сквозная мок-проверка «голос → экран → ответ провайдера → команда →
 * выполнение» для КАЖДОЙ ветки провайдера, без устройства и без настоящих
 * ключей (только фиктивный тестовый ключ).
 *
 * Для облачных провайдеров HTTP-сервер мокается MockWebServer: проверяется,
 * что запрос сформирован по формату именно этого API (URL, авторизация,
 * тело с описанием экрана), а ответ — в реальном формате провайдера —
 * распарсен движком и дошёл до CommandExecutor как launch_app.
 * Для Manus дополнительно: ответ прозой без JSON → запасной разбор.
 * Локальная модель: MediaPipe на JVM недоступен — проверяется тот же
 * parse+engine путь на фейковом клиенте с тем же контрактом LlmClient.
 */
class ProviderMatrixE2ETest {

    // ---------- фейковый бэкенд ввода и исполнитель ----------

    private class FakeBackend : InputBackend {
        val taps = mutableListOf<Pair<Float, Float>>()
        override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean {
            taps.add(x to y); return true
        }
        override suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long): Boolean = true
        override suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long): Boolean = true
        override suspend fun globalBack(): Boolean = true
        override suspend fun globalHome(): Boolean = true
        override suspend fun globalRecents(): Boolean = true
        override suspend fun globalNotifications(): Boolean = true
        override suspend fun typeText(text: String): String = InputStatus.ACTION_SET_TEXT
        override suspend fun pressEnter(): String = InputStatus.NODE_IME_ENTER
        override suspend fun backspace(): String = InputStatus.NODE_SET_TEXT
        override suspend fun pressKeyCode(keyCode: Int): Boolean = true
    }

    private class RecordingExecutor(
        private val backend: FakeBackend,
        private val launchStatus: String = "succeeded",
    ) {
        val launched = mutableListOf<String>()
        val executor: CommandExecutor = CommandExecutor(
            geometryProvider = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
            overlayBoundsProvider = { null },
            backendProvider = { backend },
            appLauncher = { app -> launched.add(app); launchStatus },
            elapsedClock = { 1_000L },
            wallClock = { 1_797_900_000_000L },
            sleeper = {},
        )
    }

    private class FakeClient(
        override val presetId: String,
        private val replyText: String,
        private val replies: List<String>? = null,
    ) : LlmClient {
        val histories = mutableListOf<List<ChatMessage>>()
        private var idx = 0
        override suspend fun chat(history: List<ChatMessage>): com.skyphone.overlay.ai.LlmReply {
            histories.add(history)
            val raw = replies?.getOrNull(idx++) ?: replyText
            return ReplyParser.parse(raw)
        }
    }

    private fun config(presetId: String, baseUrl: String = "https://example.invalid/v1", model: String = "m") =
        ProviderConfig(presetId = presetId, baseUrl = baseUrl, model = model, apiKey = "test-key")

    private fun engine(
        client: LlmClient,
        cfg: ProviderConfig,
        executor: CommandExecutor,
        statuses: MutableList<String>,
        says: MutableList<String>,
    ): PhoneAgentEngine {
        val elements = listOf(
            UiElementSnapshot("Настройки", "", true, ScreenBounds(10, 20, 110, 60)),
            UiElementSnapshot("Галерея", "", true, ScreenBounds(120, 20, 220, 60)),
        )
        return PhoneAgentEngine(
            client = client,
            config = cfg,
            executor = executor,
            geometry = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
            snapshotProvider = null,
            uiTreeProvider = UiTreeProvider { elements },
            context = mockContext(),
            onStatus = { statuses.add(it) },
            onSay = { says.add(it) },
            isCancelled = { false },
            elapsedClock = { 0L },
        )
    }

    // Контекст нужен движку только для geometry(context) — в тесте geometry
    // задана лямбдой и контекст не используется. android.content.Context —
    // абстрактный класс; конкретный ContextWrapper создаём пустым экземпляром
    // без конструктора через Unsafe.allocateInstance.
    private fun mockContext(): android.content.Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
    }

    private fun jsonResponse(body: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    /** Второй ход модели: задача выполнена, команд больше нет. */
    private val DONE_JSON = """{"say":"Готово","commands":[]}"""

    // ---------- OpenAI-совместимые: OpenAI, DeepSeek, OpenRouter, Groq, Ollama, Свой ----------

    private fun openAiCompatCase(presetId: String, basePath: String, model: String, responseText: String) {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url(basePath).toString().trimEnd('/')
            server.enqueue(jsonResponse(
                """{"choices":[{"message":{"role":"assistant","content":"${responseText.replace("\"", "\\\"")}"}}]}"""
            ))
            server.enqueue(jsonResponse(
                """{"choices":[{"message":{"role":"assistant","content":"{\"say\":\"Готово\",\"commands\":[]}"}}]}"""
            ))
            val cfg = config(presetId, base, model)
            val backend = FakeBackend()
            val rec = RecordingExecutor(backend)
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(LlmClientFactory.create(cfg), cfg, rec.executor, statuses, says)
            val answer = runBlocking { eng.runTask("открой настройки") }
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertTrue("auth for $presetId", req.getHeader("Authorization") == "Bearer test-key")
            assertTrue("screen in body for $presetId", req.body.readUtf8().contains("Настройки"))
            assertEquals("launch for $presetId", listOf("настройки"), rec.launched)
            assertTrue("say for $presetId", says.any { it.contains("Настройки") })
            assertTrue("trace heard for $presetId", statuses.any { it.startsWith("Услышал:") })
            assertTrue("trace screen for $presetId", statuses.any { it.startsWith("Снял экран:") })
            assertTrue("trace executing for $presetId", statuses.any { it.startsWith("Выполняю:") })
            assertTrue("trace done for $presetId", statuses.any { it.contains("Готово") })
            assertNotNull(answer)
        } finally { server.shutdown() }
    }

    @Test fun openaiEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_OPENAI, "/v1", "gpt-4o-mini",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun deepseekEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_DEEPSEEK, "/", "deepseek-flash",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun openrouterEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_OPENROUTER, "/api/v1", "openai/gpt-4o-mini",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun groqEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_GROQ, "/openai/v1", "openai/gpt-oss-120b",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun ollamaEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_OLLAMA, "/v1", "llama3.1",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun customEndToEnd() = openAiCompatCase(
        ProviderPresets.ID_CUSTOM, "/v1", "my-model",
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}"""
    )

    @Test fun openAiCompatProseFallback() {
        // Прозовый ответ без JSON (как у Manus) — запасной разбор открывает приложение.
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            server.enqueue(jsonResponse(
                """{"choices":[{"message":{"role":"assistant","content":"Хорошо, открываю Настройки."}}]}"""
            ))
            server.enqueue(jsonResponse(
                """{"choices":[{"message":{"role":"assistant","content":"{\"say\":\"Готово\",\"commands\":[]}"}}]}"""
            ))
            val cfg = config(ProviderPresets.ID_OPENAI, base, "gpt-4o-mini")
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(LlmClientFactory.create(cfg), cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой настройки") }
            assertEquals(listOf("настройки"), rec.launched)
            // Прозовый ответ теперь разбирает уже парсер (запасной launch_app),
            // поэтому движок идёт обычным путём команд.
            assertTrue(statuses.any { it.startsWith("Выполняю:") })
        } finally { server.shutdown() }
    }

    // ---------- Anthropic ----------

    @Test fun anthropicEndToEnd() {
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/v1").toString().trimEnd('/')
            server.enqueue(jsonResponse(
                """{"content":[{"type":"text","text":"{\"say\":\"Открываю галерею\",\"commands\":[{\"type\":\"computer.launch_app\",\"name\":\"галерея\"}]}"}]}"""
            ))
            server.enqueue(jsonResponse(
                """{"content":[{"type":"text","text":"{\"say\":\"Готово\",\"commands\":[]}"}]}"""
            ))
            val cfg = config(ProviderPresets.ID_ANTHROPIC, base, "claude-sonnet-4-5")
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(LlmClientFactory.create(cfg), cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой галерею") }
            val req = server.takeRequest()
            assertTrue(req.path!!.endsWith("/messages"))
            assertEquals("test-key", req.getHeader("x-api-key"))
            assertEquals("2023-06-01", req.getHeader("anthropic-version"))
            assertTrue(req.body.readUtf8().contains("Галерея"))
            assertEquals(listOf("галерея"), rec.launched)
            assertTrue(says.any { it.contains("галерею") })
        } finally { server.shutdown() }
    }

    // ---------- Gemini ----------

    @Test fun geminiEndToEnd() {
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/v1beta").toString().trimEnd('/')
            server.enqueue(jsonResponse(
                """{"candidates":[{"content":{"parts":[{"text":"{\"say\":\"Открываю Настройки\",\"commands\":[{\"type\":\"computer.launch_app\",\"name\":\"настройки\"}]}"}]}}]}"""
            ))
            server.enqueue(jsonResponse(
                """{"candidates":[{"content":{"parts":[{"text":"{\"say\":\"Готово\",\"commands\":[]}"}]}}]}"""
            ))
            val cfg = config(ProviderPresets.ID_GEMINI, base, "gemini-2.0-flash")
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(LlmClientFactory.create(cfg), cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой настройки") }
            val req = server.takeRequest()
            assertTrue(req.path!!.contains(":generateContent"))
            assertEquals("test-key", req.getHeader("x-goog-api-key"))
            assertTrue(req.body.readUtf8().contains("Настройки"))
            assertEquals(listOf("настройки"), rec.launched)
        } finally { server.shutdown() }
    }

    // ---------- Manus Cue: реальный формат v2 (документированный) ----------
    // POST /v2/task.create {message:{content}, agent_profile} + x-manus-api-key
    //   -> {ok:true, task_id:"..."}
    // GET /v2/task.listMessages?task_id=...&order=desc -> {ok:true, messages:[
    //   {type:"status_update", status_update:{agent_status:"running|stopped|error"}},
    //   {type:"assistant_message", assistant_message:{content:"..."}}]}
    // Финальный текст ассистента — assistant_message.content обычным текстом.

    private fun manusCreateOk(taskId: String) =
        jsonResponse("""{"ok":true,"request_id":"req-1","task_id":"$taskId"}""")

    private fun manusRunning(taskId: String) = jsonResponse(
        """{"ok":true,"task_id":"$taskId","messages":[{"id":"e1","type":"status_update","status_update":{"agent_status":"running"}}]}"""
    )

    private fun manusCompleted(taskId: String, assistantText: String): MockResponse {
        val body = JSONObject()
            .put("ok", true)
            .put("task_id", taskId)
            .put("messages", org.json.JSONArray()
                .put(JSONObject().put("id", "e2").put("type", "assistant_message")
                    .put("assistant_message", JSONObject().put("content", assistantText)))
                .put(JSONObject().put("id", "e3").put("type", "status_update")
                    .put("status_update", JSONObject().put("agent_status", "stopped"))))
            .toString()
        return jsonResponse(body)
    }

    @Test fun manusEndToEndProseFallback() {
        // Раньше мок отвечал на create полем id (формат v1) — на старом коде с
        // чтением task_id это давало пустой id и 404 «task not found» на опросе.
        // Теперь create отвечает документированным task_id, опрос — событиями v2.
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            server.enqueue(manusCreateOk("task-1"))
            server.enqueue(manusRunning("task-1"))
            server.enqueue(manusCompleted("task-1", "Хорошо, открываю Настройки."))
            server.enqueue(manusCreateOk("task-1b"))
            server.enqueue(manusCompleted("task-1b", """{"say":"Готово","commands":[]}"""))
            val cfg = ProviderConfig(
                presetId = ProviderPresets.ID_CUE, baseUrl = base,
                model = "manus-1.6", apiKey = "test-key",
            )
            val client = ManusClient(cfg, pollIntervalMs = 1)
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(client, cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой настройки") }
            // Создание задачи: POST /v2/task.create, x-manus-api-key, тело с экраном.
            val createReq = server.takeRequest()
            assertEquals("POST", createReq.method)
            assertTrue(createReq.path!!.startsWith("/v2/task.create"))
            assertEquals("test-key", createReq.getHeader("x-manus-api-key"))
            val createBody = createReq.body.readUtf8()
            assertTrue(createBody.contains("Настройки"))
            assertTrue(createBody.contains("ТОЛЬКО одним JSON"))
            assertTrue(createBody.contains("agent_profile"))
            assertEquals(listOf("настройки"), rec.launched)
            assertTrue(says.any { it.contains("открываю Настройки") })
            assertTrue(statuses.any { it.startsWith("Услышал:") })
            assertTrue(statuses.any { it.startsWith("Выполняю:") })
        } finally { server.shutdown() }
    }

    @Test fun manusEndToEndJsonInMarkdownFence() {
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            server.enqueue(manusCreateOk("task-2"))
            server.enqueue(manusCompleted("task-2",
                "Сейчас сделаю:\n```json\n{\"say\":\"Открываю галерею\",\"commands\":[{\"type\":\"computer.launch_app\",\"name\":\"галерея\"}]}\n```"))
            server.enqueue(manusCreateOk("task-3"))
            server.enqueue(manusCompleted("task-3", """{"say":"Готово","commands":[]}"""))
            val cfg = ProviderConfig(
                presetId = ProviderPresets.ID_CUE, baseUrl = base,
                model = "manus-1.6", apiKey = "test-key",
            )
            val client = ManusClient(cfg, pollIntervalMs = 1)
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(client, cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой галерею") }
            assertEquals(listOf("галерея"), rec.launched)
            assertTrue(statuses.any { it.startsWith("Выполняю:") })
        } finally { server.shutdown() }
    }

    @Test fun manusFirstPoll404IsRetriedNotFatal() {
        // Гонка регистрации: первый опрос отвечает 404 «task not found» —
        // клиент обязан повторить опрос и дойти до результата, а не падать.
        val server = MockWebServer(); server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            server.enqueue(manusCreateOk("task-404"))
            server.enqueue(MockResponse().setResponseCode(404)
                .setBody("""{"ok":false,"error":{"code":"not_found","message":"task not found"}}"""))
            server.enqueue(manusCompleted("task-404", "Хорошо, открываю Настройки."))
            server.enqueue(manusCreateOk("task-404b"))
            server.enqueue(manusCompleted("task-404b", """{"say":"Готово","commands":[]}"""))
            val cfg = ProviderConfig(
                presetId = ProviderPresets.ID_CUE, baseUrl = base,
                model = "manus-1.6", apiKey = "test-key",
            )
            val client = ManusClient(cfg, pollIntervalMs = 1)
            val rec = RecordingExecutor(FakeBackend())
            val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
            val eng = engine(client, cfg, rec.executor, statuses, says)
            runBlocking { eng.runTask("открой настройки") }
            assertEquals(listOf("настройки"), rec.launched)
            assertTrue(statuses.any { it.startsWith("Выполняю:") })
        } finally { server.shutdown() }
    }

    @Test fun manusParseTaskReadsFinalAssistantText() {
        val raw = """{"status":"completed","output":[{"role":"user","content":[{"type":"output_text","text":"задача"}]},{"role":"assistant","content":[{"type":"output_text","text":"Первый ответ"}]},{"role":"assistant","content":[{"type":"output_text","text":"Финальный ответ"}]}]}"""
        val (status, text, _) = ManusClient.parseTask(raw)
        assertEquals("completed", status)
        assertEquals("Финальный ответ", text)
    }

    @Test fun manusParseListMessagesReadsStatusAndLastAssistantText() {
        val raw = """{"ok":true,"task_id":"t1","messages":[""" +
            """{"id":"e3","type":"status_update","timestamp":300,"status_update":{"agent_status":"stopped"}},""" +
            """{"id":"e2","type":"assistant_message","timestamp":200,"assistant_message":{"content":"Финальный"}},""" +
            """{"id":"e1","type":"assistant_message","timestamp":100,"assistant_message":{"content":"Ранний"}}]}"""
        val poll = ManusClient.parseListMessages(raw)
        assertEquals("stopped", poll.status)
        assertEquals("Финальный", poll.text)
    }

    // ---------- Локальная модель: тот же контракт LlmClient ----------

    @Test fun localModelContractEndToEnd() {
        // MediaPipe LLM Inference на JVM недоступен; контракт тот же:
        // LlmClient.chat(history с экраном) → ReplyParser → команды → executor.
        val client = FakeClient(
            ProviderPresets.ID_LOCAL,
            replyText = "",
            replies = listOf(
                """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"настройки"}]}""",
                """{"say":"Готово","commands":[]}""",
            ),
        )
        val cfg = config(ProviderPresets.ID_LOCAL)
        val rec = RecordingExecutor(FakeBackend())
        val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
        val eng = engine(client, cfg, rec.executor, statuses, says)
        runBlocking { eng.runTask("открой настройки") }
        assertEquals(listOf("настройки"), rec.launched)
        val hist = client.histories.first()
        assertTrue(hist.any { it.content.contains("Элементы на экране") })
        assertTrue(hist.none { it.imageBase64Png != null })
        assertTrue(says.any { it.contains("Настройки") })
    }

    // ---------- Ошибка запуска приложения видна человеку ----------

    @Test fun appNotFoundIsReportedInRussian() {
        val client = FakeClient(
            ProviderPresets.ID_CUE,
            """{"say":"Открываю","commands":[{"type":"computer.launch_app","name":"несуществующее"}]}"""
        )
        val cfg = config(ProviderPresets.ID_CUE)
        val rec = RecordingExecutor(FakeBackend(), launchStatus = "app_not_found")
        val statuses = mutableListOf<String>(); val says = mutableListOf<String>()
        val eng = engine(client, cfg, rec.executor, statuses, says)
        val answer = runBlocking { eng.runTask("открой несуществующее") }
        assertTrue(answer.contains("Приложение не найдено"))
        assertTrue(statuses.any { it.contains("Приложение не найдено") })
    }

    // ---------- Парсер: форматы провайдеров ----------

    @Test fun parserHandlesMarkdownFencePrefixAndRepairs() {
        val fenced = ReplyParser.parse("Вот результат:\n```json\n{\"say\":\"Готово\",\"commands\":[{\"type\":\"computer.launch_app\",\"name\":\"настройки\"}]}\n```")
        assertEquals("Готово", fenced.text)
        assertEquals(1, fenced.commands.size)
        assertEquals("computer.launch_app", fenced.commands[0].optString("type"))

        val prefixed = ReplyParser.parse("Конечно! {\"say\":\"Открываю\",\"commands\":[{\"action\":\"click\",\"x\":0.5,\"y\":0.5}]}")
        assertEquals("Открываю", prefixed.text)
        assertEquals("computer.click", prefixed.commands[0].optString("type"))

        val repaired = ReplyParser.parse("{'say':'Открываю галерею','commands':[{'type':'computer.launch_app','name':'галерея',},]}")
        assertEquals(1, repaired.commands.size)
        assertEquals("галерея", repaired.commands[0].optString("name"))

        val altKeys = ReplyParser.parse("{\"message\":\"Открываю\",\"actions\":[{\"command\":\"launch_app\",\"app\":\"настройки\"}]}")
        assertEquals("Открываю", altKeys.text)
        assertEquals("computer.launch_app", altKeys.commands[0].optString("type"))
    }

    @Test fun parserFallbackOnlyForImperativeOpen() {
        assertEquals(1, ReplyParser.parse("Хорошо, открываю Настройки.").commands.size)
        assertEquals(1, ReplyParser.parse("Сейчас открою галерею").commands.size)
        assertEquals(1, ReplyParser.parse("Запускаю камеру").commands.size)
        assertTrue(ReplyParser.parse("Что такое настройки? Это раздел системы.").commands.isEmpty())
        assertTrue(ReplyParser.parse("Настройки — это экран управления телефоном.").commands.isEmpty())
        val cmd = ReplyParser.parse("Хорошо, открываю Настройки.").commands[0]
        assertEquals("computer.launch_app", cmd.optString("type"))
        assertEquals("настройки", cmd.optString("name"))
    }

    // ---------- Алиасы запуска приложений ----------

    @Test fun russianAppAliasesResolve() {
        val settings = com.skyphone.overlay.input.selectAppLaunch(
            "настройки", { false }, "", { null }, { emptyList() },
        )
        assertEquals(com.skyphone.overlay.input.AppLaunchResolution.SETTINGS, settings.first)
        val camera = com.skyphone.overlay.input.selectAppLaunch(
            "камера", { false }, "", { null }, { emptyList() },
        )
        assertEquals(com.skyphone.overlay.input.AppLaunchResolution.CAMERA, camera.first)
        val galleryPkgs = com.skyphone.overlay.input.aliasPackageCandidates("галерея", "samsung")
        assertTrue(galleryPkgs.contains("com.sec.android.gallery3d"))
        val galleryLabels = com.skyphone.overlay.input.aliasLabels("галерея")
        assertTrue(galleryLabels.contains("фотографии"))
        val calcPkgs = com.skyphone.overlay.input.aliasPackageCandidates("калькулятор", "xiaomi")
        assertTrue(calcPkgs.contains("com.miui.calculator"))
    }
}
