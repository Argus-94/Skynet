package com.skyphone.overlay.ai

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInputTest {

    @Test fun languageIsRussianRu() {
        assertEquals("ru-RU", VoiceInput.LANGUAGE_RU)
    }

    @Test fun bestResultTextMapsFirstResultTrimmed() {
        assertEquals("открой настройки", VoiceInput.bestResultText(arrayListOf("  открой настройки  ", "другое")))
        assertEquals("", VoiceInput.bestResultText(null))
        assertEquals("", VoiceInput.bestResultText(arrayListOf()))
    }

    @Test fun taskTextFromVoiceAppendsToExistingField() {
        assertEquals("открой настройки", VoiceInput.taskTextFromVoice("", "открой настройки"))
        assertEquals("привет открой настройки", VoiceInput.taskTextFromVoice("привет", "открой настройки"))
        assertEquals("привет", VoiceInput.taskTextFromVoice("привет", "  "))
    }

    @Test fun errorMessagesAreRussianAndNonBlank() {
        val codes = listOf(
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            9999,
        )
        for (code in codes) {
            val msg = VoiceInput.errorMessageRu(code)
            assertTrue("ошибка $code должна иметь русское объяснение", msg.isNotBlank())
            assertTrue("ошибка $code на русском", msg.any { it in 'а'..'я' || it in 'А'..'Я' })
        }
    }

    @Test fun micStatesCoverRequiredCases() {
        val states = VoiceInput.MicState.values().map { it.name }
        assertTrue(states.containsAll(listOf("READY", "NO_PERMISSION", "UNAVAILABLE", "LISTENING", "BUSY")))
    }

    @Test fun speechTextForReplyTrimsCollapsesAndTruncates() {
        assertEquals("Готово, открыл настройки", VoiceInput.speechTextForReply("  Готово,   открыл настройки  "))
        assertEquals("", VoiceInput.speechTextForReply("   "))
        val long = "а".repeat(600)
        val spoken = VoiceInput.speechTextForReply(long)
        assertTrue(spoken.length <= 501)
        assertTrue(spoken.endsWith("…"))
    }

    @Test fun error13MeansLanguageUnavailableButSupported() {
        assertEquals(13, VoiceInput.ERROR_LANGUAGE_UNAVAILABLE_CODE)
        val msg = VoiceInput.errorMessageRu(13)
        assertTrue("код 13 в тексте: $msg", msg.contains("13"))
        assertTrue("модель недоступна: $msg", msg.contains("недоступна"))
        assertTrue("язык поддерживается: $msg", msg.contains("поддерживается"))
        assertFalse("текстового fallback больше нет: $msg", msg.contains("текстовый ввод работает"))
    }

    @Test fun repeatedErrorStatusIsExactHonestPhrase() {
        assertEquals(
            "Распознавание речи на этом телефоне недоступно (ошибка 13). Проверьте интернет и разрешение микрофона, затем нажмите кнопку голоса ещё раз.",
            VoiceInput.repeatedErrorStatusRu(13),
        )
        assertEquals(
            "Распознавание речи на этом телефоне недоступно (ошибка 5). Проверьте интернет и разрешение микрофона, затем нажмите кнопку голоса ещё раз.",
            VoiceInput.repeatedErrorStatusRu(5),
        )
    }

    @Test fun recognitionCascadeOrderAndFlags() {
        val variants = VoiceInput.RecognitionCascade.variants
        assertEquals(3, variants.size)
        // 1: текущие параметры (офлайн по возможности), обычный recognizer.
        assertEquals(true, variants[0].preferOffline)
        assertEquals(false, variants[0].onDevice)
        // 2: без EXTRA_PREFER_OFFLINE, обычный recognizer.
        assertEquals(false, variants[1].preferOffline)
        assertEquals(false, variants[1].onDevice)
        // 3: on-device recognizer.
        assertEquals(false, variants[2].preferOffline)
        assertEquals(true, variants[2].onDevice)
        assertEquals(0, VoiceInput.RecognitionCascade.indexOf(variants[0]))
        assertEquals(2, VoiceInput.RecognitionCascade.indexOf(variants[2]))
        assertTrue(variants[0].labelRu.contains("EXTRA_PREFER_OFFLINE"))
        assertTrue(variants[2].labelRu.contains("on-device"))
    }

    @Test fun cascadeAdvancesOnError13AndNetworkCodes() {
        val second = VoiceInput.RecognitionCascade.nextAfterError(0, 13)
        assertEquals(VoiceInput.RecognitionCascade.variants[1], second)
        val third = VoiceInput.RecognitionCascade.nextAfterError(1, 13)
        assertEquals(VoiceInput.RecognitionCascade.variants[2], third)
        // Каскад исчерпан.
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(2, 13))
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(9, 13))
        // Сетевые коды 1/2/8 тоже двигают каскад: по логу 0.3.9 вариант №2
        // стабильно отдавал код 2 после onReadyForSpeech, а №3 не пробовался.
        assertEquals(
            VoiceInput.RecognitionCascade.variants[2],
            VoiceInput.RecognitionCascade.nextAfterError(1, SpeechRecognizer.ERROR_NETWORK),
        )
        assertEquals(
            VoiceInput.RecognitionCascade.variants[1],
            VoiceInput.RecognitionCascade.nextAfterError(0, SpeechRecognizer.ERROR_NETWORK_TIMEOUT),
        )
        assertEquals(
            VoiceInput.RecognitionCascade.variants[1],
            VoiceInput.RecognitionCascade.nextAfterError(0, SpeechRecognizer.ERROR_SERVER),
        )
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(2, SpeechRecognizer.ERROR_NETWORK))
        // Остальные коды каскад не двигают.
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(0, 5))
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(0, SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(0, SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertEquals(null, VoiceInput.RecognitionCascade.nextAfterError(0, 0))
    }

    // --- 0.3.13: липкий вариант после успеха, extras конца фразы ---

    @Test fun indexAfterSuccessKeepsWorkingVariant() {
        assertEquals(0, VoiceInput.RecognitionCascade.indexAfterSuccess(0))
        assertEquals(1, VoiceInput.RecognitionCascade.indexAfterSuccess(1))
        assertEquals(2, VoiceInput.RecognitionCascade.indexAfterSuccess(2))
        assertEquals(2, VoiceInput.RecognitionCascade.indexAfterSuccess(99))
        assertEquals(0, VoiceInput.RecognitionCascade.indexAfterSuccess(-5))
    }

    @Test fun silenceExtrasAreShortRussianCommandValues() {
        assertEquals(700L, VoiceInput.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(1200L, VoiceInput.COMPLETE_SILENCE_MS)
    }
}
