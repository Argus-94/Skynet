package com.skyphone.overlay.ai

/**
 * Режим главного экрана по выбранному провайдеру и решение для кнопки
 * «Голосовое управление телефоном» (одно нажатие = сразу слушание).
 *
 * Главный экран показывает только относящееся к выбранному режиму:
 * внешний провайдер/локальная модель — голосовое управление телефоном;
 * ChatGPT — голосовая Skydive-сессия и её переключатель скорости;
 * ничего не настроено — выбор модели. Никаких мёртвых GPT-контролов
 * рядом с внешним провайдером.
 */
enum class HomeMode {
    /** Выбран внешний провайдер по API-ключу или локальная модель. */
    EXTERNAL,

    /** Выбран ChatGPT/Skydive или выполнен вход через ChatGPT. */
    CHATGPT,

    /** Ничего не настроено: нужен выбор модели. */
    NONE,
}

/** Настроен ли внешний провайдер (ключ у пресета) или локальная модель. */
fun externalConfigured(
    presetId: String?,
    hasUsableApiKey: Boolean,
    hasLocalModel: Boolean,
): Boolean = when (presetId) {
    ProviderPresets.ID_LOCAL -> hasLocalModel
    ProviderPresets.ID_CHATGPT_SKYDIVE, null, "" -> false
    else -> hasUsableApiKey
}

/**
 * Режим главного экрана. Выбранный внешний провайдер важнее выполненного
 * входа ChatGPT: если выбран Cue/Manus или другой внешний провайдер,
 * GPT-контролы не показываются.
 */
fun homeMode(
    presetId: String?,
    hasUsableApiKey: Boolean,
    hasLocalModel: Boolean,
    chatGptAccountReady: Boolean,
): HomeMode = when {
    externalConfigured(presetId, hasUsableApiKey, hasLocalModel) -> HomeMode.EXTERNAL
    presetId == ProviderPresets.ID_CHATGPT_SKYDIVE || chatGptAccountReady -> HomeMode.CHATGPT
    else -> HomeMode.NONE
}

/** Что видно на главном экране в каждом режиме. */
data class HomeVisibility(
    /** Кнопка голосовой сессии ChatGPT и её пояснение. */
    val showGptControls: Boolean,
    /** Переключатель «Обычный/Быстрый» — скорость Skydive-сессии GPT. */
    val showSpeedToggle: Boolean,
    /** Кнопка «Голосовое управление телефоном» — единственный путь управления телефоном. */
    val showExternalControls: Boolean,
    /** Подсказка «выберите модель» при пустой настройке. */
    val showWizardPrompt: Boolean,
)

fun homeVisibility(mode: HomeMode): HomeVisibility = when (mode) {
    HomeMode.EXTERNAL -> HomeVisibility(
        showGptControls = false,
        showSpeedToggle = false,
        showExternalControls = true,
        showWizardPrompt = false,
    )
    HomeMode.CHATGPT -> HomeVisibility(
        showGptControls = true,
        showSpeedToggle = true,
        showExternalControls = false,
        showWizardPrompt = false,
    )
    HomeMode.NONE -> HomeVisibility(
        showGptControls = false,
        showSpeedToggle = false,
        showExternalControls = false,
        showWizardPrompt = true,
    )
}

/**
 * Что видно на экране «Настройки» в каждом режиме провайдера.
 *
 * Единый источник истины вместе с [homeVisibility]: GPT-пункты настроек
 * показываются только в режиме CHATGPT. При выбранном внешнем провайдере
 * (Cue/Manus, OpenAI, Anthropic, Gemini, DeepSeek, OpenRouter, Groq,
 * Ollama, Свой провайдер) или локальной офлайн-модели строки «Аккаунт»,
 * «Совместимость с медиа», «Область общего доступа» и «Озвучивание ответов»
 * отсутствуют: они работают только внутри Skydive-сессии ChatGPT.
 * При ненастроенном провайдере (NONE) GPT-аккаунт не навязывается.
 */
data class SettingsVisibility(
    /** Строка «Аккаунт» со статусом входа ChatGPT. */
    val showAccountRow: Boolean,
    /** «Совместимость с медиа» (VoiceAudio.MEDIA_COEXIST) — только Skydive. */
    val showMediaCoexist: Boolean,
    /** «Область общего доступа» (single_app) — только Skydive-захват экрана. */
    val showSharingScope: Boolean,
    /** «Озвучивание ответов» (ReplyReader) — только финальные субтитры Skydive. */
    val showReadout: Boolean,
)

