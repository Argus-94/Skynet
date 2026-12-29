package com.skyphone.overlay.ai

/**
 * Наглядная помощь по службе специальных возможностей: статус, решение
 * «показывать ли блок включения» и пошаговые подсказки по-русски.
 *
 * Без включённой службы (или режима Root) агент не может выполнять команды —
 * задача доходит до приложения, но выполнять её некому. Поэтому везде, где
 * служба нужна, показываем заметный статус и главную кнопку «Включить службу».
 */
object AccessibilityGuide {

    /** Состояние бэкенда ввода для текстового/голосового управления. */
    enum class InputStatus {
        /** Служба спец. возможностей подключена. */
        SERVICE_ON,

        /** Включён режим Root — служба не нужна. */
        ROOT_ON,

        /** Ни служба, ни Root не подключены. */
        OFF,
    }

    /**
     * Чистое решение для юнит-тестов: по фактам (служба подключена?, Root?)
     * определить статус и нужно ли показывать блок включения.
     */
    fun status(serviceConnected: Boolean, rootMode: Boolean): InputStatus = when {
        serviceConnected -> InputStatus.SERVICE_ON
        rootMode -> InputStatus.ROOT_ON
        else -> InputStatus.OFF
    }

    /** Показывать ли заметный блок «Включить службу» с главной кнопкой. */
    fun shouldShowEnableBlock(status: InputStatus): Boolean =
        status == InputStatus.OFF

    /** Короткий статус одной фразой для UI. */
    fun statusLineRu(status: InputStatus): String = when (status) {
        InputStatus.SERVICE_ON -> "Служба специальных возможностей: включена"
        InputStatus.ROOT_ON -> "Режим Root включён — служба специальных возможностей не нужна"
        InputStatus.OFF -> "Служба специальных возможностей: не включена"
    }

    /** Пояснение под кнопкой включения (одна-две фразы). */
    const val ENABLE_HINT_RU =
        "Нажмите кнопку и включите «Skynet» в системных настройках специальных " +
            "возможностей. Android потребует подтверждения — это нормально."

    /** Сообщение в журнал, если задачу запустили без службы (задача не теряется). */
    const val NOT_CONNECTED_RU =
        "Служба специальных возможностей не подключена, поэтому задачу выполнить некому. " +
            "Включите службу кнопкой выше и скажите задачу ещё раз голосом."

    /** Пошаговая инструкция для стокового Android. */
    val STEPS_RU: List<String> = listOf(
        "Нажмите «Включить службу» — откроются системные настройки специальных возможностей.",
        "Найдите «Skynet» в списке установленных служб.",
        "Включите переключатель «Skynet» и нажмите «Разрешить» в системном окне подтверждения.",
        "Вернитесь в «Skynet» — статус выше станет «включена», и задачу можно выполнять.",
    )

    /**
     * Одна фраза для Xiaomi/Huawei и других оболочек, где путь к настройкам
     * может отличаться и служба может «выключаться» оптимизацией батареи.
     */
    const val OEM_HINT_RU =
        "Xiaomi/Huawei: если «Skynet» нет в списке, откройте Настройки → Специальные " +
            "возможности → Установленные службы; также запретите приложению экономию " +
            "батареи, иначе система может выключить службу."

    /**
     * Сообщение при запуске задачи без бэкенда: одно человеческое по-русски
     * со ссылкой на кнопку включения, без падения и без похода в модель.
     */
    fun blockedMessageRu(status: InputStatus): String = when (status) {
        InputStatus.OFF -> NOT_CONNECTED_RU
        else -> ""
    }

    // --- Источник истины из системы (не кэш и не static instance) ---

    /**
     * ComponentName нашей службы в формате Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES:
     * «package/class» (class может быть полным или относительно пакета).
     */
    fun componentMatches(enabledEntry: String, packageName: String, serviceClassName: String): Boolean {
        val entry = enabledEntry.trim()
        if (entry.isBlank()) return false
        val slash = entry.indexOf('/')
        if (slash <= 0) return false
        val pkg = entry.substring(0, slash)
        val cls = entry.substring(slash + 1)
        if (pkg != packageName) return false
        val fullClass = if (cls.startsWith(".")) packageName + cls else cls
        if (fullClass == serviceClassName) return true
        // Debug: applicationId ".debug" + относительный класс из манифеста даёт
        // "com.skyphone.overlay.debug.input.SkyAccessibilityService", а имя класса
        // в коде — "com.skyphone.overlay.input.SkyAccessibilityService".
        val tail = serviceClassName.substring(serviceClassName.indexOf(".input.").takeIf { it >= 0 } ?: serviceClassName.lastIndexOf('.'))
        return fullClass.endsWith(tail)
    }

