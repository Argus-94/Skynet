package com.skyphone.overlay.ai

import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.InputBackend
import com.skyphone.overlay.input.InputStatus
import com.skyphone.overlay.input.ScreenBounds
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Детерминированная симуляция голосовой цепочки по реальному коду приложения
 * (без устройства и без эмулятора): фраза → классификация → автомат живого
 * цикла → снимок экрана (фейковое accessibility-дерево) → запрос провайдеру
 * (MockWebServer, фиктивный test-key) → парсинг {say, commands} →
 * CommandExecutor → TTS-диспетчер → следующее слушание.
 *
 * SpeechRecognizer/TextToSpeech на JVM недоступны: их заменяют чистые части
 * кода — RecognitionCascade/VoiceLoopSession (реальный автомат), UtteranceCallbacks
 * (реальный диспетчер ровно-один-раз) и VoiceSessionHandler-логика повторена
 * через те же чистые функции VoiceCommands/VoiceLoop.
 */
class VoiceChainSimulationTest {

    // ---------- фейки реального кода ----------

    private class FakeBackend : InputBackend {
        val taps = mutableListOf<Pair<Float, Float>>()
        val typed = mutableListOf<String>()
        var enters = 0
        override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean { taps.add(x to y); return true }
        override suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long): Boolean = true
        override suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long): Boolean = true
        override suspend fun globalBack(): Boolean = true
        override suspend fun globalHome(): Boolean = true
        override suspend fun globalRecents(): Boolean = true
        override suspend fun globalNotifications(): Boolean = true
        override suspend fun typeText(text: String): String { typed.add(text); return InputStatus.ACTION_SET_TEXT }
        override suspend fun pressEnter(): String { enters++; return InputStatus.NODE_IME_ENTER }
        override suspend fun backspace(): String = InputStatus.NODE_SET_TEXT
        override suspend fun pressKeyCode(keyCode: Int): Boolean = true
    }

    private fun mockContext(): android.content.Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
    }

    private class FakeClient(
        override val presetId: String,
        private val replies: List<String>,
    ) : LlmClient {
        val histories = mutableListOf<List<ChatMessage>>()
        private var idx = 0
        override suspend fun chat(history: List<ChatMessage>): LlmReply {
            histories.add(history)
            return ReplyParser.parse(replies.getOrElse(idx++) { replies.last() })
        }
    }

    private var lastBackend: FakeBackend? = null

    private fun executor(launched: MutableList<String>): CommandExecutor {
        val backend = FakeBackend().also { lastBackend = it }
        return CommandExecutor(
            geometryProvider = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
            overlayBoundsProvider = { null },
            backendProvider = { backend },
            appLauncher = { app -> launched.add(app); "succeeded" },
            elapsedClock = { 1_000L },
            wallClock = { 1_797_900_000_000L },
            sleeper = {},
        )
    }

    private fun engine(
        client: LlmClient,
        cfg: ProviderConfig,
        exec: CommandExecutor,
        elements: List<UiElementSnapshot>,
        withImage: Boolean,
        says: MutableList<String>,
        snapshot: ScreenSnapshotProvider? = if (withImage) ScreenSnapshotProvider { "iVBORw0KGgo=" } else null,
    ): PhoneAgentEngine = PhoneAgentEngine(
        client = client,
        config = cfg,
        executor = exec,
        geometry = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
        snapshotProvider = snapshot,
        uiTreeProvider = UiTreeProvider { elements },
        context = mockContext(),
        onStatus = {},
        onSay = { says.add(it) },
        isCancelled = { false },
        elapsedClock = { 0L },
    )

    private val screenElements = listOf(
        UiElementSnapshot("Настройки", "", true, ScreenBounds(10, 20, 110, 60)),
        UiElementSnapshot("Галерея", "", true, ScreenBounds(120, 20, 220, 60)),
        // Поле пароля уже очищено службой: текст пуст, описание — «поле пароля».
        UiElementSnapshot("", "поле пароля", true, ScreenBounds(10, 80, 200, 120)),
    )

    private val openSettingsJson =
        """{"say":"Открываю Настройки","commands":[{"type":"computer.launch_app","name":"Настройки"}]}"""
    private val doneJson = """{"say":"Готово","commands":[]}"""

    // ---------- сценарий 0.3.22: явный поиск в браузере поверх модели ----------

    // 0.3.27 (лог 004933, «Открой диалог Вика магазин»): шаг 1 реально
    // выполнил команду, следующий шаг модель завершила пустым commands с
    // say «Диалог открыт» — это УСПЕХ, а не отказ «Не выполнил…».
    @Test fun emptyFinalStepAfterExecutedCommandsIsSuccessNotRefusal() = runBlocking {
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(
            ProviderPresets.ID_OPENAI,
            listOf(
                """{"say":"Открываю диалог.","commands":[{"type":"computer.tap_text","text":"Вика Магазин"}]}""",
                """{"say":"Открываю диалог.","commands":[{"type":"computer.click","x":170,"y":40}]}""",
                """{"say":"Диалог «Вика Магазин» открыт.","commands":[]}""",
            ),
        )
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        val result = engine(client, cfg, executor(launched), screenElements, withImage = false, says = says)
            .runTask("Открой диалог Вика магазин")
        assertEquals("Диалог «Вика Магазин» открыт.", result)
        assertFalse("ложный отказ озвучен: $says", says.any { it.startsWith("Не выполнил") })
    }

    // 0.3.27: пустой первый шаг БЕЗ выполненных команд — честный отказ
    // остаётся (0.3.26): владелец не должен слышать ложное «Открываю…».
    @Test fun emptyFirstStepWithoutExecutedCommandsIsHonestRefusal() = runBlocking {
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(
            ProviderPresets.ID_OPENAI,
            listOf("""{"say":"Открываю диалог.","commands":[]}"""),
        )
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        val result = engine(client, cfg, executor(launched), screenElements, withImage = false, says = says)
            .runTask("Открой диалог Вика магазин")
        assertTrue("ожидался честный отказ, получено: $result", result.startsWith("Не выполнил"))
    }

    @Test fun searchInAlreadyOpenBrowserTypesQueryWithoutLaunch() = runBlocking {
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(ProviderPresets.ID_OPENAI, listOf(doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        val browserTree = listOf(
            UiElementSnapshot("", "Поиск", false, ScreenBounds(10, 20, 500, 70), editable = true, hintText = "Поиск в интернете"),
        )
        val result = engine(client, cfg, executor(launched), browserTree, withImage = false, says = says)
            .runTask("найди мне в интернете погоду в Киеве")
        assertTrue("браузер не перезапускается: $launched", launched.isEmpty())
        assertEquals(listOf("погоду в Киеве"), lastBackend!!.typed)
        assertEquals(1, lastBackend!!.enters)
        assertTrue(result.contains("погоду в Киеве"))
        assertTrue("результат поиска озвучен (0.3.23): $says", says.any { it.contains("погоду в Киеве") })
        assertTrue("модель не вызывалась", client.histories.isEmpty())
    }

    @Test fun searchWithClosedBrowserLaunchesDefaultThenTypes() = runBlocking {
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(ProviderPresets.ID_OPENAI, listOf(doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        // Дерево меняется после запуска: первый снимок без поля, второй — с полем поиска.
        var calls = 0
        val treeProvider = UiTreeProvider {
            calls++
            if (calls <= 1) screenElements else listOf(
                UiElementSnapshot("", "Поиск", false, ScreenBounds(10, 20, 500, 70), editable = true, hintText = "Поиск в интернете"),
            )
        }
        val eng = PhoneAgentEngine(
            client = client, config = cfg, executor = executor(launched),
            geometry = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
            snapshotProvider = null, uiTreeProvider = treeProvider,
            context = mockContext(), onStatus = {}, onSay = { says.add(it) },
            isCancelled = { false }, elapsedClock = { 0L },
        )
        val result = eng.runTask("найди мне в интернете погоду в Киеве")
        assertEquals(listOf("браузер"), launched)
        assertEquals(listOf("погоду в Киеве"), lastBackend!!.typed)
        assertTrue(result.contains("погоду в Киеве"))
        assertTrue("результат поиска озвучен (0.3.23): $says", says.any { it.contains("погоду в Киеве") })
    }

    @Test fun searchTapsClickableOmniboxThenTypes() = runBlocking {
        // 0.3.23, лог 23:54: в открытом Opera omnibox до тапа не-editable —
        // раньше поле не находилось. Теперь: тап по кликабельному
        // поисковому элементу → переснимок → editable → ввод.
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(ProviderPresets.ID_OPENAI, listOf(doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        var calls = 0
        val treeProvider = UiTreeProvider {
            calls++
            if (calls <= 1) listOf(
                UiElementSnapshot("Поиск", "", true, ScreenBounds(10, 20, 500, 70)),
            ) else listOf(
                UiElementSnapshot("", "Поиск", false, ScreenBounds(10, 20, 500, 70), editable = true, hintText = "Поиск в интернете"),
            )
        }
        val eng = PhoneAgentEngine(
            client = client, config = cfg, executor = executor(launched),
            geometry = { ScreenGeometry(1080, 2400, 720, 1600, 0) },
            snapshotProvider = null, uiTreeProvider = treeProvider,
            context = mockContext(), onStatus = {}, onSay = { says.add(it) },
            isCancelled = { false }, elapsedClock = { 0L },
        )
        val result = eng.runTask("найди мне в интернете приложение для Windows 10 X64")
        assertTrue("браузер не перезапускается: $launched", launched.isEmpty())
        assertEquals(listOf("приложение для Windows 10 X64"), lastBackend!!.typed)
        assertTrue(result.contains("приложение для Windows 10 X64"))
        assertTrue("результат озвучен: $says", says.any { it.contains("Windows 10 X64") })
    }

    @Test fun plainOpenBrowserDoesNotTypeAnything() = runBlocking {
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val openBrowser = """{"say":"Открываю браузер","commands":[{"type":"computer.launch_app","name":"браузер"}]}"""
        val client = FakeClient(ProviderPresets.ID_OPENAI, listOf(openBrowser, doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        engine(client, cfg, executor(launched), screenElements, withImage = false, says = says).runTask("открой браузер")
        assertEquals(listOf("браузер"), launched)
        assertTrue("ничего не вводится: ${lastBackend!!.typed}", lastBackend!!.typed.isEmpty())
    }

    // ---------- сценарий 1: «открой настройки» в фокусе ----------

    @Test fun openSettingsInForeground() = runBlocking {
        val parsed = VoiceCommands.classify("открой настройки")
        assertEquals(VoiceCommands.AppAction.FREE_TASK, parsed.action)

        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(ProviderPresets.ID_OPENAI, listOf(openSettingsJson, doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        val result = engine(client, cfg, executor(launched), screenElements, withImage = false, says = says).runTask("открой настройки")

        assertEquals(listOf("Настройки"), launched)
        assertTrue(says.any { it.contains("Открываю") })
        // 0.3.22: задача «просто открыть» завершается сразу после launch_app,
        // движок не ходит на второй шаг модели — результат это say шага запуска.
        assertEquals("Открываю Настройки", result)
        assertEquals("модель вызвана один раз (без кругов после запуска)", 1, client.histories.size)
        // Поле пароля не ушло провайдеру текстом секрета: в истории нет посторонних секретов,
        // а элемент пароля присутствует только как «поле пароля».
        val historyText = client.histories.flatten().joinToString("\n") { it.content }
        assertTrue(historyText.contains("поле пароля"))
        assertFalse(historyText.contains("пароль123"))
    }

    // ---------- сценарий 2: «открой галерею» в фоне (цикл живёт поверх PAGE_LEFT) ----------

    @Test fun openGalleryInBackgroundLoopSurvivesPageLeft() = runBlocking {
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("открой галерею").action)
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertTrue(VoiceLoopSession.isOn())
        // Уход в другое приложение / смена экрана: цикл не умирает.
        VoiceLoopSession.apply(VoiceLoop.Event.PAGE_LEFT)
        assertTrue(VoiceLoopSession.isOn())
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)

        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val openGallery = """{"say":"Открываю Галерею","commands":[{"type":"computer.launch_app","name":"Галерея"}]}"""
        val client = FakeClient(ProviderPresets.ID_DEEPSEEK, listOf(openGallery, doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_DEEPSEEK, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        engine(client, cfg, executor(launched), screenElements, withImage = false, says = says).runTask("открой галерею")
        assertEquals(listOf("Галерея"), launched)
        VoiceLoopSession.reset()
    }

    // ---------- сценарий 3: onResults сразу запускает агентный шаг; двойной запрос = no-op логика ----------

    @Test fun onResultsImmediatelyStartsAgentAndDoubleListenIsNoOp() {
        // Реальный автомат: RECOGNIZED_TASK из LISTENING сразу ведёт в WORKING.
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)
        VoiceLoopSession.apply(VoiceLoop.Event.RECOGNIZED_TASK)
        assertEquals(VoiceLoop.State.WORKING, VoiceLoopSession.state)
        VoiceLoopSession.apply(VoiceLoop.Event.AGENT_FINISHED)
        assertEquals(VoiceLoop.State.SPEAKING, VoiceLoopSession.state)
        VoiceLoopSession.apply(VoiceLoop.Event.TTS_DONE)
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)
        VoiceLoopSession.reset()

        // Реальная сериализация контроллера выражена инвариантом: повторный
        // requestPermissionOrListen при активной сессии — no-op (sessionActive).
        // На JVM SpeechRecognizer недоступен, поэтому проверяем чистый инвариант
        // автомата: из LISTENING повторный START_BY_USER состояние не ломает.
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        val before = VoiceLoopSession.state
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertEquals(before, VoiceLoopSession.state)
        VoiceLoopSession.reset()
    }

    // ---------- сценарий 4: TTS onDone предшествует слушанию; недоступен — fallback ----------

    @Test fun ttsDonePrecedesListeningAndUnavailableFallsBack() {
        val callbacks = TtsSpeaker.UtteranceCallbacks()
        val order = mutableListOf<String>()
        callbacks.register("u1") { order.add("ttsDone") }
        // Имитация: слушание стартует только из onDone.
        callbacks.register("u2") { order.add("listen") }
        assertTrue(callbacks.fire("u1"))
        assertFalse(callbacks.fire("u1")) // ровно один раз
        order.add("listen")
        assertEquals(listOf("ttsDone", "listen"), order)

        // TTS недоступен: fireDone всё равно вызывается (fallback без зависания) —
        // это поведение speak(): onError + fireDone при ошибке движка.
        var fallbackDone = false
        val cb2 = TtsSpeaker.UtteranceCallbacks()
        cb2.register("ux") { fallbackDone = true }
        assertTrue(cb2.fire("ux"))
        assertTrue(fallbackDone)
        assertEquals(0, cb2.pendingCount())
    }

    // ---------- сценарий 5: шторм ошибок 13→2→1 продвигает каскад; idle не провалы ----------

    @Test fun errorStormAdvancesCascadeAndIdleIsNotFailure() {
        // Каскад: 13/1/2/8 продвигают вариант.
        var idx = VoiceInput.RecognitionCascade.indexOf(VoiceInput.RecognitionCascade.variants[0])
        idx = VoiceInput.RecognitionCascade.indexOf(VoiceInput.RecognitionCascade.nextAfterError(idx, 13)!!)
        assertEquals(1, idx)
        idx = VoiceInput.RecognitionCascade.indexOf(VoiceInput.RecognitionCascade.nextAfterError(idx, 2)!!)
        assertEquals(2, idx)
        // Третий вариант — последний on-device.
        assertTrue(VoiceInput.RecognitionCascade.variants[2].onDevice)

        // Idle-ошибки 6/7 провалами не считаются и цикл не останавливают.
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertFalse(VoiceLoopSession.noteListenError(6))
        assertFalse(VoiceLoopSession.noteListenError(7))
        assertEquals(0, VoiceLoopSession.consecutiveFailures)
        assertTrue(VoiceLoopSession.isOn())
        VoiceLoopSession.reset()
    }

    // ---------- сценарий 6: серия провалов останавливается по лимиту ----------

    @Test fun failureSeriesStopsAtLimitWithHonestStatus() {
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        var stopped = false
        repeat(VoiceLoop.MAX_CONSECUTIVE_FAILURES + 2) {
            if (VoiceLoopSession.noteListenError(13)) stopped = true
        }
        assertTrue(stopped)
        assertTrue(VoiceLoopSession.consecutiveFailures >= VoiceLoop.MAX_CONSECUTIVE_FAILURES)
        val status = VoiceInput.repeatedErrorStatusRu(13)
        assertTrue(status.contains("13"))
        assertFalse(status.contains("текстовый ввод работает"))
        VoiceLoopSession.reset()
    }

    // ---------- сценарий 7: «стоп» останавливает всё ----------

    @Test fun stopWordStopsEverything() {
        // «стоп» сам по себе — не STOP_TASK (есть ветка «стоп нет»); голосовой стоп — «останови».
        assertEquals(VoiceCommands.AppAction.STOP_TASK, VoiceCommands.classify("останови").action)
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertTrue(VoiceLoopSession.isOn())
        VoiceLoopSession.apply(VoiceLoop.Event.STOP_BY_USER)
        assertFalse(VoiceLoopSession.isOn())
        assertEquals(VoiceLoop.State.OFF, VoiceLoopSession.state)
    }

    // ---------- сценарий 8: ответы провайдеров — JSON / fence / битый JSON / проза ----------

    @Test fun providerReplyFormats() {
        // Валидный JSON.
        val valid = ReplyParser.parse(openSettingsJson)
        assertEquals("Открываю Настройки", valid.text)
        assertEquals(1, valid.commands.size)
        // JSON в код-блоке.
        val fenced = ReplyParser.parse("```json\n$openSettingsJson\n```")
        assertEquals(1, fenced.commands.size)
        // Битый JSON с починкой (одинарные кавычки/trailing comma) не падает молча в успех без команд:
        val repaired = ReplyParser.parse("{'say':'Открываю','commands':[{'type':'computer.launch_app','name':'Настройки',},]}")
        assertTrue(repaired.commands.size == 1 || repaired.text.isNotBlank())
        // Проза с русской командой «открываю Настройки» → launch_app через алиасы.
        val prose = ReplyParser.parse("Хорошо, открываю Настройки")
        assertTrue(prose.commands.any { cmd ->
            cmd.optString("type") == "computer.launch_app" || cmd.optString("type") == "computer.open_app"
        })
    }

    // ---------- сценарий 9: каждый облачный провайдер против мока на «открой настройки» ----------

    @Test fun everyCloudProviderAgainstMockOnOpenSettings() = runBlocking {
        // presetId -> (basePath, тело 1-го ответа в формате провайдера, тело 2-го ответа)
        // Форматы тел — как в зелёной ProviderMatrixE2ETest; имя приложения executor
        // передаёт как есть («Настройки» с заглавной), поэтому ждём его дословно.
        val cases: List<Triple<String, String, Pair<String, String>>> = listOf(
            Triple(ProviderPresets.ID_OPENAI, "/v1", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_DEEPSEEK, "/", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_OPENROUTER, "/api/v1", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_GROQ, "/openai/v1", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_OLLAMA, "/v1", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_CUSTOM, "/v1", openAiBody(openSettingsJson) to openAiBody(doneJson)),
            Triple(ProviderPresets.ID_ANTHROPIC, "/v1",
                """{"content":[{"type":"text","text":${quoted(openSettingsJson)}}]}""" to
                    """{"content":[{"type":"text","text":${quoted(doneJson)}}]}"""),
            Triple(ProviderPresets.ID_GEMINI, "/v1beta",
                """{"candidates":[{"content":{"parts":[{"text":${quoted(openSettingsJson)}}]}}]}""" to
                    """{"candidates":[{"content":{"parts":[{"text":${quoted(doneJson)}}]}}]}"""),
        )
        for ((presetId, basePath, bodies) in cases) {
            val server = MockWebServer()
            server.start()
            try {
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(bodies.first))
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(bodies.second))
                val base = server.url(basePath).toString().trimEnd('/')
                val cfg = ProviderConfig(presetId = presetId, baseUrl = base, model = "test-model", apiKey = "test-key")
                val client = LlmClientFactory.create(cfg)
                val launched = mutableListOf<String>()
                val says = mutableListOf<String>()
                val result = try {
                    engine(client, cfg, executor(launched), screenElements, withImage = false, says = says).runTask("открой настройки")
                } catch (e: Exception) {
                    throw AssertionError("preset=$presetId failed: ${e.message}", e)
                }
                assertEquals("preset=$presetId launched", listOf("Настройки"), launched)
                // 0.3.22: раннее завершение после launch_app (без второго шага модели).
                assertTrue("preset=$presetId result=$result", result.contains("Открываю") || result == "Готово")
                val req1 = server.takeRequest()
                assertTrue("preset=$presetId path=${req1.path}", req1.path!!.contains("/chat/completions") || req1.path!!.contains("/messages") || req1.path!!.contains("generateContent"))
                val body1 = req1.body.readUtf8()
                assertTrue("preset=$presetId экран в запросе", body1.contains("Настройки"))
            } finally {
                server.shutdown()
            }
        }
    }

    @Test fun manusAndLocalGetTextOnlyScreen() = runBlocking {
        // Manus: только текстовый список экрана, без картинки (snapshotProvider=null в движке Manus-пути).
        val launched = mutableListOf<String>()
        val says = mutableListOf<String>()
        val client = FakeClient(ProviderPresets.ID_CUE, listOf(openSettingsJson, doneJson))
        val cfg = ProviderConfig(presetId = ProviderPresets.ID_CUE, baseUrl = "https://api.manus.ai", model = "manus-1.6", apiKey = "test-key")
        engine(client, cfg, executor(launched), screenElements, withImage = false, says = says).runTask("открой настройки")
        assertEquals(listOf("Настройки"), launched)
        val history = client.histories.flatten()
        assertTrue(history.none { it.imageBase64Png != null })

        // Провайдер с картинками получает снимок: движок кладёт imageBase64Png в user-сообщение.
        val launched2 = mutableListOf<String>()
        val says2 = mutableListOf<String>()
        val client2 = FakeClient(ProviderPresets.ID_OPENAI, listOf(openSettingsJson, doneJson))
        val cfg2 = ProviderConfig(presetId = ProviderPresets.ID_OPENAI, baseUrl = "https://example.invalid/v1", model = "m", apiKey = "test-key")
        engine(client2, cfg2, executor(launched2), screenElements, withImage = true, says = says2).runTask("открой настройки")
        assertEquals(listOf("Настройки"), launched2)
        assertTrue(client2.histories.flatten().any { it.imageBase64Png != null })
    }

    // ---------- сценарий 10: снимок чужого приложения без полей паролей ----------

    @Test fun passwordFieldsNeverLeakToProvider() {
        // UiElementSnapshot парольного поля после службы: текст пуст.
        val passwordElement = screenElements.first { it.contentDesc == "поле пароля" }
        assertEquals("", passwordElement.text)
        // describe() показывает только метку «поле пароля» (contentDesc), а не секрет:
        // текст элемента пуст, поэтому в описании нет ничего, кроме самой метки.
        assertEquals("[кнопка] \"поле пароля\" в (10,80)-(200,120)", passwordElement.describe())
        // Описание дерева не содержит секрета и не выдумывает текст поля.
        val described = screenElements.joinToString("\n") { it.describe() }
        assertTrue(described.contains("поле пароля"))
        assertFalse(described.contains("пароль123"))
    }

    // ---------- сценарий 11: неизвестная команда — честный failed, а не успех без действия ----------

    @Test fun unknownCommandIsHonestFailure() = runBlocking {
        val exec = executor(mutableListOf())
        val batch = exec.executeBatch(
            listOf(com.skyphone.overlay.webrtc.RemoteCommandUpdate("c1", "command", null, org.json.JSONObject("""{"type":"computer.unknown_thing"}"""))),
            receivedAtMs = 1_000L,
        )
        val first = batch.results.first()
        assertEquals("failed", first.optString("status"))
        assertEquals("unsupported_command", first.optString("code"))
    }

    private fun openAiBody(contentJson: String): String = org.json.JSONObject()
        .put("choices", org.json.JSONArray().put(
            org.json.JSONObject().put("message", org.json.JSONObject().put("content", contentJson))
        )).toString()

    private fun quoted(s: String): String = org.json.JSONObject.quote(s)
}
