package com.skyphone.overlay.ai

import android.content.Context
import android.content.SharedPreferences
import com.skyphone.overlay.net.KeyStoreTokenCipher
import com.skyphone.overlay.net.TokenStore
import com.skyphone.overlay.net.TokenCipher
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Защищённое хранилище API-ключей и настроек провайдера.
 *
 * Ключи никогда не попадают в обычные SharedPreferences в открытом виде:
 * они шифруются AES-GCM ключом из Android KeyStore (тот же механизм,
 * что и у TokenStore для ChatGPT-сессии), а в prefs лежит только base64
 * от шифротекста. Отдельный алиас ключа KeyStore — чтобы очистка
 * ChatGPT-токенов (TokenStore.clear удаляет свой алиас) не трогала ключи.
 */
class ApiKeyVault(
    private val storage: TokenStore.Storage,
    private val cipher: TokenCipher,
) {
    private fun aad(key: String) = "skyphone.ai.vault:$key".toByteArray(StandardCharsets.UTF_8)

    private fun putEncrypted(key: String, plaintext: String): Boolean {
        val encrypted = cipher.encrypt(plaintext.toByteArray(StandardCharsets.UTF_8), aad(key))
        return storage.put(key, Base64.getEncoder().encodeToString(encrypted))
    }

    private fun getDecrypted(key: String): String? {
        val raw = storage.get(key) ?: return null
        return runCatching {
            val bytes = Base64.getDecoder().decode(raw)
            String(cipher.decrypt(bytes, aad(key)), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    /** Сохранить API-ключ для пресета. Пустой ключ = удалить. */
    fun saveApiKey(presetId: String, apiKey: String): Boolean {
        val key = apiKeyKey(presetId)
        val trimmed = apiKey.trim()
        return if (trimmed.isEmpty()) storage.put(key, null)
        else putEncrypted(key, trimmed)
    }

    /**
     * Исторические имена пресетов, под которыми ключ мог быть сохранён в
     * ранее выданных сборках. Нужны для миграции без повторного ввода:
     * Cue начинался как OpenAI-совместимый шлюз (preset id мог быть "cue",
     * модель "cue"), затем стал нативным Manus-пресетом с тем же id "cue";
     * на всякий случай поддерживаем и "manus" как старое имя.
     */
    fun legacyPresetIds(presetId: String): List<String> = when (presetId) {
        ProviderPresets.ID_CUE -> listOf(ProviderPresets.ID_CUE, "manus")
        "manus" -> listOf(ProviderPresets.ID_CUE, "manus")
        else -> listOf(presetId)
    }

    fun loadApiKey(presetId: String): String? {
        // 1) Актуальное отдельное хранилище (и исторические имена Cue).
        for (id in legacyPresetIds(presetId)) {
            getDecrypted(apiKeyKey(id))?.takeIf { it.isNotBlank() }?.let { found ->
                // Миграция: переносим найденный ключ под актуальное имя.
                if (id != presetId) saveApiKey(presetId, found)
                return found
            }
        }
        // 2) Миграция из старого формата: ключ лежал только внутри зашифрованного
        // конфига (saveConfig до фикса), а отдельное хранилище было пустым.
        // Именно это терялось после обновления: поле читало loadApiKey(),
        // который смотрел только в отдельное хранилище.
        val configKey = runCatching {
            val raw = getDecrypted(CONFIG_KEY) ?: return null
            val json = JSONObject(raw)
            val storedPreset = json.optString("preset")
            val wanted = legacyPresetIds(presetId)
            if (storedPreset in wanted) {
                json.optString("api_key").takeIf { it.isNotBlank() }
            } else null
        }.getOrNull()
        if (!configKey.isNullOrBlank()) {
            saveApiKey(presetId, configKey)
            return configKey
        }
        return null
    }

    fun hasApiKey(presetId: String): Boolean = loadApiKey(presetId) != null

    fun clearApiKey(presetId: String): Boolean {
        var ok = true
        for (id in legacyPresetIds(presetId)) {
            ok = storage.put(apiKeyKey(id), null) && ok
        }
        // Если активный конфиг — этот пресет, ключ внутри конфига тоже чистим,
        // иначе loadApiKey() мигрирует его обратно.
        val raw = getDecrypted(CONFIG_KEY)
        if (raw != null) {
            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (json != null && json.optString("preset") in legacyPresetIds(presetId)) {
                json.remove("api_key")
                ok = putEncrypted(CONFIG_KEY, json.toString()) && ok
            }
        }
        return ok
    }

    /**
     * Сохранить полные настройки провайдера одним зашифрованным JSON:
     * {preset, baseUrl, model, apiKey, systemPrompt, temperature, maxSteps}.
     * Ключ дополнительно пишется в отдельное хранилище по presetId — единый
     * источник для loadApiKey()/hasApiKey() (поле ключа, проверка подключения,
     * стартовая маршрутизация). Раньше здесь была только запись в конфиг, а
     * поле читало отдельное хранилище — ключ визуально «пропадал» после
     * обновления/перезапуска экрана.
     */
    fun saveConfig(config: ProviderConfig): Boolean {
        val json = JSONObject()
            .put("preset", config.presetId)
            .put("base_url", config.baseUrl)
            .put("model", config.model)
            .put("system_prompt", config.systemPrompt)
            .put("temperature", config.temperature.toDouble())
            .put("max_steps", config.maxSteps)
        config.apiKey?.takeIf { it.isNotBlank() }?.let { json.put("api_key", it) }
        val configOk = putEncrypted(CONFIG_KEY, json.toString())
        val keyOk = config.apiKey?.takeIf { it.isNotBlank() }?.let { saveApiKey(config.presetId, it) } ?: true
        return configOk && keyOk
    }

    fun loadConfig(): ProviderConfig? {
        val raw = getDecrypted(CONFIG_KEY) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val rawPresetId = json.optString("preset").ifBlank { ProviderPresets.ID_OPENAI }
        // Нормализация id ДО пресета/base/model: старое имя "manus" обязано
        // сразу давать актуальный пресет Cue, иначе baseUrl/model пусты.
        val presetId = if (rawPresetId == "manus") ProviderPresets.ID_CUE else rawPresetId
        val preset = ProviderPresets.byId(presetId)
        // Миграция старой конфигурации Cue (обновление поверх старой сборки):
        // ранние сборки были OpenAI-совместимыми (baseUrl https://api.manus.im/v1,
        // модель «cue»). Актуальный нативный Manus-пресет обязан ходить на
        // https://api.manus.ai с agentProfile manus-1.6, если пользователь сам
        // профиль не менял. Старый адрес/модель в нативный запрос не попадают.
        val isCue = presetId == ProviderPresets.ID_CUE || presetId == "manus"
        val savedBase = json.optString("base_url")
        val savedModel = json.optString("model")
        val normalizedBase = if (isCue) {
            val legacy = savedBase.contains("api.manus.im") ||
                (savedBase.trimEnd('/').endsWith("/v1") && savedBase.contains("manus"))
            if (legacy || savedBase.isBlank()) preset?.baseUrl.orEmpty() else savedBase
        } else savedBase.ifBlank { preset?.baseUrl.orEmpty() }
        val normalizedModel = if (isCue) {
            if (savedModel.isBlank() || savedModel == "cue") preset?.defaultModel.orEmpty() else savedModel
        } else savedModel.ifBlank { preset?.defaultModel.orEmpty() }
        val normalizedPresetId = presetId
        return ProviderConfig(
            presetId = normalizedPresetId,
            baseUrl = normalizedBase,
            model = normalizedModel,
            apiKey = json.optString("api_key").ifBlank { null }
                ?: loadApiKey(normalizedPresetId),
            systemPrompt = json.optString("system_prompt", ProviderConfig.DEFAULT_SYSTEM_PROMPT_RU),
            temperature = json.optDouble("temperature", 0.2).toFloat().coerceIn(0f, 2f),
            maxSteps = json.optInt("max_steps", 8).coerceIn(1, 30),
        )
    }

    /** Активный конфиг с фолбэками на дефолты пресета, если ничего не сохранено. */
    fun activeConfig(): ProviderConfig = loadConfig() ?: ProviderConfig(
        presetId = ProviderPresets.ID_OPENAI,
        baseUrl = ProviderPresets.byId(ProviderPresets.ID_OPENAI)!!.baseUrl,
        model = ProviderPresets.byId(ProviderPresets.ID_OPENAI)!!.defaultModel,
        apiKey = loadApiKey(ProviderPresets.ID_OPENAI),
    )

    fun clearAll(): Boolean {
        var ok = storage.put(CONFIG_KEY, null)
        for (preset in ProviderPresets.all) {
            // F1 аудита F: чистим и исторические имена (legacyPresetIds):
            // для Cue это api_key:cue И api_key:manus. Раньше clearAll не
            // трогал api_key:manus, и loadApiKey("cue") после полной очистки
            // «воскрешал» старый ключ (clearApiKey при этом оба чистил верно).
            for (id in legacyPresetIds(preset.id)) {
                ok = storage.put(apiKeyKey(id), null) && ok
            }
        }
        // Явно на всякий случай (если пресет Cue когда-то уберут из списка).
        ok = storage.put(apiKeyKey("manus"), null) && ok
        return ok
    }

    companion object {
        const val PREFS_NAME = "skyphone.ai.vault"
        const val KEY_ALIAS = "skyphone.ai.apikeys"
        private const val CONFIG_KEY = "provider_config"

        fun apiKeyKey(presetId: String) = "api_key:$presetId"

        /**
         * Маска сохранённого ключа для поля ввода: «Ключ сохранён ••••1234»
         * (последние 4 символа). Сам ключ в UI не показываем и не печатаем.
         * Пустой/короткий ключ — просто «Ключ сохранён».
         */
        /**
         * Признак «ключ сохранён» для UI (0.3.23): чистое определение по
         * фактическому сохранённому значению. Пусто/пробелы = не введён.
         * Сам ключ наружу не отдаётся — только булево состояние.
         */
        fun hasSavedKey(savedKey: String?): Boolean = !savedKey.isNullOrBlank()

        fun savedKeyHintRu(key: String?): String {
            val trimmed = key?.trim().orEmpty()
            if (trimmed.isEmpty()) return "Вставьте ключ провайдера"
            val tail = if (trimmed.length >= 4) trimmed.takeLast(4) else ""
            return if (tail.isNotEmpty()) "Ключ сохранён ••••$tail — введите новый, чтобы заменить"
            else "Ключ сохранён — введите новый, чтобы заменить"
        }

        fun create(context: Context): ApiKeyVault = ApiKeyVault(
            storage = TokenStore.SharedPrefsStorage(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ),
            cipher = KeyStoreTokenCipher(alias = KEY_ALIAS),
        )

        /** prefs без шифрования — только для служебных флагов (не для ключей). */
        fun plainPrefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}

data class ProviderConfig(
    val presetId: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String? = null,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT_RU,
    val temperature: Float = 0.2f,
    val maxSteps: Int = 8,
) {
    val preset: ProviderPreset? get() = ProviderPresets.byId(presetId)
    val kind: ProviderKind get() = preset?.kind ?: ProviderKind.OPENAI_COMPATIBLE
    val isLocal: Boolean get() = kind == ProviderKind.LOCAL_OFFLINE
    val isChatGptSkydive: Boolean get() = ProviderPresets.isChatGptSkydive(presetId)

    /** Готовый URL chat/completions для OpenAI-совместимых провайдеров. */
    fun chatCompletionsUrl(): String {
        val raw = baseUrl.trim().trimEnd('/')
        return when {
            raw.isEmpty() -> ""
            raw.endsWith("/chat/completions") -> raw
            raw.endsWith("/v1") -> "$raw/chat/completions"
            else -> "$raw/chat/completions"
        }
    }

    /** Валидация перед сетевым вызовом. Возвращает русское сообщение об ошибке или null. */
    fun validationError(): String? = when {
        isLocal -> null
        isChatGptSkydive -> null
        kind == ProviderKind.MANUS && apiKey.isNullOrBlank() -> "Не указан API-ключ Manus. Вставьте ключ в поле «API-ключ»."
        kind == ProviderKind.MANUS -> null
        baseUrl.isBlank() -> "Не указан базовый URL провайдера"
        !baseUrl.startsWith("https://") && !baseUrl.startsWith("http://") ->
            "Базовый URL должен начинаться с http:// или https://"
        model.isBlank() -> "Не указана модель"
        kind != ProviderKind.ANTHROPIC && preset?.needsApiKey == true && apiKey.isNullOrBlank() ->
            "Не указан API-ключ. Вставьте ключ или выберите пресет без ключа (Ollama)."
        kind == ProviderKind.ANTHROPIC && apiKey.isNullOrBlank() ->
            "Не указан API-ключ Anthropic"
        kind == ProviderKind.GEMINI && apiKey.isNullOrBlank() ->
            "Не указан API-ключ Google AI Studio"
        else -> null
    }

    /** Копия без ключа — безопасно для логов и UI-превью. */
    fun redacted(): ProviderConfig = copy(apiKey = if (apiKey.isNullOrBlank()) null else "•••")

    companion object {
        const val DEFAULT_SYSTEM_PROMPT_RU =
            "Ты — помощник управления телефоном в приложении «Skynet». Отвечай только JSON-объектом вида " +
                "{\"say\":\"короткий текст пользователю по-русски\",\"commands\":[{\"type\":\"computer.click\",\"x\":0.5,\"y\":0.5}]}. " +
                "Координаты — доли экрана от 0 до 1 (x слева направо, y сверху вниз). " +
                "Доступные команды: computer.click (x,y), computer.long_press (x,y), computer.scroll (x1,y1,x2,y2), " +
                "computer.text (text), computer.tap_text (text — нажать элемент с таким текстом), " +
                "computer.launch_app (name — название приложения), computer.back, computer.home, computer.stop (завершить). " +
                "Не выдумывай координаты вслепую: опирайся на снимок экрана и список элементов. " +
                "За один шаг давай не больше 3 команд. Если задача выполнена — верни пустой список commands и объясни в say."

        fun defaultsFor(presetId: String, apiKey: String? = null): ProviderConfig {
            val preset = ProviderPresets.byId(presetId) ?: ProviderPresets.byId(ProviderPresets.ID_OPENAI)!!
            return ProviderConfig(
                presetId = preset.id,
                baseUrl = preset.baseUrl,
                model = preset.defaultModel,
                apiKey = apiKey,
            )
        }
    }
}
