package com.skyphone.overlay.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.github.csukuangfj.piper.phonemize.PiperPhonemizeResult
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.skyphone.overlay.AppLog

/**
 * Встроенные офлайн-голоса Piper (женский irina / мужской dmitri) через
 * sherpa-onnx: модели лежат в assets APK (tts/irina, tts/dmitri), системные
 * TTS-движки телефона не требуются, сеть не нужна.
 *
 * Библиотеки (AAR в app/libs):
 *  - sherpa-onnx v2.0.1 (Apache-2.0), SHA-256 AAR
 *    a8d09d1d32f3eb8520482c6d3d43fae674681c5b050385967c70a3c2c9bf0ee7,
 *    источник: https://github.com/k2-fsa/sherpa-onnx (JitPack/release);
 *  - piper-phonemize 1.6.1 (MIT), SHA-256 AAR
 *    e8cf1b31c85a199f3258144bc5c4c23b1ce942c3e5ed7fea7dd0d4227980e285,
 *    источник: https://github.com/csukuangfj/piper-phonemize/releases.
 *
 * Модели (medium, вариант low для ru_RU в источнике отсутствует — 404):
 *  - ru_RU-irina-medium.onnx (63149192 байт, SHA-256
 *    44c31fdb9de753d25380b558effb84f250d98acb2cc0971fea78ec40eda98cdd);
 *    карточка модели: датасет RHVoice, лицензия датасета указана как Unknown;
 *  - ru_RU-dmitri-medium.onnx (63149192 байт, SHA-256
 *    f98e751ed00b34b3e1b09ff8c3a7cfbd620fc24777e500e1605e10e7bbb86ea2), CC0.
 * Динамическая int8-квантизация onnxruntime размер этих моделей не уменьшила
 * (63 МБ остались), поэтому в APK лежат полные medium-модели.
 *
 * Чистая часть ([BundledVoice], [chunkText]) вынесена для юнит-тестов;
 * нативная инференция на JVM недоступна и гейтится как Robolectric.
 */
typealias VoiceGenderMode = TtsSpeaker.VoiceGenderMode

object BundledTts {

    /** Встроенный голос: каталог в assets и человекочитаемое имя для UI/лога. */
    enum class BundledVoice(val assetDir: String, val displayName: String, val mode: VoiceGenderMode) {
        FEMALE_IRINA("tts/irina", "Piper ru_RU-irina (встроенный, женский)", VoiceGenderMode.FEMALE),
        MALE_DMITRI("tts/dmitri", "Piper ru_RU-dmitri (встроенный, мужской)", VoiceGenderMode.MALE);

        companion object {
            fun forMode(mode: VoiceGenderMode): BundledVoice? = when (mode) {
                VoiceGenderMode.FEMALE -> FEMALE_IRINA
                VoiceGenderMode.MALE -> MALE_DMITRI
                VoiceGenderMode.AUTO -> null
            }
        }
    }

    /** Максимум символов в одном фрагменте синтеза (по предложениям). */
    const val MAX_CHUNK_CHARS = 240

    /**
     * Голос фонемизатора espeak для русского: короткое имя языка "ru"
     * (android-demo библиотеки: "ru" to "Russian"; примеры API: "en-us").
     * "ru-RU" отклоняется SetVoiceByName на устройстве — каждый вызов
     * piperPhonemizeText возвращал null (лог 23:39, все реплики FEMALE).
     */
    const val PHONEMIZER_VOICE_RU = "ru"

