package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Видимость блока включения по системному статусу: включённая служба —
 * кнопка и инструкция скрыты, одна строка статуса; выключена — видны.
 * Никаких одновременных «включена» + кнопка «Включить», без дубля статуса.
 */
class StatusRenderTest {

    @Test fun `service on hides enable button and steps single line`() {
        val render = AccessibilityGuide.statusRender(
            AccessibilityGuide.InputStatus.SERVICE_ON,
            AccessibilityGuide.PermissionSnapshot(serviceOn = true, micGranted = true, recognitionAvailable = true, ttsRussianAvailable = true),
        )
        assertFalse(render.showEnableButton)
        assertFalse(render.showEnableSteps)
        assertEquals("Служба специальных возможностей: включена (разрешено)", render.serviceLineRu)
        // Дубля статуса нет: соседние строки не содержат строку службы.
        assertTrue(render.permissionLinesRu.none { it.contains("Служба специальных возможностей") })
        assertEquals(3, render.permissionLinesRu.size)
        // Всё разрешено — никаких кнопок действия рядом.
        assertEquals(null, render.actionButtonRu)
    }

    @Test fun `service off shows enable button and steps`() {
        val render = AccessibilityGuide.statusRender(
            AccessibilityGuide.InputStatus.OFF,
            AccessibilityGuide.PermissionSnapshot(serviceOn = false, micGranted = true, recognitionAvailable = true, ttsRussianAvailable = true),
        )
        assertTrue(render.showEnableButton)
        assertTrue(render.showEnableSteps)
        assertTrue(render.serviceLineRu.contains("не включена"))
        assertEquals("Включить службу", render.actionButtonRu)
    }

    @Test fun `root on also hides enable block`() {
        val render = AccessibilityGuide.statusRender(
            AccessibilityGuide.InputStatus.ROOT_ON,
            AccessibilityGuide.PermissionSnapshot(serviceOn = true, micGranted = true, recognitionAvailable = true, ttsRussianAvailable = true),
        )
        assertFalse(render.showEnableButton)
        assertFalse(render.showEnableSteps)
    }

    @Test fun `mic denied shows one action only when service on`() {
        val render = AccessibilityGuide.statusRender(
            AccessibilityGuide.InputStatus.SERVICE_ON,
            AccessibilityGuide.PermissionSnapshot(serviceOn = true, micGranted = false, recognitionAvailable = true, ttsRussianAvailable = true),
        )
        assertFalse(render.showEnableButton)
        assertEquals("Разрешить микрофон", render.actionButtonRu)
        assertTrue(render.permissionLinesRu[0].contains("не разрешён"))
    }

    @Test fun `debug suffix component recognized as enabled hides block`() {
        // Реальный случай владельца: debug applicationId ".debug" + относительный класс.
        val raw = "com.skyphone.overlay.debug/.input.SkyAccessibilityService"
        assertTrue(AccessibilityGuide.isServiceEnabledInSetting(raw, "com.skyphone.overlay.debug", "com.skyphone.overlay.input.SkyAccessibilityService"))
        val status = AccessibilityGuide.statusFromSystem(
            serviceEnabledInSystem = AccessibilityGuide.isServiceEnabledInSetting(raw, "com.skyphone.overlay.debug", "com.skyphone.overlay.input.SkyAccessibilityService"),
            instanceConnected = false,
            rootMode = false,
        )
        assertEquals(AccessibilityGuide.InputStatus.SERVICE_ON, status)
        assertFalse(AccessibilityGuide.shouldShowEnableBlock(status))
        val render = AccessibilityGuide.statusRender(status, AccessibilityGuide.PermissionSnapshot(true, true, true, true))
        assertFalse(render.showEnableButton)
        assertFalse(render.showEnableSteps)
    }
}
