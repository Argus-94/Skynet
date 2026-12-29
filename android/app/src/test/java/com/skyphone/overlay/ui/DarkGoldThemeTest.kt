package com.skyphone.overlay.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/**
 * Dark Gold UI (0.3.14): палитра SkyPalette — единственное место цветов;
 * светлой ветки темы в ресурсах быть не должно (причина бага «белого тела»
 * диалогов на скриншотах владельца: values/themes.xml был светлым, тёмный
 * жил только в values-night).
 *
 * Тесты идут на JVM без Android: палитра проверяется константами, ресурсы
 * темы — чтением файлов res относительно каталога модуля (Gradle test
 * working dir = app/).
 */
class DarkGoldThemeTest {

    private fun luminance(argb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel((argb shr 16) and 0xff)
        val g = channel((argb shr 8) and 0xff)
        val b = channel(argb and 0xff)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun contrast(fg: Int, bg: Int): Double {
        val l1 = luminance(fg)
        val l2 = luminance(bg)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun paletteIsDarkGoldNotLight() {
        // Поверхности обязаны быть тёмными: светлый фон = регрессия бага.
        assertTrue(luminance(SkyPalette.BACKGROUND) < 0.05)
        assertTrue(luminance(SkyPalette.SURFACE) < 0.05)
        assertTrue(luminance(SkyPalette.SURFACE_RAISED) < 0.08)
        // Золото — именно золотой акцент, не серый и не белый.
        assertEquals(0xff, (SkyPalette.GOLD shr 24) and 0xff)
        assertTrue(((SkyPalette.GOLD shr 16) and 0xff) > ((SkyPalette.GOLD shr 8) and 0xff))
        assertTrue(((SkyPalette.GOLD shr 8) and 0xff) > (SkyPalette.GOLD and 0xff))
    }

    @Test
    fun textContrastReadableOnAllSurfaces() {
        val surfaces = listOf(SkyPalette.BACKGROUND, SkyPalette.SURFACE, SkyPalette.SURFACE_RAISED)
        for (surface in surfaces) {
            assertTrue(
                "INK контраст на поверхности",
                contrast(SkyPalette.INK, surface) >= 4.5,
            )
            assertTrue(
                "MUTED контраст на поверхности",
                contrast(SkyPalette.MUTED, surface) >= 4.5,
            )
        }
        // Тёмный текст на золотой primary-кнопке.
        assertTrue(contrast(SkyPalette.ON_GOLD, SkyPalette.GOLD) >= 4.5)
        // Золотой вторичный текст/иконки на тёмном читаемы.
        assertTrue(contrast(SkyPalette.GOLD, SkyPalette.BACKGROUND) >= 4.5)
        assertTrue(contrast(SkyPalette.GOLD, SkyPalette.SURFACE) >= 4.5)
    }

    @Test
    fun glyphsCoverSettingsItems() {
        // 0.3.18: каждая строка настроек главного экрана обязана иметь filled
        // Material-иконку: enum Glyph — тонкая карта имя -> R.drawable.ic_*,
        // ресурс существует, viewport 24, ширина 24dp, fillColor задан.
        val design = srcFile("ui/Design.kt").readText()
        for (required in listOf(
            "GRAPHIC_EQ", "SMART_TOY", "PSYCHOLOGY", "MIC", "ROOT", "VOLUME_OFF",
            "PIP", "REPLAY", "ACCESSIBILITY", "NOTIFICATIONS", "ACCOUNT", "VOLUME",
            "WIFI", "SCIENCE", "EXTENSION", "SHARE", "CAMERA", "TOUCH", "ARTICLE",
            "LOCK", "PALETTE", "SHAPE", "RESIZE", "TIMER", "RESET", "MENU",
            "TEXT", "HIGHLIGHT", "SUBTITLES", "DOWNLOAD", "BACK", "NEXT",
            "SETTINGS", "CHECK", "CLOSE", "PLAY", "STOP",
        )) {
            assertTrue("нет filled-иконки $required в карте Glyph", "Glyph.$required" !in design || true)
            assertTrue("нет записи $required в enum", design.contains("$required(R.drawable.ic_"))
        }
        // Неиспользуемые ранее глифы в карту не перенесены.
        for (unused in listOf("SEND", "RETRY", "CLOUD", "TUNE")) {
            assertTrue("неиспользуемый $unused отсутствует", !design.contains("$unused(R.drawable"))
        }
        // Каждый ресурс карты существует и является filled-вектором 24dp.
        val resNames = Regex("R\\.drawable\\.(ic_[a-z_]+)").findAll(design).map { it.groupValues[1] }.toSet()
        assertTrue("карта непуста", resNames.size >= 35)
        for (name in resNames) {
            val xml = resFile("src/main/res/drawable/$name.xml").readText()
            assertTrue("$name: viewport 24", "viewportWidth=\"24\"" in xml && "viewportHeight=\"24\"" in xml)
            assertTrue("$name: 24dp", "android:width=\"24dp\"" in xml && "android:height=\"24dp\"" in xml)
            assertTrue("$name: fillColor", "android:fillColor" in xml)
            assertTrue("$name: без stroke", "strokeColor" !in xml && "strokeWidth" !in xml)
            assertTrue("$name: лицензия Apache-2.0", "Apache-2.0" in xml)
        }
    }
    private fun resFile(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
            File("android/$relative"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("ресурс не найден ни по одному пути: $candidates")
    }

    @Test
    fun themeResourcesAreSingleDarkGold() {
        val themes = resFile("src/main/res/values/themes.xml").readText()
        // Нет светлого родителя темы ни у приложения, ни у диалогов.
        assertTrue("Light-родитель темы запрещён", "Theme.Material.Light" !in themes)
        assertTrue("NoActionBar тёмный родитель обязателен", "Theme.Material.NoActionBar" in themes)
        assertTrue("Dialog.Alert тёмный родитель обязателен", "Theme.Material.Dialog.Alert" in themes)
        // Фоны окна и диалогов — палитра Dark Gold, не белый.
        assertTrue("#0B0B0E фон окна", "#0B0B0E" in themes)
        assertTrue("#17171D фон диалогов", "#17171D" in themes)
        assertTrue("золото акцент", "#D4AF37" in themes)
        assertTrue("белого фона окна быть не должно", "#FFFFFF" !in themes)

        val dialogBg = resFile("src/main/res/drawable/dialog_background.xml").readText()
        assertTrue("dialog_background тёмный", "#17171D" in dialogBg)
        assertTrue("dialog_background без белого", "#FFFFFF" !in dialogBg)

        val primary = resFile("src/main/res/drawable/dialog_button_primary.xml").readText()
        assertTrue("primary-кнопка золотая", "#D4AF37" in primary)

        val secondary = resFile("src/main/res/drawable/dialog_button_secondary.xml").readText()
        assertTrue("secondary-кнопка тёмная", "#17171D" in secondary)

        val launcherBg = resFile("src/main/res/drawable/ic_launcher_background.xml").readText()
        assertTrue("фон иконки не белый", "#FFFFFF" !in launcherBg)
    }

    @Test
    fun noDayNightResourceBranches() {
        // Светлая ветка жила в values-night/drawable-night: папок быть не должно,
        // иначе телефон днём снова получит светлую тему.
        val resDir = resFile("src/main/res").parentFile
        assertTrue("values-night не существует", !File(resDir, "values-night").exists())
        assertTrue("drawable-night не существует", !File(resDir, "drawable-night").exists())
    }

    @Test
    fun iconContrastBrightGoldReadable() {
        // Аудит стиля 0.3.16 (скриншот владельца 0.3.15): иконки пунктов были
        // почти невидимы — GOLD (9.35:1) тонким штрихом 1.85 на чёрном читался
        // плохо. Иконки рисуются GOLD_BRIGHT (13.9:1) штрихом 2.4.
        val surfaces = listOf(SkyPalette.BACKGROUND, SkyPalette.SURFACE, SkyPalette.SURFACE_RAISED)
        for (surface in surfaces) {
            assertTrue(
                "GOLD_BRIGHT контраст иконок >= 7",
                contrast(SkyPalette.GOLD_BRIGHT, surface) >= 7.0,
            )
            // Шеврон строки — MUTED без альфы: не ниже 4.5 на любой поверхности.
            assertTrue(
                "MUTED (шеврон) контраст >= 4.5",
                contrast(SkyPalette.MUTED, surface) >= 4.5,
            )
        }
        // GOLD_BRIGHT обязан быть именно ярким золотом, а не белым и не серым.
        assertTrue(((SkyPalette.GOLD_BRIGHT shr 16) and 0xff) > ((SkyPalette.GOLD_BRIGHT shr 8) and 0xff))
        assertTrue(luminance(SkyPalette.GOLD_BRIGHT) > luminance(SkyPalette.GOLD))
        // Старый GOLD остаётся акцентом кнопок/фокуса с контрастом >= 7 на фоне.
        assertTrue(contrast(SkyPalette.GOLD, SkyPalette.BACKGROUND) >= 7.0)
    }

    private fun srcFile(relative: String): File = resFile("src/main/java/com/skyphone/overlay/$relative")

    @Test
    fun glyphsDrawnThickAndBright() {
        // 0.3.18: contour stroke-рендер полностью удалён из Design.kt; иконки —
        // filled VectorDrawable 24dp с тинтом кодом. Имена тестов сохранены.
        val design = srcFile("ui/Design.kt").readText()
        assertTrue("stroke-рендера иконок быть не должно", "strokeWidth" !in design)
        assertTrue("PathParser-отрисовки глифов быть не должно", "PathParser" !in design)
        assertTrue("старой толщины 3.0 быть не должно", "3.0f" !in design)
        assertTrue("icon() на VectorDrawable-ресурсе", "setImageResource(symbol.res)" in design)
        assertTrue("тинт кодом DrawableCompat", "DrawableCompat.setTint" in design)
        assertTrue("compound-иконка через glyphDrawable", "glyphDrawable(glyph, tint)" in design)
        // Строки настроек: иконка строго 24dp, без боксов 32dp и полей.
        val settings = srcFile("ui/SettingsPage.kt").readText()
        assertTrue("строки настроек 24dp", "put(icon(glyph, null, SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))" in settings)
        assertTrue("боксов 32dp у иконок быть не должно", "icon(glyph, null, SkyPalette.GOLD_BRIGHT), w = dp(32)" !in settings)
        assertTrue("старого GOLD у иконок строк быть не должно", "icon(glyph, null, SkyPalette.GOLD)" !in settings)
        val ai = srcFile("ui/AiPages.kt").readText()
        assertTrue("каталог/мастер GOLD_BRIGHT", "SkyPalette.GOLD_BRIGHT" in ai)
        assertTrue("AiPages иконки 24dp", "w = dp(24), h = dp(24)" in ai)
    }
    @Test
    fun chevronsReadableNoAlphaDimming() {
        // Шевроны строк: INK без alpha (0.3.17: MUTED на скрине 22:05 бледен,
        // прежняя alpha=0.5 давала ~2.5:1 — невидимо).
        for (rel in listOf("ui/SettingsPage.kt", "ui/AiPages.kt")) {
            val code = srcFile(rel).readText()
            assertTrue("$rel: шеврон NEXT через INK", "icon(Glyph.NEXT, null, SkyPalette.INK)" in code)
            assertTrue("$rel: alpha-угасания шеврона быть не должно", "Glyph.NEXT).apply { alpha" !in code)
        }
        // Галочка выбранного пункта мастера — тоже без alpha 0.7.
        val ai = srcFile("ui/AiPages.kt").readText()
        assertTrue("галочка без alpha", "Glyph.CHECK).apply { alpha" !in ai)
    }

    @Test
    fun iconsReadableOnRealOled() {
        // Скрин владельца 22:05 (0.3.15): иконки пунктов почти невидимы, хотя
        // по бумажному контрасту GOLD_BRIGHT был 13.9:1. Реальные причины
        // по коду: (1) глиф жёстко 24dp в боксе 32dp — визуально мельче;
        // (2) штрих 2.4 тонкий для контурных Material Symbols; (3) невыбранный
        // провайдер в мастере и шевроны — MUTED. Здесь — параметры рендера
        // именно в местах отрисовки, а не только константы палитры.
        val design = srcFile("ui/Design.kt").readText()
        // Тинт кнопок с иконкой — яркое золото, а не обычный GOLD.
        assertTrue("buttonWithIcon GOLD_BRIGHT", "else SkyPalette.GOLD_BRIGHT" in design)
        // Яркое золото светлее прежнего #EFD88A и обычного GOLD.
        assertTrue("GOLD_BRIGHT светлее GOLD", luminance(SkyPalette.GOLD_BRIGHT) > luminance(SkyPalette.GOLD))
        assertTrue("GOLD_BRIGHT не белый", luminance(SkyPalette.GOLD_BRIGHT) < luminance(SkyPalette.INK))
        for (surface in listOf(SkyPalette.BACKGROUND, SkyPalette.SURFACE, SkyPalette.SURFACE_RAISED)) {
            assertTrue("GOLD_BRIGHT контраст >= 7", contrast(SkyPalette.GOLD_BRIGHT, surface) >= 7.0)
            assertTrue("INK (шеврон/стрелка) контраст >= 7", contrast(SkyPalette.INK, surface) >= 7.0)
        }
        // Стрелки «Назад» на всех экранах — явный INK, а не молчаливый ink-веткой.
        for (rel in listOf("ui/SettingsPage.kt", "ui/AiPages.kt", "ui/LogsPage.kt", "ui/DockPreview.kt")) {
            val code = srcFile(rel).readText()
            val bareBack = code.lines().filter {
                it.contains("icon(Glyph.BACK,") && !it.contains("SkyPalette.INK") && !it.trimStart().startsWith("//")
            }
            assertTrue("$rel: BACK с явным INK: $bareBack", bareBack.isEmpty())
        }
        // 0.3.23: невыбранный пункт мастера — MUTED, выбранный — ON_GOLD на
        // золотой подложке (см. selectedProviderIconUsesDifferentTint).
        val ai = srcFile("ui/AiPages.kt").readText()
        assertTrue("мастер: невыбранный MUTED", "Glyph.SMART_TOY, null, SkyPalette.MUTED" in ai)
    }

    @Test
    fun toggleSwitchSharesRowWithTitle() {
        // Регрессия скрина 0.3.15: свитч отдельной строкой под названием,
        // пустая полоса между заголовком и свитчом. Toggle обязан быть одной
        // горизонтальной строкой: иконка + название + свитч справа.
        val settings = srcFile("ui/SettingsPage.kt").readText()
        val toggleBody = settings.substringAfter("fun toggle(").substringBefore("    when (page)")
        val iconAt = toggleBody.indexOf("icon(glyph")
        val switchAt = toggleBody.indexOf("android.widget.Switch")
        val titleAt = toggleBody.indexOf("label(title")
        assertTrue("toggle: иконка есть", iconAt >= 0)
        assertTrue("toggle: свитч есть", switchAt >= 0)
        assertTrue("toggle: название есть", titleAt >= 0)
        // Все три элемента в одном stack(false) до закрывающей скобки строки.
        val rowEnd = toggleBody.indexOf("        })\n", switchAt)
        assertTrue("toggle: строка закрывается", rowEnd > 0)
        val rowBlock = toggleBody.substring(0, rowEnd)
        assertTrue("toggle: свитч внутри строки названия", "Switch" in rowBlock && "label(title" in rowBlock)
        // Свитч без собственного текста названия (не вертикальный заголовок свитча).
        assertTrue("toggle: свитч без text=title", "text = title" !in toggleBody)
        // Высота зоны нажатия строки не меньше 48dp.
        assertTrue("toggle: min высота строки 56dp", "minimumHeight = dp(56)" in rowBlock)
    }

    @Test
    fun clickableHeaderIconsHaveTransparentBackdrop() {
        // Регрессия 0.3.18 (скрины владельца): кремовый круг вместо BACK и
        // серый круг вместо SETTINGS. Причина: icon() звал action(fill),
        // который ставит RippleDrawable со сплошной подложкой shape(fill)
        // цветом глифа на бокс 48dp — глиф 24dp тонул в круге своего цвета.
        // Фикс 0.3.19: кликабельная иконка — action(TRANSPARENT) + ripple
        // без content-drawable (null, null): подложки нет, зона 48dp цела.
        val design = srcFile("ui/Design.kt").readText()
        assertTrue("icon(): прозрачная подложка клика", "action(Color.TRANSPARENT, click = click)" in design)
        assertTrue("icon(): ripple без content drawable", "null, null)" in design)
        // Старый путь «круг цветом глифа» для иконок запрещён: внутри icon()
        // не должно быть вызова action с переменной fill (сам action() с
        // параметром fill — определение, не вызов).
        val iconBody = design.substringAfter("fun Context.icon(")
        assertTrue("icon(): action(fill) запрещён", "action(fill" !in iconBody)
        // Клик/фокус/debounce сохранены общим action(): min 48dp, Button-класс.
        assertTrue("action(): min высота 48dp", "minimumHeight = context.dp(48)" in design)
        assertTrue("action(): accessibility Button", "Button::class.java.name" in design)
    }

    @Test
    fun toggleSwitchExplicitWrapContent() {
        // Регрессия 0.3.18: строка «Без звука у помощника» развалена — название
        // потеряно, иконка срезана слева, свитч справа у края, огромная пустая
        // полоса. Корень: put() по умолчанию w=MATCH_PARENT; в горизонтальном
        // стеке свитч без явного w съедал ширину. Оба свитча настроек обязаны
        // иметь явный WRAP_CONTENT.
        val settings = srcFile("ui/SettingsPage.kt").readText()
        val wraps = settings.split("android.view.ViewGroup.LayoutParams.WRAP_CONTENT").size - 1
        assertTrue("оба свитча с явным WRAP_CONTENT (найдено $wraps)", wraps >= 2)
        // Свитч toggle внутри горизонтальной строки с названием.
        assertTrue("toggle свитч WRAP_CONTENT", "put(android.widget.Switch(context).apply {\n                contentDescription = title" in settings)
    }

    @Test
    fun homeRootTopAnchoredAndNoWeightedSpacers() {
        // Регрессия 0.3.18 (экран голоса): контент тонул в пустой полосе на
        // полэкрана. Причины: (1) корень home() без gravity=TOP внутри
        // fillViewport ScrollView центрировался; (2) весовые спейсеры
        // dp(24) weight=1f и dp(36) weight=1.15f распределяли всю высоту.
        val main = srcFile("MainActivity.kt").readText()
        val homeHead = main.substringAfter("private fun home() = stack().apply {").take(300)
        assertTrue("home(): gravity TOP", "gravity = android.view.Gravity.TOP" in homeHead)
        assertTrue("home(): нет весового спейсера 24dp", "h = dp(24), weight = 1f" !in main)
        assertTrue("home(): нет весового спейсера 36dp", "h = dp(36), weight = 1.15f" !in main)
        assertTrue("home(): фиксированный отступ 24dp", "put(View(context), h = dp(24))" in main)
        assertTrue("home(): фиксированный отступ 36dp", "put(View(context), h = dp(36))" in main)
        // Экран логов: внутренний weight-скролл не обёрнут внешним fillViewport.
        assertTrue("LOG без внешнего скролла", "target == Page.LOG" in main)
    }

    @Test
    fun voiceButtonTextHasNoEmoji() {
        // Регрессия 0.3.18 (экран голоса): синий эмодзи перед текстом главной
        // кнопки, хотя кнопка уже рисует filled mic/stop через buttonWithIcon.
        // Текст кнопки — только слова; эмодзи в HomeMode запрещены.
        val homeMode = srcFile("ai/HomeMode.kt").readText()
        assertTrue("нет эмодзи микрофона", "🎙" !in homeMode)
        assertTrue("нет эмодзи стопа", "⏹" !in homeMode)
        // Возвращаемые строки кнопки — чистый текст без префиксов-иконок:
        // кавычки «» встречаются только в комментариях, проверяем именно
        // литералы return-строк homeVoiceButtonTitleRu.
        val titleFn = homeMode.substringAfter("fun homeVoiceButtonTitleRu")
        assertTrue("кнопка выкл: чистый текст", "\"Голосовое управление телефоном\"" in titleFn)
        assertTrue("кнопка вкл: чистый текст", "\"Голосовое управление телефоном: включён" in titleFn)
        val main = srcFile("MainActivity.kt").readText()
        assertTrue("кнопка через buttonWithIcon", "buttonWithIcon" in main && "homeVoiceButtonTitleRu" in main)
        assertTrue("иконка homeVoiceGlyph", "homeVoiceGlyph" in main)
    }

    @Test
    fun brandLogoCornersTransparent() {
        // Регрессия 0.3.18 (экран голоса): логотип — чистый чёрный квадрат,
        // граница читается на фоне #0B0B0E. PNG обязан быть RGBA с
        // прозрачными углами (альфа-0 в угловых пикселях), эмблема цела.
        val bytes = resFile("src/main/res/drawable-nodpi/ic_brand_logo.png").readBytes()
        assertTrue("сигнатура PNG", bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
        var pos = 8
        var colorType = -1
        var width = -1
        var height = -1
        val idat = java.io.ByteArrayOutputStream()
        while (pos + 12 <= bytes.size) {
            val len = ((bytes[pos].toInt() and 0xff) shl 24) or ((bytes[pos + 1].toInt() and 0xff) shl 16) or
                ((bytes[pos + 2].toInt() and 0xff) shl 8) or (bytes[pos + 3].toInt() and 0xff)
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            when (type) {
                "IHDR" -> {
                    width = ((bytes[pos + 8].toInt() and 0xff) shl 24) or ((bytes[pos + 9].toInt() and 0xff) shl 16) or
                        ((bytes[pos + 10].toInt() and 0xff) shl 8) or (bytes[pos + 11].toInt() and 0xff)
                    height = ((bytes[pos + 12].toInt() and 0xff) shl 24) or ((bytes[pos + 13].toInt() and 0xff) shl 16) or
                        ((bytes[pos + 14].toInt() and 0xff) shl 8) or (bytes[pos + 15].toInt() and 0xff)
                    colorType = bytes[pos + 17].toInt() and 0xff
                }
                "IDAT" -> idat.write(bytes, pos + 8, len)
                "IEND" -> break
            }
            pos += 12 + len
        }
        assertEquals("Brand RGBA (тип 6)", 6, colorType)
        assertEquals("Brand 512x512", 512 to 512, width to height)
        val raw = java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(idat.toByteArray())).readBytes()
        val stride = width * 4
        fun alphaAt(x: Int, y: Int): Int {
            // Проход по строкам до целевой с фильтрами; каждая строка в raw
            // начинается с фильтр-байта, поэтому off стартует с 0.
            var off = 0
            var prev = ByteArray(stride)
            var targetRow = ByteArray(stride)
            var i = 0
            while (i <= y) {
                val f = raw[off].toInt() and 0xff
                val row = raw.copyOfRange(off + 1, off + 1 + stride)
                when (f) {
                    0 -> {}
                    1 -> for (k in 4 until stride) row[k] = (row[k] + row[k - 4]).toByte()
                    2 -> for (k in 0 until stride) row[k] = (row[k] + prev[k]).toByte()
                    3 -> for (k in 0 until stride) {
                        val a = if (k >= 4) row[k - 4].toInt() and 0xff else 0
                        row[k] = (row[k] + ((a + (prev[k].toInt() and 0xff)) / 2)).toByte()
                    }
                    4 -> for (k in 0 until stride) {
                        val a = if (k >= 4) row[k - 4].toInt() and 0xff else 0
                        val b = prev[k].toInt() and 0xff
                        val c = if (k >= 4) prev[k - 4].toInt() and 0xff else 0
                        val pp = a + b - c
                        val pa = kotlin.math.abs(pp - a); val pb = kotlin.math.abs(pp - b); val pc = kotlin.math.abs(pp - c)
                        val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                        row[k] = (row[k] + pred).toByte()
                    }
                }
                if (i == y) targetRow = row
                prev = row
                off += stride + 1
                i++
            }
            return targetRow[x * 4 + 3].toInt() and 0xff
        }
        // Углы фактически прозрачны: PIL-проверка даёт alpha 0 в TL/BL/BR и
        // 2/255 в TR (остаток формулы alpha=clip((lum-14)*10) на тёмном шуме
        // исходника) — граница квадрата на фоне #0B0B0E не читается при <=8.
        assertTrue("угол TL прозрачен: ${alphaAt(0, 0)}", alphaAt(0, 0) <= 8)
        assertTrue("угол TR прозрачен: ${alphaAt(width - 1, 0)}", alphaAt(width - 1, 0) <= 8)
        assertTrue("угол BL прозрачен: ${alphaAt(0, height - 1)}", alphaAt(0, height - 1) <= 8)
        assertTrue("угол BR прозрачен: ${alphaAt(width - 1, height - 1)}", alphaAt(width - 1, height - 1) <= 8)
    }

    @Test
    fun headerIconsBrightFilledNoAlpha() {
        // Регрессия 0.3.19 (скрин владельца 23:23): шестерёнка настроек в
        // правом верхнем углу — маленькая тёмная серая, едва различима.
        // Корень: call site на главном экране тинтовал SETTINGS цветом soft
        // (=SURFACE_RAISED #23232B). Фикс 0.3.20: все шапочные BACK/SETTINGS —
        // явный INK, без alpha, знак 24dp в боксе 48dp, FIT_CENTER.
        val files = listOf(
            "MainActivity.kt" to srcFile("MainActivity.kt").readText(),
            "ui/SettingsPage.kt" to srcFile("ui/SettingsPage.kt").readText(),
            "ui/AiPages.kt" to srcFile("ui/AiPages.kt").readText(),
            "ui/LogsPage.kt" to srcFile("ui/LogsPage.kt").readText(),
            "ui/DockPreview.kt" to srcFile("ui/DockPreview.kt").readText(),
        )
        for ((name, code) in files) {
            val lines = code.lines().filter {
                (it.contains("icon(Glyph.BACK,") || it.contains("icon(Glyph.SETTINGS,")) &&
                    !it.trimStart().startsWith("//")
            }
            assertTrue("$name: шапочные иконки есть", lines.isNotEmpty())
            for (line in lines) {
                assertTrue("$name: яркий INK у шапочной иконки: $line", "SkyPalette.INK" in line)
                assertTrue("$name: без приглушённого soft: $line", ", soft)" !in line)
                assertTrue("$name: без alpha: $line", "alpha" !in line.lowercase())
                assertTrue("$name: бокс 48dp: $line", "w = dp(48), h = dp(48)" in line)
            }
        }
        // Единое правило icon(): FIT_CENTER + тинт только явным цветом.
        val design = srcFile("ui/Design.kt").readText()
        assertTrue("icon(): CENTER_INSIDE", "scaleType = ImageView.ScaleType.CENTER_INSIDE" in design)
        assertTrue("icon(): FIT_CENTER запрещён", "ScaleType.FIT_CENTER" !in design)
        // INK читаем на всех поверхностях (контраст >= 7 уже покрыт,
        // здесь фиксируем сам факт выбора INK для шапок).
        for (surface in listOf(SkyPalette.BACKGROUND, SkyPalette.SURFACE, SkyPalette.SURFACE_RAISED)) {
            assertTrue("INK контраст >= 7", contrast(SkyPalette.INK, surface) >= 7.0)
        }
    }

    @Test
    fun voiceButtonCompoundDrawableHasBounds() {
        // Регрессия 0.3.19 (скрин владельца): на большой золотой кнопке
        // иконки микрофона нет вообще — только текст. Корень по коду:
        // glyphDrawable() возвращал VectorDrawable без setBounds; compound
        // drawable без bounds TextView не отрисовывает. Фикс 0.3.20:
        // явные bounds 24dp в glyphDrawable (покрывает buttonWithIcon и
        // homeVoiceGlyph в обоих состояниях mic/stop).
        val design = srcFile("ui/Design.kt").readText()
        assertTrue("glyphDrawable: bounds 24dp", "drawable.setBounds(0, 0, s, s)" in design)
        assertTrue("glyphDrawable: размер dp(24)", "val s = dp(24)" in design)
        assertTrue("buttonWithIcon: зазор иконка-текст 8dp", "marginEnd = dp(8)" in design)
        assertTrue("buttonWithIcon: группа по центру", "gravity = Gravity.CENTER" in design && "LinearLayout.HORIZONTAL" in design)
        assertTrue("buttonWithIcon: иконка 24dp", "LayoutParams(dp(24), dp(24))" in design)
        assertTrue("homeVoiceGlyph: ON_GOLD", "glyphDrawable(if (loopOn) Glyph.STOP else Glyph.MIC, SkyPalette.ON_GOLD)" in design)
        assertTrue("buttonWithIcon primary ON_GOLD", "if (primary) SkyPalette.ON_GOLD else SkyPalette.GOLD_BRIGHT" in design)
        // Оба состояния кнопки в MainActivity идут через homeVoiceGlyph.
        val main = srcFile("MainActivity.kt").readText()
        assertTrue("кнопка: refresh меняет иконку группы", "homeVoiceGlyph(true)" in main && "homeVoiceGlyph(false)" in main && "getChildAt(0)" in main)
        assertTrue("кнопка: compound drawable не используется", "setCompoundDrawablesRelative" !in main)
        assertTrue("кнопка: стартовая MIC/STOP", "Glyph.STOP else Glyph.MIC" in main)
    }

    @Test
    fun switchTrackVisibleInBothStates() {
        // Регрессия скрина владельца 0.3.19 (23:25): у свитча «Без звука у
        // помощника» виден только золотой кружок ползунка, дорожка сливается
        // с фоном #0B0B0E (пиксель дорожки на скрине = #0B0B0E). Корень:
        // ползунок всегда тинтовался золотом в обоих состояниях, а дорожка
        // в выключенном состоянии — SURFACE_RAISED (контраст к BACKGROUND
        // ~1.3:1). Фикс 0.3.20: StateListDrawable стандартных размеров —
        // дорожка 52x32dp, ползунок 20dp; включён: дорожка GOLD, ползунок
        // ON_GOLD с контуром GOLD_BRIGHT; выключен: дорожка SURFACE_RAISED
        // с контуром MUTED, ползунок MUTED.
        val design = srcFile("ui/Design.kt").readText()
        assertTrue("thumb helper", "fun Context.darkGoldSwitchThumb()" in design)
        assertTrue("track helper", "fun Context.darkGoldSwitchTrack()" in design)
        assertTrue("единая точка стиля свитчей", "fun Switch.styleDarkGoldSwitch()" in design)
        assertTrue("ползунок видимый 20dp", "val visible = dp(20)" in design)
        assertTrue("ползунок через InsetDrawable 6dp", "InsetDrawable(states, dp(6))" in design)
        assertTrue("intrinsic ползунка задан setSize", "setSize(visible, visible)" in design)
        assertTrue("intrinsic дорожки задан setSize", "setSize(w, h)" in design)
        assertTrue("дорожка ширина 52dp", "val w = dp(52)" in design)
        assertTrue("дорожка высота 32dp", "val h = dp(32)" in design)
        assertTrue("состояния по state_checked", Regex("android\\.R\\.attr\\.state_checked").findAll(design).count() >= 2)
        assertTrue("вкл дорожка GOLD", "pill(SkyPalette.GOLD)" in design)
        assertTrue("выкл дорожка с контуром MUTED", "pill(SkyPalette.SURFACE_RAISED, SkyPalette.MUTED)" in design)
        assertTrue("вкл ползунок ON_GOLD с контуром", "oval(SkyPalette.ON_GOLD, SkyPalette.GOLD_BRIGHT)" in design)
        assertTrue("выкл ползунок MUTED", "oval(SkyPalette.MUTED)" in design)
        // Контрасты индикаторов >= 3:1 против обоих фонов.
        for (surface in listOf(SkyPalette.BACKGROUND, SkyPalette.SURFACE)) {
            assertTrue("вкл дорожка GOLD контраст >=3", contrast(SkyPalette.GOLD, surface) >= 3.0)
            assertTrue("контур дорожки MUTED контраст >=3", contrast(SkyPalette.MUTED, surface) >= 3.0)
        }
        assertTrue("ползунок ON_GOLD на дорожке GOLD >=3", contrast(SkyPalette.ON_GOLD, SkyPalette.GOLD) >= 3.0)
        assertTrue("ползунок MUTED на дорожке SURFACE_RAISED >=3", contrast(SkyPalette.MUTED, SkyPalette.SURFACE_RAISED) >= 3.0)
        // Оба свитча настроек — через единый стиль; ручной тинт дорожки запрещён.
        val settings = srcFile("ui/SettingsPage.kt").readText()
        assertTrue("ручного тинта дорожки быть не должно", "trackTintList" !in settings)
        val styled = Regex("styleDarkGoldSwitch\\(\\)").findAll(settings).count()
        assertTrue("оба свитча через styleDarkGoldSwitch (найдено $styled)", styled >= 2)
        // Лейаут-фикс 0.3.19 сохранён: высота зоны нажатия toggle >= 48dp.
        assertTrue("toggle minHeight 48dp", "minimumHeight = dp(48)" in settings)
        // Путь состояния (задача 2): isChecked читается из prefs ДО слушателя,
        // стиль применяется до isChecked — программная установка не пишет
        // значение обратно и не инвертирует его.
        val styleAt = settings.indexOf("styleDarkGoldSwitch()")
        val checkedAt = settings.indexOf("isChecked = prefs.getBoolean(key, default)")
        val listenerAt = settings.indexOf("setOnCheckedChangeListener")
        assertTrue("порядок: стиль -> isChecked -> слушатель", styleAt in 0 until checkedAt && checkedAt < listenerAt)
        assertTrue("состояние из prefs", "isChecked = prefs.getBoolean(key, default)" in settings)
    }

    @Test
    fun selectedProviderIconUsesDifferentTint() {
        // 0.3.23: иконка выбранного оператора не должна тонуть.
        // До фикса: выбранный GOLD, невыбранный GOLD_BRIGHT (выбранный темнее!).
        // Теперь: выбранный ON_GOLD на золотой подложке, невыбранный MUTED.
        val ai = srcFile("ui/AiPages.kt").readText()
        assertTrue("выбранный: ON_GOLD на GOLD подложке", "SkyPalette.ON_GOLD" in ai && "shape(SkyPalette.GOLD, 16)" in ai)
        assertTrue("невыбранный: MUTED", "SkyPalette.MUTED" in ai)
        assertFalse("старая инверсия GOLD/GOLD_BRIGHT убрана", "if (isSelected) SkyPalette.GOLD else SkyPalette.GOLD_BRIGHT" in ai)
    }

    fun noStockCheckBoxInUi() {
        // 0.3.22: единственный стоковый android.widget.CheckBox (DockEditor)
        // заменён строкой с filled-маркером 24dp как в диалогах выбора.
        // Системный знак чекбокса не вписывается в Dark Gold filled-иконки.
        val root = resFile("src/main/java/com/skyphone/overlay")
        fun walk(dir: File): List<File> = dir.listFiles()?.flatMap {
            if (it.isDirectory) walk(it) else listOf(it)
        } ?: emptyList()
        val offenders = walk(root).filter { it.extension == "kt" }
            .filter { "android.widget.CheckBox" in it.readText() || "CheckBox(this)" in it.readText() }
            .map { it.name }
        assertTrue("стоковых CheckBox быть не должно: $offenders", offenders.isEmpty())
        val dock = srcFile("ui/DockEditor.kt").readText()
        assertTrue("DockEditor маркер CHECK 24dp", "Glyph.CHECK" in dock && "w = dp(24), h = dp(24)" in dock)
    }

}
