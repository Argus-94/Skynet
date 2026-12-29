package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.edit
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.AppLog
import com.skyphone.overlay.Page
import com.skyphone.overlay.ai.AccessibilityGuide
import com.skyphone.overlay.ai.AccessibilityUiTree
import com.skyphone.overlay.ai.ApiKeyVault
import com.skyphone.overlay.ai.LlmClientFactory
import com.skyphone.overlay.ai.PhoneAgentEngine
import com.skyphone.overlay.ai.ProviderConfig
import com.skyphone.overlay.ai.CatalogModel
import com.skyphone.overlay.ai.DownloadException
import com.skyphone.overlay.ai.LocalModelCatalog
import com.skyphone.overlay.ai.ManusClient
import com.skyphone.overlay.ai.ModelDownloader
import com.skyphone.overlay.ai.ProviderPresets
import com.skyphone.overlay.ai.ScreenSnapshotProvider
import com.skyphone.overlay.ai.VoiceInput
import com.skyphone.overlay.ai.VoiceCommands
import com.skyphone.overlay.ai.VoiceLoop
import com.skyphone.overlay.ai.VoiceLoopSession
import com.skyphone.overlay.ai.PermissionStatuses
import com.skyphone.overlay.ai.TtsSpeaker
import com.skyphone.overlay.service.VoiceLoopService
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.RootInputBackend
import com.skyphone.overlay.input.RootInputConnection
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.localai.LocalMediaPipeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Контроллер голосового ввода на уровне приложения: SpeechRecognizer (ru-RU),
 * запрос разрешения RECORD_AUDIO с русским объяснением, состояния кнопки.
 * Живёт между экранами: уход со страницы и навигация цикл НЕ останавливают
 * (пользователь показывает экран телефону в других приложениях). Отменяется
 * только текущее прослушивание при необходимости; включённый цикл и
 * следующее слушание при возврате в приложение сохраняются.
 *
 * Строгая сериализация (по реальному логу устройства 0.3.7: двойные
 * startListening подряд давали code=5, а ошибка 13 повторялась 54 раза):
 * один экземпляр SpeechRecognizer, одно активное слушание за раз. Повторный
 * запрос при уже активном слушании — no-op с записью в лог. При ошибке 13
 * (ERROR_LANGUAGE_UNAVAILABLE) контроллер идёт по каскаду вариантов
 * [VoiceInput.RecognitionCascade] и сообщает код ошибки наверх через
 * [onErrorCode], чтобы обработчики цикла могли применить backoff и лимит
 * одинаковых ошибок вместо бесконечного рестарта.
 */
class VoiceController(
    activity: MainActivity?,
    internal val appContext: Context,
    private val onState: (VoiceInput.MicState) -> Unit,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onErrorCode: ((Int, String) -> Unit)? = null,
) {
    // Activity не храним: только WeakReference для запроса разрешения.
    // Контроллер переживает пересоздание экрана и не держит старый Activity/View.
    private val activityRef = java.lang.ref.WeakReference(activity)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private fun postToMain(block: () -> Unit) { mainHandler.post(block) }
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    /** Текущий вариант каскада распознавания (индекс в RecognitionCascade). */
    private var variantIndex = 0
    /** Идёт ли сейчас одна сессия слушания (от startListening до onError/onResults/cancel). */
    private var sessionActive = false
    /** Замеры одной сессии слушания для лога (wall-clock мс; только длительности). */
    private var sessionStartMs = 0L
    private var sessionReadyMs = 0L

    /** Идёт ли слушание прямо сейчас (для no-op повторных запросов и тестов). */
    fun isListeningActive(): Boolean = sessionActive

    fun requestPermissionOrListen() {
        // Повторный запрос при уже активном слушании — no-op: второй
        // startListening поверх первого сбивает recognizer в ошибку 5/13.
        if (sessionActive) {
            AppLog.i(AppLog.TAG_VOICE, "Запрос слушания: уже слушаем — повторный startListening пропущен (no-op)")
            return
        }
        AppLog.i(AppLog.TAG_VOICE, "Запрос слушания: разрешение микрофона=${appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED}")
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) {
            // Разрешение формально выдано, но AppOps может его игнорировать
            // (доступ отозван в настройках приложения): слушать нельзя,
            // честно говорим об этом вместо молчаливой ошибки распознавания.
            val appOp = micAppOpStatus(appContext)
            if (!PermissionStatuses.micUsable(micGranted = true, appOp = appOp)) {
                AppLog.w(AppLog.TAG_VOICE, "Запрос слушания: RECORD_AUDIO granted, но AppOps=$appOp — слушание не стартует")
                onState(VoiceInput.MicState.NO_PERMISSION)
                onError(PermissionStatuses.micBlockedStatusRu(micGranted = true, appOp = appOp))
                return
            }
            startListening()
        } else {
            onState(VoiceInput.MicState.NO_PERMISSION)
            val host = activityRef.get()
            if (host != null) {
                AppLog.w(AppLog.TAG_VOICE, "Микрофон не разрешён — запрашиваю RECORD_AUDIO (код 220)")
                ActivityCompat.requestPermissions(
                    host,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    VOICE_PERMISSION_REQUEST,
                )
            } else {
                AppLog.e(AppLog.TAG_VOICE, "Микрофон не разрешён и нет Activity для запроса разрешения")
                onError(PermissionStatuses.micBlockedStatusRu(micGranted = false, appOp = PermissionStatuses.MicAppOp.UNKNOWN))
            }
        }
    }

    /** Вызывается из MainActivity.onRequestPermissionsResult (код 220). */
    fun onPermissionResult(granted: Boolean) {
        AppLog.i(AppLog.TAG_VOICE, "Результат разрешения микрофона: granted=$granted")
        if (!granted) {
            onState(VoiceInput.MicState.NO_PERMISSION)
            return
        }
        // Как в requestPermissionOrListen: формальный granted при AppOps=ignored
        // слушать не даёт — тот же честный статус вместо молчаливой ошибки.
        val appOp = micAppOpStatus(appContext)
        if (!PermissionStatuses.micUsable(micGranted = true, appOp = appOp)) {
            AppLog.w(AppLog.TAG_VOICE, "Результат разрешения: RECORD_AUDIO granted, но AppOps=$appOp — слушание не стартует")
            onState(VoiceInput.MicState.NO_PERMISSION)
            onError(PermissionStatuses.micBlockedStatusRu(micGranted = true, appOp = appOp))
            return
        }
        // Разрешение только что выдано из Activity: если живой цикл включён,
        // поднимаем фоновый сервис до слушания, чтобы он жил и в фоне.
        VoiceLoopService.startIfMicUsable(appContext, micUsable = true)
        startListening()
    }

    private fun startListening() {
        if (sessionActive) {
            AppLog.i(AppLog.TAG_VOICE, "startListening: сессия уже активна — повторный запуск пропущен (no-op)")
            return
        }
        val recogAvailable = runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }
            .getOrDefault(false)
        AppLog.i(AppLog.TAG_VOICE, "startListening: isRecognitionAvailable=$recogAvailable")
        if (!recogAvailable) {
            AppLog.e(AppLog.TAG_VOICE, "Распознавание недоступно на устройстве (isRecognitionAvailable=false)")
            onError(AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU)
            onState(VoiceInput.MicState.UNAVAILABLE)
            return
        }
        // Между сессиями слушания старый recognizer уничтожаем полностью:
        // параллельных экземпляров не существует никогда.
        stopInternal()
        val variant = VoiceInput.RecognitionCascade.variants.getOrElse(variantIndex) {
            VoiceInput.RecognitionCascade.variants.first()
        }
        val rec = if (variant.onDevice) {
            runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) }
                .onFailure { failure ->
                    AppLog.w(AppLog.TAG_VOICE, "createOnDeviceSpeechRecognizer недоступен: ${failure.javaClass.simpleName} — откат на обычный recognizer без EXTRA_PREFER_OFFLINE")
                }.getOrNull() ?: runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
        } else {
            runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
        }
        if (rec == null) {
            AppLog.e(AppLog.TAG_VOICE, "SpeechRecognizer: создать recognizer не удалось (вариант: ${variant.labelRu})")
            onState(VoiceInput.MicState.UNAVAILABLE)
            return
        }
        recognizer = rec
        AppLog.i(
            AppLog.TAG_VOICE,
            "Слушание: recognizer создан (${variant.labelRu}), вариант каскада №${variantIndex + 1}/${VoiceInput.RecognitionCascade.variants.size}, EXTRA_PREFER_OFFLINE=${variant.preferOffline}",
        )
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                // Поздний колбэк от уже уничтоженного экземпляра (в логе
                // устройства onReadyForSpeech приходил после onError/destroy):
                // игнорируем, чтобы не сбрасывать серию ошибок новой сессии.
                if (recognizer !== rec) {
                    AppLog.w(AppLog.TAG_VOICE, "onReadyForSpeech от уничтоженного recognizer — проигнорирован")
                    return
                }
                listening = true
                postToMain { onState(VoiceInput.MicState.LISTENING) }
                // recognizer готов слушать. Вариант каскада НЕ сбрасываем
                // («липкий» успешный вариант) и серию ошибок НЕ сбрасываем:
                // по логу устройства 0.3.9 сброс здесь возвращал каждый запуск
                // к варианту №1 с гарантированным кодом 13, а код 2 после
                // onReadyForSpeech никогда не копил лимит. В onResults вариант
                // тоже НЕ сбрасываем (липкий рабочий вариант между сессиями);
                // сброс к №1 — только при явном стоп/старт цикла (stop()).
                sessionReadyMs = System.currentTimeMillis()
                AppLog.i(AppLog.TAG_VOICE, "Распознавание готово к речи (onReadyForSpeech), старт->ready=${sessionReadyMs - sessionStartMs}мс")
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (recognizer !== rec) {
                    AppLog.w(AppLog.TAG_VOICE, "onError code=$error от уничтоженного recognizer — проигнорирован")
                    return
                }
                listening = false
                sessionActive = false
                val message = VoiceInput.errorMessageRu(error)
                val sessMs = System.currentTimeMillis() - sessionStartMs
                val readyMs = if (sessionReadyMs > 0L) sessionReadyMs - sessionStartMs else -1L
                AppLog.w(AppLog.TAG_VOICE, "Ошибка распознавания onError code=$error: $message (сессия ${sessMs}мс, старт->ready=${readyMs}мс)")
                // Каскад при ошибках 13/1/2/8: следующий вариант применится при
                // следующем запуске слушания (после паузы/backoff у вызывающего).
                val nextVariant = VoiceInput.RecognitionCascade.nextAfterError(variantIndex, error)
                if (nextVariant != null) {
                    variantIndex = VoiceInput.RecognitionCascade.indexOf(nextVariant)
                    AppLog.i(
                        AppLog.TAG_VOICE,
                        "Слушание: ошибка $error — следующий запуск с вариантом №${variantIndex + 1} (${nextVariant.labelRu})",
                    )
                }
                postToMain {
                    if (onErrorCode != null) onErrorCode(error, message) else onError(message)
                    onState(VoiceInput.MicState.READY)
                }
                // Сессия завершена ошибкой: recognizer уничтожаем, чтобы
                // следующий запуск начался с чистого экземпляра.
                stopInternal()
            }
            override fun onResults(results: Bundle?) {
                if (recognizer !== rec) {
                    AppLog.w(AppLog.TAG_VOICE, "onResults от уничтоженного recognizer — проигнорирован")
                    return
                }
                listening = false
                sessionActive = false
                // Успешный вариант каскада «липкий»: следующий запуск — с него же,
                // а не с №1. Сброс на №1 после каждого onResults на телефоне без
                // офлайн-модели ru-RU давал гарантированную ошибку 13 (~80 мс) и
                // паузу 1200 мс перед каждым рабочим слушанием (лог 0.3.12: 24
                // запуска №1, 23 ошибки 13). Сброс — только в stop() при явном
                // стоп/старт цикла. Счётчики провалов/backoff сбрасывает
                // noteListenSuccess() полностью (включая показ ошибок).
                variantIndex = VoiceInput.RecognitionCascade.indexAfterSuccess(variantIndex)
                VoiceLoopSession.noteListenSuccess()
                val text = VoiceInput.bestResultText(VoiceInput.resultsFromBundle(results))
                val sessMs = System.currentTimeMillis() - sessionStartMs
                val readyMs = if (sessionReadyMs > 0L) sessionReadyMs - sessionStartMs else -1L
                AppLog.i(AppLog.TAG_VOICE, "onResults: распознанный текст=\"${text.take(200)}\" (длина ${text.length}, сессия ${sessMs}мс, старт->ready=${readyMs}мс, вариант №${variantIndex + 1} липкий)")
                postToMain {
                    onState(VoiceInput.MicState.READY)
                    if (text.isNotEmpty()) onText(text)
                    else onError("Не разобрал речь. Скажите команду ещё раз.")
                }
                stopInternal()
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        runCatching {
            sessionActive = true
            sessionStartMs = System.currentTimeMillis()
            sessionReadyMs = 0L
            rec.startListening(VoiceInput.buildRecognitionIntent(preferOffline = variant.preferOffline))
            listening = true
            AppLog.i(
                AppLog.TAG_VOICE,
                "startListening вызван (ru-RU, вариант: ${variant.labelRu}, EXTRA_PREFER_OFFLINE=${variant.preferOffline}, конец фразы possibly=${VoiceInput.POSSIBLY_COMPLETE_SILENCE_MS}мс complete=${VoiceInput.COMPLETE_SILENCE_MS}мс)",
            )
            onState(VoiceInput.MicState.LISTENING)
        }.onFailure {
            listening = false
            sessionActive = false
            AppLog.e(AppLog.TAG_VOICE, "startListening не удался: ${it.javaClass.simpleName}: ${it.message}", it)
            onError("Не удалось включить микрофон. Попробуйте ещё раз.")
            onState(VoiceInput.MicState.READY)
            stopInternal()
        }
    }

    fun stop() {
        // Явный стоп: каскад начинаем заново со следующего включения цикла.
        // 0.3.24 (аудит зоны A): сброс sticky-варианта — БЕЗУСЛОВНО, а не
        // только при активном слушании: стоп во время WORKING/SPEAKING тоже
        // должен вернуть каскад к варианту №1 на следующем старте.
        variantIndex = 0
        if (!sessionActive && !listening) return
        stopInternal()
        onState(VoiceInput.MicState.READY)
    }

    /** Отменить только текущее прослушивание; включённый цикл не трогаем. */
    fun cancelCurrentListening() {
        if (!sessionActive && !listening) return
        stopInternal()
        onState(VoiceInput.MicState.READY)
    }

    private fun stopInternal() {
        listening = false
        sessionActive = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    /**
     * Уничтожение экрана/контроллера НЕ останавливает включённый цикл:
     * отменяется только текущее прослушивание, VoiceLoopSession сохраняется,
     * и при возврате в приложение слушание продолжится без повторного старта.
     */
    fun destroy() = cancelCurrentListening()

    companion object { const val VOICE_PERMISSION_REQUEST = 220 }
}

