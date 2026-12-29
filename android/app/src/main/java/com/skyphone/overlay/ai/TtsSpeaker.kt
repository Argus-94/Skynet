package com.skyphone.overlay.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.skyphone.overlay.AppLog
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Единственная точка озвучки приложения (центральный TtsSpeaker).
 *
 * Режимы голоса ([VoiceGenderMode], настройка «Голос озвучки», ключ
 * `tts_voice_gender` в plainPrefs):
 *  - по умолчанию (сохранённой настройки нет) — [VoiceGenderMode.FEMALE]:
 *    встроенный офлайн женский голос Piper ru_RU-irina из assets APK;
 *  - [VoiceGenderMode.MALE] — встроенный мужской Piper ru_RU-dmitri;
 *  - [VoiceGenderMode.AUTO] — системный TTS телефона (как раньше).
 * Отказ встроенного синтеза → fallback на системный TTS с pitch по режиму
 * (женский ~1.2, мужской ~0.85) и записью причины в AppLog. Молчаливого
 * no-op нет: onDone вызывающего всегда срабатывает ровно один раз.
 *
 * Системный движок живёт на applicationContext и переживает Activity;
 * колбэки возвращаются на главный поток через Handler.
 */
object TtsSpeaker {

    /** Режим голоса озвучки. Значение по умолчанию без сохранённой настройки — FEMALE. */
enum class VoiceGenderMode(val prefValue: String, val labelRu: String) {
        AUTO("auto", "Авто"),
        FEMALE("female", "Женский"),
        MALE("male", "Мужской");

        companion object {
            /** По умолчанию (нет сохранённой настройки) — встроенный женский голос. */
            val DEFAULT_MODE = FEMALE

            fun fromPref(value: String?): VoiceGenderMode =
                entries.firstOrNull { it.prefValue == value?.trim()?.lowercase(Locale.ROOT) }
                    ?: DEFAULT_MODE
        }
    }

    /** Ключ настройки голоса в plainPrefs (не шифруется: это не секрет). */
    const val PREF_KEY_VOICE_GENDER = "tts_voice_gender"

    /** Pitch системного fallback для женского режима. */
    const val PITCH_FEMALE = 1.2f

    /** Pitch системного fallback для мужского режима. */
    const val PITCH_MALE = 0.85f

    /** Скорость системного fallback для мужского режима. */
    const val RATE_MALE = 0.98f

    // --- Чистая логика выбора голоса (для юнит-тестов, без Android) ---

    /** Кандидат голоса системного TTS для выбора лучшего. */
    data class VoiceCandidate(
        val name: String,
        val localeTag: String,
        val quality: Int,
        val latency: Int,
        val networkRequired: Boolean,
    )

    private val FEMALE_MARKERS = listOf("female", "woman", "жен", "frau", "she")
    private val MALE_MARKERS = listOf("male", "man", "муж", "herr", "mister")

    /**
     * Определить пол голоса по имени движка/голоса. Маркеры женского
     * проверяются первыми («woman» содержит «man» — женский приоритет важен).
     * Неизвестное имя → AUTO (пол не определён).
     */
    fun classifyGender(name: String?): VoiceGenderMode {
        val n = name?.lowercase(Locale.ROOT).orEmpty()
        if (n.isBlank()) return VoiceGenderMode.AUTO
        if (FEMALE_MARKERS.any { it in n }) return VoiceGenderMode.FEMALE
        if (MALE_MARKERS.any { it in n }) return VoiceGenderMode.MALE
        return VoiceGenderMode.AUTO
    }

    /**
     * Pitch для системного TTS: AUTO или найденный голос совпал по полу с
     * режимом → 1.0; FEMALE → [PITCH_FEMALE]; MALE → [PITCH_MALE].
     */
    fun pitchFor(mode: VoiceGenderMode, foundGender: VoiceGenderMode): Float = when {
        mode == VoiceGenderMode.AUTO -> 1.0f
        foundGender == mode -> 1.0f
        mode == VoiceGenderMode.FEMALE -> PITCH_FEMALE
        else -> PITCH_MALE
    }

