package com.skyphone.overlay.ai
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
/** Статус службы по факту из системы + строки разрешений — без устройства. */
class SystemStatusTest {
    private val pkg = "com.skyphone.overlay.debug"
    private val cls = "com.skyphone.overlay.input.SkyAccessibilityService"
    @Test fun `exact component match`() {
        assertTrue(AccessibilityGuide.isServiceEnabledInSetting("$pkg/$cls", pkg, cls))
    }
    @Test fun `relative class match`() {
        assertTrue(AccessibilityGuide.isServiceEnabledInSetting("$pkg/.input.SkyAccessibilityService", pkg, cls))
    }
    @Test fun `among several services`() {
        val raw = "com.other/.Svc:$pkg/$cls:com.x/.Y"
        assertTrue(AccessibilityGuide.isServiceEnabledInSetting(raw, pkg, cls))
    }
    @Test fun `other package or other service does not match`() {
        assertFalse(AccessibilityGuide.isServiceEnabledInSetting("com.other/$cls", pkg, cls))
        assertFalse(AccessibilityGuide.isServiceEnabledInSetting("$pkg/com.other.Svc", pkg, cls))
        assertFalse(AccessibilityGuide.isServiceEnabledInSetting("", pkg, cls))
        assertFalse(AccessibilityGuide.isServiceEnabledInSetting(null, pkg, cls))
    }
    @Test fun `system enabled wins even without instance`() {
        assertEquals(AccessibilityGuide.InputStatus.SERVICE_ON,
            AccessibilityGuide.statusFromSystem(serviceEnabledInSystem = true, instanceConnected = false, rootMode = false))
        // Единый источник истины: только Settings.Secure. Живой instance сам по
        // себе статус не включает (иначе UI расходится с системным списком).
        assertEquals(AccessibilityGuide.InputStatus.OFF,
            AccessibilityGuide.statusFromSystem(serviceEnabledInSystem = false, instanceConnected = true, rootMode = false))
        assertEquals(AccessibilityGuide.InputStatus.OFF,
            AccessibilityGuide.statusFromSystem(serviceEnabledInSystem = false, instanceConnected = false, rootMode = false))
    }
    @Test fun `permission lines reflect facts`() {
        val on = AccessibilityGuide.permissionLinesRu(
            AccessibilityGuide.PermissionSnapshot(true, true, true, true))
        assertTrue(on[0].contains("включена"))
        assertTrue(on[1].contains("разрешён"))
        assertTrue(on[2].contains("доступно"))
        val off = AccessibilityGuide.permissionLinesRu(
            AccessibilityGuide.PermissionSnapshot(false, false, false, false))
        assertTrue(off[0].contains("не включена"))
        assertTrue(off[1].contains("не разрешён"))
        assertTrue(off[2].contains("недоступно на этом телефоне"))
    }
    @Test fun `recognition unavailable message is honest`() {
        assertTrue(AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU.contains("недоступно"))
        assertFalse(AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU.contains("Текстовое управление"))
        // Реальный текст константы: «нажмите кнопку голоса ещё раз».
        assertTrue(AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU.contains("кнопку голоса"))
    }
}