    /** Есть ли наша служба в списке включённых (несколько служб через «:»). */
    fun isServiceEnabledInSetting(enabledServicesSetting: String?, packageName: String, serviceClassName: String): Boolean {
        if (enabledServicesSetting.isNullOrBlank()) return false
        return enabledServicesSetting.split(':').any { componentMatches(it, packageName, serviceClassName) }
    }

    /** Статус по факту из системы: только список включённых служб (Settings.Secure) — единый источник истины. */
    fun statusFromSystem(serviceEnabledInSystem: Boolean, instanceConnected: Boolean, rootMode: Boolean): InputStatus = when {
        serviceEnabledInSystem -> InputStatus.SERVICE_ON
        rootMode -> InputStatus.ROOT_ON
        else -> InputStatus.OFF
    }

    /** Статус разрешений по мокаемым признакам — для UI и тестов. */
    data class PermissionSnapshot(
        val serviceOn: Boolean,
        val micGranted: Boolean,
        val recognitionAvailable: Boolean,
        val ttsRussianAvailable: Boolean,
        /** AppOps OP_RECORD_AUDIO игнорирует доступ (разрешение формально granted). */
        val micAppOpIgnored: Boolean = false,
        /** Уведомления приложения включены (areNotificationsEnabled). */
        val notificationsEnabled: Boolean = false,
        /** Плавающее окно разрешено (Settings.canDrawOverlays). */
        val overlayAllowed: Boolean = false,
        /** Экономия батареи игнорируется для приложения. */
        val batteryOptimizationsIgnored: Boolean = false,
    )

    fun permissionLinesRu(snap: PermissionSnapshot): List<String> = listOf(
        if (snap.serviceOn) "Служба специальных возможностей: включена (разрешено)"
        else "Служба специальных возможностей: не включена",
        if (snap.micGranted) "Микрофон: разрешён" else "Микрофон: не разрешён",
        if (snap.recognitionAvailable) "Распознавание речи: доступно"
        else "Распознавание речи недоступно на этом телефоне",
        if (snap.ttsRussianAvailable) "Озвучка по-русски: доступна"
        else "Озвучка по-русски недоступна — ответ появится на экране",
    )

    /**
     * Единый рендер статуса на экране (один источник, один рендер): строка
     * службы ровно одна; кнопка включения и инструкция — только когда служба
     * реально выключена; соседние разрешения без кнопок, когда они доступны.
     */
    data class StatusRender(
        /** Единственная строка статуса службы. */
        val serviceLineRu: String,
        /** Показывать ли кнопку «Включить службу». */
        val showEnableButton: Boolean,
        /** Показывать ли пошаговую инструкцию включения. */
        val showEnableSteps: Boolean,
        /** Строки соседних разрешений (микрофон/распознавание/озвучка), без дубля службы. */
        val permissionLinesRu: List<String>,
        /** Одна понятная кнопка действия, только когда что-то недоступно. */
        val actionButtonRu: String?,
    )

    fun statusRender(status: InputStatus, snap: PermissionSnapshot): StatusRender {
        val showBlock = shouldShowEnableBlock(status)
        val serviceLine = if (snap.serviceOn) {
            "Служба специальных возможностей: включена (разрешено)"
        } else {
            statusLineRu(status)
        }
        val lines = listOf(
            if (snap.micGranted) "Микрофон: разрешён" else "Микрофон: не разрешён",
            if (snap.recognitionAvailable) "Распознавание речи: доступно"
            else "Распознавание речи недоступно на этом телефоне",
            if (snap.ttsRussianAvailable) "Озвучка по-русски: доступна"
            else "Озвучка по-русски недоступна — ответ появится на экране",
        )
        val action = when {
            showBlock -> "Включить службу"
            !snap.micGranted -> "Разрешить микрофон"
            else -> null
        }
        return StatusRender(
            serviceLineRu = serviceLine,
            showEnableButton = showBlock,
            showEnableSteps = showBlock,
            permissionLinesRu = lines,
            actionButtonRu = action,
        )
    }

    const val RECOGNITION_UNAVAILABLE_RU =
        "Распознавание речи недоступно на этом телефоне. Проверьте интернет, разрешение микрофона и нажмите кнопку голоса ещё раз."
}
