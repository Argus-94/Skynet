package com.skyphone.overlay.ai

import com.skyphone.overlay.net.TokenCipher
import com.skyphone.overlay.net.TokenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Регрессии хранилища ключей без устройства: round-trip каждого пресета,
 * миграция ключа, который в старой сборке лежал только внутри конфига,
 * и миграция со старого имени Cue. Шифр — локальный AES-GCM, хранилище — память.
 * В проде vault получает KeyStoreTokenCipher, в тестах — локальный TokenCipher.
 */
class ApiKeyVaultTest {

    private class MemoryStorage : TokenStore.Storage {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?): Boolean {
            if (value == null) map.remove(key) else map[key] = value
            return true
        }
    }

    private class LocalAesCipher : TokenCipher {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
            init(256, SecureRandom())
        }.generateKey()
        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            return cipher.iv + cipher.doFinal(plaintext)
        }
        override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext, 0, 12))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
        }
        override fun clear() {}
    }

    private fun vaultWithLocalCipher(storage: MemoryStorage = MemoryStorage()): ApiKeyVault {
        return ApiKeyVault(storage, LocalAesCipher())
    }

    @Test
    fun `saved key hint masks tail and never shows full key`() {
        assertEquals("Вставьте ключ провайдера", ApiKeyVault.savedKeyHintRu(null))
        assertEquals("Вставьте ключ провайдера", ApiKeyVault.savedKeyHintRu("  "))
        val hint = ApiKeyVault.savedKeyHintRu("sk-test-1234")
        assertEquals("Ключ сохранён ••••1234 — введите новый, чтобы заменить", hint)
        assertTrue(!hint.contains("sk-test"))
    }

    @Test
    fun `legacy cue ids include manus alias`() {
        val v = vaultWithLocalCipher()
        assertEquals(listOf("cue", "manus"), v.legacyPresetIds(ProviderPresets.ID_CUE))
        assertEquals(listOf("openai"), v.legacyPresetIds(ProviderPresets.ID_OPENAI))
    }

    @Test
    fun `round trip saveApiKey loadApiKey for every preset`() {
        val v = vaultWithLocalCipher()
        for (preset in ProviderPresets.all) {
            val key = "key-for-${preset.id}-9999"
            assertTrue(v.saveApiKey(preset.id, key))
            assertEquals(key, v.loadApiKey(preset.id))
            assertTrue(v.hasApiKey(preset.id))
        }
    }

    @Test
    fun `saveConfig also writes separate key storage`() {
        val v = vaultWithLocalCipher()
        val cfg = ProviderConfig.defaultsFor(ProviderPresets.ID_CUE, apiKey = "manus-key-7777")
        assertTrue(v.saveConfig(cfg))
        assertEquals("manus-key-7777", v.loadApiKey(ProviderPresets.ID_CUE))
        assertEquals("manus-key-7777", v.loadConfig()?.apiKey)
    }

    @Test
    fun `migration from config-only old format restores key`() {
        val storage = MemoryStorage()
        val v = vaultWithLocalCipher(storage)
        val cfg = ProviderConfig.defaultsFor(ProviderPresets.ID_CUE, apiKey = "old-cue-key-4321")
        assertTrue(v.saveConfig(cfg))
        storage.put(ApiKeyVault.apiKeyKey(ProviderPresets.ID_CUE), null)
        assertEquals("old-cue-key-4321", v.loadApiKey(ProviderPresets.ID_CUE))
        assertEquals("old-cue-key-4321", v.loadApiKey(ProviderPresets.ID_CUE))
    }

    @Test
    fun `migration from legacy manus name to cue`() {
        val v = vaultWithLocalCipher()
        assertTrue(v.saveApiKey("manus", "legacy-manus-5555"))
        assertEquals("legacy-manus-5555", v.loadApiKey(ProviderPresets.ID_CUE))
    }

    @Test
    fun `clearApiKey removes key everywhere`() {
        val v = vaultWithLocalCipher()
        val cfg = ProviderConfig.defaultsFor(ProviderPresets.ID_CUE, apiKey = "to-delete-1111")
        assertTrue(v.saveConfig(cfg))
        assertTrue(v.clearApiKey(ProviderPresets.ID_CUE))
        assertNull(v.loadApiKey(ProviderPresets.ID_CUE))
        assertNull(v.loadConfig()?.apiKey)
    }

    @Test
    fun `preset ids are stable and unique`() {
        val ids = ProviderPresets.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("cue", ProviderPresets.ID_CUE)
        assertTrue(ids.contains("cue"))
        assertTrue(ids.contains("local_mediapipe"))
    }

    @Test
    fun `legacy OpenAI Cue config migrates to native Manus keeping key`() {
        // Самая первая выданная сборка Cue: OpenAI-совместимый формат,
        // baseUrl https://api.manus.im/v1, модель «cue», ключ внутри конфига.
        // Обновление поверх: loadConfig обязан нормализовать адрес и профиль,
        // ключ — остаться доступным актуальному пресету.
        val storage = MemoryStorage()
        val v = vaultWithLocalCipher(storage)
        val legacy = ProviderConfig(
            presetId = ProviderPresets.ID_CUE,
            baseUrl = "https://api.manus.im/v1",
            model = "cue",
            apiKey = "test-key",
        )
        assertTrue(v.saveConfig(legacy))
        storage.put(ApiKeyVault.apiKeyKey(ProviderPresets.ID_CUE), null)
        val loaded = v.loadConfig()
        assertEquals(ProviderPresets.ID_CUE, loaded?.presetId)
        assertEquals("https://api.manus.ai", loaded?.baseUrl)
        assertEquals("manus-1.6", loaded?.model)
        assertEquals("test-key", loaded?.apiKey)
        assertEquals("test-key", v.loadApiKey(ProviderPresets.ID_CUE))
        assertTrue(ApiKeyVault.savedKeyHintRu(loaded?.apiKey).contains("Ключ сохранён"))
        // Клиент с мигрированным конфигом обязан ходить на нативный v2-адрес,
        // а не на старый api.manus.im/v1/chat/completions.
        val client = ManusClient(loaded!!)
        assertTrue(client.createTaskUrl().startsWith("https://api.manus.ai/v2/task.create"))
        assertTrue(!client.createTaskUrl().contains("api.manus.im"))
        assertEquals("manus-1.6", client.createTaskBody("x").optString("agent_profile"))
    }
}
