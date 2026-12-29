package com.skyphone.overlay.ai

/**
 * Статусы разрешений и спецдоступов одной строкой для шапки файла лога и
 * экрана «Логи» (аудит разрешений 0.3.9). Чистые функции: вход — уже снятые
 * с системы факты (granted/denied, AppOps, canDrawOverlays и т.п.), выход —
 * русские строки без личных данных и без содержимого уведомлений.
 *
 * Факты снимаются в UI-слое (AiPages.permissionSnapshot и LogsPage):
 * RECORD_AUDIO может быть granted, но AppOps OP_RECORD_AUDIO — ignored
 * (доступ отозван в настройках приложения); тогда микрофон фактически
 * недоступен, и слушание стартовать нельзя.
 */
object PermissionStatuses {

    /** Результат AppOps для микрофона. */
    enum class MicAppOp { ALLOWED, IGNORED, UNKNOWN }

    /** Можно ли реально слушать: разрешение выдано и AppOps не игнорирует. */
    fun micUsable(micGranted: Boolean, appOp: MicAppOp): Boolean =
        micGranted && appOp != MicAppOp.IGNORED

    /**
     * Нужен ли runtime-запрос POST_NOTIFICATIONS при данном targetSdk:
     * обязателен только с API 33 (Android 13) и выше; при targetSdk ниже
     * система выдаёт уведомления сама, лишний запрос не нужен.
     */
    fun needsPostNotificationsRequest(targetSdk: Int): Boolean = targetSdk >= 33

    /** Строки шапки лога по снятым фактам (порядок стабилен для тестов). */
    fun headerLinesRu(
        micGranted: Boolean,
        micAppOp: MicAppOp,
        notificationsEnabled: Boolean,
        overlayAllowed: Boolean,
        batteryOptimizationsIgnored: Boolean,
        accessibilityEnabled: Boolean,
        recognitionAvailable: Boolean,
        ttsAvailable: Boolean,
    ): List<String> = listOf(
        "Микрофон RECORD_AUDIO: " + when {
            !micGranted -> "не разрешён"
            micAppOp == MicAppOp.IGNORED -> "разрешён, но AppOps игнорирует (доступ отозван в настройках приложения)"
            micAppOp == MicAppOp.ALLOWED -> "разрешён (AppOps allowed)"
            else -> "разрешён (AppOps не проверен)"
        },
        "Уведомления POST_NOTIFICATIONS: " + if (notificationsEnabled) "включены" else "выключены",
        "Плавающее окно SYSTEM_ALERT_WINDOW: " + if (overlayAllowed) "разрешено" else "не разрешено",
        "Экономия батареи: " + if (batteryOptimizationsIgnored) "игнорируется для приложения" else "не игнорируется (система может усыплять в фоне)",
        "Служба специальных возможностей: " + if (accessibilityEnabled) "включена" else "выключена",
        "Распознавание речи: " + if (recognitionAvailable) "доступно" else "недоступно",
        "Озвучка TTS: " + if (ttsAvailable) "доступна" else "недоступна",
    )

    /** Честный статус микрофона, когда слушание нельзя стартовать. */
    fun micBlockedStatusRu(micGranted: Boolean, appOp: MicAppOp): String = when {
        !micGranted -> "Нет доступа к микрофону: нажмите кнопку голоса и разрешите запись звука."
        appOp == MicAppOp.IGNORED -> "Доступ к микрофону отозван в настройках приложения (AppOps). Верните разрешение в настройках приложения и нажмите кнопку голоса ещё раз."
        else -> "Микрофон недоступен. Проверьте разрешение в настройках приложения."
    }
}
