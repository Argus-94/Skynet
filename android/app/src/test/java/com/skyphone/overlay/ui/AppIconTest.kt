package com.skyphone.overlay.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.InflaterInputStream

/**
 * Иконка Skynet (0.3.15): картинка владельца (золотая эмблема на чёрном)
 * во всех плотностях без растягивания. Адаптивная иконка: эмблема ~60%
 * слоя — целиком внутри безопасной зоны (центральные 66dp из 108dp),
 * маски лаунчеров ничего не срезают. Monochrome — силуэт той же эмблемы
 * для тематических иконок Android 13+. В приложении логотип — bitmap
 * drawable-nodpi/ic_brand_logo.png (Brand.kt, FIT_CENTER, 1:1).
 *
 * ImageIO в unit-test classpath Android нет, поэтому PNG декодируется
 * минимальным своим декодером (IHDR + IDAT + Inflater + фильтры строк,
 * битовая глубина 8, цветовые типы 2 RGB и 6 RGBA). Рабочая папка теста =
 * каталог модуля app/ (как в DarkGoldThemeTest).
 */
class AppIconTest {
    private fun resFile(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
            File("android/$relative"),
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }

    private class Png(val width: Int, val height: Int, val argb: IntArray)

    private fun readPng(path: String): Png {
        val bytes = resFile(path).readBytes()
        assertTrue("$path: сигнатура PNG", bytes.size > 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
        var pos = 8
        var width = -1
        var height = -1
        var colorType = -1
        val idat = java.io.ByteArrayOutputStream()
        while (pos + 12 <= bytes.size) {
            val len = ((bytes[pos].toInt() and 0xff) shl 24) or
                ((bytes[pos + 1].toInt() and 0xff) shl 16) or
                ((bytes[pos + 2].toInt() and 0xff) shl 8) or
                (bytes[pos + 3].toInt() and 0xff)
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            when (type) {
                "IHDR" -> {
                    width = ((bytes[pos + 8].toInt() and 0xff) shl 24) or
                        ((bytes[pos + 9].toInt() and 0xff) shl 16) or
                        ((bytes[pos + 10].toInt() and 0xff) shl 8) or
                        (bytes[pos + 11].toInt() and 0xff)
                    height = ((bytes[pos + 12].toInt() and 0xff) shl 24) or
                        ((bytes[pos + 13].toInt() and 0xff) shl 16) or
                        ((bytes[pos + 14].toInt() and 0xff) shl 8) or
                        (bytes[pos + 15].toInt() and 0xff)
                    colorType = bytes[pos + 17].toInt() and 0xff
                    assertEquals("$path: битовая глубина 8", 8, bytes[pos + 16].toInt() and 0xff)
                }
                "IDAT" -> idat.write(bytes, pos + 8, len)
                "IEND" -> break
            }
            pos += 12 + len
        }
        assertTrue("$path: IHDR найден", width > 0 && height > 0)
        val channels = if (colorType == 6) 4 else 3
        assertTrue("$path: цветовой тип 2 или 6", colorType == 2 || colorType == 6)
        val raw = InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).readBytes()
        val stride = width * channels
        val px = IntArray(width * height)
        var prevRow = ByteArray(stride)
        var srcPos = 0
        for (y in 0 until height) {
            val filter = raw[srcPos].toInt() and 0xff
            srcPos++
            val row = raw.copyOfRange(srcPos, srcPos + stride)
            srcPos += stride
            when (filter) {
                0 -> {}
                1 -> for (i in channels until stride) {
                    row[i] = (row[i] + row[i - channels]).toByte()
                }
                2 -> for (i in 0 until stride) {
                    row[i] = (row[i] + prevRow[i]).toByte()
                }
                3 -> for (i in 0 until stride) {
                    val a = if (i >= channels) row[i - channels].toInt() and 0xff else 0
                    val b = prevRow[i].toInt() and 0xff
                    row[i] = (row[i] + ((a + b) / 2)).toByte()
                }
                4 -> for (i in 0 until stride) {
                    val a = if (i >= channels) row[i - channels].toInt() and 0xff else 0
                    val b = prevRow[i].toInt() and 0xff
                    val c = if (i >= channels) prevRow[i - channels].toInt() and 0xff else 0
                    val p = a + b - c
                    val pa = kotlin.math.abs(p - a)
                    val pb = kotlin.math.abs(p - b)
                    val pc = kotlin.math.abs(p - c)
                    val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    row[i] = (row[i] + pred).toByte()
                }
                else -> error("$path: неизвестный фильтр строки $filter")
            }
            prevRow = row
            for (x in 0 until width) {
                val o = x * channels
                val r = row[o].toInt() and 0xff
                val g = row[o + 1].toInt() and 0xff
                val b = row[o + 2].toInt() and 0xff
                val a = if (channels == 4) row[o + 3].toInt() and 0xff else 0xff
                px[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Png(width, height, px)
    }

    private fun pngSize(path: String): Pair<Int, Int> {
        val png = readPng(path)
        return png.width to png.height
    }

    @Test
    fun legacyIconsExistInAllDensities() {
        // Стандартные размеры лаунчерных иконок по плотностям, квадрат.
        val expected = mapOf(
            "mipmap-mdpi" to 48,
            "mipmap-hdpi" to 72,
            "mipmap-xhdpi" to 96,
            "mipmap-xxhdpi" to 144,
            "mipmap-xxxhdpi" to 192,
        )
        for ((dir, px) in expected) {
            assertEquals("$dir/ic_launcher.png", px to px, pngSize("src/main/res/$dir/ic_launcher.png"))
            assertEquals("$dir/ic_launcher_round.png", px to px, pngSize("src/main/res/$dir/ic_launcher_round.png"))
        }
    }

    @Test
    fun adaptiveLayersExistInAllDensities() {
        // Слой адаптивной иконки — 108dp: 108/162/216/324/432 px по плотностям.
        val expected = mapOf(
            "mipmap-mdpi" to 108,
            "mipmap-hdpi" to 162,
            "mipmap-xhdpi" to 216,
            "mipmap-xxhdpi" to 324,
            "mipmap-xxxhdpi" to 432,
        )
        for ((dir, px) in expected) {
            assertEquals("$dir/foreground", px to px, pngSize("src/main/res/$dir/ic_launcher_foreground.png"))
            assertEquals("$dir/monochrome", px to px, pngSize("src/main/res/$dir/ic_launcher_monochrome.png"))
        }
    }

    @Test
    fun adaptiveXmlUsesPngLayersAndMonochrome() {
        for (name in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            val xml = resFile("src/main/res/mipmap-anydpi-v26/$name").readText()
            assertTrue("$name: foreground PNG", xml.contains("@mipmap/ic_launcher_foreground"))
            assertTrue("$name: monochrome", xml.contains("@mipmap/ic_launcher_monochrome"))
            assertTrue("$name: background", xml.contains("@drawable/ic_launcher_background"))
            assertFalse("$name: старого вектора быть не должно", xml.contains("ic_splash_logo"))
        }
        // Старые векторные слои foreground/monochrome удалены (дубли имён в drawable).
        assertFalse(resFile("src/main/res/drawable/ic_launcher_foreground.xml").exists())
        assertFalse(resFile("src/main/res/drawable/ic_launcher_monochrome.xml").exists())
        assertFalse(resFile("src/main/res/drawable/ic_splash_logo.xml").exists())
    }

    @Test
    fun foregroundEmblemInsideSafeZone() {
        // xxxhdpi слой 432px: безопасная зона — центральные 66/108,
        // непрозрачные пиксели обязаны лежать во внутренней части по обеим осям
        // (эмблема ~60% слоя = 259px, запас по краям обязателен).
        val png = readPng("src/main/res/mipmap-xxxhdpi/ic_launcher_foreground.png")
        assertEquals(432, png.width)
        val lo = 432 * 17 / 108 // 68px: внешняя полоса 21dp
        val hi = 432 - lo
        var minX = Int.MAX_VALUE; var maxX = -1
        var minY = Int.MAX_VALUE; var maxY = -1
        for (y in 0 until png.height) {
            for (x in 0 until png.width) {
                val alpha = (png.argb[y * png.width + x] ushr 24) and 0xff
                if (alpha > 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        assertTrue("эмблема пуста", maxX >= 0)
        assertTrue("левая граница эмблемы вне безопасной зоны: $minX < $lo", minX >= lo)
        assertTrue("правая граница эмблемы вне безопасной зоны: $maxX >= $hi", maxX < hi)
        assertTrue("верхняя граница эмблемы вне безопасной зоны: $minY < $lo", minY >= lo)
        assertTrue("нижняя граница эмблемы вне безопасной зоны: $maxY >= $hi", maxY < hi)
        // И эмблема не должна быть крошечной: занимает не меньше половины слоя.
        assertTrue("эмблема слишком мала: ${maxX - minX + 1}px", (maxX - minX + 1) >= 216)
    }

    @Test
    fun brandBitmapIsSquareAndSplashUsesIt() {
        assertEquals(512 to 512, pngSize("src/main/res/drawable-nodpi/ic_brand_logo.png"))
        val themes = resFile("src/main/res/values/themes.xml").readText()
        assertTrue("splash показывает картинку владельца", themes.contains("@drawable/ic_brand_logo"))
        assertFalse("старого splash-вектора быть не должно", themes.contains("ic_splash_logo"))
        val brand = resFile("src/main/java/com/skyphone/overlay/ui/Brand.kt").readText()
        assertTrue("Brand показывает bitmap", brand.contains("ic_brand_logo"))
        assertTrue("Brand не растягивает картинку", brand.contains("FIT_CENTER"))
    }

    @Test
    fun launcherBackgroundIsPureBlack() {
        // Фон адаптивной иконки — чистый чёрный как на исходной картинке:
        // градиент давал видимый шов по краю чёрного квадрата foreground.
        val bg = resFile("src/main/res/drawable/ic_launcher_background.xml").readText()
        assertTrue(bg.contains("#000000"))
        assertFalse("градиента фона быть не должно", bg.contains("gradient"))
    }
}
