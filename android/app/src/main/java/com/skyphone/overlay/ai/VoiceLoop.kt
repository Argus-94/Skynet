package com.skyphone.overlay.ai

import com.skyphone.overlay.AppLog

/**
 * Живой голосовой цикл: автомат состояний без устройства.
 *
 * Цикл НЕ завершается после результата распознавания, после ошибки слушания
 * (тишина/сеть/нет совпадения), после озвучки TTS или после шага агента.
 * Завершение — только по явному стопу пользователя (фраза «стоп», кнопка)
 * или когда распознавание недоступно на устройстве. Уход со страницы,
 * навигация между экранами и переход в другие приложения цикл НЕ
 * останавливают: пользователь запускает цикл и дальше показывает экран
 * телефону в других приложениях. Состояние живёт в VoiceLoopSession
 * (память приложения), а не в локальной переменной экрана.
 */
object VoiceLoop {

    enum class State {
        /** Цикл выключен пользователем. */
        OFF,
        /** Слушаем следующую фразу. */
        LISTENING,
        /** Агент выполняет задачу. */
        WORKING,
        /** Озвучиваем результат (TTS). */
        SPEAKING,
        /** Пауза перед перезапуском слушания после ошибки. */
        RESTARTING,
    }

    /** События автомата. */
    enum class Event {
        START_BY_USER,
        STOP_BY_USER,
        /** Уход со страницы/переход в другое приложение: цикл НЕ останавливает. */
        PAGE_LEFT,
        RECOGNIZED_TASK,
        AGENT_FINISHED,
        TTS_DONE,
        LISTEN_ERROR,
        RESTART_TIMER,
        RECOGNITION_UNAVAILABLE,
    }

    /** Куда автомат переходит по событию; null — событие игнорируется. */
    fun next(state: State, event: Event): State? = when (event) {
        Event.START_BY_USER -> State.LISTENING
        // Уход со страницы цикл не выключает: показывая экран в других
        // приложениях, пользователь не должен заново нажимать старт.
        Event.PAGE_LEFT -> state
        Event.STOP_BY_USER, Event.RECOGNITION_UNAVAILABLE -> State.OFF
        Event.RECOGNIZED_TASK -> if (state == State.LISTENING || state == State.RESTARTING) State.WORKING else null
        Event.AGENT_FINISHED -> if (state == State.WORKING) State.SPEAKING else null
        Event.TTS_DONE -> if (state == State.SPEAKING) State.LISTENING else null
        Event.LISTEN_ERROR -> when (state) {
            State.LISTENING, State.RESTARTING -> State.RESTARTING
            else -> null
        }
        Event.RESTART_TIMER -> if (state == State.RESTARTING) State.LISTENING else null
    }

    /** Нужно ли (пере)запускать слушание в новом состоянии. */
    fun shouldListen(state: State): Boolean = state == State.LISTENING

    /** Человеческий статус цикла для постоянного индикатора в UI. */
    fun statusLineRu(state: State): String = when (state) {
        State.OFF -> "Живой голосовой цикл: выключен"
        State.LISTENING -> "Живой голосовой цикл включён — слушаю…"
        State.WORKING -> "Живой голосовой цикл включён — выполняю…"
        State.SPEAKING -> "Живой голосовой цикл включён — озвучиваю…"
        State.RESTARTING -> "Живой голосовой цикл включён — снова слушаю…"
    }

    /**
     * Статус одной фразой, когда приложение свёрнуто: цикл при этом живёт в
     * foreground service и продолжает слушать/озвучивать поверх других
     * приложений; останавливается только явным стопом пользователя.
     */
    const val FOREGROUND_LISTEN_HINT_RU =
        "Живой голосовой цикл включён и работает в фоне поверх других приложений: " +
            "слушание и озвучка продолжаются. Цикл не выключен — заново стартовать не нужно."

    /** Пауза перед перезапуском слушания после ошибки, мс. */
    const val RESTART_DELAY_MS = 1200L

    /** Код «тишина» (SpeechRecognizer.ERROR_SPEECH_TIMEOUT): речь не началась. */
    const val ERROR_SPEECH_TIMEOUT_CODE = 6

    /** Код «нет совпадения» (SpeechRecognizer.ERROR_NO_MATCH): речь не разобрана. */
    const val ERROR_NO_MATCH_CODE = 7