/** Активный контроллер голоса на всё приложение (между экранами). */
object VoiceCleanupRegistry {
    @Volatile var active: VoiceController? = null
    fun register(controller: VoiceController) {
        // Старый контроллер не уничтожаем жёстко: только отменяем его
        // текущее прослушивание, цикл при этом сохраняется.
        if (active !== controller) active?.cancelCurrentListening()
        active = controller
    }
    fun unregister(controller: VoiceController) {
        if (active === controller) active = null
        controller.cancelCurrentListening()
    }
    fun cancelActive() {
        active?.stop()
    }
}

/** Код запроса разрешения микрофона для голосового ввода (страница чата). */
const val VOICE_PERMISSION_REQUEST = 220

/**
 * Отменить только текущее прослушивание при уходе со страницы/в другое
 * приложение. Включённый живой цикл НЕ останавливается: VoiceLoopSession
 * сохраняется, при возврате слушание продолжится без повторного старта.
 */
fun cancelActiveVoiceInput() = VoiceCleanupRegistry.cancelActive()

/** Реестр обновления статуса службы спец. возможностей на странице чата. */
private object AccessibilityStatusRegistry {
    @Volatile var refresh: (() -> Unit)? = null
    fun register(callback: () -> Unit) { refresh = callback }
    fun unregister(callback: () -> Unit) { if (refresh === callback) refresh = null }
}
/** Обновить статус службы при возврате в приложение (вызывается из onResume). */
fun refreshAccessibilityStatus() { AccessibilityStatusRegistry.refresh?.invoke() }

/** Факт из системы: включена ли наша служба в ENABLED_ACCESSIBILITY_SERVICES / AccessibilityManager. */
fun isSkyAccessibilityEnabledInSystem(context: Context): Boolean {
    val pkg = context.packageName
    val cls = SkyAccessibilityService::class.java.name
    val fromSetting = runCatching {
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        AccessibilityGuide.isServiceEnabledInSetting(raw, pkg, cls)
    }.getOrDefault(false)
    if (fromSetting) return true
    val fromManager = runCatching {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        am?.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { it.resolveInfo.serviceInfo.packageName == pkg && it.resolveInfo.serviceInfo.name == cls }
            ?: false
    }.getOrDefault(false)
    return fromManager
}

/** Статус ввода по факту из системы: только Settings.Secure/AccessibilityManager — единый источник. */
fun systemInputStatus(context: Context, rootMode: Boolean): AccessibilityGuide.InputStatus =
    AccessibilityGuide.statusFromSystem(
        serviceEnabledInSystem = isSkyAccessibilityEnabledInSystem(context),
        instanceConnected = false,
        rootMode = rootMode,
    )