    /**
     * Нарезать длинный текст на фрагменты по предложениям (точка/!/ ?), каждый
     * не длиннее [maxChars]: длинные предложения режутся по пробелам.
     * Пустой/пробельный текст даёт пустой список. Чистая функция для тестов.
     */
    fun chunkText(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return emptyList()
        val limit = maxChars.coerceAtLeast(20)
        val sentences = Regex("[^.!?…]+(?:[.!?…]+|$)").findAll(clean)
            .map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
            .ifEmpty { listOf(clean) }
        val out = ArrayList<String>()
        var current = StringBuilder()
        fun flush() {
            if (current.isNotBlank()) out.add(current.toString().trim())
            current = StringBuilder()
        }
        for (sentence in sentences) {
            if (sentence.length > limit) {
                flush()
                var rest = sentence
                while (rest.length > limit) {
                    var cut = rest.lastIndexOf(' ', limit)
                    if (cut <= 0) cut = limit
                    out.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trim()
                }
                if (rest.isNotBlank()) current.append(rest).append(" ")
                continue
            }
            if (current.isNotEmpty() && current.length + sentence.length + 1 > limit) flush()
            current.append(sentence).append(" ")
        }
        flush()
        return out.filter { it.isNotBlank() }
    }

    /** Конверсия float-сэмплов [-1,1] в PCM16 для AudioTrack. Чистая функция. */
    fun floatsToPcm16(samples: FloatArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i].coerceIn(-1f, 1f)
            out[i] = (v * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    @Volatile
    private var phonemizerReady = false

    /** Код возврата последней неудачной инициализации фонемайзера (0 = ok). */
    @Volatile
    private var phonemizerInitRc: Int = 0

    private val engines = HashMap<BundledVoice, OfflineTts?>()
    private val enginesLock = Any()

    @Volatile
    private var failedVoice: BundledVoice? = null

    /**
     * Последняя причина отказа встроенного пути одной читаемой строкой для UI
     * и шапки экспортируемого лога, например «создание TTS: …». Пишется на
     * каждой стадии (load-lib не выделен отдельно: загрузка .so происходит
     * внутри инициализации/конструктора и попадает в стадию как
     * UnsatisfiedLinkError), сбрасывается при успешном синтезе и при
     * [shutdown]. Текст реплик сюда не попадает — только стадия и причина.
     */
    @Volatile
    var lastFailureRu: String? = null
        private set

    /** Стадия отказа встроенного пути — для лога и тестов маппинга. */
    enum class Stage(val labelRu: String) {
        EXTRACT_ASSETS("проверка файлов модели"),
        INIT_PHONEMIZER("инициализация фонемайзера"),
        CREATE_TTS("создание TTS"),
        PHONEMIZE("фонемизация"),
        GENERATE("синтез"),
        PLAYBACK("воспроизведение"),
    }

    /** Чистый маппинг стадии+причины в строку для UI/шапки лога (для тестов). */
    fun failureRu(stage: Stage, detail: String): String {
        val clean = detail.trim().replace(Regex("\\s+"), " ").take(160)
        return if (clean.isEmpty()) stage.labelRu else "${stage.labelRu}: $clean"
    }

    private fun noteFailure(stage: Stage, t: Throwable) {
        val detail = "${t.javaClass.simpleName}: ${t.message ?: "без сообщения"}"
        lastFailureRu = failureRu(stage, detail)
        AppLog.e(AppLog.TAG_TTS, "BundledTts отказ [${stage.name}] $detail", t)
    }

    private fun noteFailure(stage: Stage, detail: String) {
        lastFailureRu = failureRu(stage, detail)
        AppLog.w(AppLog.TAG_TTS, "BundledTts отказ [${stage.name}] $detail")
    }

    /** Голос, который реально используется сейчас (для UI и шапки лога). */
    @Volatile
    var activeVoiceName: String? = null
        private set

    fun voiceStatusRu(): String {
        val mode = TtsSpeaker.loadModeHint()
        val active = activeVoiceName
        val failure = lastFailureRu
        return when {
            active != null -> "режим ${mode.labelRu}, голос: $active"
            failure != null -> "режим ${mode.labelRu}, встроенный голос недоступен ($failure), работает системный запасной"
            mode == VoiceGenderMode.AUTO -> "режим Авто, голос: системный TTS"
            else -> "режим ${mode.labelRu}, голос: встроенный Piper (ещё не запускался)"
        }
    }

    /**
     * Инициализация фонемайзера с проверкой кода возврата. Раньше phonemizerReady
     * выставлялся безусловно даже при rc != 0: повторные попытки не делались, а
     * отказ прятался до стадии фонемизации. Теперь неудача не помечается готовой:
     * следующая реплика повторит init (extract внутри AAR идемпотентен).
     */
    private fun ensurePhonemizer(context: Context): Boolean {
        if (phonemizerReady) return true
        return synchronized(BundledTts) {
            if (phonemizerReady) return@synchronized true
            try {
                val rc = piperPhonemizeInitialize(context.applicationContext)
                phonemizerInitRc = rc
                AppLog.i(AppLog.TAG_TTS, "BundledTts: piper-phonemize init -> $rc")
                // Возврат нативной инициализации — НЕ код ошибки: первый вызов
                // возвращает sample rate espeak (на устройстве 22050), повторные
                // из-за call_once внутри возвращают 0. Отказ — только rc < 0.
                // Прежняя проверка rc != 0 ошибочно помечала успешный первый
                // init (22050) отказом INIT_PHONEMIZER (лог 23:39, реплика 1).
                if (rc < 0) {
                    noteFailure(Stage.INIT_PHONEMIZER, "piperPhonemizeInitialize вернул rc=$rc")
                    false
                } else {
                    phonemizerReady = true
                    true
                }
            } catch (t: Throwable) {
                noteFailure(Stage.INIT_PHONEMIZER, t)
                false
            }
        }
    }

    /**
     * Проверка файлов модели в assets до создания движка: наличие model.onnx и
     * tokens.txt и размер model.onnx. Без этой проверки битый/обрезанный asset
     * давал нечитаемый отказ внутри нативного конструктора.
     */
    /**
     * Сброс и повторная инициализация фонемизатора после отказа фонемизации.
     * Плавающий null у piperPhonemizeText на устройстве: фонемизатор мог
     * инициализироваться до готовности нативных данных или потерять хэндл.
     * Сброс phonemizerReady заставляет следующую попытку пройти полный init;
     * при неудаче причина пишется в lastFailureRu как раньше.
     * Важно: нативный Initialize внутри защищён call_once, поэтому повторный
     * вызов фактически no-op (возвращает 0) — реальный ремонт фонемизации
     * даёт выбор голоса "ru" в [speakBundled] (espeak_SetVoiceByName).
     */
    private fun reinitializePhonemizer(context: Context): Boolean {
        synchronized(BundledTts) { phonemizerReady = false }
        return ensurePhonemizer(context)
    }

    private fun checkAssets(context: Context, voice: BundledVoice): Boolean {
        val assets = context.applicationContext.assets
        val modelPath = "${voice.assetDir}/model.onnx"
        val tokensPath = "${voice.assetDir}/tokens.txt"
        val modelSize = try {
            assets.open(modelPath).use { it.available().toLong() }
        } catch (t: Throwable) {
            noteFailure(Stage.EXTRACT_ASSETS, t)
            return false
        }
        if (modelSize != EXPECTED_MODEL_SIZE) {
            noteFailure(
                Stage.EXTRACT_ASSETS,
                "$modelPath размер $modelSize, ожидался $EXPECTED_MODEL_SIZE",
            )
            return false
        }
        return try {
            assets.open(tokensPath).use { it.read() }
            true
        } catch (t: Throwable) {
            noteFailure(Stage.EXTRACT_ASSETS, t)
            false
        }
    }

    private fun engineFor(context: Context, voice: BundledVoice): OfflineTts? {
        if (failedVoice == voice) return null
        return synchronized(enginesLock) {
            engines[voice]?.let { return it }
            // Стадии идут по порядку; failedVoice помечается только после
            // CREATE_TTS: отказ инициализации фонемайзера или проверки файлов
            // на следующей реплике повторится, а не закрепит fallback навсегда.
            try {
                if (!checkAssets(context, voice)) return@synchronized null
                if (!ensurePhonemizer(context)) return@synchronized null
                val created = try {
                    val vits = OfflineTtsVitsModelConfig(
                        model = "${voice.assetDir}/model.onnx",
                        lexicon = "",
                        tokens = "${voice.assetDir}/tokens.txt",
                        dataDir = "",
                        dictDir = "",
                    )
                    val config = OfflineTtsConfig(
                        model = OfflineTtsModelConfig(vits = vits, numThreads = 2, provider = "cpu"),
                        maxNumSentences = 1,
                        silenceScale = 0.2f,
                    )
                    OfflineTts(assetManager = context.applicationContext.assets, config = config)
                } catch (t: Throwable) {
                    noteFailure(Stage.CREATE_TTS, t)
                    failedVoice = voice
                    return@synchronized null
                }
                engines[voice] = created
                activeVoiceName = voice.displayName
                lastFailureRu = null
                AppLog.i(
                    AppLog.TAG_TTS,
                    "BundledTts: встроенный голос загружен: ${voice.displayName}, " +
                        "sampleRate=${created.sampleRate()}, lang=${created.lang()}",
                )
                created
            } catch (t: Throwable) {
                // Страховочный перехват остальных стадий этой функции.
                noteFailure(Stage.CREATE_TTS, t)
                failedVoice = voice
                null
            }
        }
    }

    /**
     * Синтезировать и проиграть [text] встроенным голосом [voice].
     * Блокирующий вызов — выполнять вне главного потока.
     * Возвращает true при полном успешном воспроизведении; false — при отказе
     * синтеза/воспроизведения или отмене ([isCancelled] стал true).
     * Audio focus специально НЕ запрашивается: его уже держит VoiceLoopService
     * на время цикла; без сервиса короткий запрос фокуса не ломает контракт.
     */
    fun speakBundled(
        context: Context,
        voice: BundledVoice,
        text: String,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        val tts = engineFor(context, voice) ?: return false
        val chunks = chunkText(text)
        if (chunks.isEmpty()) return true
        var track: AudioTrack? = null
        var stage = Stage.PHONEMIZE
        var anyAudio = false
        return try {
            if (!ensurePhonemizer(context)) return false
            for (chunk in chunks) {
                if (isCancelled()) return false
                // Голос espeak — короткое имя языка "ru" (как в android-demo
                // библиотеки и примерах "en-us"): SetVoiceByName("ru-RU") на
                // устройстве отклонялся ("Failed to set eSpeak-ng voice") и
                // piperPhonemizeText возвращал null на каждой реплике.
                var result: PiperPhonemizeResult? = piperPhonemizeText(chunk, PHONEMIZER_VOICE_RU)
                if (result == null) {
                    // Транзиентный отказ фонемизатора: переинициализировать и
                    // повторить ТОТ ЖЕ фрагмент один раз, прежде чем отдавать
                    // реплику системному fallback. Стихийный null одной реплики
                    // не должен закреплять fallback навсегда.
                    AppLog.w(AppLog.TAG_TTS, "Фонемизация вернула null, повтор после переинициализации: ${chunk.take(40)}")
                    if (reinitializePhonemizer(context)) {
                        result = piperPhonemizeText(chunk, PHONEMIZER_VOICE_RU)
                    }
                }
                if (result == null) {
                    noteFailure(
                        Stage.PHONEMIZE,
                        "piperPhonemizeText вернул null (голос=$PHONEMIZER_VOICE_RU, initRc=$phonemizerInitRc) после повторной инициализации",
                    )
                    return false
                }
                val phonemes: Array<IntArray> = try {
                    Array(result.numSentences) { i -> result.getPhonemes(i) }
                } finally {
                    result.close()
                }
                if (phonemes.isEmpty()) continue
                val gen = GenerationConfig(silenceScale = 0.2f, speed = 1.0f, sid = 0)
                gen.phonemeCodepoints = phonemes
                stage = Stage.GENERATE
                val audio = tts.generateWithConfig("", gen)
                if (audio.samples.isEmpty() || audio.sampleRate <= 0) continue
                anyAudio = true
                stage = Stage.PLAYBACK
                if (track == null || track.sampleRate != audio.sampleRate) {
                    track?.release()
                    track = newTrack(audio.sampleRate) ?: run {
                        noteFailure(Stage.PLAYBACK, "AudioTrack не создан (sampleRate=${audio.sampleRate})")
                        return false
                    }
                }
                if (!writeAll(track, floatsToPcm16(audio.samples), isCancelled)) return false
                stage = Stage.PHONEMIZE
            }
            if (track != null) {
                // Дограть хвост и дождаться конца воспроизведения (0.3.23):
                // stop() сразу после WRITE_BLOCKING обрезал последние
                // ~200-400 мс реплики на устройстве. Сначала pause+flush
                // не нужен — ждём, пока playbackHeadPosition дойдёт до
                // записанного объёма (marker-позиция не ставится в MODE_STREAM
                // без уведомления, поэтому поллим с таймаутом 5 с).
                val rc = track.write(ShortArray(0), 0, 0)
                if (rc < 0) {
                    noteFailure(Stage.PLAYBACK, "завершающая запись в AudioTrack вернула $rc")
                    return false
                }
                // WRITE_BLOCKING уже вернул управление после записи в буфер,
                // но звук ещё играет из буфера. Ждём по простою головы:
                // playbackHeadPosition перестала расти — хвост доигран.
                // Таймаут 5 с — потолок, отмена — немедленный выход.
                var lastHead = -1
                var stillMs = 0L
                val deadline = System.nanoTime() + 5_000_000_000L
                while (System.nanoTime() < deadline) {
                    if (isCancelled()) return false
                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(lastHead)
                    if (head != lastHead) {
                        lastHead = head
                        stillMs = 0L
                    } else {
                        stillMs += 25L
                        if (stillMs >= 300L) break
                    }
                    try { Thread.sleep(25) } catch (t: InterruptedException) { return false }
                }
                runCatching { track.pause() }
                runCatching { track.flush() }
                track.stop()
            }
            if (!anyAudio) {
                // Синтез не дал ни одного сэмпла: молчаливый «успех» здесь
                // означал бы пропущенную реплику без fallback и без следа в логе.
                noteFailure(stage, "синтез не дал аудио (все фрагменты пусты)")
                return false
            }
            lastFailureRu = null
            true
        } catch (t: Throwable) {
            if (t is InterruptedException) return false
            noteFailure(stage, t)
            false
        } finally {
            runCatching { track?.release() }
        }
    }

    private fun newTrack(sampleRate: Int): AudioTrack? {
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack(attrs, format, minBuffer * 2, AudioTrack.MODE_STREAM, 0)
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        track.play()
        return track
    }

    /** Записать все сэмплы блокирующе; false при отмене/ошибке записи. */
    private fun writeAll(track: AudioTrack, pcm: ShortArray, isCancelled: () -> Boolean): Boolean {
        var offset = 0
        while (offset < pcm.size) {
            if (isCancelled()) return false
            val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) return false
            offset += written
        }
        return true
    }

    /** Остановить все встроенные движки (полный стоп цикла). */
    fun shutdown() {
        synchronized(enginesLock) {
            for ((_, tts) in engines) runCatching { tts?.release() }
            engines.clear()
        }
        failedVoice = null
        activeVoiceName = null
        lastFailureRu = null
    }

    /** Признак «движок помечен как недоступный» для диагностики/тестов. */
    fun isVoiceFailed(voice: BundledVoice): Boolean = failedVoice == voice

    /** Размер model.onnx встроенных голосов (проверяется перед созданием движка). */
    const val EXPECTED_MODEL_SIZE: Long = 63_149_192L

}