    /**
     * Ошибки простоя (тишина/нет совпадения) — не провалы распознавания:
     * recognizer работал, пользователь просто молчал или речь не разобрана.
     * Они не засчитываются в счётчики провалов и цикл не останавливают.
     */
    fun isIdleListenError(code: Int): Boolean =
        code == ERROR_SPEECH_TIMEOUT_CODE || code == ERROR_NO_MATCH_CODE

    /**
     * Сколько одинаковых ошибок распознавания подряд допустимо, прежде чем
     * цикл честно остановится (код 13 на реальном логе повторялся 54 раза
     * каждые 1.2 с — бесконечный круг недопустим). Transient-ошибки
     * (тишина, нет совпадения) сюда не попадают: см. [isIdleListenError].
     * Серия сбрасывается только успешным результатом распознавания
     * (onResults), а не готовностью recognizer (onReadyForSpeech): иначе
     * чередование кодов 13→2 обходило лимит бесконечным кругом.
     */
    const val MAX_CONSECUTIVE_SAME_ERRORS = 4

    /**
     * Сколько провалов распознавания подряд (любые коды, кроме простоя)
     * допустимо до честной остановки цикла. Нужен рядом с лимитом одинаковых
     * ошибок: по логу устройства коды чередовались 13→2→13→2, и счётчик
     * одинаковых никогда не доходил до своего лимита.
     */
    const val MAX_CONSECUTIVE_FAILURES = 8

    /** Потолок экспоненциального backoff между перезапусками слушания, мс. */
    const val MAX_RESTART_DELAY_MS = 15000L

    /**
     * Короткая пауза перед переслушиванием после простоя (коды 6/7): recognizer
     * только что работал, пользователь молчал — штрафная экспонента тут не нужна.
     * По логу устройства 0.3.12 простой платил те же 1200 мс, что и провал 13.
     */
    const val IDLE_RESTART_DELAY_MS = 300L

    /** Пауза перед перезапуском слушания после ошибки [code] при [consecutiveFailures] провалах подряд. */
    fun restartDelayForError(code: Int, consecutiveFailures: Int): Long =
        if (isIdleListenError(code)) IDLE_RESTART_DELAY_MS
        else if (consecutiveFailures <= 0) RESTART_DELAY_MS
        else restartDelayMs(consecutiveFailures)

    /**
     * Пауза перед перезапуском слушания после [consecutiveErrors]-й ошибки
     * подряд: 1200 мс → 2400 → 4800 → … с потолком [MAX_RESTART_DELAY_MS].
     * Чистая функция для тестов.
     */
    fun restartDelayMs(consecutiveErrors: Int): Long {
        val n = consecutiveErrors.coerceAtLeast(1)
        var delay = RESTART_DELAY_MS
        repeat(n - 1) { delay = (delay * 2).coerceAtMost(MAX_RESTART_DELAY_MS) }
        return delay.coerceAtMost(MAX_RESTART_DELAY_MS)
    }

    /** Пора ли останавливать рестарты: одинаковых ошибок подряд не меньше лимита. */
    fun shouldStopAfterErrors(consecutiveSameErrors: Int): Boolean =
        consecutiveSameErrors >= MAX_CONSECUTIVE_SAME_ERRORS

    /** Пора ли останавливать рестарты: провалов подряд (любые коды) не меньше лимита. */
    fun shouldStopAfterFailures(consecutiveFailures: Int): Boolean =
        consecutiveFailures >= MAX_CONSECUTIVE_FAILURES

    /**
     * Чистый гейт старта фонового foreground service голосового цикла:
     * сервис с типом microphone можно стартовать только при включённом цикле
     * и реально доступном микрофоне (разрешение выдано, AppOps не игнорирует).
     */
    fun shouldRunBackgroundService(loopOn: Boolean, micUsable: Boolean): Boolean =
        loopOn && micUsable
}

/**
 * Состояние цикла на всё приложение (не на экран): переживает пересоздание
 * страниц управления, пока жив процесс. Навигация и уход в другие
 * приложения состояние не сбрасывают.
 */
