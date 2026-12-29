package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Диспетчер завершения озвучки (0.3.10): TTS-движок живёт на
 * applicationContext, onDone каждого utteranceId срабатывает ровно один раз —
 * по этому onDone в фоне стартует следующее слушание. Живой TTS на устройстве
 * здесь не проверяется — только чистая логика диспетчера.
 */
class TtsSpeakerTest {

    @Test fun fireCallsCallbackExactlyOnce() {
        val callbacks = TtsSpeaker.UtteranceCallbacks()
        var calls = 0
        callbacks.register("u1") { calls++ }
        assertEquals(1, callbacks.pendingCount())
        assertTrue(callbacks.fire("u1"))
        assertEquals(1, calls)
        // Повторный onDone того же utteranceId — игнор, не дубль слушания.
        assertFalse(callbacks.fire("u1"))
        assertEquals(1, calls)
        assertEquals(0, callbacks.pendingCount())
    }

    @Test fun unknownUtteranceIsIgnored() {
        val callbacks = TtsSpeaker.UtteranceCallbacks()
        var calls = 0
        callbacks.register("u1") { calls++ }
        assertFalse(callbacks.fire("чужой-id"))
        assertFalse(callbacks.fire(null))
        assertEquals(0, calls)
        assertEquals(1, callbacks.pendingCount())
    }

    @Test fun eachUtteranceHasOwnCallback() {
        val callbacks = TtsSpeaker.UtteranceCallbacks()
        val done = mutableListOf<String>()
        callbacks.register("u1") { done.add("u1") }
        callbacks.register("u2") { done.add("u2") }
        // Завершение второго не трогает первое (очередь TTS идёт по порядку).
        assertTrue(callbacks.fire("u2"))
        assertEquals(listOf("u2"), done)
        assertTrue(callbacks.fire("u1"))
        assertEquals(listOf("u2", "u1"), done)
    }

    @Test fun clearDropsPendingCallbacks() {
        val callbacks = TtsSpeaker.UtteranceCallbacks()
        var calls = 0
        callbacks.register("u1") { calls++ }
        callbacks.clear()
        assertFalse(callbacks.fire("u1"))
        assertEquals(0, calls)
    }

    // --- 0.3.13: режим голоса, дефолт «Женский», pitch, выбор голоса ---

    @Test fun defaultModeWithoutSavedSettingIsFemale() {
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.DEFAULT_MODE)
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref(null))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref("  "))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref("мусор"))
    }

    @Test fun explicitSavedModesArePreserved() {
        assertEquals(TtsSpeaker.VoiceGenderMode.AUTO, TtsSpeaker.VoiceGenderMode.fromPref("auto"))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.fromPref("female"))
        assertEquals(TtsSpeaker.VoiceGenderMode.MALE, TtsSpeaker.VoiceGenderMode.fromPref("MALE"))
        assertEquals("Женский", TtsSpeaker.VoiceGenderMode.FEMALE.labelRu)
        assertEquals("Мужской", TtsSpeaker.VoiceGenderMode.MALE.labelRu)
        assertEquals("Авто", TtsSpeaker.VoiceGenderMode.AUTO.labelRu)
    }

    @Test fun classifyGenderFemaleMarkersWinOverMale() {
        // "woman" содержит "man" — женский маркер обязан проверяться первым.
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.classifyGender("en-US-language-female"))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.classifyGender("ru-RU-woman-voice"))
        assertEquals(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.classifyGender("Голос женский"))
        assertEquals(TtsSpeaker.VoiceGenderMode.MALE, TtsSpeaker.classifyGender("en-GB-language-male"))
        assertEquals(TtsSpeaker.VoiceGenderMode.MALE, TtsSpeaker.classifyGender("мужской голос"))
        assertEquals(TtsSpeaker.VoiceGenderMode.AUTO, TtsSpeaker.classifyGender("ru-RU-default"))
        assertEquals(TtsSpeaker.VoiceGenderMode.AUTO, TtsSpeaker.classifyGender(null))
        assertEquals(TtsSpeaker.VoiceGenderMode.AUTO, TtsSpeaker.classifyGender(""))
    }

    @Test fun pitchAndRateMapping() {
        assertEquals(1.0f, TtsSpeaker.pitchFor(TtsSpeaker.VoiceGenderMode.AUTO, TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(1.0f, TtsSpeaker.pitchFor(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(1.2f, TtsSpeaker.pitchFor(TtsSpeaker.VoiceGenderMode.FEMALE, TtsSpeaker.VoiceGenderMode.MALE))
        assertEquals(0.85f, TtsSpeaker.pitchFor(TtsSpeaker.VoiceGenderMode.MALE, TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(1.0f, TtsSpeaker.speechRateFor(TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(0.98f, TtsSpeaker.speechRateFor(TtsSpeaker.VoiceGenderMode.MALE))
        assertEquals(1.0f, TtsSpeaker.speechRateFor(TtsSpeaker.VoiceGenderMode.AUTO))
    }

    @Test fun selectBestVoicePrefersRuAndGenderAndOffline() {
        val cands = listOf(
            TtsSpeaker.VoiceCandidate("en-US-female", "en-US", 5, 1, false),
            TtsSpeaker.VoiceCandidate("ru-RU-male-net", "ru-RU", 5, 1, true),
            TtsSpeaker.VoiceCandidate("ru-RU-female-off", "ru-RU", 3, 2, false),
        )
        assertEquals("ru-RU-female-off", TtsSpeaker.selectBestVoice(cands, TtsSpeaker.VoiceGenderMode.FEMALE)?.name)
        assertEquals("ru-RU-male-net", TtsSpeaker.selectBestVoice(cands, TtsSpeaker.VoiceGenderMode.MALE)?.name)
        assertEquals(null, TtsSpeaker.selectBestVoice(listOf(cands[0]), TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(null, TtsSpeaker.selectBestVoice(emptyList(), TtsSpeaker.VoiceGenderMode.AUTO))
    }

    @Test fun bundledVoiceMappingAndChunks() {
        assertEquals(BundledTts.BundledVoice.FEMALE_IRINA, BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.FEMALE))
        assertEquals(BundledTts.BundledVoice.MALE_DMITRI, BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.MALE))
        assertEquals(null, BundledTts.BundledVoice.forMode(TtsSpeaker.VoiceGenderMode.AUTO))
        assertEquals(emptyList<String>(), BundledTts.chunkText("   "))
        val chunks = BundledTts.chunkText("Первое предложение. " + "Второе предложение длиннее первого. ".repeat(30))
        assertTrue(chunks.all { it.length <= BundledTts.MAX_CHUNK_CHARS })
        assertTrue(chunks.joinToString(" ").contains("Первое предложение"))
        val pcm = BundledTts.floatsToPcm16(floatArrayOf(-2f, -1f, 0f, 0.5f, 2f))
        assertEquals(5, pcm.size)
        // -2 clamp-ится к -1f, затем -1 * 32767 = -32767 (не Short.MIN_VALUE).
        assertEquals(-32767, pcm[0].toInt())
        assertEquals(-32767, pcm[1].toInt())
        assertEquals(0, pcm[2].toInt())
        assertEquals(32767, pcm[4].toInt())
    }
}
