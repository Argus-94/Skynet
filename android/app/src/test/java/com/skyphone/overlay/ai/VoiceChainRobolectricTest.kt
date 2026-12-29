package com.skyphone.overlay.ai

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.UtteranceProgressListener
import com.skyphone.overlay.service.VoiceLoopService
import com.skyphone.overlay.ui.AppVoiceSession
import com.skyphone.overlay.ui.VoiceController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Те же сценарии голосовой цепочки, но поверх НАСТОЯЩИХ Android-классов
 * приложения (VoiceLoopService, TtsSpeaker, VoiceController) через тени
 * Robolectric (ShadowSpeechRecognizer / ShadowTextToSpeech / ServiceController)
 * на targetSdk 36 проекта.
 *
 * Платформенный гейт ([platformGate]): в sandbox linux-aarch64 тени не
 * запускаются — дословно проверено прогоном 2026-12-28 (Robolectric 4.16.1,
 * JDK 21): "java.lang.AssertionError: The Robolectric native runtime is not
 * supported on Linux (aarch64)" на всех 6 тестах до логики приложения, плюс
 * "Android SDK 36 requires Java 21 (have Java 17)" под проектным JDK 17.
 * Флага отключения native runtime в DefaultNativeRuntimeLoader нет (строки
 * класса проверены javap/strings), aarch64-сборки native runtime не
 * существует. Поэтому на linux-aarch64 класс честно пропускается через
 * assumption в @BeforeClass (до инициализации Robolectric); на x86_64-хосте
 * сценарии ниже выполняются поверх настоящих классов.
 *
 * Эквивалентность фейковой симуляции (VoiceChainSimulationTest) настоящим
 * классам: общие чистые части (VoiceLoop/VoiceLoopSession/RecognitionCascade/
 * UtteranceCallbacks/ReplyParser/PhoneAgentEngine/CommandExecutor) — те же
 * переходы автомата. Неэквивалентность: поведение конкретного
 * RecognitionService и TTS-движка на телефоне (тайминги аудио, коды ошибок
 * сервиса, audio focus в фоне) тени не моделируют — это только живое устройство.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class VoiceChainRobolectricTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun platformGate() {
            org.junit.Assume.assumeTrue(
                "Robolectric native runtime не поддерживает Linux aarch64 " +
                    "(дословно: 'The Robolectric native runtime is not supported on Linux (aarch64)'); " +
                    "SDK 36 дополнительно требует Java 21",
                System.getProperty("os.arch")?.contains("aarch64") != true &&
                    System.getProperty("os.arch")?.contains("arm") != true,
            )
        }
    }

    private fun appContext() = RuntimeEnvironment.getApplication()

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Before
    fun setUp() {
        VoiceLoopSession.reset()
        TtsSpeaker.resetForTest()
        AppVoiceSession.resetForTest()
        ShadowSpeechRecognizer.reset()
        ShadowTextToSpeech.reset()
        Shadows.shadowOf(appContext()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    }

    @After
    fun tearDown() {
        TtsSpeaker.resetForTest()
        AppVoiceSession.resetForTest()
        VoiceLoopSession.reset()
        ShadowSpeechRecognizer.reset()
        ShadowTextToSpeech.reset()
    }

    // ---------- 1. VoiceLoopService на настоящем ServiceController ----------

    @Test
    fun serviceStartsWithActionStartAndStopsWithActionStop() {
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertTrue(VoiceLoopSession.isOn())

        val intent = Intent(appContext(), VoiceLoopService::class.java)
            .setAction(VoiceLoopService.ACTION_START)
        val controller = Robolectric.buildService(VoiceLoopService::class.java, intent)
        val service = controller.create().get()
        assertNotNull(service)

        controller.startCommand(0, 1)
        idleMain()
        assertTrue("сервис поднялся и держит foreground", VoiceLoopService.running)

        // ACTION_STOP: единый stopEverything внутри сервиса.
        val stopIntent = Intent(appContext(), VoiceLoopService::class.java)
            .setAction(VoiceLoopService.ACTION_STOP)
        val stopController = Robolectric.buildService(VoiceLoopService::class.java, stopIntent)
        val stopService = stopController.create().get()
        stopService.onStartCommand(stopIntent, 0, 2)
        idleMain()
        assertFalse("явный стоп выключает цикл", VoiceLoopSession.isOn())

        controller.destroy()
        stopController.destroy()
        assertFalse(VoiceLoopService.running)
    }

    @Test
    fun serviceNullIntentRestartStopsWhenLoopOff() {
        // Системный рестарт (intent == null) при выключенном цикле:
        // сервис обязан сам остановиться, а не висеть foreground-ом.
        VoiceLoopSession.reset()
        assertFalse(VoiceLoopSession.isOn())
        val controller = Robolectric.buildService(VoiceLoopService::class.java)
        val service = controller.create().get()
        val result = service.onStartCommand(null, 0, 7)
        idleMain()
        assertEquals(
            "START_NOT_STICKY при честном отказе от рестарта",
            android.app.Service.START_NOT_STICKY, result,
        )
        assertFalse(VoiceLoopService.running)
        controller.destroy()
    }

    // ---------- 2. TtsSpeaker против настоящего TextToSpeech (тень) ----------

    @Test
    fun ttsSpeakOnDoneExactlyOnceThroughRealEngine() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag("ru-RU"))

        val doneCount = AtomicInteger(0)
        val errors = mutableListOf<String>()
        TtsSpeaker.speak(
            context = appContext(),
            text = "Живой голосовой цикл включён. Скажите задачу.",
            onDone = { doneCount.incrementAndGet() },
            onError = { errors.add(it) },
        )
        idleMain()

        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull("TtsSpeaker создал настоящий TextToSpeech", engine)
        val shadow = Shadows.shadowOf(engine)
        assertEquals(
            "текст дошёл до движка дословно",
            "Живой голосовой цикл включён. Скажите задачу.", shadow.lastSpokenText,
        )
        assertTrue("utterance поставлен в очередь", shadow.spokenTextList.isNotEmpty())

        // Движок завершает произнесение: onDone ровно один раз.
        val listener = shadow.utteranceProgressListener
        assertNotNull("слушатель TtsSpeaker навешан на движок", listener)
        (listener as UtteranceProgressListener).onDone("skyphone-agent-1")
        idleMain()
        assertEquals(1, doneCount.get())
        // Повторный onDone того же utteranceId — игнорируется диспетчером.
        (listener as UtteranceProgressListener).onDone("skyphone-agent-1")
        idleMain()
        assertEquals("onDone ровно один раз", 1, doneCount.get())
        assertTrue("ошибок озвучки нет: $errors", errors.isEmpty())

        TtsSpeaker.shutdown()
        assertTrue("shutdown отпускает движок", shadow.isShutdown)
    }

    @Test
    fun ttsUnavailableLanguageStillFiresDoneOnce() {
        // Язык НЕ добавлен: setLanguage даст LANG_NOT_SUPPORTED,
        // TtsSpeaker обязан вызвать onError + fireDone (слушание не зависает).
        val doneCount = AtomicInteger(0)
        val errors = mutableListOf<String>()
        TtsSpeaker.speak(
            context = appContext(),
            text = "Привет",
            onDone = { doneCount.incrementAndGet() },
            onError = { errors.add(it) },
        )
        idleMain()
        assertEquals("onDone ровно один раз даже при недоступном TTS", 1, doneCount.get())
        assertTrue("честная ошибка пользователю: $errors", errors.isNotEmpty())
    }

    // ---------- 3. VoiceController против настоящего SpeechRecognizer (тень) ----------

    @Test
    fun recognizerSessionErrorCascadeAndDestroyBetweenSessions() {
        val states = mutableListOf<VoiceInput.MicState>()
        val texts = mutableListOf<String>()
        val errorCodes = mutableListOf<Int>()
        val controller = VoiceController(
            activity = null,
            appContext = appContext(),
            onState = { states.add(it) },
            onText = { texts.add(it) },
            onError = { },
            onErrorCode = { code, _ -> errorCodes.add(code) },
        )

        controller.requestPermissionOrListen()
        idleMain()
        assertTrue("слушание стартовало", controller.isListeningActive())
        val firstRecognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(firstRecognizer)
        val firstShadow = Shadows.shadowOf(firstRecognizer)
        assertFalse(firstShadow.isDestroyed)
        // Вариант №1 каскада: EXTRA_PREFER_OFFLINE=true.
        assertEquals(
            true,
            firstShadow.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
        )

        // Готовность речи НЕ сбрасывает серию (липкий вариант, как на устройстве).
        firstShadow.triggerOnReadyForSpeech(Bundle())
        idleMain()
        assertTrue(states.contains(VoiceInput.MicState.LISTENING))

        // Ошибка 13: экземпляр уничтожается, следующая сессия — новый экземпляр
        // со следующим вариантом каскада (сетевой, без офлайн-предпочтения).
        firstShadow.triggerOnError(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
        idleMain()
        assertEquals(listOf(SpeechRecognizer.ERROR_NETWORK_TIMEOUT), errorCodes)
        assertFalse(controller.isListeningActive())
        assertTrue("recognizer уничтожен после ошибки сессии", firstShadow.isDestroyed)

        controller.requestPermissionOrListen()
        idleMain()
        val secondRecognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(secondRecognizer)
        assertTrue("новый экземпляр между сессиями", secondRecognizer !== firstRecognizer)
        val secondShadow = Shadows.shadowOf(secondRecognizer)
        assertEquals(
            "вариант №2 каскада: без офлайн-предпочтения",
            false,
            secondShadow.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
        )

        // Успешный результат: текст уходит наверх, вариант сбрасывается.
        val results = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("открой настройки"))
        }
        secondShadow.triggerOnResults(results)
        idleMain()
        assertEquals(listOf("открой настройки"), texts)
        assertTrue("recognizer уничтожен после результата", secondShadow.isDestroyed)
        assertFalse(controller.isListeningActive())

        // Колбэки уничтоженного экземпляра игнорируются гардом recognizer!==rec.
        val textsBefore = texts.size
        firstShadow.triggerOnResults(results)
        idleMain()
        assertEquals("поздний onResults уничтоженного recognizer проигнорирован", textsBefore, texts.size)

        controller.stop()
    }

    @Test
    fun doubleListenRequestIsNoOpWithRealRecognizer() {
        val controller = VoiceController(
            activity = null,
            appContext = appContext(),
            onState = { },
            onText = { },
            onError = { },
        )
        controller.requestPermissionOrListen()
        idleMain()
        val first = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(first)
        // Повторный запрос при активной сессии — no-op: второй
        // startListening поверх первого на устройстве давал ошибку 5/13.
        controller.requestPermissionOrListen()
        idleMain()
        val latest = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertTrue("второй запрос не создал второй recognizer", latest === first)
        assertTrue(controller.isListeningActive())
        controller.stop()
        assertFalse(controller.isListeningActive())
    }
}
