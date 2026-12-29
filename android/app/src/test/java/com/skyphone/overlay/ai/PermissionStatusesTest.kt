package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Аудит разрешений (0.3.9): маппинг granted/denied/AppOps в честные статусы,
 * логика запроса POST_NOTIFICATIONS по targetSdk, каскад отказа микрофона.
 * Живая выдача разрешений на устройстве не проверялась — тесты чистые.
 */
class PermissionStatusesTest {

    @Test fun micUsableRequiresGrantAndNonIgnoredAppOp() {
        assertTrue(PermissionStatuses.micUsable(true, PermissionStatuses.MicAppOp.ALLOWED))
        assertTrue(PermissionStatuses.micUsable(true, PermissionStatuses.MicAppOp.UNKNOWN))
        // Granted, но AppOps игнорирует: слушать нельзя.
        assertFalse(PermissionStatuses.micUsable(true, PermissionStatuses.MicAppOp.IGNORED))
        // Нет разрешения — нельзя при любом AppOps.
        assertFalse(PermissionStatuses.micUsable(false, PermissionStatuses.MicAppOp.ALLOWED))
        assertFalse(PermissionStatuses.micUsable(false, PermissionStatuses.MicAppOp.IGNORED))
        assertFalse(PermissionStatuses.micUsable(false, PermissionStatuses.MicAppOp.UNKNOWN))
    }

    @Test fun postNotificationsRequestOnlyFromApi33() {
        // targetSdk проекта — 36: запрос нужен. Ниже 33 система выдаёт сама.
        assertTrue(PermissionStatuses.needsPostNotificationsRequest(36))
        assertTrue(PermissionStatuses.needsPostNotificationsRequest(33))
        assertFalse(PermissionStatuses.needsPostNotificationsRequest(32))
        assertFalse(PermissionStatuses.needsPostNotificationsRequest(28))
    }

    @Test fun headerLinesCoverAllStatuses() {
        val lines = PermissionStatuses.headerLinesRu(
            micGranted = true,
            micAppOp = PermissionStatuses.MicAppOp.ALLOWED,
            notificationsEnabled = true,
            overlayAllowed = false,
            batteryOptimizationsIgnored = false,
            accessibilityEnabled = true,
            recognitionAvailable = true,
            ttsAvailable = false,
        )
        assertEquals(7, lines.size)
        assertTrue(lines[0].contains("RECORD_AUDIO"))
        assertTrue(lines[0].contains("разрешён"))
        assertTrue(lines[1].contains("POST_NOTIFICATIONS"))
        assertTrue(lines[1].contains("включены"))
        assertTrue(lines[2].contains("SYSTEM_ALERT_WINDOW"))
        assertTrue(lines[2].contains("не разрешено"))
        assertTrue(lines[3].contains("Экономия батареи"))
        assertTrue(lines[4].contains("специальных возможностей"))
        assertTrue(lines[4].contains("включена"))
        assertTrue(lines[5].contains("доступно"))
        assertTrue(lines[6].contains("недоступна"))
        // Без личных данных: ни URL, ни содержимого уведомлений.
        assertTrue(lines.none { it.contains("http") })
    }

    @Test fun headerLinesFlagAppOpIgnoredMic() {
        val lines = PermissionStatuses.headerLinesRu(
            micGranted = true,
            micAppOp = PermissionStatuses.MicAppOp.IGNORED,
            notificationsEnabled = false,
            overlayAllowed = true,
            batteryOptimizationsIgnored = true,
            accessibilityEnabled = false,
            recognitionAvailable = false,
            ttsAvailable = true,
        )
        assertTrue(lines[0].contains("AppOps игнорирует"))
        assertTrue(lines[1].contains("выключены"))
        assertTrue(lines[2].contains("разрешено"))
        assertTrue(lines[3].contains("игнорируется"))
        assertTrue(lines[4].contains("выключена"))
    }

    @Test fun micBlockedStatusExplainsBothCauses() {
        val denied = PermissionStatuses.micBlockedStatusRu(false, PermissionStatuses.MicAppOp.UNKNOWN)
        assertTrue(denied.contains("Нет доступа к микрофону"))
        assertTrue(denied.contains("кнопку голоса"))
        assertFalse(denied.contains("текстом"))
        val ignored = PermissionStatuses.micBlockedStatusRu(true, PermissionStatuses.MicAppOp.IGNORED)
        assertTrue(ignored.contains("AppOps"))
        assertTrue(ignored.contains("настройках приложения"))
        // При разрешённом и доступном микрофоне блокирующий статус не нужен:
        // общий fallback не должен обещать отказ.
        val ok = PermissionStatuses.micBlockedStatusRu(true, PermissionStatuses.MicAppOp.ALLOWED)
        assertFalse(ok.contains("Нет доступа"))
    }

    @Test fun manifestDeclaresRequiredPermissions() {
        // Набор разрешений по факту манифеста (проверено аудитом 0.3.9):
        // лишних опасных нет, нужные на месте. Чтение файла — из корня проекта.
        val manifest = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("android/app/src/main/AndroidManifest.xml"),
            java.io.File("/workspace/skyphone-ru/android/app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.exists() }
        assertTrue("AndroidManifest.xml не найден", manifest != null)
        val text = manifest!!.readText()
        val required = listOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.RECORD_AUDIO",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.WAKE_LOCK",
            "android.permission.MODIFY_AUDIO_SETTINGS",
        )
        for (perm in required) {
            assertTrue("в манифесте нет $perm", text.contains(perm))
        }
        // Видимость пакетов без QUERY_ALL_PACKAGES: RecognitionService,
        // TTS и MAIN/LAUNCHER — через <queries>.
        assertFalse("QUERY_ALL_PACKAGES не нужен", text.contains("QUERY_ALL_PACKAGES"))
        assertTrue(text.contains("android.speech.RecognitionService"))
        assertTrue(text.contains("android.intent.action.TTS_SERVICE"))
        assertTrue(text.contains("android.intent.category.LAUNCHER"))
        // Хранилище не нужно: логи и модели — app-specific external files.
        assertFalse(text.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(text.contains("READ_EXTERNAL_STORAGE"))
        assertFalse(text.contains("MANAGE_EXTERNAL_STORAGE"))
        // Типы foreground-сервисов при targetSdk 36 объявлены в манифесте.
        assertTrue(text.contains("mediaProjection|microphone"))
        assertTrue(text.contains("specialUse"))
        // Фоновый голосовой цикл (0.3.10): свой сервис microphone|mediaPlayback,
        // не экспортируется — старт только из приложения по действию пользователя.
        assertTrue("VoiceLoopService объявлен", text.contains(".service.VoiceLoopService"))
        assertTrue("тип microphone|mediaPlayback", text.contains("microphone|mediaPlayback"))
    }
}
