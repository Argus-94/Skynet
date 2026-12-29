package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Главный экран по выбранному провайдеру + однонажатие кнопки голоса. */
class HomeModeTest {

    @Test fun `external cue hides gpt controls and speed toggle`() {
        val mode = homeMode(ProviderPresets.ID_CUE, hasUsableApiKey = true, hasLocalModel = false, chatGptAccountReady = false)
        assertEquals(HomeMode.EXTERNAL, mode)
        val vis = homeVisibility(mode)
        assertFalse(vis.showGptControls)
        assertFalse(vis.showSpeedToggle)
        assertTrue(vis.showExternalControls)
        assertFalse(vis.showWizardPrompt)
    }

    @Test fun `external wins over signed in chatgpt`() {
        // Выбран Cue/Manus: GPT-контролы не показываются, даже если вход GPT выполнен.
        val mode = homeMode(ProviderPresets.ID_CUE, hasUsableApiKey = true, hasLocalModel = false, chatGptAccountReady = true)
        assertEquals(HomeMode.EXTERNAL, mode)
        assertFalse(homeVisibility(mode).showGptControls)
        assertFalse(homeVisibility(mode).showSpeedToggle)
    }

    @Test fun `other cloud and local hide gpt`() {
        assertEquals(HomeMode.EXTERNAL, homeMode(ProviderPresets.ID_OPENAI, true, false, false))
        assertEquals(HomeMode.EXTERNAL, homeMode(ProviderPresets.ID_LOCAL, false, true, false))
        assertFalse(homeVisibility(HomeMode.EXTERNAL).showGptControls)
    }

    @Test fun `chatgpt selected shows gpt controls and speed`() {
        val mode = homeMode(ProviderPresets.ID_CHATGPT_SKYDIVE, false, false, false)
        assertEquals(HomeMode.CHATGPT, mode)
        val vis = homeVisibility(mode)
        assertTrue(vis.showGptControls)
        assertTrue(vis.showSpeedToggle)
        assertFalse(vis.showExternalControls)
    }

    @Test fun `nothing configured shows wizard prompt only`() {
        val mode = homeMode(null, false, false, false)
        assertEquals(HomeMode.NONE, mode)
        val vis = homeVisibility(mode)
        assertFalse(vis.showGptControls)
        assertFalse(vis.showSpeedToggle)
        assertFalse(vis.showExternalControls)
        assertTrue(vis.showWizardPrompt)
    }

    @Test fun `voice button starts loop in one tap when ready`() {
        assertEquals(VoiceStartAction.START_LOOP, voiceStartAction(
            loopOn = false, providerConfigured = true, recognitionAvailable = true,
            serviceOn = true, micGranted = true, micPermanentlyDenied = false))
    }

    @Test fun `voice button second tap stops loop`() {
        assertEquals(VoiceStartAction.STOP_LOOP, voiceStartAction(
            loopOn = true, providerConfigured = true, recognitionAvailable = true,
            serviceOn = true, micGranted = true, micPermanentlyDenied = false))
    }

    @Test fun `voice button branches without settings detour`() {
        // Нет провайдера → мастер (единственный логичный переход).
        assertEquals(VoiceStartAction.OPEN_ONBOARDING, voiceStartAction(false, false, true, true, true, false))
        // Нет распознавания → честное сообщение, без настроек.
        assertEquals(VoiceStartAction.RECOGNITION_UNAVAILABLE, voiceStartAction(false, true, false, true, true, false))
        // Служба реально выключена → inline-блок включения.
        assertEquals(VoiceStartAction.SHOW_ENABLE_SERVICE, voiceStartAction(false, true, true, false, true, false))
        // Микрофон ещё можно спросить → запрос прямо из нажатия.
        assertEquals(VoiceStartAction.REQUEST_MIC, voiceStartAction(false, true, true, true, false, false))
        // Запрещён навсегда → только тогда вторичные настройки приложения.
        assertEquals(VoiceStartAction.OPEN_APP_SETTINGS, voiceStartAction(false, true, true, true, false, true))
    }

    @Test fun `home voice button title reflects loop state`() {
        assertTrue(homeVoiceButtonTitleRu(true).contains("остановить"))
        assertTrue(homeVoiceButtonTitleRu(false).contains("Голосовое управление телефоном"))
    }

