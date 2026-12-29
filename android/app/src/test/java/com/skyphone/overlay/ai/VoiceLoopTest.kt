package com.skyphone.overlay.ai
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
/** Живой голосовой цикл: не умирает после результата/ошибки/TTS/ухода со страницы; стоп только явный. */
class VoiceLoopTest {
    private fun seq(vararg events: VoiceLoop.Event): VoiceLoop.State {
        var st = VoiceLoop.State.OFF
        for (e in events) st = VoiceLoop.next(st, e) ?: st
        return st
    }
    @Test fun `start listens`() {
        assertEquals(VoiceLoop.State.LISTENING, seq(VoiceLoop.Event.START_BY_USER))
    }
    @Test fun `result task tts returns to listening not off`() {
        val st = seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.RECOGNIZED_TASK,
            VoiceLoop.Event.AGENT_FINISHED, VoiceLoop.Event.TTS_DONE)
        assertEquals(VoiceLoop.State.LISTENING, st)
        assertTrue(VoiceLoop.shouldListen(st))
    }
    @Test fun `listen error restarts then listens again`() {
        val restarting = seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.LISTEN_ERROR)
        assertEquals(VoiceLoop.State.RESTARTING, restarting)
        val again = VoiceLoop.next(restarting, VoiceLoop.Event.RESTART_TIMER)
        assertEquals(VoiceLoop.State.LISTENING, again)
        val second = VoiceLoop.next(VoiceLoop.State.LISTENING, VoiceLoop.Event.LISTEN_ERROR)
        assertEquals(VoiceLoop.State.RESTARTING, second)
    }
    @Test fun `only explicit stop turns off page left keeps loop`() {
        assertEquals(VoiceLoop.State.OFF, seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.STOP_BY_USER))
        // Уход со страницы / переход в другое приложение цикл НЕ выключает:
        // пользователь показывает экран телефону и возвращается без рестарта.
        assertEquals(VoiceLoop.State.LISTENING, seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.PAGE_LEFT))
        assertEquals(VoiceLoop.State.WORKING, seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.RECOGNIZED_TASK, VoiceLoop.Event.PAGE_LEFT))
        assertEquals(VoiceLoop.State.OFF, seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.RECOGNITION_UNAVAILABLE))
        assertFalse(VoiceLoop.shouldListen(VoiceLoop.State.OFF))
    }
    @Test fun `navigation and pause do not reset session resume listens`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        // onPause/onDestroy экрана = PAGE_LEFT: состояние сохраняется.
        VoiceLoopSession.apply(VoiceLoop.Event.PAGE_LEFT)
        assertTrue(VoiceLoopSession.isOn())
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)
        assertTrue(VoiceLoop.shouldListen(VoiceLoopSession.state))
        // Возврат в приложение: слушание продолжается без повторного старта.
        VoiceLoopSession.apply(VoiceLoop.Event.RECOGNIZED_TASK)
        assertEquals(VoiceLoop.State.WORKING, VoiceLoopSession.state)
        VoiceLoopSession.reset()
    }
    @Test fun `agent finished without tts still can listen after timer path`() {
        val st = seq(VoiceLoop.Event.START_BY_USER, VoiceLoop.Event.RECOGNIZED_TASK, VoiceLoop.Event.AGENT_FINISHED)
        assertEquals(VoiceLoop.State.SPEAKING, st)
    }
    @Test fun `session survives page recreation`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        VoiceLoopSession.apply(VoiceLoop.Event.RECOGNIZED_TASK)
        assertTrue(VoiceLoopSession.isOn())
        assertEquals(VoiceLoop.State.WORKING, VoiceLoopSession.state)
        VoiceLoopSession.apply(VoiceLoop.Event.AGENT_FINISHED)
        VoiceLoopSession.apply(VoiceLoop.Event.TTS_DONE)
        assertTrue(VoiceLoopSession.isOn())
        VoiceLoopSession.reset()
    }
    @Test fun `status lines mention loop state`() {
        assertTrue(VoiceLoop.statusLineRu(VoiceLoop.State.LISTENING).contains("слушаю"))
        assertTrue(VoiceLoop.statusLineRu(VoiceLoop.State.WORKING).contains("выполняю"))
        assertTrue(VoiceLoop.statusLineRu(VoiceLoop.State.SPEAKING).contains("озвучиваю"))
        assertTrue(VoiceLoop.statusLineRu(VoiceLoop.State.OFF).contains("выключен"))
        assertTrue(VoiceLoop.FOREGROUND_LISTEN_HINT_RU.contains("не выключен"))
    }

    @Test fun `restart delay grows exponentially with cap`() {
        // По логу устройства рестарты шли каждые 1.2 с 54 раза подряд —
        // теперь пауза растёт экспоненциально с потолком 15 с.
        assertEquals(1200L, VoiceLoop.restartDelayMs(1))
        assertEquals(2400L, VoiceLoop.restartDelayMs(2))
        assertEquals(4800L, VoiceLoop.restartDelayMs(3))
        assertEquals(9600L, VoiceLoop.restartDelayMs(4))
        assertEquals(15000L, VoiceLoop.restartDelayMs(5))
        assertEquals(15000L, VoiceLoop.restartDelayMs(20))
        assertEquals(1200L, VoiceLoop.restartDelayMs(0))
        assertEquals(1200L, VoiceLoop.restartDelayMs(-3))
    }

    @Test fun `stop after limited same errors`() {
        assertEquals(4, VoiceLoop.MAX_CONSECUTIVE_SAME_ERRORS)
        assertFalse(VoiceLoop.shouldStopAfterErrors(1))
        assertFalse(VoiceLoop.shouldStopAfterErrors(3))
        assertTrue(VoiceLoop.shouldStopAfterErrors(4))
        assertTrue(VoiceLoop.shouldStopAfterErrors(10))
    }

    @Test fun `noteListenError counts series and stops at limit`() {
        VoiceLoopSession.reset()
        assertFalse(VoiceLoopSession.noteListenError(13))
        assertEquals(1, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(1, VoiceLoopSession.consecutiveFailures)
        assertFalse(VoiceLoopSession.noteListenError(13))
        assertFalse(VoiceLoopSession.noteListenError(13))
        assertEquals(3, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(3, VoiceLoopSession.consecutiveFailures)
        assertTrue(VoiceLoopSession.noteListenError(13))
        assertEquals(4, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(4, VoiceLoopSession.consecutiveFailures)
        assertEquals(13, VoiceLoopSession.lastErrorCode)
        VoiceLoopSession.reset()
    }

    @Test fun `different error code resets series`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.noteListenError(13)
        VoiceLoopSession.noteListenError(13)
        assertFalse(VoiceLoopSession.noteListenError(5))
        assertEquals(1, VoiceLoopSession.consecutiveSameErrors)
        // Общий счётчик провалов при смене кода НЕ сбрасывается.
        assertEquals(3, VoiceLoopSession.consecutiveFailures)
        assertEquals(5, VoiceLoopSession.lastErrorCode)
        VoiceLoopSession.reset()
    }

    @Test fun `alternating errors stop by total failures limit`() {
        // Реальный круг из лога 0.3.9: коды чередуются 13→2→13→2, счётчик
        // одинаковых никогда не доходил до 4 — цикл крутился бесконечно.
        VoiceLoopSession.reset()
        assertEquals(8, VoiceLoop.MAX_CONSECUTIVE_FAILURES)
        val codes = listOf(13, 2, 13, 2, 13, 2, 13)
        for (code in codes) {
            assertFalse("провал code=$code ещё не стоп", VoiceLoopSession.noteListenError(code))
        }
        assertEquals(1, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(7, VoiceLoopSession.consecutiveFailures)
        assertTrue(VoiceLoopSession.noteListenError(2))
        assertEquals(8, VoiceLoopSession.consecutiveFailures)
        VoiceLoopSession.reset()
    }

    @Test fun `idle errors do not count as failures and never stop`() {
        VoiceLoopSession.reset()
        assertTrue(VoiceLoop.isIdleListenError(6))
        assertTrue(VoiceLoop.isIdleListenError(7))
        assertFalse(VoiceLoop.isIdleListenError(13))
        assertFalse(VoiceLoop.isIdleListenError(2))
        // Тишина/нет совпадения хоть сто раз подряд — не провалы.
        repeat(20) {
            assertFalse(VoiceLoopSession.noteListenError(6))
            assertFalse(VoiceLoopSession.noteListenError(7))
        }
        assertEquals(0, VoiceLoopSession.consecutiveFailures)
        assertEquals(0, VoiceLoopSession.consecutiveSameErrors)
        // Пауза после простоя — базовая, без экспоненты.
        assertEquals(VoiceLoop.RESTART_DELAY_MS, VoiceLoopSession.currentRestartDelayMs())
        VoiceLoopSession.reset()
    }

    @Test fun `restart delay follows total failures not same code`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.noteListenError(13)
        assertEquals(1200L, VoiceLoopSession.currentRestartDelayMs())
        VoiceLoopSession.noteListenError(2)
        assertEquals(2400L, VoiceLoopSession.currentRestartDelayMs())
        VoiceLoopSession.noteListenError(13)
        assertEquals(4800L, VoiceLoopSession.currentRestartDelayMs())
        VoiceLoopSession.reset()
        assertEquals(1200L, VoiceLoopSession.currentRestartDelayMs())
    }

    @Test fun `background service gate requires loop on and usable mic`() {
        assertTrue(VoiceLoop.shouldRunBackgroundService(loopOn = true, micUsable = true))
        assertFalse(VoiceLoop.shouldRunBackgroundService(loopOn = true, micUsable = false))
        assertFalse(VoiceLoop.shouldRunBackgroundService(loopOn = false, micUsable = true))
        assertFalse(VoiceLoop.shouldRunBackgroundService(loopOn = false, micUsable = false))
    }

    @Test fun `noteListenSuccess resets series and reset clears counters`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.noteListenError(13)
        VoiceLoopSession.noteListenError(13)
        VoiceLoopSession.noteListenSuccess()
        assertEquals(0, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(0, VoiceLoopSession.consecutiveFailures)
        assertEquals(0, VoiceLoopSession.lastErrorCode)
        VoiceLoopSession.noteListenError(13)
        VoiceLoopSession.reset()
        assertEquals(0, VoiceLoopSession.consecutiveSameErrors)
        assertEquals(0, VoiceLoopSession.consecutiveFailures)
        assertEquals(0, VoiceLoopSession.lastErrorCode)
        assertEquals(VoiceLoop.State.OFF, VoiceLoopSession.state)
    }

    @Test fun `page left while listening keeps state for resume`() {
        VoiceLoopSession.reset()
        VoiceLoopSession.apply(VoiceLoop.Event.START_BY_USER)
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)
        VoiceLoopSession.apply(VoiceLoop.Event.PAGE_LEFT)
        assertEquals(VoiceLoop.State.LISTENING, VoiceLoopSession.state)
        assertTrue(VoiceLoop.shouldListen(VoiceLoopSession.state))
        VoiceLoopSession.reset()
    }

    // --- 0.3.13: idle-ошибки 6/7 не наращивают паузу ---

    @Test fun idleErrorsUseShortRestartDelay() {
        assertEquals(300L, VoiceLoop.restartDelayForError(6, 1))
        assertEquals(300L, VoiceLoop.restartDelayForError(7, 5))
        assertEquals(300L, VoiceLoop.restartDelayForError(7, 0))
    }

    @Test fun nonIdleErrorsUseBackoff() {
        assertTrue(VoiceLoop.restartDelayForError(13, 3) > 300L)
        assertEquals(VoiceLoop.RESTART_DELAY_MS, VoiceLoop.restartDelayForError(13, 0))
    }
}
