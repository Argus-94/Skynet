package com.skyphone.overlay.ai

/**
 * Решение о стартовом экране после запуска и после мастера первого запуска.
 *
 * Экран «Войти через ChatGPT» нужен только голосовой Skydive-сессии и не должен
 * быть гейтом всего приложения: если настроен любой внешний ИИ-провайдер
 * (облачный пресет с ключом, включая Cue/Manus, «Свой провайдер») или выбрана
 * локальная офлайн-модель, приложение открывается на главном экране с входом
 * в текстовое управление телефоном.
 */
enum class StartupDestination {
    /** Показать мастер первого запуска (ничего не настроено, мастер не пройден). */
    ONBOARDING,

    /** Главный экран: текстовое управление доступно сразу. */
    HOME_TEXT_CONTROL,

    /** Главный экран голосового режима (вход ChatGPT выполнен или выбран Skydive). */
    HOME_VOICE,
}

/**
 * Чистая функция маршрутизации (покрыта юнит-тестами).
 *
 * @param aiOnboarded мастер пройден ранее (флаг ai_onboarded)
 * @param chatGptAccountReady вход через ChatGPT выполнен (Account.READY)
 * @param presetId активный пресет провайдера
 * @param hasUsableApiKey у активного пресета есть сохранённый ключ
 * @param hasLocalModel выбрана локальная офлайн-модель (файл существует)
 */
fun startupDestination(
    aiOnboarded: Boolean,
    chatGptAccountReady: Boolean,
    presetId: String?,
    hasUsableApiKey: Boolean,
    hasLocalModel: Boolean,
): StartupDestination {
    // Настроен внешний провайдер или локальная модель → главный экран сразу,
    // минуя гейт входа через ChatGPT.
    val externalConfigured = when (presetId) {
        ProviderPresets.ID_LOCAL -> hasLocalModel
        ProviderPresets.ID_CHATGPT_SKYDIVE, null, "" -> false
        else -> hasUsableApiKey
    }
    if (externalConfigured) {
        return if (chatGptAccountReady) StartupDestination.HOME_VOICE
        else StartupDestination.HOME_TEXT_CONTROL
    }
    // Аккаунт ChatGPT уже выполнен → обычный главный экран голосового режима.
    if (chatGptAccountReady) return StartupDestination.HOME_VOICE
    // Выбран голосовой Skydive без входа → главный экран (кнопка входа там же),
    // мастер при этом не навязываем, если он уже пройден.
    if (presetId == ProviderPresets.ID_CHATGPT_SKYDIVE && aiOnboarded) {
        return StartupDestination.HOME_VOICE
    }
    // Ничего не настроено: мастер, пока он не пройден; после пропуска мастер
    // снова покажется при следующем запуске (aiOnboarded остаётся false).
    return if (aiOnboarded) StartupDestination.HOME_TEXT_CONTROL
    else StartupDestination.ONBOARDING
}
