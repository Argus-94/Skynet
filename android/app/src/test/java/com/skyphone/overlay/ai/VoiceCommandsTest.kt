package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Классификация голосовых команд всего приложения — без устройства. */
class VoiceCommandsTest {

    @Test
    fun `free task goes to agent`() {
        val p = VoiceCommands.classify("открой настройки и включи темную тему")
        // «открой настройки» без уточнения — команда приложения только для провайдеров;
        // свободная задача с действием остаётся задачей агенту, если не совпала с явной командой.
        assertTrue(p.action == VoiceCommands.AppAction.FREE_TASK || p.action == VoiceCommands.AppAction.OPEN_PROVIDERS)
        val free = VoiceCommands.classify("позвони маме и напиши сообщение")
        assertEquals(VoiceCommands.AppAction.FREE_TASK, free.action)
        assertEquals("позвони маме и напиши сообщение", free.text)
    }

    @Test
    fun `app commands map to actions`() {
        assertEquals(VoiceCommands.AppAction.RUN_TASK, VoiceCommands.classify("выполни задачу").action)
        assertEquals(VoiceCommands.AppAction.STOP_TASK, VoiceCommands.classify("останови").action)
        assertEquals(VoiceCommands.AppAction.OPEN_PROVIDERS, VoiceCommands.classify("открой настройки провайдеров").action)
        assertEquals(VoiceCommands.AppAction.ENABLE_ACCESSIBILITY, VoiceCommands.classify("включи службу").action)
        assertEquals(VoiceCommands.AppAction.CHECK_CONNECTION, VoiceCommands.classify("проверь подключение").action)
        assertEquals(VoiceCommands.AppAction.DOWNLOAD_MODEL, VoiceCommands.classify("скачай модель").action)
        assertEquals(VoiceCommands.AppAction.SPEAK_REPLY, VoiceCommands.classify("озвучь ответ").action)
        assertEquals(VoiceCommands.AppAction.CLEAR_LOG, VoiceCommands.classify("очисти журнал").action)
        // Текстовой страницы больше нет: фраза про управление телефоном ведёт
        // на главный экран, где живёт голосовой цикл.
        assertEquals(VoiceCommands.AppAction.OPEN_HOME, VoiceCommands.classify("управление телефоном").action)
        assertEquals(VoiceCommands.AppAction.OPEN_HOME, VoiceCommands.classify("текстовое управление").action)
        assertEquals(VoiceCommands.AppAction.OPEN_HOME, VoiceCommands.classify("главный экран").action)
    }

    @Test
    fun `choose provider by voice`() {
        val manus = VoiceCommands.classify("выбери Manus")
        assertEquals(ProviderPresets.ID_CUE, manus.presetId)
        assertEquals(VoiceCommands.AppAction.OPEN_PROVIDERS, manus.action)
        val local = VoiceCommands.classify("выбери локальную модель")
        assertEquals(ProviderPresets.ID_LOCAL, local.presetId)
        val openai = VoiceCommands.classify("выбери OpenAI")
        assertEquals(ProviderPresets.ID_OPENAI, openai.presetId)
    }

    @Test
    fun `key phrases never dictate key`() {
        val p = VoiceCommands.classify("введи ключ sk-secret-1234")
        assertEquals(VoiceCommands.AppAction.KEY_MANUAL_ONLY, p.action)
        assertTrue(VoiceCommands.mustNeverSpeakKey(p))
        val spoken = VoiceCommands.spokenReplyRu(p)
        assertTrue(spoken.contains("вручную"))
        assertFalse(spoken.contains("sk-secret"))
    }

    @Test
    fun `delete key requires confirmation`() {
        val p = VoiceCommands.classify("удали ключ")
        assertEquals(VoiceCommands.AppAction.DELETE_KEY, p.action)
        assertTrue(VoiceCommands.requiresConfirmation(p))
        assertTrue(VoiceCommands.confirmationQuestionRu(p).contains("да"))
        assertEquals(VoiceCommands.AppAction.CONFIRM_YES, VoiceCommands.classify("да").action)
        assertEquals(VoiceCommands.AppAction.CONFIRM_NO, VoiceCommands.classify("нет").action)
    }

    @Test
    fun `download model phrase`() {
        assertEquals(VoiceCommands.AppAction.DOWNLOAD_MODEL, VoiceCommands.classify("скачай Qwen 0.5").action)
    }

    @Test
    fun `open system app goes to agent not app providers`() {
        // «Открой настройки»/«открой галерею» — задача телефону, а не переход
        // на страницу провайдеров внутри приложения.
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("открой настройки").action)
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("открой галерею").action)
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("открой камеру").action)
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("запусти калькулятор").action)
        assertEquals(VoiceCommands.AppAction.FREE_TASK, VoiceCommands.classify("открой фотографии").action)
        // Явно про само приложение/провайдеров — прежние команды приложения.
        assertEquals(VoiceCommands.AppAction.OPEN_PROVIDERS, VoiceCommands.classify("открой настройки провайдеров").action)
        assertEquals(VoiceCommands.AppAction.OPEN_PROVIDERS, VoiceCommands.classify("открой настройки скайфон").action)
    }

    @Test
    fun `spoken replies are short russian`() {
        for (a in VoiceCommands.AppAction.values()) {
            val s = VoiceCommands.spokenReplyRu(VoiceCommands.Parsed(a))
            assertTrue("$a reply empty", s.isNotBlank())
            assertTrue("$a reply too long", s.length < 220)
        }
    }
}
