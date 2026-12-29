package com.skyphone.overlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
/**
 * Регрессия 0.3.23 «в логах не переключаются разделы ошибки/инфо»:
 * клик по чипу уровня звал show(Page.LOG), который пересоздавал экран,
 * а minLevel был локальной переменной logsPage() — новый экран каждый
 * раз стартовал с VERBOSE. Фикс: состояние в LogFilterState (companion),
 * клик перекрашивает чипы и список на месте без перестройки страницы.
 */
class LogsFilterSectionsTest {
    private fun src(): String = File("src/main/java/com/skyphone/overlay/ui/LogsPage.kt").readText()
    @Test fun levelChipsRepaintInPlaceWithoutShow() {
        val s = src()
        assertTrue("состояние фильтра в companion", "object LogFilterState" in s)
        assertTrue("клик пишет уровень в состояние", "LogFilterState.minLevel = level" in s)
        assertTrue("чипы перекрашиваются на месте", "repaintLevelButtons()" in s)
        // Клик чипа не должен пересоздавать экран: в обработчике levelButton
        // нет show(Page.LOG) (show ниже — кнопка записи, она экран пересоздаёт осознанно).
        val chipHandler = s.substringAfter("fun levelButton").substringBefore("\n    // Шапка")
        assertFalse("клик чипа не пересоздаёт экран: $chipHandler", "show(Page.LOG)" in chipHandler)
    }
    @Test fun allSectionsFilterByRealLevelValues() {
        val entries = listOf(
            AppLog.Entry(1L, AppLog.Level.VERBOSE, "T", "main", "v"),
            AppLog.Entry(2L, AppLog.Level.DEBUG, "T", "main", "d"),
            AppLog.Entry(3L, AppLog.Level.INFO, "T", "main", "i"),
            AppLog.Entry(4L, AppLog.Level.WARN, "T", "main", "w"),
            AppLog.Entry(5L, AppLog.Level.ERROR, "T", "main", "e"),
        )
        assertEquals(5, AppLog.filter(entries, AppLog.Level.VERBOSE, "").size)
        assertEquals(3, AppLog.filter(entries, AppLog.Level.INFO, "").size)
        assertEquals(2, AppLog.filter(entries, AppLog.Level.WARN, "").size)
        assertEquals(1, AppLog.filter(entries, AppLog.Level.ERROR, "").size)
        assertEquals("e", AppLog.filter(entries, AppLog.Level.ERROR, "").single().message)
    }
    @Test fun selectedLevelIsVisuallyMarked() {
        val s = src()
        assertTrue("выбранный чип золотой", "SkyPalette.GOLD" in s && "SkyPalette.ON_GOLD" in s)
        assertTrue("метка выбранного для доступности", "(выбран)" in s)
    }
}