/** Снимок разрешений по факту из системы в момент показа. */
fun permissionSnapshot(context: Context, rootMode: Boolean): AccessibilityGuide.PermissionSnapshot {
    val serviceOn = systemInputStatus(context, rootMode) != AccessibilityGuide.InputStatus.OFF
    val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val recog = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    val ttsOk = runCatching {
        val pm = context.packageManager
        pm.queryIntentServices(Intent("android.intent.action.TTS_SERVICE"), 0).isNotEmpty()
    }.getOrDefault(false)
    // Расширенный снимок для шапки лога: AppOps микрофона, уведомления,
    // плавающее окно, экономия батареи — всё по факту из системы.
    val appOp = micAppOpStatus(context)
    val notifications = runCatching {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
            ?.areNotificationsEnabled() ?: false
    }.getOrDefault(false)
    val overlay = runCatching { android.provider.Settings.canDrawOverlays(context) }.getOrDefault(false)
    val batteryIgnored = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }.getOrDefault(false)
    return AccessibilityGuide.PermissionSnapshot(serviceOn, mic, recog, ttsOk).copy(
        micAppOpIgnored = appOp == PermissionStatuses.MicAppOp.IGNORED,
        notificationsEnabled = notifications,
        overlayAllowed = overlay,
        batteryOptimizationsIgnored = batteryIgnored,
    )
}

/**
 * Факт AppOps для микрофона (OP_RECORD_AUDIO): разрешение может быть
 * granted, но доступ отозван в настройках приложения — тогда AppOps
 * возвращает ignored, и слушать нельзя, хотя checkSelfPermission врёт
 * «разрешено». Безопасная проверка без noteOp (не шумит в AppOps-истории).
 */
fun micAppOpStatus(context: Context): PermissionStatuses.MicAppOp = runCatching {
    val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
        ?: return PermissionStatuses.MicAppOp.UNKNOWN
    val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        ops.unsafeCheckOp(android.app.AppOpsManager.OPSTR_RECORD_AUDIO, android.os.Process.myUid(), context.packageName)
    } else {
        @Suppress("DEPRECATION")
        ops.checkOp(android.app.AppOpsManager.OPSTR_RECORD_AUDIO, android.os.Process.myUid(), context.packageName)
    }
    when (mode) {
        android.app.AppOpsManager.MODE_ALLOWED -> PermissionStatuses.MicAppOp.ALLOWED
        android.app.AppOpsManager.MODE_IGNORED -> PermissionStatuses.MicAppOp.IGNORED
        else -> PermissionStatuses.MicAppOp.UNKNOWN
    }
}.getOrDefault(PermissionStatuses.MicAppOp.UNKNOWN)
/** Результат запроса разрешения микрофона для голосового ввода. */
fun onVoicePermissionResult(granted: Boolean) {
    VoiceCleanupRegistry.active?.onPermissionResult(granted)
}

/**
 * Общий обработчик распознанной фразы для главного экрана и страницы
 * управления: один и тот же живой цикл. Свободная фраза в живом цикле
 * сразу уходит агенту выбранного провайдера вместе с описанием экрана;
 * команды приложения («стоп», «открой настройки провайдеров» и т.д.)
 * выполняются как те же кнопки. API-ключ голосом не диктуется.
 */