object VoiceLoopSession {
    @Volatile var state: VoiceLoop.State = VoiceLoop.State.OFF
    @Volatile var lastErrorShownAtMs: Long = 0L
    /** Код последней ошибки распознавания и сколько раз она повторилась подряд. */
    @Volatile var lastErrorCode: Int = 0
    @Volatile var consecutiveSameErrors: Int = 0
    /** Провалов распознавания подряд (любые коды, кроме простоя 6/7). */
    @Volatile var consecutiveFailures: Int = 0

    fun isOn(): Boolean = state != VoiceLoop.State.OFF

    /** Применить событие; возвращает новое состояние. */
    fun apply(event: VoiceLoop.Event): VoiceLoop.State {
        val from = state
        val n = VoiceLoop.next(state, event)
        if (n == null) {
            AppLog.d(AppLog.TAG_VOICE, "Живой цикл: событие $event в состоянии $from проигнорировано")
            return state
        }
        state = n
        AppLog.i(AppLog.TAG_VOICE, "Живой цикл: $from + $event -> $n")
        return n
    }

    /**
     * Зарегистрировать ошибку распознавания [code]. Возвращает true, если
     * рестарты пора останавливать: достигнут лимит одинаковых ошибок подряд
     * ([VoiceLoop.MAX_CONSECUTIVE_SAME_ERRORS]) или общий лимит провалов
     * ([VoiceLoop.MAX_CONSECUTIVE_FAILURES]). Ошибки простоя (6/7) счётчики
     * не двигают и остановку не вызывают.
     */
    fun noteListenError(code: Int): Boolean {
        if (VoiceLoop.isIdleListenError(code)) {
            AppLog.w(
                AppLog.TAG_VOICE,
                "Слушание: ошибка code=$code — тишина/нет совпадения, не провал распознавания " +
                    "(провалов подряд: $consecutiveFailures, лимит ${VoiceLoop.MAX_CONSECUTIVE_FAILURES})",
            )
            return false
        }
        consecutiveSameErrors = if (code == lastErrorCode) consecutiveSameErrors + 1 else 1
        lastErrorCode = code
        consecutiveFailures += 1
        AppLog.w(
            AppLog.TAG_VOICE,
            "Слушание: ошибка code=$code подряд №$consecutiveSameErrors " +
                "(всего провалов подряд: $consecutiveFailures, лимиты ${VoiceLoop.MAX_CONSECUTIVE_SAME_ERRORS}/${VoiceLoop.MAX_CONSECUTIVE_FAILURES}, " +
                "пауза перед рестартом ${currentRestartDelayMs()} мс)",
        )
        return VoiceLoop.shouldStopAfterErrors(consecutiveSameErrors) ||
            VoiceLoop.shouldStopAfterFailures(consecutiveFailures)
    }

    /** Пауза перед следующим перезапуском слушания по текущим счётчикам. */
    fun currentRestartDelayMs(): Long =
        if (consecutiveFailures <= 0) VoiceLoop.RESTART_DELAY_MS
        else VoiceLoop.restartDelayMs(consecutiveFailures)

    /**
     * Пауза перед перезапуском после конкретной ошибки [code]: для простоя
     * (6/7) — короткая [VoiceLoop.IDLE_RESTART_DELAY_MS] без экспоненты,
     * для прочих — по счётчикам провалов. Чистый расчёт для обработчиков цикла.
     */
    fun restartDelayForError(code: Int): Long =
        VoiceLoop.restartDelayForError(code, consecutiveFailures)

    /**
     * Слушание дало результат (onResults): счётчики провалов сбрасываются.
     * Вызывается только по успешному распознаванию, НЕ по onReadyForSpeech:
     * готовность recognizer ещё не означает, что речь будет распознана.
     */
    fun noteListenSuccess() {
        if (consecutiveSameErrors > 0 || consecutiveFailures > 0) {
            AppLog.i(
                AppLog.TAG_VOICE,
                "Слушание: серия ошибок (код=$lastErrorCode, одинаковых=$consecutiveSameErrors, " +
                    "провалов=$consecutiveFailures) сброшена после успешного распознавания",
            )
        }
        lastErrorCode = 0
        consecutiveSameErrors = 0
        consecutiveFailures = 0
        lastErrorShownAtMs = 0L
    }

    fun reset() {
        state = VoiceLoop.State.OFF
        lastErrorShownAtMs = 0L
        lastErrorCode = 0
        consecutiveSameErrors = 0
        consecutiveFailures = 0
    }
}