    @Test fun `account row visible only for chatgpt skydive`() {
        // Строка «Аккаунт» в настройках — только при выбранном ChatGPT/Skydive.
        assertTrue(shouldShowAccountRow(ProviderPresets.ID_CHATGPT_SKYDIVE))
        // Cue/Manus и все API-провайдеры — строка отсутствует.
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_CUE))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_OPENAI))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_ANTHROPIC))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_GEMINI))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_DEEPSEEK))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_OPENROUTER))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_GROQ))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_OLLAMA))
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_CUSTOM))
        // Локальная офлайн-модель — строка отсутствует.
        assertFalse(shouldShowAccountRow(ProviderPresets.ID_LOCAL))
        // Ничего не настроено — GPT-аккаунт не навязывается.
        assertFalse(shouldShowAccountRow(null))
        assertFalse(shouldShowAccountRow(""))
        assertFalse(shouldShowAccountRow("unknown_preset"))
    }

    @Test fun `settings gpt rows follow home mode`() {
        // ChatGPT: все GPT-строки настроек видны.
        val gpt = settingsVisibility(HomeMode.CHATGPT)
        assertTrue(gpt.showAccountRow)
        assertTrue(gpt.showMediaCoexist)
        assertTrue(gpt.showSharingScope)
        assertTrue(gpt.showReadout)
        // Внешний провайдер (Cue/Manus и др.): GPT-строк нет.
        val ext = settingsVisibility(HomeMode.EXTERNAL)
        assertFalse(ext.showAccountRow)
        assertFalse(ext.showMediaCoexist)
        assertFalse(ext.showSharingScope)
        assertFalse(ext.showReadout)
        // Ничего не настроено: GPT-аккаунт не навязывается.
        val none = settingsVisibility(HomeMode.NONE)
        assertFalse(none.showAccountRow)
        assertFalse(none.showMediaCoexist)
        assertFalse(none.showSharingScope)
        assertFalse(none.showReadout)
    }

    @Test fun `settings visibility matches home mode for each provider`() {
        // Единый источник истины: режим считается тем же homeMode(), что и
        // главный экран; строка «Аккаунт» видна ровно когда режим CHATGPT.
        val cases = listOf(
            Triple(ProviderPresets.ID_CHATGPT_SKYDIVE, false, false),
            Triple(ProviderPresets.ID_CUE, true, false),
            Triple(ProviderPresets.ID_OPENAI, true, false),
            Triple(ProviderPresets.ID_LOCAL, false, true),
            Triple<String?, Boolean, Boolean>(null, false, false),
        )
        for ((preset, hasKey, hasLocal) in cases) {
            val mode = homeMode(preset, hasKey, hasLocal, chatGptAccountReady = false)
            val vis = settingsVisibility(mode)
            val homeVis = homeVisibility(mode)
            assertEquals(shouldShowAccountRow(preset), vis.showAccountRow)
            assertEquals(homeVis.showGptControls, vis.showAccountRow)
        }
        // Выбран Cue, но вход ChatGPT выполнен: внешний режим побеждает,
        // строка «Аккаунт» скрыта (как GPT-контролы на главном экране).
        val extWins = homeMode(ProviderPresets.ID_CUE, true, false, chatGptAccountReady = true)
        assertEquals(HomeMode.EXTERNAL, extWins)
        assertFalse(settingsVisibility(extWins).showAccountRow)
    }

    @Test fun `back from logs returns to previous page`() {
        // Логи открыли со страницы управления телефоном → возврат туда же.
        assertEquals("CHAT", backTargetFor("LOG", "CHAT", accountFromHome = false, onboarded = true))
        // Логи открыли из Диагностики → возврат в Диагностику, а не в SETTINGS.
        assertEquals("TOOLS", backTargetFor("LOG", "TOOLS", accountFromHome = false, onboarded = true))
        // Нет предыдущей страницы → прежнее правило для логов.
        assertEquals("SETTINGS", backTargetFor("LOG", null, accountFromHome = false, onboarded = true))
        assertEquals("SETTINGS", backTargetFor("LOG", "", accountFromHome = false, onboarded = true))
    }

    @Test fun `back never returns to same page`() {
        // previous == current: берётся правило по умолчанию, не та же страница.
        val target = backTargetFor("LOG", "LOG", accountFromHome = false, onboarded = true)
        assertEquals("SETTINGS", target)
        assertFalse(target == "LOG")
    }

    @Test fun `back from home and guide bypass history`() {
        // HOME: «назад» сворачивает приложение — стеком не обрабатывается.
        assertEquals(null, backTargetFor("HOME", "SETTINGS", accountFromHome = false, onboarded = true))
        // GUIDE: завершение знакомства отдельно, стек не нужен.
        assertEquals(null, backTargetFor("GUIDE", "HOME", accountFromHome = false, onboarded = true))
    }

    @Test fun `back defaults for other pages without history`() {
        assertEquals("HOME", backTargetFor("SETTINGS", null, accountFromHome = false, onboarded = true))
        assertEquals("HOME", backTargetFor("ACCOUNT", null, accountFromHome = true, onboarded = true))
        assertEquals("SETTINGS", backTargetFor("ACCOUNT", null, accountFromHome = false, onboarded = true))
        assertEquals("SETTINGS", backTargetFor("AI", null, accountFromHome = false, onboarded = true))
        assertEquals("SETTINGS", backTargetFor("CHAT", null, accountFromHome = false, onboarded = true))
        assertEquals("SETTINGS", backTargetFor("ONBOARD", null, accountFromHome = false, onboarded = true))
        assertEquals("HOME", backTargetFor("ONBOARD", null, accountFromHome = false, onboarded = false))
    }
}