class VoiceSessionHandler(
    private val activity: MainActivity,
    private val onFreeTask: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onStopLoop: () -> Unit,
    private val onOpenPage: (Page) -> Unit,
    private val onOpenAccessibilitySettings: () -> Unit,
    private val autoSpeak: () -> Boolean,
    private val speak: (String) -> Unit,
    private val clearLog: () -> Unit,
    private val toggleSpeak: () -> Unit,
    private val repeatSpeech: () -> Unit,
    private val speakReply: () -> Unit,
    private val runTaskFromField: (String) -> Unit,
    private val confirmYes: () -> Unit,
    private val confirmNo: () -> Unit,
    private val checkConnection: () -> Unit,
    private val downloadModel: () -> Unit,
    private val saveSettings: () -> Unit,
    private val deleteKeyRequest: () -> Unit,
    private val keyManualOnly: () -> Unit,
) {
    fun handle(recognized: String) {
        // 0.3.27 (лог 004933): детерминированные команды (OPEN_HOME и др.)
        // раньше только озвучивали реплику — слушание после неё никто не
        // перезапускал (состояние цикла оставалось LISTENING, а recognizer
        // уже завершил сессию): пауза ~80 с до следующего PAGE_LEFT.
        // Теперь любая реплика handler'а возобновляет слушание по onDone.
        fun speakAndResume(text: String) {
            if (!autoSpeak()) return
            val resume = {
                if (VoiceLoopSession.isOn() &&
                    VoiceLoopSession.state == VoiceLoop.State.LISTENING) {
                    AppVoiceSession.restartListeningIfOn()
                }
            }
            activity.speakRussianPublic(text, onDone = resume, onError = { resume() })
        }
        val parsed = VoiceCommands.classify(recognized)
        AppLog.i(AppLog.TAG_VOICE, "Распознанная фраза: \"${recognized.take(200)}\" -> действие=${parsed.action}, живой цикл=${VoiceLoopSession.isOn()} (${VoiceLoopSession.state})")
        onStatus("Вы сказали: $recognized")
        when (parsed.action) {
            VoiceCommands.AppAction.FREE_TASK -> {
                if (VoiceLoopSession.isOn()) {
                    VoiceLoopSession.apply(VoiceLoop.Event.RECOGNIZED_TASK)
                    onFreeTask(recognized)
                } else {
                    // Цикл выключен: голос — единственный путь, задачу сразу
                    // запускает агент (без промежуточного поля ввода).
                    onFreeTask(recognized)
                }
            }
            VoiceCommands.AppAction.RUN_TASK -> onFreeTask(recognized)
            VoiceCommands.AppAction.STOP_TASK -> {
                onStopLoop()
                speakAndResume(VoiceCommands.spokenReplyRu(parsed))
            }
            VoiceCommands.AppAction.OPEN_PROVIDERS -> {
                if (parsed.presetId != null) {
                    val vault = ApiKeyVault.create(activity)
                    val chosen = ProviderPresets.byId(parsed.presetId)
                    if (chosen != null) {
                        val base = vault.loadConfig()
                        vault.saveConfig(ProviderConfig(
                            presetId = chosen.id,
                            baseUrl = chosen.baseUrl,
                            model = chosen.defaultModel,
                            apiKey = vault.loadApiKey(chosen.id) ?: base?.takeIf { it.presetId == chosen.id }?.apiKey,
                            systemPrompt = base?.systemPrompt ?: ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU,
                            temperature = base?.temperature ?: 0.2f,
                            maxSteps = base?.maxSteps ?: 8,
                        ))
                    }
                }
                speakAndResume(VoiceCommands.spokenReplyRu(parsed))
                onOpenPage(Page.AI)
            }
            VoiceCommands.AppAction.OPEN_ONBOARD -> { speakAndResume(VoiceCommands.spokenReplyRu(parsed)); onOpenPage(Page.ONBOARD) }
            VoiceCommands.AppAction.OPEN_HOME -> { speakAndResume(VoiceCommands.spokenReplyRu(parsed)); onOpenPage(Page.HOME) }
            VoiceCommands.AppAction.ENABLE_ACCESSIBILITY -> {
                speakAndResume(VoiceCommands.spokenReplyRu(parsed))
                onOpenAccessibilitySettings()
            }
            VoiceCommands.AppAction.CHECK_CONNECTION -> { checkConnection(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.SAVE_SETTINGS -> { saveSettings(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.DELETE_KEY -> { deleteKeyRequest(); speakAndResume(VoiceCommands.confirmationQuestionRu(parsed)) }
            VoiceCommands.AppAction.CONFIRM_YES -> { confirmYes(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.CONFIRM_NO -> { confirmNo(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.DOWNLOAD_MODEL -> { downloadModel(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.SPEAK_REPLY, VoiceCommands.AppAction.REPEAT_SPEECH -> repeatSpeech()
            VoiceCommands.AppAction.TOGGLE_SPEAK -> toggleSpeak()
            VoiceCommands.AppAction.CLEAR_LOG -> { clearLog(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
            VoiceCommands.AppAction.KEY_MANUAL_ONLY -> { keyManualOnly(); speakAndResume(VoiceCommands.spokenReplyRu(parsed)) }
        }
    }
}

/** Единый контроллер голоса на всё приложение: переживает смену экранов. */
object AppVoiceSession {
    @Volatile var controller: VoiceController? = null
    @Volatile var handler: VoiceSessionHandler? = null
    @Volatile var onState: ((VoiceInput.MicState) -> Unit)? = null
    @Volatile var onError: ((String) -> Unit)? = null
    /** Ошибка распознавания с кодом (для backoff/лимита одинаковых ошибок в цикле). */
    @Volatile var onErrorCode: ((Int, String) -> Unit)? = null
    @Volatile var onListeningRestart: (() -> Unit)? = null

    fun ensure(activity: MainActivity): VoiceController {
        controller?.let { return it }
        val created = VoiceController(
            activity = activity,
            appContext = activity.applicationContext,
            onState = { state -> onState?.invoke(state) },
            onText = { text -> handler?.handle(text) },
            onError = { message -> onError?.invoke(message) },
            onErrorCode = { code, message ->
                val codeHandler = onErrorCode
                if (codeHandler != null) codeHandler(code, message) else onError?.invoke(message)
            },
        )
        controller = created
        VoiceCleanupRegistry.register(created)
        return created
    }

    /** Перезапуск слушания после ошибки/TTS/возврата в приложение, если цикл включён. */
    fun restartListeningIfOn() {
        if (!VoiceLoopSession.isOn()) return
        // Контроллер уже слушает (например, PAGE_LEFT при навигации между
        // своими экранами): повторный startListening не нужен и вреден.
        if (controller?.isListeningActive() == true) {
            AppLog.i(AppLog.TAG_VOICE, "Перезапуск слушания: уже слушаем — запуск пропущен (no-op)")
            return
        }
        if (VoiceLoopSession.state == VoiceLoop.State.RESTARTING) {
            VoiceLoopSession.apply(VoiceLoop.Event.RESTART_TIMER)
        }
        if (VoiceLoopSession.state != VoiceLoop.State.LISTENING) return
        val c = controller ?: return
        onListeningRestart?.invoke() ?: c.requestPermissionOrListen()
    }

    /** Явный стоп пользователя: единственное место выключения цикла кнопкой/голосом. */
    fun stopLoopExplicitly() {
        VoiceLoopSession.apply(VoiceLoop.Event.STOP_BY_USER)
        controller?.stop()
        // 0.3.24 (аудит зоны A): озвучка глушится ЗДЕСЬ, безусловно, а не
        // косвенно через VoiceLoopService: если FGS не стартовал или стоп
        // пришёл раньше создания сервиса, реплика не должна продолжать
        // звучать после выключения цикла.
        com.skyphone.overlay.ai.TtsSpeaker.shutdown()
        // Фон живёт, только пока включён цикл: явный стоп гасит и сервис.
        controller?.let { VoiceLoopService.stop(it.appContext) }
    }

    /** Отписать все UI-колбэки (вызывается из onDestroy экрана). */
    fun detachCallbacks() {
        // 0.3.24 (аудит зоны A): UI-колбэки отписываем, но ОБРАБОТЧИК
        // (handler) НЕ трогаем: он живёт на уровне процесса, и фоновый
        // VoiceLoopService без Activity должен продолжать принимать
        // распознанные фразы, а не терять их в handler?.handle при null.
        onState = null; onError = null; onErrorCode = null; onListeningRestart = null
    }

    fun resetForTest() {
        detachCallbacks()
        handler = null
        controller = null
        VoiceCleanupRegistry.active = null
    }
}
/** Человеческая русская ошибка подключения: без сырого технического текста. */
private fun humanConnectionErrorRu(e: Throwable?): String {
    val msg = e?.message?.trim().orEmpty()
    if (msg.isNotBlank() && !msg.contains("Unexpected char") && !msg.contains("Unable to resolve") &&
        !msg.contains("java.") && !msg.contains("kotlin.") && !msg.contains("okhttp3")) {
        return if (msg.startsWith("Не удалось") || msg.startsWith("Подключение") ||
            msg.startsWith("Ключ") || msg.startsWith("Адрес") || msg.startsWith("Лимит") ||
            msg.startsWith("Сервер") || msg.startsWith("Модель") || msg.startsWith("Не указан")) {
            "Не удалось связаться: $msg"
        } else {
            "Не удалось связаться с провайдером. Проверьте интернет, адрес, модель и ключ."
        }
    }
    return "Не удалось связаться с провайдером. Проверьте интернет, адрес, модель и ключ."
}
/** Человеческая русская ошибка агентного цикла без сырого e.message. */
private fun humanAgentErrorRu(e: Throwable): String {
    val msg = e.message?.trim().orEmpty()
    if (msg.isNotBlank() && (msg.startsWith("Не удалось") || msg.startsWith("Модель") ||
        msg.startsWith("Ключ") || msg.startsWith("Адрес") || msg.startsWith("Лимит") ||
        msg.startsWith("Сервер") || msg.startsWith("Превышено"))) {
        return msg
    }
    return "Модель не выполнила задачу. Проверьте интернет, провайдера и ключ, затем попробуйте ещё раз."
}

/**
 * Страницы «ИИ и провайдеры» для русского форка. Управление телефоном — только голосом с главного экрана.
 * Стиль — как в SettingsPage: программный UI через хелперы Design.kt.
 */

/** Общий заголовок с кнопкой «Назад». */
private fun MainActivity.aiHeader(title: String): LinearLayout = stack(false).apply {
    put(icon(Glyph.BACK, "Назад", SkyPalette.INK) { back() }, w = dp(48), h = dp(48))
    put(label(title, 20, bold = true).apply { isAccessibilityHeading = true }, w = 0, weight = 1f)
    put(View(context), w = dp(48), h = dp(48))
}

private fun LinearLayout.aiSection(title: String) {
    put(context.label(title, 15, context.muted).apply { gravity = Gravity.START }, 26)
}

/**
 * Ссылка «Где взять API-ключ» (0.3.23): иконка open-in-new 24dp GOLD_BRIGHT
 * + подпись с хостом. Тап открывает официальную страницу провайдера во
 * внешнем браузере (ACTION_VIEW). У локальной модели и «Своего провайдера»
 * ссылки нет (apiKeyUrl=null) — выдуманных адресов не показываем.
 */
private fun LinearLayout.aiKeyLink(preset: com.skyphone.overlay.ai.ProviderPreset) {
    val url = preset.apiKeyUrl ?: return
    val host = preset.apiKeyHostRu ?: runCatching { Uri.parse(url).host }.getOrNull() ?: return
    val caption = if (preset.id == ProviderPresets.ID_OLLAMA) "Скачать Ollama · $host" else "Где взять API-ключ · $host"
    val row = context.stack(false).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48)
        put(context.icon(Glyph.OPEN_IN_NEW, null, SkyPalette.GOLD_BRIGHT), w = context.dp(24), h = context.dp(24))
        put(context.label(caption, 15, SkyPalette.GOLD_BRIGHT).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = false
        }, w = 0, weight = 1f)
    }
    row.setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
    row.contentDescription = caption
    row.isClickable = true
    row.isFocusable = true
    row.setOnClickListener {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) {
            runCatching { (context as? MainActivity)?.toast("Не удалось открыть страницу провайдера") }
        }
        AppLog.i(AppLog.TAG_SYSTEM, "Экран провайдеров: открыта ссылка «$caption» ($url), opened=$opened")
    }
    put(row, 10)
}

/**
 * Признак состояния API-ключа (0.3.23): «Ключ сохранён» с filled-иконкой
 * ключа, либо «Ключ не введён». Состояние — из фактического хранилища
 * (loadApiKey), сам ключ не раскрывается. Только для провайдеров, где
 * ключ реально хранится; Ollama/локальная модель сюда не попадают.
 */
private fun LinearLayout.aiKeyStatus(preset: com.skyphone.overlay.ai.ProviderPreset, savedKey: String?) {
    // Только провайдеры с реально хранимым ключом. Ollama (локальный сервер
    // без ключа) и локальная модель признака не получают — ложного
    // «Ключ не введён» для них нет.
    if (!preset.needsApiKey) return
    val saved = ApiKeyVault.hasSavedKey(savedKey)
    val caption = if (saved) "Ключ сохранён" else "Ключ не введён"
    val tint = if (saved) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED
    val row = context.stack(false).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(40)
        put(context.icon(Glyph.LOCK, null, tint), w = context.dp(24), h = context.dp(24))
        put(context.label(caption, 15, tint).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = false
        }, w = 0, weight = 1f)
    }
    row.contentDescription = caption
    put(row, 6)
}

private fun LinearLayout.aiHint(text: String) {
    put(context.label(text, 14, context.muted).apply { gravity = Gravity.START }, 8)
}

/** Поле ввода в стиле SettingsPage.field, но с настраиваемым типом. */
private fun LinearLayout.aiField(
    title: String,
    placeholder: String,
    initial: String = "",
    password: Boolean = false,
    multiline: Boolean = false,
    numeric: Boolean = false,
): EditText {
    aiSection(title)
    return with(context) {
        EditText(this).apply {
            hint = placeholder
            contentDescription = title
            setText(initial)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                numeric -> InputType.TYPE_CLASS_NUMBER
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            if (!multiline) setSingleLine()
            minimumHeight = dp(56)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = shape(SkyPalette.SURFACE_RAISED, 16, border = true)
        }.also { put(it, 10) }
    }
}

// ---------------------------------------------------------------------------
// Страница «ИИ и провайдеры»
// ---------------------------------------------------------------------------

fun MainActivity.aiProvidersPage() = stack().apply {
    gravity = Gravity.TOP
    val vault = ApiKeyVault.create(this@aiProvidersPage)
    val active = vault.activeConfig()
    val preset = ProviderPresets.byId(active.presetId) ?: ProviderPresets.byId(ProviderPresets.ID_OPENAI)!!

    put(aiHeader("ИИ и провайдеры"))

    // --- Выбор провайдера ---
    aiSection("Провайдер")
    put(stack(false).apply {
        action(radius = 12) {
            val items = ProviderPresets.all.map { it.titleRu }.toTypedArray()
            val currentIndex = ProviderPresets.all.indexOfFirst { it.id == active.presetId }.coerceAtLeast(0)
            // DEF-UI-02 аудита D: единый механизм showSky (как все диалоги) —
            // раньше здесь были create()+ручной фон+show() в обход. Тело
            // собирается до показа, строки выбора обращаются к lateinit.
            lateinit var providerDialog: android.app.AlertDialog
            // Пункты выбора — кастомные строки в прокручиваемом контейнере вместо
            // setSingleChoiceItems (на части телефонов список не отрисовывался).
            val ctx = this@aiProvidersPage
            val body = ScrollView(ctx).apply {
                    isVerticalScrollBarEnabled = true
                    addView(stack().apply {
                        setPadding(dp(12), dp(4), dp(12), dp(4))
                        for (i in items.indices) {
                            val isSel = i == currentIndex
                            put(stack(false).apply {
                                minimumHeight = dp(52)
                                action(radius = 12) {
                                    providerDialog.dismiss()
                                    val chosen = ProviderPresets.all[i]
                                    val base = vault.loadConfig()
                                    val next = ProviderConfig(
                                        presetId = chosen.id,
                                        baseUrl = chosen.baseUrl,
                                        model = chosen.defaultModel,
                                        apiKey = vault.loadApiKey(chosen.id) ?: base?.takeIf { it.presetId == chosen.id }?.apiKey,
                                        systemPrompt = base?.systemPrompt ?: ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU,
                                        temperature = base?.temperature ?: 0.2f,
                                        maxSteps = base?.maxSteps ?: 8,
                                    )
                                    vault.saveConfig(next)
                                    show(Page.AI)
                                }
                                put(icon(if (isSel) Glyph.CHECK else Glyph.CLOSE, null,
                                    if (isSel) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED), w = dp(24), h = dp(24))
                                put(View(context), w = dp(10), h = 1)
                                put(label(items[i], 17, if (isSel) ink else muted).apply {
                                    gravity = Gravity.START
                                }, w = 0, weight = 1f)
                            }, 4)
                        }
                    })
                }
            providerDialog = skyDialogBuilder(this@aiProvidersPage)
                .setTitle("Выберите провайдера")
                .setView(body)
                .setNegativeButton("Отмена", null)
                .showSky()
        }
        minimumHeight = dp(60)
        setPadding(0, dp(8), 0, dp(8))
        // Текущий (выбранный) оператор: ON_GOLD на золотой подложке (0.3.23).
        val currentBadge = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = shape(SkyPalette.GOLD, 16)
            put(icon(Glyph.SMART_TOY, null, SkyPalette.ON_GOLD), w = dp(24), h = dp(24))
        }
        put(currentBadge, w = dp(32), h = dp(32))
        put(View(context), w = dp(10), h = 1)
        put(label(preset.titleRu, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
        put(icon(Glyph.NEXT, null, SkyPalette.INK), w = dp(24), h = dp(24))
    })
    put(View(context).apply { setBackgroundColor(edge) }, h = 1)
    aiHint(preset.hintRu)

    val isLocal = preset.kind == com.skyphone.overlay.ai.ProviderKind.LOCAL_OFFLINE
    val isSkydive = ProviderPresets.isChatGptSkydive(preset.id)

    if (isSkydive) {
        aiHint("Голосовой режим ChatGPT настраивается на экране «Аккаунт». Текстовый чат управления телефоном в этом режиме недоступен — выберите ниже провайдера с API-ключом или локальную модель.")
        put(button("Экран «Аккаунт»") { show(Page.ACCOUNT) }, 16)
    } else if (isLocal) {
        // --- Локальная офлайн-модель ---
        val plain = ApiKeyVault.plainPrefs(this@aiProvidersPage)
        val modelPath = plain.getString("local_model_path", null)
        val modelName = plain.getString("local_model_name", null)
        val modelFile = modelPath?.let { File(it) }
        aiSection("Локальная модель")
        put(label(
            if (modelFile != null && modelFile.exists()) "Выбрана модель: ${modelName ?: modelFile.name}"
            else "Модель ещё не выбрана",
            16, bold = true,
        ).apply { gravity = Gravity.START }, 8)
        aiHint(preset.helpRu)
        aiHint("Подходящие модели: Gemma 2 2B IT, Gemma 3 1B/4B, Phi-2 — в формате MediaPipe (.task), например из коллекции litert-community на Hugging Face. Файл большой (1–3 ГБ), скачайте его на компьютере и перенесите на телефон, затем выберите ниже.")
        put(button("Выбрать файл модели…", true) {
            pickLocalModel()
        }, 16)
        if (modelFile != null && modelFile.exists()) {
            put(button("Удалить модель с устройства") {
                skyDialogBuilder(this@aiProvidersPage)
                    .setTitle("Удалить локальную модель?")
                    .setMessage("Файл «${modelName ?: modelFile.name}» будет удалён из папки приложения. Скачать его снова можно с Hugging Face.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        runCatching { modelFile.delete() }
                        plain.edit(commit = true) {
                            remove("local_model_path")
                            remove("local_model_name")
                        }
                        LocalMediaPipeClient.Companion.LocalAppContextHolder.context = null
                        toast("Модель удалена")
                        show(Page.AI)
                    }.showSky()
            }, 12)
        }
        appendLocalCatalog(this, Page.AI)
        aiHint("Локальная текстовая модель не видит экран картинкой: агент опирается на список элементов из службы специальных возможностей. Интернет для неё не нужен.")
    } else {
        // --- Облачный провайдер по API-ключу ---
        val savedKey = vault.loadApiKey(preset.id)
        // Пресет Cue: адрес шлюза вшит в сборку, поле URL пользователю не показываем.
        val isCue = preset.id == ProviderPresets.ID_CUE
        val baseUrlField = if (isCue) null else aiField("Базовый URL", "https://api.openai.com/v1", active.baseUrl)
        val modelField = aiField(
            if (isCue) "Профиль агента" else "Модель",
            preset.defaultModel.ifBlank { "имя модели" },
            if (isCue && (active.model.isBlank() || active.model == "cue")) preset.defaultModel else active.model,
        )
        val keyField = aiField(
            if (preset.needsApiKey) "API-ключ" else "API-ключ (необязательно)",
            ApiKeyVault.savedKeyHintRu(savedKey),
            initial = "",
            password = true,
        )
        aiKeyLink(preset)
        aiKeyStatus(preset, savedKey)
        aiHint(preset.helpRu)
        if (savedKey != null) {
            aiHint("Ключ для этого провайдера уже сохранён на устройстве в зашифрованном виде. Оставьте поле пустым, чтобы не менять его.")
        }
        val promptField = aiField(
            "Системный промпт агента",
            "Инструкции для модели…",
            active.systemPrompt,
            multiline = true,
        )
        promptField.minimumHeight = dp(120)
        val tempField = aiField("Температура (0–2)", "0.2", active.temperature.toString(), numeric = false)
        tempField.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val stepsField = aiField("Максимум шагов агента", "8", active.maxSteps.toString(), numeric = true)

        fun collect(): ProviderConfig {
            val typedKey = keyField.text.toString().trim()
            return ProviderConfig(
                presetId = preset.id,
                baseUrl = baseUrlField?.text?.toString()?.trim()?.ifBlank { null } ?: preset.baseUrl,
                model = modelField.text.toString().trim(),
                apiKey = typedKey.ifBlank { savedKey },
                systemPrompt = promptField.text.toString().ifBlank { ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU },
                temperature = tempField.text.toString().toFloatOrNull()?.coerceIn(0f, 2f) ?: 0.2f,
                maxSteps = stepsField.text.toString().toIntOrNull()?.coerceIn(1, 30) ?: 8,
            )
        }

        val statusLabel = label("", 15, muted).apply { gravity = Gravity.START }
        put(statusLabel, 16)

        put(button("Сохранить", true) {
            val cfg = collect()
            val err = cfg.validationError()
            if (err != null) {
                statusLabel.text = err
                statusLabel.setTextColor(alert)
                return@button
            }
            val ok = vault.saveConfig(cfg)
            // Отдельно ключ не дублируем: он уже внутри зашифрованного конфига.
            statusLabel.text = if (ok) "Сохранено. Ключ хранится в зашифрованном виде на устройстве." else "Не удалось сохранить. Проверьте блокировку экрана."
            statusLabel.setTextColor(if (ok) muted else alert)
            if (ok) toast("Настройки провайдера сохранены")
        }, 12)

        put(button("Проверить подключение") {
            val cfg = collect()
            val err = cfg.validationError()
            if (err != null) {
                statusLabel.text = err
                statusLabel.setTextColor(alert)
                return@button
            }
            statusLabel.text = "Проверяю подключение…"
            statusLabel.setTextColor(muted)
            aiScope.launch {
                val result = runCatching {
                    val client = LlmClientFactory.create(cfg)
                    if (client is ManusClient) client.checkConnection()
                    else client.chat(listOf(com.skyphone.overlay.ai.ChatMessage("user", "Ответь одним словом: готово"))).text
                }
                val ok = result.isSuccess
                val msg = if (ok) "Подключение работает: провайдер ответил."
                else humanConnectionErrorRu(result.exceptionOrNull())
                statusLabel.text = msg
                statusLabel.setTextColor(if (ok) muted else alert)
            }
        }, 12)

        if (savedKey != null) {
            put(button("Удалить сохранённый ключ") {
                skyDialogBuilder(this@aiProvidersPage)
                    .setTitle("Удалить API-ключ?")
                    .setMessage("Ключ провайдера «${preset.titleRu}» будет удалён с устройства. Ввести его можно снова в этом же поле.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        vault.clearApiKey(preset.id)
                        // Если активный конфиг — этот пресет, пересохраняем без ключа.
                        if (active.presetId == preset.id) {
                            vault.saveConfig(active.copy(apiKey = null))
                            vault.clearApiKey(preset.id)
                        }
                        toast("Ключ удалён")
                        show(Page.AI)
                    }.showSky()
            }, 12)
        }
    }
}

// ---------------------------------------------------------------------------
// Агент управления телефоном: запуск только голосом с главного экрана
// (текстовой страницы управления больше нет — голос единственный путь).
// ---------------------------------------------------------------------------

/** Состояние запуска агента: один запуск за раз, отмена флагом. */
object PhoneAgentControl {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile var job: Job? = null
    @Volatile var cancelled = AtomicBoolean(false)
    @Volatile var running = false
}

/** Отменён ли текущий запуск агента пользователем (явный стоп). */
fun isPhoneAgentCancelled(): Boolean = PhoneAgentControl.cancelled.get()

/** Явная отмена текущего запуска агента (кнопка/голос «стоп» с главного экрана). */
fun cancelPhoneAgent() {
    if (PhoneAgentControl.running) {
        PhoneAgentControl.cancelled.set(true)
        PhoneAgentControl.job?.cancel()
        PhoneAgentControl.running = false
    }
}

/** Публичный запуск задачи для главного экрана: тот же агентный цикл. */
fun MainActivity.startPhoneTaskPublic(
    task: String,
    onStatus: (String) -> Unit,
    onSay: (String) -> Unit,
    onFinished: () -> Unit = {},
): Unit = startPhoneTask(task, onStatus, onSay, onFinished)

/** Публичная озвучка по-русски для главного экрана. */
fun MainActivity.speakRussianPublic(
    text: String,
    onDone: (() -> Unit)? = null,
    onError: (String) -> Unit = {},
): Unit = speakRussian(text, onDone, onError)

private fun MainActivity.startPhoneTask(
    task: String,
    onStatus: (String) -> Unit,
    onSay: (String) -> Unit,
    onFinished: () -> Unit = {},
) {
    val vault = ApiKeyVault.create(this)
    val config = vault.activeConfig()
    AppLog.i(AppLog.TAG_AGENT, "startPhoneTask: задача=\"${task.take(200)}\" провайдер=${config.presetId} модель=${config.model} хост=${runCatching { java.net.URI(config.baseUrl).host }.getOrNull()}")
    if (ProviderPresets.isChatGptSkydive(config.presetId)) {
        AppLog.w(AppLog.TAG_AGENT, "startPhoneTask остановлен: выбран режим ChatGPT Skydive")
        onStatus("Выбран голосовой режим ChatGPT (Skydive): голосовой цикл недоступен. Откройте «ИИ и провайдеры» и выберите провайдера с API-ключом или локальную модель.")
        onFinished()
        return
    }
    val plain = ApiKeyVault.plainPrefs(this)
    val localPath = plain.getString("local_model_path", null)
    if (config.isLocal && (localPath.isNullOrBlank() || !File(localPath).exists())) {
        AppLog.w(AppLog.TAG_AGENT, "startPhoneTask остановлен: локальная модель не выбрана (путь=${localPath ?: "—"})")
        onStatus("Локальная модель не выбрана. Откройте «ИИ и провайдеры» → «Локальная модель» и выберите файл .task.")
        onFinished()
        return
    }
    val err = config.validationError()
    if (err != null) {
        AppLog.w(AppLog.TAG_AGENT, "startPhoneTask остановлен: валидация конфига: $err")
        onStatus(err)
        onFinished()
        return
    }
    if (com.skyphone.overlay.service.OverlayService.status.active) {
        AppLog.w(AppLog.TAG_AGENT, "startPhoneTask остановлен: идёт голосовой сеанс ChatGPT")
        onStatus("Сейчас идёт голосовой сеанс ChatGPT. Сначала остановите его на главном экране, затем запускайте текстового агента.")
        onFinished()
        return
    }
    // Бэкенд ввода: Root (если включён) или служба специальных возможностей.
    val backend: com.skyphone.overlay.input.InputBackend? = when {
        rootMode -> null // Root-соединение открывается ниже асинхронно
        else -> SkyAccessibilityService.instance
    }
    if (!rootMode && backend == null) {
        AppLog.e(AppLog.TAG_AGENT, "startPhoneTask остановлен: служба специальных возможностей не подключена и Root выключен")
        // Одно человеческое сообщение со ссылкой на кнопку включения на странице;
        // в модель не уходим и не делаем вид, что выполнили.
        onStatus(AccessibilityGuide.blockedMessageRu(AccessibilityGuide.InputStatus.OFF))
        onFinished()
        return
    }

    PhoneAgentControl.cancelled.set(false)
    PhoneAgentControl.running = true
    AppLog.i(AppLog.TAG_AGENT, "Агент запущен: backend=${if (rootMode) "root" else "accessibility"}")
    onStatus("Запускаю агента (${config.preset?.titleRu ?: config.presetId})…")

    PhoneAgentControl.job = PhoneAgentControl.scope.launch {
        try {
            val rootBackend = if (rootMode) {
                onStatus("Подключаюсь к Root…")
                val connection = withContext(Dispatchers.IO) { RootInputConnection.open(packageCodePath) }
                RootInputBackend(this@startPhoneTask, connection)
            } else backend

            if (config.isLocal) {
                LocalMediaPipeClient.Companion.LocalAppContextHolder.context = applicationContext
            }
            val client = LlmClientFactory.create(config, localPath) { stage -> onStatus(stage) }
            val executor = CommandExecutor(
                context = this@startPhoneTask,
                overlayBoundsProvider = { null },
                backendProvider = { rootBackend },
                onAfterAction = {},
                onStopCommand = {},
            )
            val snapshotProvider = ScreenSnapshotProvider {
                SkyAccessibilityService.instance?.capturePngBase64()
            }
            val engine = PhoneAgentEngine(
                client = client,
                config = config,
                executor = executor,
                geometry = { ctx -> Geometry.current(ctx) },
                snapshotProvider = snapshotProvider,
                uiTreeProvider = AccessibilityUiTree,
                context = this@startPhoneTask,
                onStatus = { msg -> onStatus(msg) },
                onSay = { msg -> onSay(msg) },
                isCancelled = { PhoneAgentControl.cancelled.get() },
            )
            val answer = engine.runTask(task)
            if (!PhoneAgentControl.cancelled.get()) {
                onStatus("Готово. ${answer.take(200)}")
            }
            AppLog.i(AppLog.TAG_AGENT, "Агент завершил задачу: preset=${config.presetId}, ответ=\"${answer.take(200)}\"")
        } catch (e: kotlinx.coroutines.CancellationException) {
            AppLog.i(AppLog.TAG_AGENT, "Агент отменён пользователем")
            onStatus("Выполнение остановлено пользователем.")
        } catch (e: Exception) {
            AppLog.e(AppLog.TAG_AGENT, "Агент упал: ${e.javaClass.simpleName}: ${e.message}", e)
            onStatus(humanAgentErrorRu(e))
        } finally {
            PhoneAgentControl.running = false
            onFinished()
        }
    }
}

/**
 * Простая озвучка по-русски через системный TextToSpeech.
 * Движок живёт в [TtsSpeaker] на applicationContext: озвучка работает и
 * когда приложение свёрнуто (приветствие и результат поверх другого экрана),
 * а onDone приходит на главный поток без зависимости от окна Activity.
 * [onDone] вызывается один раз: после завершения произнесения фразы
 * (UtteranceProgressListener.onDone) либо при ошибке/недоступности TTS —
 * чтобы вызывающий мог начать слушание только после озвучки, а не
 * одновременно с ней (по логу устройства одновременный старт давал
 * ошибку распознавания в ту же миллисекунду).
 */
private fun MainActivity.speakRussian(
    text: String,
    onDone: (() -> Unit)? = null,
    onError: (String) -> Unit = {},
): Unit = TtsSpeaker.speak(this, text, onDone, onError)

// ---------------------------------------------------------------------------
// Выбор файла локальной модели (ACTION_OPEN_DOCUMENT)
// ---------------------------------------------------------------------------

const val LOCAL_MODEL_REQUEST = 210

fun MainActivity.pickLocalModel() {
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        // D3 аудита B: без "*/*" — выбор файла модели сужен до бинарных типов;
        // расширение дополнительно проверяется в copyLocalModel (D3/D4).
        type = "application/octet-stream"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "application/x-binary"))
    }
    runCatching { startActivityForResult(intent, LOCAL_MODEL_REQUEST) }
        .onFailure { toast("Не удалось открыть выбор файла") }
}

/** Вызывается из MainActivity.onActivityResult при коде LOCAL_MODEL_REQUEST. */
fun MainActivity.handleLocalModelResult(data: Intent?): Boolean {
    val uri: Uri = data?.data ?: return false
    toast("Копирую модель на устройство… это может занять время")
    PhoneAgentControl.scope.launch {
        val ok = withContext(Dispatchers.IO) { copyLocalModel(uri) }
        if (ok) {
            toast("Локальная модель выбрана")
            if (!isFinishing) show(if (prefs.getBoolean("ai_onboarded", false)) Page.AI else Page.ONBOARD)
        } else {
            toast("Не удалось скопировать файл модели")
        }
    }
    return true
}

private fun MainActivity.copyLocalModel(uri: Uri): Boolean {
    val dir = File(filesDir, "local-models").apply { mkdirs() }
    val name = queryDisplayName(uri) ?: "model.task"
    // D3/D4 аудита B: проверяем расширение ДО копирования и записи prefs —
    // модель MediaPipe бывает только .task/.bin; случайный файл (фото,
    // архив) раньше молча принимался и потом падал в движке.
    val lowerName = name.lowercase()
    if (!lowerName.endsWith(".task") && !lowerName.endsWith(".bin")) {
        AppLog.w(AppLog.TAG_SYSTEM, "Импорт локальной модели отклонён: имя «$name» не .task/.bin")
        return false
    }
    val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val target = File(dir, safeName)
    val tmp = File(dir, "$safeName.part")
    return runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { out -> input.copyTo(out) }
        } ?: return false
        // D4 аудита B: результат renameTo проверяем — при неудаче prefs НЕ
        // пишем (иначе путь указывал бы на несуществующий файл).
        if (target.exists()) target.delete()
        val renamed = tmp.renameTo(target)
        if (!renamed || !target.exists() || target.length() <= 0L) {
            runCatching { tmp.delete() }
            AppLog.w(AppLog.TAG_SYSTEM, "Импорт локальной модели не завершён: renameTo=$renamed")
            return false
        }
        ApiKeyVault.plainPrefs(this).edit(commit = true) {
            putString("local_model_path", target.absolutePath)
            putString("local_model_name", name)
        }
        LocalMediaPipeClient.Companion.LocalAppContextHolder.context = applicationContext
        true
    }.getOrDefault(false)
}

private fun MainActivity.queryDisplayName(uri: Uri): String? {
    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return c.getString(idx)
        }
    }
    return uri.lastPathSegment
}

