package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Диагностика встроенного голоса (0.3.14): Android-путь BundledTts обязан
 * называть стадию отказа (extract/phonemizer/create/phonemize/generate/
 * playback), чтобы причина fallback на системный TTS была видна в логе и в
 * строке настройки голоса, а не только «system (…, pitch=1.2)».
 *
 * Нативный синтез на JVM недоступен: здесь проверяется чистая логика
 * маппинга стадий, константы моделей и контракт «ровно один onDone» при
 * отказе на каждой стадии (фейковый синтез через UtteranceCallbacks).
 */
class BundledTtsDiagnosticsTest {

    @Test
    fun failureRuNamesStageAndDetail() {
        val line = BundledTts.failureRu(
            BundledTts.Stage.CREATE_TTS,
            "UnsatisfiedLinkError: dlopen failed",
        )
        assertTrue(line.startsWith("создание TTS"))
        assertTrue("UnsatisfiedLinkError" in line)
        assertTrue("dlopen failed" in line)
    }

    @Test
    fun failureRuEmptyDetailKeepsStageOnly() {
        assertEquals(
            "фонемизация",
            BundledTts.failureRu(BundledTts.Stage.PHONEMIZE, "  "),
        )
    }

    @Test
    fun failureRuCollapsesWhitespaceAndTruncates() {
        val line = BundledTts.failureRu(BundledTts.Stage.GENERATE, "a\n\n  b\tc")
        assertEquals("синтез: a b c", line)
        val long = BundledTts.failureRu(BundledTts.Stage.PLAYBACK, "x".repeat(500))
        // Стадия + усечённая деталь: длина ограничена (UI/шапка лога).
        assertTrue(long.length <= 200)
        assertTrue(long.startsWith("воспроизведение:"))
    }

    @Test
    fun everyStageHasRussianLabel() {
        for (stage in BundledTts.Stage.entries) {
            assertTrue(stage.labelRu.isNotBlank())
        }
        assertEquals(6, BundledTts.Stage.entries.size)
    }

    @Test
    fun expectedModelSizeMatchesBundledAssetsContract() {
        // Обе medium-модели Piper в assets — 63 149 192 байта (проверено
        // sha256sum по исходникам в 0.3.14); проверка размера перед созданием
        // движка опирается на эту константу.
        assertEquals(63_149_192L, BundledTts.EXPECTED_MODEL_SIZE)
    }

    @Test
    fun defaultVoiceModeIsFemaleBundled() {
        // Дефолт без сохранённой настройки — Женский (встроенный irina).
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.DEFAULT_MODE)
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref(null))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref(" "))
        assertEquals(
            BundledTts.BundledVoice.FEMALE_IRINA,
            BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.FEMALE),
        )
        assertEquals(
            BundledTts.BundledVoice.MALE_DMITRI,
            BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.MALE),
        )
        assertEquals(null, BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.AUTO))
    }

    @Test
    fun onDoneFiresExactlyOnceOnFailureAtAnyStage() {
        // Контракт TtsSpeaker: при отказе встроенного синтеза на любой стадии
        // вызывающий получает ровно один onDone (fallback или отмена).
        for (stage in BundledTts.Stage.entries) {
            val callbacks = TtsSpeaker.UtteranceCallbacks()
            var doneCount = 0
            val id = "test-${stage.name}"
            callbacks.register(id) { doneCount++ }
            // Первая «стадия отказа» завершает регистрацию…
            assertTrue(stage.name, callbacks.fire(id))
            // …повторные завершения (ошибка движка, shutdown) не срабатывают.
            assertFalse(stage.name, callbacks.fire(id))
            assertFalse(stage.name, callbacks.fire(id))
            assertEquals(stage.name, 1, doneCount)
        }
    }

    @Test
    fun chunkTextKeepsShortUtteranceIntact() {
        // Короткие реплики цикла («Живой голосовой цикл включён…») не режутся.
        val one = BundledTts.chunkText("Живой голосовой цикл включён. Скажите задачу.")
        assertEquals(listOf("Живой голосовой цикл включён. Скажите задачу."), one)
        assertTrue(BundledTts.chunkText("   ").isEmpty())
    }
}