    /** Скорость речи системного TTS: мужской режим чуть медленнее. */
    fun speechRateFor(mode: VoiceGenderMode): Float =
        if (mode == VoiceGenderMode.MALE) RATE_MALE else 1.0f

    /**
     * Выбрать лучший системный голос под режим: приоритет —
    точный ru-RU > совпадение пола > офлайн (без сети) > качество > низкая задержка.
     * Русских кандидатов нет → возвращается null (вызывающий оставляет голос по умолчанию).
     */
    fun selectBestVoice(candidates: List<VoiceCandidate>, mode: VoiceGenderMode): VoiceCandidate? {
        val ru = candidates.filter { it.localeTag.lowercase(Locale.ROOT).startsWith("ru") }
        if (ru.isEmpty()) return null
        return ru.sortedWith(
            compareByDescending<VoiceCandidate> { it.localeTag.equals("ru-RU", ignoreCase = true) }
                .thenByDescending { mode == VoiceGenderMode.AUTO || classifyGender(it.name) == mode }
                .thenByDescending { !it.networkRequired }
                .thenByDescending { it.quality }
                .thenBy { it.latency },
        ).firstOrNull()
    }

    /** Диспетчер завершения произнесения: onDone ровно один раз на utteranceId. */
    class UtteranceCallbacks {
        private val pending = ConcurrentHashMap<String, () -> Unit>()

        fun register(utteranceId: String, onDone: () -> Unit) {
            pending[utteranceId] = onDone
        }

        /** Завершить произнесение [utteranceId] (onDone/ошибка): колбэк вызывается один раз. */
        fun fire(utteranceId: String?): Boolean {
            if (utteranceId == null) return false
            val callback = pending.remove(utteranceId) ?: return false
            callback()
            return true
        }

        fun pendingCount(): Int = pending.size

        fun clear() {
            pending.clear()
        }
    }

    // --- Состояние ---

    // Лениво: чистая логика выбора голоса тестируется на JVM без Android,
    // eager Handler(Looper.getMainLooper()) ронял класс инициализацией.
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val callbacks = UtteranceCallbacks()
    private val utteranceSeq = AtomicLong(0)
    private val utteranceStartMs = ConcurrentHashMap<String, Long>()
    // 0.3.24 (аудит зоны A): onError вызывающего по utteranceId — асинхронная
    // ошибка системного TTS доводится до него, а не теряется в fire().
    private val utteranceErrors = ConcurrentHashMap<String, (String) -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var engine: TextToSpeech? = null

    @Volatile
    private var initRequested = false

    @Volatile
    private var createdRef: TextToSpeech? = null

    private val pendingQueue = ArrayDeque<PendingSpeak>()
    private val pendingLock = Any()

