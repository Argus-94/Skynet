package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class StartupRoutingTest {

    @Test fun manusKeyConfiguredOpensTextControlWithoutChatGpt() {
        val dest = startupDestination(
            aiOnboarded = true,
            chatGptAccountReady = false,
            presetId = ProviderPresets.ID_CUE,
            hasUsableApiKey = true,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.HOME_TEXT_CONTROL, dest)
    }

    @Test fun otherCloudKeyConfiguredOpensHome() {
        val dest = startupDestination(
            aiOnboarded = true,
            chatGptAccountReady = false,
            presetId = ProviderPresets.ID_OPENAI,
            hasUsableApiKey = true,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.HOME_TEXT_CONTROL, dest)
    }

    @Test fun localModelSelectedOpensHome() {
        val dest = startupDestination(
            aiOnboarded = true,
            chatGptAccountReady = false,
            presetId = ProviderPresets.ID_LOCAL,
            hasUsableApiKey = false,
            hasLocalModel = true,
        )
        assertEquals(StartupDestination.HOME_TEXT_CONTROL, dest)
    }

    @Test fun nothingConfiguredAndWizardNotDoneShowsOnboarding() {
        val dest = startupDestination(
            aiOnboarded = false,
            chatGptAccountReady = false,
            presetId = null,
            hasUsableApiKey = false,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.ONBOARDING, dest)
    }

    @Test fun chatGptSignedInOpensVoiceHome() {
        val dest = startupDestination(
            aiOnboarded = false,
            chatGptAccountReady = true,
            presetId = ProviderPresets.ID_CHATGPT_SKYDIVE,
            hasUsableApiKey = false,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.HOME_VOICE, dest)
    }

    @Test fun wizardSkippedShowsOnboardingAgainNextLaunch() {
        // «Пропустить / Позже»: ai_onboarded остаётся false, ничего не настроено.
        val dest = startupDestination(
            aiOnboarded = false,
            chatGptAccountReady = false,
            presetId = ProviderPresets.ID_OPENAI,
            hasUsableApiKey = false,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.ONBOARDING, dest)
    }

    @Test fun externalWithoutKeyAndWizardDoneFallsBackToHome() {
        val dest = startupDestination(
            aiOnboarded = true,
            chatGptAccountReady = false,
            presetId = ProviderPresets.ID_OPENAI,
            hasUsableApiKey = false,
            hasLocalModel = false,
        )
        assertEquals(StartupDestination.HOME_TEXT_CONTROL, dest)
    }
}
