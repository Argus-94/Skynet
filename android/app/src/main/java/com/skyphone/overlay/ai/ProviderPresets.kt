package com.skyphone.overlay.ai

/**
 * Пресеты ИИ-провайдеров для русского форка «Skynet».
 *
 * Все пресеты, кроме локальной модели, ходят по HTTP в OpenAI-совместимый
 * chat/completions API. Anthropic и Google Gemini имеют собственные
 * нативные протоколы и обрабатываются отдельными клиентами
 * (см. AnthropicClient / GeminiClient), но здесь для них тоже указаны
 * базовый URL и модель по умолчанию — пользователь может править всё.
 */

enum class ProviderKind {
    OPENAI_COMPATIBLE,
    ANTHROPIC,
    GEMINI,
    /** Нативный Manus API v1 (пресет Cue): задачи вместо chat/completions. */
    MANUS,
    LOCAL_OFFLINE,
}

data class ProviderPreset(
    val id: String,
    val titleRu: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val defaultModel: String,
    val hintRu: String,
    /** Нужен ли API-ключ. Для Ollama на localhost ключ обычно не требуется. */
    val needsApiKey: Boolean = true,
    /** Официальная страница, где пользователь берёт API-ключ (0.3.23). */
    val apiKeyUrl: String? = null,
    /** Короткий хост для подписи ссылки «Где взять API-ключ · …». */
    val apiKeyHostRu: String? = null,
    /** Подсказка, где взять ключ / модель. */
    val helpRu: String,
)