    // 0.3.24 (аудит зоны A): bundled-реплики сериализуются СТРОГОЙ очередью.
    // Раньше каждый запрос запускал свою корутину и перезаписывал единственные
    // bundledJob/bundledCancelled: старая реплика читала уже НОВЫЙ флаг отмены,
    // стоп отменял только последнюю реплику, а две реплики могли играть
    // параллельно на разных AudioTrack. Теперь: очередь в scope, у каждой
    // реплики свой Job и свой AtomicBoolean, стоп отменяет все.
    private data class BundledRequest(
        val appContext: Context,
        val voice: BundledTts.BundledVoice,
        val mode: VoiceGenderMode,
        val text: String,
        val utteranceId: String,
        val onError: (String) -> Unit,
        val fireDone: () -> Unit,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private val bundledQueue = ArrayDeque<BundledRequest>()
    private val bundledLock = Any()
    private var bundledRunning = false
    private val bundledJobs = mutableSetOf<Job>()

    @Volatile
    private var bundledJob: Job? = null

    @Volatile
    private var bundledCancelled = AtomicBoolean(false)

    /** Фактически применённый голос последней реплики (для UI и шапки лога). */
    @Volatile
    var lastAppliedVoiceName: String? = null
        private set

    @Volatile
    private var lastModeHint: VoiceGenderMode = VoiceGenderMode.DEFAULT_MODE

    private data class PendingSpeak(
        val context: Context,
        val text: String,
        val utteranceId: String,
        val onError: (String) -> Unit,
        val fireDone: () -> Unit,
    )

    // --- Настройка голоса ---

    /** Сохранённый режим голоса; нет настройки → [VoiceGenderMode.DEFAULT_MODE] (Женский). */
    fun loadMode(context: Context): VoiceGenderMode {
        val mode = runCatching {
            VoiceGenderMode.fromPref(
                ApiKeyVault.plainPrefs(context.applicationContext).getString(PREF_KEY_VOICE_GENDER, null),
            )
        }.getOrDefault(VoiceGenderMode.DEFAULT_MODE)
        lastModeHint = mode
        return mode
    }

    /** Режим без контекста (для статуса в UI/логе): последняя загруженная подсказка. */
    fun loadModeHint(): VoiceGenderMode = lastModeHint

    /** Сохранить явный выбор владельца (персистентно, дефолт его не перезаписывает). */
    fun saveMode(context: Context, mode: VoiceGenderMode) {
        runCatching {
            ApiKeyVault.plainPrefs(context.applicationContext).edit()
                .putString(PREF_KEY_VOICE_GENDER, mode.prefValue).apply()
        }
        lastModeHint = mode
        // Смена режима: прежний фактически применённый движок больше не относится
        // к новому режиму — строка настройки и шапка лога не должны показывать
        // чужой голос до следующей реплики.
        lastAppliedVoiceName = null
        AppLog.i(AppLog.TAG_TTS, "TTS: настройка голоса изменена -> ${mode.labelRu} (${mode.prefValue})")
    }

    /** Статус голоса для UI и шапки экспортируемого лога одной строкой. */
    fun voiceStatusRu(context: Context): String {
        val mode = loadMode(context)
        val applied = lastAppliedVoiceName
        val failure = BundledTts.lastFailureRu
        return when {
            // Фактически сработал системный запасной, а встроенный отказал:
            // причина стадии обязана быть видна в шапке лога, а не только
            // «system» — иначе следующий лог с устройства причину не покажет.
            applied != null && applied.startsWith("system") && failure != null ->
                "режим ${mode.labelRu}, движок: $applied; встроенный недоступен ($failure)"
            applied != null -> "режим ${mode.labelRu}, движок: $applied"
            failure != null && mode != VoiceGenderMode.AUTO ->
                "режим ${mode.labelRu}, движок: системный запасной; встроенный недоступен ($failure)"
            mode == VoiceGenderMode.AUTO -> "режим Авто, движок: system (системный TTS)"
            else -> "режим ${mode.labelRu}, движок: bundled (встроенный Piper, ещё не запускался)"
        }
    }

    // --- Произношение ---

    /** Произнести [text]. [onDone] — ровно один раз (успех/ошибка/отказ/таймаут/shutdown). */
    fun speak(context: Context, text: String, onDone: (() -> Unit)? = null, onError: (String) -> Unit = {}) {
        val appContext = context.applicationContext
        val mode = loadMode(appContext)
        AppLog.i(AppLog.TAG_TTS, "Озвучка: запрос, длина текста ${text.length}, режим голоса=${mode.labelRu}")
        val utteranceId = "skyphone-agent-" + utteranceSeq.incrementAndGet()
        var doneFired = false
        fun fireDoneOnce() {
            if (doneFired) return
            doneFired = true
            utteranceStartMs.remove(utteranceId)
            utteranceErrors.remove(utteranceId)
            mainHandler.post { onDone?.invoke() }
        }
        callbacks.register(utteranceId) { fireDoneOnce() }
        utteranceErrors[utteranceId] = onError
        val bundledVoice = BundledTts.BundledVoice.forMode(mode)
        if (bundledVoice != null) {
            speakBundled(appContext, bundledVoice, mode, text, utteranceId, onError) { fireDoneOnce() }
            return
        }
        speakSystem(appContext, text, utteranceId, onError) { fireDoneOnce() }
    }

    /**
     * Встроенный голос: синтез+воспроизведение на Dispatchers.Default.
     * Отказ → системный fallback с pitch режима и записью причины в AppLog.
     */
    private fun speakBundled(
        appContext: Context,
        voice: BundledTts.BundledVoice,
        mode: VoiceGenderMode,
        text: String,
        utteranceId: String,
        onError: (String) -> Unit,
        fireDone: () -> Unit,
    ) {
        utteranceStartMs[utteranceId] = SystemClock.elapsedRealtime()
        val request = BundledRequest(appContext, voice, mode, text, utteranceId, onError, fireDone)
        synchronized(bundledLock) {
            bundledQueue.addLast(request)
            if (bundledRunning) return
            bundledRunning = true
        }
        drainBundledQueue()
    }

    /** Забрать следующую реплику очереди; null — очередь пуста, running=false. */
    private fun nextBundledRequest(): BundledRequest? = synchronized(bundledLock) {
        val next = bundledQueue.pollFirst()
        if (next == null) bundledRunning = false
        next
    }

    private fun drainBundledQueue() {
        val request = nextBundledRequest() ?: return
        // jobRef объявлен ДО launch: тело корутины может выполниться раньше,
        // чем launch вернёт Job, и снять себя из bundledJobs по jobRef.
        lateinit var jobRef: Job
        jobRef = scope.launch {
            val ok = runCatching {
                BundledTts.speakBundled(request.appContext, request.voice, request.text) {
                    request.cancelled.get()
                }
            }.getOrDefault(false)
            val ms = SystemClock.elapsedRealtime() -
                (utteranceStartMs[request.utteranceId] ?: SystemClock.elapsedRealtime())
            if (ok) {
                lastAppliedVoiceName = request.voice.displayName
                AppLog.i(
                    AppLog.TAG_TTS,
                    "TTS bundled: голос=${request.voice.displayName}, произнесено за ${ms}мс, длина=${request.text.length}, id=${request.utteranceId}",
                )
                if (callbacks.fire(request.utteranceId)) request.fireDone()
            } else {
                // Причина именно стадии отказа встроенного пути (BundledTts
                // пишет её в lastFailureRu на каждой стадии) — в лог одной
                // строкой вместе с fallback-решением; текст реплики не пишем.
                val reason = if (request.cancelled.get()) "отменено (stop/shutdown)"
                    else BundledTts.lastFailureRu ?: "встроенный синтез недоступен (причина не зафиксирована)"
                AppLog.w(
                    AppLog.TAG_TTS,
                    "TTS bundled отказал (${request.voice.displayName}): $reason за ${ms}мс — fallback на системный TTS (режим ${request.mode.labelRu})",
                )
                if (request.cancelled.get()) {
                    if (callbacks.fire(request.utteranceId)) request.fireDone()
                } else {
                    speakSystem(
                        request.appContext, request.text, request.utteranceId,
                        request.onError, request.mode, request.fireDone,
                    )
                }
            }
            synchronized(bundledLock) { bundledJobs.remove(jobRef) }
            drainBundledQueue()
        }
        synchronized(bundledLock) { bundledJobs.add(jobRef) }
        bundledJob = jobRef
    }

    /** Отменить все bundled-реплики (очередь + текущую): стоп/shutdown. */
    private fun cancelAllBundled() {
        val queued: List<BundledRequest>
        val jobs: List<Job>
        synchronized(bundledLock) {
            queued = bundledQueue.toList()
            bundledQueue.clear()
            jobs = bundledJobs.toList()
            bundledJobs.clear()
            bundledRunning = false
        }
        bundledCancelled.set(true)
        for (request in queued) {
            request.cancelled.set(true)
            if (callbacks.fire(request.utteranceId)) request.fireDone()
        }
        for (job in jobs) job.cancel()
        bundledJob = null
    }

    /** Системный TTS (режим Авто или fallback встроенного). */
    private fun speakSystem(
        appContext: Context,
        text: String,
        utteranceId: String,
        onError: (String) -> Unit,
        mode: VoiceGenderMode = VoiceGenderMode.AUTO,
        fireDone: () -> Unit,
    ) {
        val current = engine
        if (current != null) {
            speakWithEngine(current, text, utteranceId, onError, mode) { fireDone() }
            return
        }
        synchronized(pendingLock) {
            pendingQueue.addLast(PendingSpeak(appContext, text, utteranceId, onError) { fireDone() })
        }
        if (initRequested) return
        initRequested = true
        val created = TextToSpeech(appContext) { status ->
            mainHandler.post { onInitFinished(appContext, createdRef, status, mode) }
        }
        createdRef = created
        engine = created
        attachListener(created)
    }

    private fun drainPending(): List<PendingSpeak> = synchronized(pendingLock) {
        val out = pendingQueue.toList()
        pendingQueue.clear()
        out
    }

    private fun onInitFinished(context: Context, tts: TextToSpeech?, status: Int, mode: VoiceGenderMode) {
        val pending = drainPending()
        if (status != TextToSpeech.SUCCESS || tts == null) {
            AppLog.e(AppLog.TAG_TTS, "TTS init failed status=$status engine=${tts != null}")
            runCatching { tts?.shutdown() }
            engine = null
            createdRef = null
            initRequested = false
            for (p in pending) {
                p.onError("Озвучка недоступна на этом устройстве.")
                callbacks.fire(p.utteranceId)
                p.fireDone()
            }
            return
        }
        val langResult = tts.setLanguage(Locale.forLanguageTag("ru-RU"))
        AppLog.i(AppLog.TAG_TTS, "TTS setLanguage ru-RU -> $langResult (SUCCESS=${TextToSpeech.LANG_AVAILABLE})")
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            val fallback = tts.setLanguage(Locale.getDefault())
            if (fallback == TextToSpeech.LANG_MISSING_DATA || fallback == TextToSpeech.LANG_NOT_SUPPORTED) {
                AppLog.e(AppLog.TAG_TTS, "TTS: русский голос недоступен, fallback=${Locale.getDefault()} -> $fallback")
                engine = null
                createdRef = null
                initRequested = false
                runCatching { tts.shutdown() }
                for (p in pending) {
                    p.onError("Русский голос не установлен. Ответ показан текстом ниже.")
                    callbacks.fire(p.utteranceId)
                    p.fireDone()
                }
                return
            }
            AppLog.w(AppLog.TAG_TTS, "TTS: ru-RU недоступен, fallback на ${Locale.getDefault()} -> $fallback")
        }
        initRequested = false
        // 0.3.24 (аудит зоны A): очередь произносится ВСЯ по порядку с
        // QUEUE_ADD — раньше произносилась только первая реплика, остальные
        // молча получали onDone без звука (silent-drop).
        for (p in pending) {
            speakWithEngine(tts, p.text, p.utteranceId, p.onError, mode, queueMode = TextToSpeech.QUEUE_ADD) {
                p.fireDone()
            }
        }
    }

