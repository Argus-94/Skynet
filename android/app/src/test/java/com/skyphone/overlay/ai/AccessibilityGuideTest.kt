package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Статус службы спец. возможностей и решение о блоке включения — без устройства. */
class AccessibilityGuideTest {

    @Test
    fun `service connected means SERVICE_ON even without root`() {
        assertEquals(
            AccessibilityGuide.InputStatus.SERVICE_ON,
            AccessibilityGuide.status(serviceConnected = true, rootMode = false),
        )
    }

    @Test
    fun `root mode means ROOT_ON when service is off`() {
        assertEquals(
            AccessibilityGuide.InputStatus.ROOT_ON,
            AccessibilityGuide.status(serviceConnected = false, rootMode = true),
        )
    }

    @Test
    fun `service wins over root when both are available`() {
        assertEquals(
            AccessibilityGuide.InputStatus.SERVICE_ON,
            AccessibilityGuide.status(serviceConnected = true, rootMode = true),
        )
    }

    @Test
    fun `nothing connected means OFF`() {
        assertEquals(
            AccessibilityGuide.InputStatus.OFF,
            AccessibilityGuide.status(serviceConnected = false, rootMode = false),
        )
    }

    @Test
    fun `enable block shows only when OFF`() {
        assertTrue(AccessibilityGuide.shouldShowEnableBlock(AccessibilityGuide.InputStatus.OFF))
        assertFalse(AccessibilityGuide.shouldShowEnableBlock(AccessibilityGuide.InputStatus.SERVICE_ON))
        assertFalse(AccessibilityGuide.shouldShowEnableBlock(AccessibilityGuide.InputStatus.ROOT_ON))
    }

    @Test
    fun `status lines are human Russian`() {
        assertEquals(
            "Служба специальных возможностей: включена",
            AccessibilityGuide.statusLineRu(AccessibilityGuide.InputStatus.SERVICE_ON),
        )
        assertEquals(
            "Служба специальных возможностей: не включена",
            AccessibilityGuide.statusLineRu(AccessibilityGuide.InputStatus.OFF),
        )
        assertTrue(
            AccessibilityGuide.statusLineRu(AccessibilityGuide.InputStatus.ROOT_ON)
                .contains("Root"),
        )
    }

    @Test
    fun `blocked message points to enable button and keeps task`() {
        val msg = AccessibilityGuide.blockedMessageRu(AccessibilityGuide.InputStatus.OFF)
        assertTrue(msg.contains("не подключена"))
        assertTrue(msg.contains("кнопкой"))
        // Текстового пути больше нет: задачу нужно сказать ещё раз голосом.
        assertTrue(msg.contains("голосом"))
        assertEquals("", AccessibilityGuide.blockedMessageRu(AccessibilityGuide.InputStatus.SERVICE_ON))
        assertEquals("", AccessibilityGuide.blockedMessageRu(AccessibilityGuide.InputStatus.ROOT_ON))
    }

    @Test
    fun `steps and hints are non-empty Russian`() {
        assertTrue(AccessibilityGuide.STEPS_RU.size >= 3)
        assertTrue(AccessibilityGuide.STEPS_RU.all { it.isNotBlank() })
        assertTrue(AccessibilityGuide.ENABLE_HINT_RU.contains("нормально"))
        assertTrue(AccessibilityGuide.OEM_HINT_RU.contains("Xiaomi"))
    }
}