object ProviderPresets {
    const val ID_CHATGPT_SKYDIVE = "chatgpt_skydive"
    const val ID_OPENAI = "openai"
    const val ID_ANTHROPIC = "anthropic"
    const val ID_GEMINI = "gemini"
    const val ID_DEEPSEEK = "deepseek"
    const val ID_OPENROUTER = "openrouter"
    const val ID_GROQ = "groq"
    const val ID_OLLAMA = "ollama"
    const val ID_CUSTOM = "custom"
    const val ID_CUE = "cue"
    const val ID_LOCAL = "local_mediapipe"

    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = ID_CHATGPT_SKYDIVE,
            titleRu = "ChatGPT (голосовая сессия Skydive)",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "",
            defaultModel = "",
            hintRu = "Исходный режим: вход через ChatGPT, голосовое управление по WebRTC. API-ключ не нужен.",
            needsApiKey = false,
            helpRu = "Вход выполняется на экране «Аккаунт». Работает только голосовая сессия; текстовый чат с командами в этом режиме недоступен.",
        ),
        ProviderPreset(
            id = ID_OPENAI,
            titleRu = "OpenAI",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
            hintRu = "Ключ с платформы OpenAI (sk-…).",
            apiKeyUrl = "https://platform.openai.com/api-keys",
            apiKeyHostRu = "platform.openai.com",
            helpRu = "Создайте ключ на platform.openai.com → API keys. Для управления телефоном подойдут модели с вызовом функций, например gpt-4o-mini или gpt-4o.",
        ),
        ProviderPreset(
            id = ID_ANTHROPIC,
            titleRu = "Anthropic (Claude)",
            kind = ProviderKind.ANTHROPIC,
            baseUrl = "https://api.anthropic.com/v1",
            defaultModel = "claude-sonnet-4-5",
            hintRu = "Ключ Anthropic (sk-ant-…).",
            apiKeyUrl = "https://console.anthropic.com/settings/keys",
            apiKeyHostRu = "console.anthropic.com",
            helpRu = "Создайте ключ в console.anthropic.com. Приложение само добавит заголовок x-api-key и версию API.",
        ),
        ProviderPreset(
            id = ID_GEMINI,
            titleRu = "Google Gemini",
            kind = ProviderKind.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-2.0-flash",
            hintRu = "Ключ Google AI Studio (AIza…).",
            apiKeyUrl = "https://aistudio.google.com/apikey",
            apiKeyHostRu = "aistudio.google.com",
            helpRu = "Создайте ключ в aistudio.google.com → API keys. Приложение само подставит ключ в запрос.",
        ),
        ProviderPreset(
            id = ID_DEEPSEEK,
            titleRu = "DeepSeek",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://api.deepseek.com",
            defaultModel = "deepseek-flash",
            hintRu = "Ключ DeepSeek.",
            apiKeyUrl = "https://platform.deepseek.com/api_keys",
            apiKeyHostRu = "platform.deepseek.com",
            helpRu = "Создайте ключ на platform.deepseek.com. Старые имена deepseek-chat и deepseek-reasoner выведены из работы 24 июля 2026 года; актуальны deepseek-flash и deepseek-v4-pro. DeepSeek хорошо отвечает по-русски и поддерживает JSON-режим.",
        ),
        ProviderPreset(
            id = ID_OPENROUTER,
            titleRu = "OpenRouter",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModel = "openai/gpt-4o-mini",
            hintRu = "Ключ OpenRouter (sk-or-…). Один ключ — модели разных компаний.",
            apiKeyUrl = "https://openrouter.ai/settings/keys",
            apiKeyHostRu = "openrouter.ai",
            helpRu = "Создайте ключ на openrouter.ai. В поле модели укажите полный id, например anthropic/claude-sonnet-4.5 или google/gemini-2.0-flash-001.",
        ),
        ProviderPreset(
            id = ID_GROQ,
            titleRu = "Groq",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://api.groq.com/openai/v1",
            defaultModel = "openai/gpt-oss-120b",
            hintRu = "Ключ Groq (gsk_…). Очень быстрый вывод.",
            apiKeyUrl = "https://console.groq.com/keys",
            apiKeyHostRu = "console.groq.com",
            helpRu = "Создайте ключ в console.groq.com. Актуальные имена моделей смотрите в панели Groq; llama-3.3-70b-versatile переведён в разряд enterprise и deprecated для обычных ключей.",
        ),
        ProviderPreset(
            id = ID_OLLAMA,
            titleRu = "Ollama (свой сервер)",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModel = "llama3.1",
            hintRu = "Локальный сервер Ollama на компьютере или телефоне. Ключ не нужен.",
            apiKeyUrl = "https://ollama.com/download",
            apiKeyHostRu = "ollama.com",
            needsApiKey = false,
            helpRu = "Запустите Ollama на компьютере (ollama serve), телефон и компьютер должны быть в одной сети. Если Ollama на телефоне — оставьте 127.0.0.1. Укажите имя скачанной модели, например llama3.1 или qwen2.5:7b.",
        ),
        ProviderPreset(
            id = ID_CUE,
            titleRu = "Cue (вход по API-ключу)",
            kind = ProviderKind.MANUS,
            // Внутренний адрес Manus API из сборки; в интерфейсе не показывается.
            baseUrl = com.skyphone.overlay.BuildConfig.CUE_GATEWAY_BASE_URL,
            defaultModel = "manus-1.6",
            hintRu = "Войдите по API-ключу Manus. Задача выполняется на сервере и может занять время.",
            apiKeyUrl = "https://www.manus.im/",
            apiKeyHostRu = "manus.im",
            needsApiKey = true,
            helpRu = "Войдите по API-ключу Manus: вставьте ключ со страницы разработчиков Manus и выберите профиль агента. Адрес вводить не нужно. Учтите: каждая задача выполняется на сервере Manus, может занимать время и списывает кредиты аккаунта.",
        ),
        ProviderPreset(
            id = ID_CUSTOM,
            titleRu = "Свой провайдер (OpenAI-совместимый)",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://example.com/v1",
            defaultModel = "my-model",
            hintRu = "Любой сервер с API /chat/completions: свой Cue-шлюз, корпоративный прокси, LM Studio и т.д.",
            helpRu = "Укажите базовый URL до /v1 (приложение само добавит /chat/completions), API-ключ и модель. Если у провайдера другой путь — укажите полный URL к chat/completions в поле «Базовый URL».",
        ),
        ProviderPreset(
            id = ID_LOCAL,
            titleRu = "Локальная модель (офлайн)",
            kind = ProviderKind.LOCAL_OFFLINE,
            baseUrl = "",
            defaultModel = "",
            hintRu = "Модель на устройстве через MediaPipe LLM Inference. Интернет не нужен.",
            needsApiKey = false,
            helpRu = "Скачайте .task / .bin модель (например Gemma 2 2B IT или Phi-2 в формате MediaPipe с Hugging Face) и выберите файл ниже. Файл копируется в папку приложения и не удаляется при перезапуске.",
        ),
    )

    fun byId(id: String?): ProviderPreset? = all.firstOrNull { it.id == id }

    fun isChatGptSkydive(id: String?): Boolean = id == ID_CHATGPT_SKYDIVE

    fun isLocal(id: String?): Boolean = id == ID_LOCAL

    /** Пресеты, доступные в текстовом чате управления телефоном. */
    val chatEnabled: List<ProviderPreset> = all.filter {
        it.id != ID_CHATGPT_SKYDIVE
    }
}