fun settingsVisibility(mode: HomeMode): SettingsVisibility = when (mode) {
    HomeMode.CHATGPT -> SettingsVisibility(
        showAccountRow = true,
        showMediaCoexist = true,
        showSharingScope = true,
        showReadout = true,
    )
    HomeMode.EXTERNAL, HomeMode.NONE -> SettingsVisibility(
        showAccountRow = false,
        showMediaCoexist = false,
        showSharingScope = false,
        showReadout = false,
    )
}

/**
 * Видимость строки «Аккаунт» по выбранному провайдеру (чистая функция для
 * тестов): видна только при выбранном ChatGPT/Skydive.
 */
fun shouldShowAccountRow(presetId: String?): Boolean =
    ProviderPresets.isChatGptSkydive(presetId)

/**
 * Куда ведёт кнопка/жест «назад» (чистая функция, покрыта тестами).
 *
 * Приоритет — предыдущая страница из стека навигации: с логов, открытых со
 * страницы управления телефоном, возврат ведёт туда, а из Диагностики — в
 * Диагностику. HOME (сворачивание) и GUIDE (завершение знакомства) стеком
 * не обрабатываются. Если стека нет — прежние правила экранов.
 * Возврат на ту же страницу запрещён: если previous == current, берётся
 * правило по умолчанию.
 */
fun backTargetFor(
    current: String,
    previous: String?,
    accountFromHome: Boolean,
    onboarded: Boolean,
): String? {
    if (current == "HOME" || current == "GUIDE") return null
    if (!previous.isNullOrBlank() && previous != current) return previous
    return when (current) {
        "SETTINGS" -> "HOME"
        "ACCOUNT" -> if (accountFromHome) "HOME" else "SETTINGS"
        "AI", "LOG" -> "SETTINGS"
        "ONBOARD" -> if (onboarded) "SETTINGS" else "HOME"
        else -> "SETTINGS"
    }
}

/** Действие кнопки голоса с главного экрана в одно нажатие. */
enum class VoiceStartAction {
    /** Сразу начать слушание живого цикла (разрешение и служба уже есть). */
    START_LOOP,

    /** Цикл уже включён: это нажатие его останавливает. */
    STOP_LOOP,

    /** Нет разрешения микрофона: запросить прямо сейчас, без настроек. */
    REQUEST_MIC,

    /** Микрофон запрещён навсегда: вторичная кнопка в настройки приложения. */
    OPEN_APP_SETTINGS,

    /** На устройстве нет распознавания речи: честное сообщение. */
    RECOGNITION_UNAVAILABLE,

    /** Провайдер не настроен: единственный переход — в мастер выбора модели. */
    OPEN_ONBOARDING,

    /** Служба реально выключена: inline-блок включения на главном экране. */
    SHOW_ENABLE_SERVICE,
}

/**
 * Чистое решение для кнопки голоса с главного экрана (покрыто тестами).
 * Порядок проверок: явный стоп → провайдер → распознавание → служба → микрофон.
 */
fun voiceStartAction(
    loopOn: Boolean,
    providerConfigured: Boolean,
    recognitionAvailable: Boolean,
    serviceOn: Boolean,
    micGranted: Boolean,
    micPermanentlyDenied: Boolean,
): VoiceStartAction = when {
    loopOn -> VoiceStartAction.STOP_LOOP
    !providerConfigured -> VoiceStartAction.OPEN_ONBOARDING
    !recognitionAvailable -> VoiceStartAction.RECOGNITION_UNAVAILABLE
    !serviceOn -> VoiceStartAction.SHOW_ENABLE_SERVICE
    !micGranted && micPermanentlyDenied -> VoiceStartAction.OPEN_APP_SETTINGS
    !micGranted -> VoiceStartAction.REQUEST_MIC
    else -> VoiceStartAction.START_LOOP
}

/** Заголовок кнопки голосового управления на главном экране по состоянию цикла. */
fun homeVoiceButtonTitleRu(loopOn: Boolean): String =
    if (loopOn) "Голосовое управление телефоном: включён — нажмите, чтобы остановить"
    else "Голосовое управление телефоном"