    private fun attachListener(tts: TextToSpeech) {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                val started = utteranceId?.let { utteranceStartMs.remove(it) }
                val ms = started?.let { SystemClock.elapsedRealtime() - it }
                AppLog.i(AppLog.TAG_TTS, "TTS: фраза произнесена полностью (onDone)${if (ms != null) " за ${ms}мс" else ""} id=$utteranceId")
                if (!callbacks.fire(utteranceId)) {
                    AppLog.w(AppLog.TAG_TTS, "TTS onDone для неизвестного utteranceId — проигнорирован")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                val started = utteranceId?.let { utteranceStartMs.remove(it) }
                val ms = started?.let { SystemClock.elapsedRealtime() - it }
                AppLog.w(AppLog.TAG_TTS, "TTS: ошибка произнесения фразы${if (ms != null) " за ${ms}мс" else ""} id=$utteranceId")
                // 0.3.24: ошибка доводится до вызывающего (раньше терялась).
                utteranceId?.let { utteranceErrors.remove(it) }
                    ?.invoke("Системная озвучка вернула ошибку при произнесении фразы.")
                callbacks.fire(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val started = utteranceId?.let { utteranceStartMs.remove(it) }
                val ms = started?.let { SystemClock.elapsedRealtime() - it }
                AppLog.w(AppLog.TAG_TTS, "TTS: ошибка произнесения фразы code=$errorCode${if (ms != null) " за ${ms}мс" else ""} id=$utteranceId")
                utteranceId?.let { utteranceErrors.remove(it) }
                    ?.invoke("Системная озвучка вернула ошибку code=$errorCode при произнесении фразы.")
                callbacks.fire(utteranceId)
            }
        })
    }

    /** Применить pitch/rate/голос системного TTS под режим перед произнесением. */
    private fun applyVoicePreferences(tts: TextToSpeech, mode: VoiceGenderMode) {
        runCatching {
            val candidates = tts.voices?.map { v: Voice ->
                VoiceCandidate(
                    name = v.name ?: "",
                    localeTag = v.locale?.toLanguageTag().orEmpty(),
                    quality = v.quality,
                    latency = v.latency,
                    networkRequired = v.isNetworkConnectionRequired,
                )
            }.orEmpty()
            val best = selectBestVoice(candidates, mode)
            var foundGender = VoiceGenderMode.AUTO
            if (best != null) {
                val voice = tts.voices?.firstOrNull { (it.name ?: "") == best.name }
                if (voice != null) {
                    tts.voice = voice
                    foundGender = classifyGender(best.name)
                }
            }
            val pitch = pitchFor(mode, foundGender)
            val rate = speechRateFor(mode)
            tts.setPitch(pitch)
            tts.setSpeechRate(rate)
            lastAppliedVoiceName = "system (${best?.name ?: "голос по умолчанию"}, pitch=$pitch, rate=$rate)"
            AppLog.i(
                AppLog.TAG_TTS,
                "TTS голос (системный): режим=${mode.labelRu}, голос=${best?.name ?: "по умолчанию"}, pitch=$pitch, rate=$rate",
            )
        }.onFailure { t ->
            AppLog.w(AppLog.TAG_TTS, "TTS: не удалось применить настройки голоса: ${t.message}")
        }
    }

    private fun speakWithEngine(
        tts: TextToSpeech,
        text: String,
        utteranceId: String,
        onError: (String) -> Unit,
        mode: VoiceGenderMode,
        queueMode: Int = TextToSpeech.QUEUE_FLUSH,
        fireDone: () -> Unit,
    ) {
        attachListener(tts)
        applyVoicePreferences(tts, mode)
        utteranceStartMs[utteranceId] = SystemClock.elapsedRealtime()
        // QUEUE_FLUSH — одиночная реплика прерывает текущую; QUEUE_ADD —
        // pending-очередь после init произносится по порядку без потерь.
        val speakResult = tts.speak(text, queueMode, null, utteranceId)
        AppLog.i(AppLog.TAG_TTS, "TTS speak -> $speakResult (SUCCESS=${TextToSpeech.SUCCESS}), текст=\"${text.take(120)}\"")
        if (speakResult != TextToSpeech.SUCCESS) {
            AppLog.w(AppLog.TAG_TTS, "TTS speak не принят движком ($speakResult) — слушание стартуем без озвучки")
            onError("Озвучка недоступна на этом устройстве.")
            utteranceErrors.remove(utteranceId)
            callbacks.fire(utteranceId)
            fireDone()
        }
    }

    /** Корректно остановить движки (вызывается при полном стопе цикла). */
    fun shutdown() {
        // 0.3.24: отменяем ВСЕ bundled-реплики (очередь + текущую), а не
        // только последнюю по единственной ссылке bundledJob.
        cancelAllBundled()
        BundledTts.shutdown()
        val e = engine
        engine = null
        createdRef = null
        initRequested = false
        // Гонка стоп во время init: каждое отложенное произнесение обязано
        // получить свой onDone, иначе вызывающий (TTS-then-listen) зависнет
        // в SPEAKING и слушание не стартует. callbacks.clear() ниже уже
        // удалил регистрации, поэтому fireDone зовём напрямую из очереди.
        val pending = drainPending()
        callbacks.clear()
        utteranceErrors.clear()
        utteranceStartMs.clear()
        for (p in pending) runCatching { p.fireDone() }
        runCatching { e?.shutdown() }
    }

    /** Сброс только для тестов: движок останавливается, а не теряется. */
    fun resetForTest() {
        shutdown()
    }
}

/** Подпись пункта выбора голоса в диалоге настроек: режим + источник движка. */
fun voiceOptionLabelRu(mode: VoiceGenderMode): String = when (mode) {
    VoiceGenderMode.FEMALE -> "Женский (встроенный)"
    VoiceGenderMode.MALE -> "Мужской (встроенный)"
    VoiceGenderMode.AUTO -> "Авто (системный)"
}