/** Собственный скоуп страниц ИИ (scope в MainActivity приватный). */
private val MainActivity.aiScope: CoroutineScope
    get() = PhoneAgentControl.scope


// ---------------------------------------------------------------------------
// Каталог офлайн-моделей: скачивание, активация, удаление
// ---------------------------------------------------------------------------

private object CatalogDownloadControl {
    @Volatile var job: Job? = null
    @Volatile var downloadingId: String? = null
}

private fun formatModelMb(bytes: Long): String =
    String.format(Locale.forLanguageTag("ru-RU"), "%,d МБ", (bytes + 500_000L) / 1_000_000L)

private fun MainActivity.appendLocalCatalog(owner: LinearLayout, returnPage: Page) {
    val plain = ApiKeyVault.plainPrefs(this)
    val activePath = plain.getString("local_model_path", null)
    with(owner) {
        aiSection("Каталог офлайн-моделей")
        aiHint("Модели в формате MediaPipe (.task) с Hugging Face. Скачивание — только по кнопке ниже; после загрузки размер и контрольная сумма SHA-256 проверяются автоматически.")
        for (model in LocalModelCatalog.all) {
            val target = ModelDownloader.targetFile(this@appendLocalCatalog, model)
            val downloaded = ModelDownloader.isDownloaded(this@appendLocalCatalog, model)
            val isActive = downloaded && activePath == target.absolutePath
            val isDownloading = CatalogDownloadControl.downloadingId == model.id &&
                CatalogDownloadControl.job?.isActive == true
            put(stack(false).apply {
                put(icon(Glyph.PSYCHOLOGY, null, SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))
                put(View(context), w = dp(10), h = 1)
                put(label(model.titleRu, 17, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            }, 20)
            put(label(
                when {
                    isActive -> "Активна · ${formatModelMb(model.sizeBytes)}"
                    downloaded -> "Скачано · ${formatModelMb(model.sizeBytes)}"
                    else -> "Не скачано · ${formatModelMb(model.sizeBytes)}"
                }, 14, muted,
            ).apply { gravity = Gravity.START }, 2)
            aiHint(model.descriptionRu)
            aiHint("Источник: ${model.sourceRu}. Файл: ${model.fileName}")
            if (isDownloading) {
                val bar = ProgressBar(this@appendLocalCatalog, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = 0
                    progressTintList = android.content.res.ColorStateList.valueOf(gold)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(SkyPalette.SURFACE_RAISED)
                }
                val status = label("Скачивается…", 14, muted).apply { gravity = Gravity.START }
                put(bar, 10)
                put(status, 6)
                put(buttonWithIcon(Glyph.CLOSE, "Отменить загрузку") {
                    CatalogDownloadControl.job?.cancel()
                    CatalogDownloadControl.job = null
                    CatalogDownloadControl.downloadingId = null
                    runCatching { ModelDownloader.partFile(this@appendLocalCatalog, model).delete() }
                    if (!isFinishing) show(returnPage)
                }, 10)
                // Текущая загрузка обновляет эти представления напрямую.
                CatalogProgressViews.status = status
                CatalogProgressViews.bar = bar
            } else if (downloaded) {
                if (!isActive) {
                    put(buttonWithIcon(Glyph.CHECK, "Активировать", true) {
                        if (ModelDownloader.activate(this@appendLocalCatalog, model)) {
                            toast("Модель «${model.titleRu}» активирована")
                        } else {
                            toast("Не удалось активировать модель")
                        }
                        if (!isFinishing) show(returnPage)
                    }, 10)
                }
                put(buttonWithIcon(Glyph.CLOSE, "Удалить модель") {
                    skyDialogBuilder(this@appendLocalCatalog)
                        .setTitle("Удалить модель?")
                        .setMessage("Файл «${model.fileName}» будет удалён с устройства. Скачать его снова можно из этого каталога.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Удалить") { _, _ ->
                            ModelDownloader.delete(this@appendLocalCatalog, model)
                            toast("Модель удалена")
                            if (!isFinishing) show(returnPage)
                        }.showSky()
                }, 10)
            } else {
                put(buttonWithIcon(Glyph.DOWNLOAD, "Скачать (${formatModelMb(model.sizeBytes)})", true) {
                    startCatalogDownload(model, returnPage)
                }, 10)
            }
            put(View(context).apply { setBackgroundColor(edge) }, 16, h = 1)
        }
        aiHint("Модели Gemma, Llama и Phi-2 в каталог не входят: их репозитории на Hugging Face закрыты для анонимного скачивания. Если у вас есть свой .task-файл такой модели, выберите его кнопкой выше — ручной выбор работает как раньше.")
    }
}

private object CatalogProgressViews {
    @Volatile var status: TextView? = null
    @Volatile var bar: ProgressBar? = null
}

private fun MainActivity.startCatalogDownload(model: CatalogModel, returnPage: Page) {
    if (CatalogDownloadControl.job?.isActive == true) {
        toast("Уже идёт загрузка другой модели — дождитесь её или отмените")
        return
    }
    CatalogDownloadControl.downloadingId = model.id
    if (!isFinishing) show(returnPage)
    CatalogDownloadControl.job = aiScope.launch {
        try {
            ModelDownloader.download(this@startCatalogDownload, model) { downloaded, total ->
                aiScope.launch {
                    val status = CatalogProgressViews.status
                    val bar = CatalogProgressViews.bar
                    if (status != null && bar != null) {
                        val effectiveTotal = if (total > 0) total else model.sizeBytes
                        val pct = if (effectiveTotal > 0) (downloaded * 100 / effectiveTotal).toInt() else 0
                        status.text = "Скачивается: ${formatModelMb(downloaded)} из ${formatModelMb(effectiveTotal)} ($pct%)"
                        bar.progress = (pct * 10).coerceIn(0, 1000)
                    }
                }
            }
            CatalogDownloadControl.downloadingId = null
            CatalogDownloadControl.job = null
            CatalogProgressViews.status = null
            CatalogProgressViews.bar = null
            toast("Модель «${model.titleRu}» скачана и проверена. Нажмите «Активировать», чтобы использовать её.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            CatalogDownloadControl.downloadingId = null
            CatalogDownloadControl.job = null
            CatalogProgressViews.status = null
            CatalogProgressViews.bar = null
            toast("Загрузка отменена")
        } catch (e: DownloadException) {
            CatalogDownloadControl.downloadingId = null
            CatalogDownloadControl.job = null
            CatalogProgressViews.status = null
            CatalogProgressViews.bar = null
            toast(e.message ?: "Не удалось скачать модель")
        } catch (e: Exception) {
            CatalogDownloadControl.downloadingId = null
            CatalogDownloadControl.job = null
            CatalogProgressViews.status = null
            CatalogProgressViews.bar = null
            toast("Не удалось скачать модель. Проверьте интернет и попробуйте ещё раз.")
        }
        if (!isFinishing) show(returnPage)
    }
}

// ---------------------------------------------------------------------------
// Мастер первого запуска: выбор модели
// ---------------------------------------------------------------------------

private object OnboardHolder {
    @Volatile var selectedId: String? = null
}

fun MainActivity.onboardingPage() = stack().apply {
    gravity = Gravity.TOP
    val vault = ApiKeyVault.create(this@onboardingPage)
    val active = vault.activeConfig()
    val selectedId = OnboardHolder.selectedId
        ?: active.presetId.takeIf { it.isNotBlank() }
        ?: ProviderPresets.ID_OPENAI
    OnboardHolder.selectedId = selectedId
    val preset = ProviderPresets.byId(selectedId) ?: ProviderPresets.byId(ProviderPresets.ID_OPENAI)!!

    put(aiHeader("Настройка ИИ"))
    aiHint("Выберите модель, которая будет управлять телефоном по вашим задачам. Выбор можно изменить позже в настройках: «ИИ и провайдеры» или строка «Выбрать модель».")

    aiSection("Модель")
    for (option in ProviderPresets.all) {
        val isSelected = option.id == selectedId
        put(stack(false).apply {
            action(radius = 12) {
                if (!isSelected) {
                    OnboardHolder.selectedId = option.id
                    show(Page.ONBOARD)
                }
            }
            minimumHeight = dp(56)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            // 0.3.23: иконка выбранного оператора — ON_GOLD на золотой
            // подложке 32dp (знак 24dp внутри), невыбранного — MUTED.
            // Раньше выбранный красился GOLD (#D4AF37), невыбранный —
            // GOLD_BRIGHT (#F7E7B0): выбранный был темнее и тонул.
            if (isSelected) {
                val badge = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = shape(SkyPalette.GOLD, 16)
                    put(icon(Glyph.SMART_TOY, null, SkyPalette.ON_GOLD), w = dp(24), h = dp(24))
                }
                put(badge, w = dp(32), h = dp(32))
            } else {
                put(icon(Glyph.SMART_TOY, null, SkyPalette.MUTED), w = dp(24), h = dp(24))
                put(View(context), w = dp(8), h = 1)
            }
            put(View(context), w = dp(6), h = 1)
            put(label(option.titleRu, 17, if (isSelected) ink else muted, bold = isSelected).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            // 0.3.23: признак сохранённого ключа у провайдера (LOCK 24dp),
            // отдельно от маркера выбора CHECK и от иконки провайдера.
            if (option.needsApiKey && ApiKeyVault.hasSavedKey(vault.loadApiKey(option.id))) {
                put(icon(Glyph.LOCK, "Ключ сохранён", SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))
            }
            if (isSelected) put(icon(Glyph.CHECK, null, SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))
        })
        put(View(context).apply { setBackgroundColor(edge) }, h = 1)
    }
    aiHint(preset.hintRu)

    val statusLabel = label("", 15, muted).apply { gravity = Gravity.START }
    fun showStatus(text: String, error: Boolean) {
        statusLabel.text = text
        statusLabel.setTextColor(if (error) alert else muted)
    }
    fun finishOnboarded() {
        prefs.edit { putBoolean("ai_onboarded", true) }
        OnboardHolder.selectedId = null
        toast("Модель выбрана. Её можно сменить в настройках.")
        // После сохранения внешнего провайдера (включая Cue/Manus) или локальной
        // модели открываем главное экран с текстовым управлением — вход через
        // ChatGPT не является гейтом приложения.
        val saved = vault.loadConfig()
        val isExternal = when (saved?.presetId) {
            ProviderPresets.ID_LOCAL, ProviderPresets.ID_CHATGPT_SKYDIVE, null -> false
            else -> true
        }
        if (isExternal || saved?.presetId == ProviderPresets.ID_LOCAL) {
            show(Page.HOME)
        } else {
            show(Page.HOME)
        }
    }

    val isSkydive = ProviderPresets.isChatGptSkydive(preset.id)
    val isLocal = preset.kind == com.skyphone.overlay.ai.ProviderKind.LOCAL_OFFLINE

    if (isSkydive) {
        aiHint("Голосовой режим ChatGPT: вход выполняется на экране «Аккаунт» после пропуска мастера. Текстовый чат управления телефоном в этом режиме недоступен.")
        put(statusLabel, 16)
        put(button("Сохранить и продолжить", true) {
            vault.saveConfig(ProviderConfig.defaultsFor(ProviderPresets.ID_CHATGPT_SKYDIVE))
            finishOnboarded()
        }, 12)
    } else if (isLocal) {
        val plain = ApiKeyVault.plainPrefs(this@onboardingPage)
        val modelPath = plain.getString("local_model_path", null)
        val modelName = plain.getString("local_model_name", null)
        val modelFile = modelPath?.let { File(it) }
        aiSection("Локальная модель")
        put(label(
            if (modelFile != null && modelFile.exists()) "Выбрана модель: ${modelName ?: modelFile.name}"
            else "Модель ещё не выбрана",
            16, bold = true,
        ).apply { gravity = Gravity.START }, 8)
        aiHint(preset.helpRu)
        put(button("Выбрать файл модели…", true) { pickLocalModel() }, 16)
        appendLocalCatalog(this, Page.ONBOARD)
        put(statusLabel, 16)
        put(button("Сохранить и продолжить", true) {
            val freshPlain = ApiKeyVault.plainPrefs(this@onboardingPage)
            val path = freshPlain.getString("local_model_path", null)
            val name = freshPlain.getString("local_model_name", null)
            if (path.isNullOrBlank() || !File(path).exists()) {
                showStatus("Сначала скачайте модель из каталога выше, нажмите «Активировать» — или выберите свой .task-файл.", true)
                return@button
            }
            val prev = vault.loadConfig()
            val ok = vault.saveConfig(ProviderConfig(
                presetId = ProviderPresets.ID_LOCAL,
                baseUrl = "",
                model = name ?: File(path).name,
                apiKey = null,
                systemPrompt = prev?.systemPrompt ?: ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU,
                temperature = prev?.temperature ?: 0.2f,
                maxSteps = prev?.maxSteps ?: 8,
            ))
            if (ok) finishOnboarded() else showStatus("Не удалось сохранить настройки. Проверьте блокировку экрана.", true)
        }, 12)
    } else {
        val savedKey = vault.loadApiKey(preset.id)
        val presetMatchesActive = active.presetId == preset.id
        // Пресет Cue: адрес шлюза вшит в сборку, поле URL в мастере не показываем.
        val isCueWizard = preset.id == ProviderPresets.ID_CUE
        val baseUrlField = if (isCueWizard) null else aiField(
            "Базовый URL",
            "https://api.openai.com/v1",
            if (presetMatchesActive) active.baseUrl else preset.baseUrl,
        )
        val wizardModelValue = when {
            isCueWizard && presetMatchesActive && (active.model.isBlank() || active.model == "cue") -> preset.defaultModel
            isCueWizard && !presetMatchesActive -> preset.defaultModel
            presetMatchesActive -> active.model
            else -> preset.defaultModel
        }
        val modelField = aiField(
            if (isCueWizard) "Профиль агента" else "Модель",
            preset.defaultModel.ifBlank { "имя модели" },
            wizardModelValue,
        )
        val keyField = aiField(
            if (preset.needsApiKey) "API-ключ" else "API-ключ (необязательно)",
            ApiKeyVault.savedKeyHintRu(savedKey),
            initial = "",
            password = true,
        )
        aiKeyLink(preset)
        aiKeyStatus(preset, savedKey)
        aiHint(preset.helpRu)
        if (savedKey != null) {
            aiHint("Ключ для этого провайдера уже сохранён на устройстве в зашифрованном виде. Оставьте поле пустым, чтобы не менять его.")
        }
        fun collect(): ProviderConfig = ProviderConfig(
            presetId = preset.id,
            baseUrl = baseUrlField?.text?.toString()?.trim()?.ifBlank { null } ?: preset.baseUrl,
            model = modelField.text.toString().trim(),
            apiKey = keyField.text.toString().trim().ifBlank { savedKey },
            systemPrompt = if (presetMatchesActive) active.systemPrompt else ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU,
            temperature = if (presetMatchesActive) active.temperature else 0.2f,
            maxSteps = if (presetMatchesActive) active.maxSteps else 8,
        )
        put(statusLabel, 16)
        put(button("Проверить подключение") {
            val cfg = collect()
            val err = cfg.validationError()
            if (err != null) {
                showStatus(err, true)
                return@button
            }
            showStatus("Проверяю подключение…", false)
            aiScope.launch {
                val result = runCatching {
                    val client = LlmClientFactory.create(cfg)
                    if (client is ManusClient) client.checkConnection()
                    else client.chat(listOf(com.skyphone.overlay.ai.ChatMessage("user", "Ответь одним словом: готово"))).text
                }
                if (result.isSuccess) {
                    showStatus("Подключение работает: провайдер ответил. Теперь нажмите «Сохранить и продолжить».", false)
                } else {
                    showStatus(humanConnectionErrorRu(result.exceptionOrNull()), true)
                }
            }
        }, 12)
        put(button("Сохранить и продолжить", true) {
            val cfg = collect()
            val err = cfg.validationError()
            if (err != null) {
                showStatus(err, true)
                return@button
            }
            if (vault.saveConfig(cfg)) finishOnboarded()
            else showStatus("Не удалось сохранить настройки. Проверьте блокировку экрана.", true)
        }, 12)
    }

    put(button("Пропустить / Позже") {
        OnboardHolder.selectedId = null
        show(if (prefs.getBoolean("ai_onboarded", false)) Page.SETTINGS else Page.HOME)
    }, 12)
    aiHint("Если нажать «Пропустить / Позже», мастер снова покажется при следующем запуске. Открыть его вручную можно в настройках строкой «Выбрать модель».")
}
