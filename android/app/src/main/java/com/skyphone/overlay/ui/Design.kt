package com.skyphone.overlay.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import android.graphics.drawable.Drawable
import kotlin.math.roundToInt

import android.app.AlertDialog
import com.skyphone.overlay.R

/**
 * Единый стиль всех окон приложения: Dark Gold UI — глубокий чёрный фон,
 * тёмные поверхности, золотой акцент, светлый тёплый текст (тема
 * Theme.Skyphone.Dialog, res/values/themes.xml). Светлой ветки темы больше
 * нет ни в ресурсах, ни здесь: приложение всегда тёмное независимо от
 * системного night mode. Все диалоги обязаны показываться только через
 * этот хелпер.
 */
/**
 * Реестр открытых sky-диалогов (0.3.24, аудит зоны E D-01): системный
 * «назад» закрывает верхний диалог первым, до навигации по экранам.
 * Раньше в MainActivity.dockDialog регистрировались только DockEditor/
 * DockPreview; обычные skyDialog системный back своим путём не закрывал
 * (порядок predictive-back PRIORITY_OVERLAY vs собственного back окна
 * Dialog на разных Android не гарантирован).
 */
object ActiveSkyDialogs {
    private val stack = ArrayDeque<android.app.Dialog>()

    @Synchronized
    fun register(dialog: android.app.Dialog) {
        if (dialog !in stack) stack.addLast(dialog)
    }

    @Synchronized
    fun unregister(dialog: android.app.Dialog) {
        stack.remove(dialog)
    }

    /** Верхний показываемый диалог или null; закрытые на лету выбрасываются. */
    @Synchronized
    fun topShowing(): android.app.Dialog? {
        while (stack.isNotEmpty()) {
            val top = stack.last()
            if (top.isShowing) return top
            stack.removeLast()
        }
        return null
    }

    @Synchronized
    fun clear() = stack.clear()
}

fun AlertDialog.Builder.showSky(): AlertDialog {
    val dialog = create()
    dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
    // Регистрация для системного «назад» (E D-01): диалог закроется первым
    // шагом, экран под ним не сменится. Свой OnDismissListener здесь НЕ
    // ставим: AlertDialog хранит один listener, и DockEditor ставит свой
    // (dockDialog=null) уже после showSky — перезапись сломала бы его
    // очистку. Закрытые диалоги реестр выбрасывает сам в topShowing()
    // по isShowing==false.
    ActiveSkyDialogs.register(dialog)
    dialog.show()
    return dialog
}

/** Билдер диалога сразу с темой приложения — единая точка применения темы. */
fun skyDialogBuilder(context: Context): AlertDialog.Builder =
    AlertDialog.Builder(context, R.style.Theme_Skyphone_Dialog)

fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()

/**
 * Dark Gold палитра — единственное место с цветами интерфейса (0.3.14).
 * Те же значения продублированы в res/values/themes.xml и drawable диалогов.
 * Контраст: ink на поверхностях 13–16:1, muted 5.8–7.4:1, тёмный текст на
 * золоте 8.7:1 (проверяется тестом SkyPaletteTest).
 */
object SkyPalette {
    /** Глубокий чёрный фон приложения. */
    val BACKGROUND = 0xff0B0B0E.toInt()
    /** Основная тёмная поверхность (карточки, диалоги, поля). */
    val SURFACE = 0xff17171D.toInt()
    /** Приподнятая поверхность (поля ввода, вторичные кнопки, ripple-маска). */
    val SURFACE_RAISED = 0xff23232B.toInt()
    /** Золотой акцент: основные кнопки, выбранный вариант, фокус, переключатели. */
    val GOLD = 0xffD4AF37.toInt()
    /** Яркое золото для filled Material-иконок и значимых индикаторов:
     *  сплошной силуэт #F7E7B0 на BACKGROUND/SURFACE даёт контраст >11:1
     *  (0.3.18: контурный stroke-рендер заменён официальными filled-векторами
     *  Material Icons 24dp, Apache-2.0, res/drawable/ic_*.xml). */
    val GOLD_BRIGHT = 0xffF7E7B0.toInt()
    /** Золото темнее — pressed-состояние основных кнопок. */
    val GOLD_PRESSED = 0xffB8941F.toInt()
    /** Тёмный текст на золотых кнопках. */
    val ON_GOLD = 0xff1A1405.toInt()
    /** Основной текст — тёплый светлый. */
    val INK = 0xffF2ECDC.toInt()
    /** Вторичный текст — приглушённый тёпло-серый. */
    val MUTED = 0xffA39E93.toInt()
    /** Разделители и контуры — тёмные с тёплым оттенком. */
    val EDGE = 0xff2B2720.toInt()
    /** Ошибка — приглушённая красная, читаемая на чёрном. */
    val ALERT = 0xffFF9289.toInt()
}

val Context.paper get() = SkyPalette.BACKGROUND
val Context.ink get() = SkyPalette.INK
val Context.muted get() = SkyPalette.MUTED
val Context.soft get() = SkyPalette.SURFACE_RAISED
val Context.edge get() = SkyPalette.EDGE
val Context.alert get() = SkyPalette.ALERT
val Context.gold get() = SkyPalette.GOLD

fun Context.shape(fill: Int, radius: Int = 32, border: Boolean = false) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    if (border) setStroke(dp(1), edge)
}

fun View.action(fill: Int = Color.TRANSPARENT, radius: Int = 32, click: () -> Unit) {
    // Ripple: на золотой кнопке — тёмное золото, на тёмной — полупрозрачное золото.
    val ripple = if (fill == SkyPalette.GOLD) SkyPalette.GOLD_PRESSED
        else (SkyPalette.GOLD and 0xffffff) or 0x33000000
    background = RippleDrawable(ColorStateList.valueOf((ripple and 0xffffff) or 0x28000000),
        context.shape(fill, radius), context.shape(SkyPalette.SURFACE_RAISED, radius))
    isFocusable = true
    minimumHeight = context.dp(48)
    minimumWidth = context.dp(48)
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
        }
    }
    var last = -500L
    setOnClickListener {
        val now = SystemClock.elapsedRealtime()
        if (now - last >= 400) {
            last = now
            click()
        }
    }
}

fun Context.label(copy: String, sp: Int = 16, color: Int = ink, bold: Boolean = false) =
    TextView(this).apply {
        text = copy
        textSize = sp.toFloat()
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
    }

fun Context.button(copy: String, primary: Boolean = false, click: () -> Unit) =
    label(copy, 17, if (primary) SkyPalette.ON_GOLD else ink, true).apply {
        action(if (primary) SkyPalette.GOLD else SkyPalette.SURFACE, click = click)
        // Secondary: контур внутри ripple, иначе shape() затирал RippleDrawable
        // от action() и кнопка теряла ripple (прежний баг порядка).
        if (!primary) background = RippleDrawable(
            ColorStateList.valueOf((SkyPalette.GOLD and 0xffffff) or 0x28000000),
            shape(SkyPalette.SURFACE, 32, border = true),
            shape(SkyPalette.SURFACE_RAISED, 32))
        minimumHeight = dp(56)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

/**
 * Кнопка с filled Material-иконкой слева от текста (строка кнопки остаётся
 * одним кликабельным TextView: иконка — декоративный вектор внутри,
 * contentDescription не дублирует текст кнопки). Тинт: primary — тёмный на
 * золоте, иначе яркое золото. Иконка — официальный filled VectorDrawable
 * 24dp (res/drawable/ic_*.xml, тинт задаётся кодом), без stroke-отрисовки.
 */
fun Context.buttonWithIcon(
    glyph: Glyph,
    copy: String,
    primary: Boolean = false,
    click: () -> Unit,
): View {
    // Фикс скрина 0.3.20: compound drawable на TextView с gravity=CENTER
    // рисуется от левого паддинга, а текст центрируется отдельно (Layout
    // ALIGN_CENTER внутри content-области без иконки) — mic прилипал к краю,
    // между иконкой и текстом был разрыв ~50dp. Здесь группа строится явно:
    // горизонтальный LinearLayout с gravity=CENTER: иконка 24dp, зазор 8dp,
    // текст. Клик — на всей кнопке (action на корне), ripple цел.
    val tint = if (primary) SkyPalette.ON_GOLD else SkyPalette.GOLD_BRIGHT
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        val iconView = ImageView(this@buttonWithIcon).apply {
            setImageDrawable(glyphDrawable(glyph, tint))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = null
        }
        addView(iconView, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
            marginEnd = dp(8)
        })
        addView(label(copy, 17, if (primary) SkyPalette.ON_GOLD else ink, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = false
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    return row.apply {
        action(if (primary) SkyPalette.GOLD else SkyPalette.SURFACE, click = click)
        if (!primary) background = RippleDrawable(
            ColorStateList.valueOf((SkyPalette.GOLD and 0xffffff) or 0x28000000),
            shape(SkyPalette.SURFACE, 32, border = true),
            shape(SkyPalette.SURFACE_RAISED, 32))
        minimumHeight = dp(56)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        contentDescription = copy
    }
}

/** Тинтованный filled VectorDrawable 24dp для compound-кнопок. */
fun Context.glyphDrawable(glyph: Glyph, tint: Int): Drawable {
    val drawable = ContextCompat.getDrawable(this, glyph.res)!!.mutate()
    DrawableCompat.setTint(drawable, tint)
    // Явные bounds 24dp: compound drawable без bounds TextView не рисует
    // (на скрине владельца 0.3.19 иконки mic на золотой кнопке не было
    // вообще — только текст). Intrinsic size вектора 24dp не полагаемся.
    val s = dp(24)
    drawable.setBounds(0, 0, s, s)
    return drawable
}

/** Иконка главной кнопки голосового цикла: MIC в покое, STOP когда цикл идёт. */
fun Context.homeVoiceGlyph(loopOn: Boolean): Drawable =
    glyphDrawable(if (loopOn) Glyph.STOP else Glyph.MIC, SkyPalette.ON_GOLD)

/**
 * Стандартный Material Switch в Dark Gold (фикс скринов 0.3.20–0.3.21).
 *
 * Механика android.widget.Switch (AOSP Switch.java): вертикальные bounds
 * ползунка выставляются как switchTop..switchBottom, а высота switch —
 * max(intrinsicHeight(track), intrinsicHeight(thumb)). GradientDrawable
 * после setSize() отдаёт intrinsic -1,-1 (размер хранится только в
 * bounds): в 0.3.20 track давал высоту 0, Switch растягивал thumb на
 * высоту View (WRAP_CONTENT внутри строки 56dp) — ползунок-полукруг на
 * всю высоту дорожки. Плюс ползунок всегда был золотым, а выключенная
 * дорожка без контура сливалась с фоном (1.26:1).
 *
 * Здесь размеры заданы честно: GradientDrawable.setSize() + обёртка
 * InsetDrawable(6dp) для ползунка — его intrinsic 32x32dp при видимом
 * круге 20dp с полями 6dp внутри дорожки; дорожка 52x32dp с явным
 * intrinsic. Состояния переключает сам Switch (state_checked ->
 * setState в drawableStateChanged и анимация позиции ползунка):
 * включён — дорожка GOLD, ползунок ON_GOLD с контуром GOLD_BRIGHT
 * справа; выключен — дорожка SURFACE_RAISED с контуром MUTED, ползунок
 * MUTED слева. Проверено по коду пути настройки: isChecked читается из
 * prefs до слушателя, значение не инвертируется и не сбрасывается.
 */
fun Context.darkGoldSwitchThumb(): Drawable {
    val visible = dp(20)
    val strokePx = dp(2)
    fun oval(fill: Int, stroke: Int = 0): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setSize(visible, visible)
        if (stroke != 0) setStroke(strokePx, stroke)
    }
    val states = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_checked), oval(SkyPalette.ON_GOLD, SkyPalette.GOLD_BRIGHT))
        addState(intArrayOf(), oval(SkyPalette.MUTED))
    }
    // Inset 6dp со всех сторон: intrinsic ползунка 32x32dp = высоте дорожки,
    // видимый круг 20dp всегда целиком внутри дорожки с полями 6dp.
    return InsetDrawable(states, dp(6))
}

fun Context.darkGoldSwitchTrack(): Drawable {
    val w = dp(52)
    val h = dp(32)
    val strokePx = dp(2)
    fun pill(fill: Int, stroke: Int = 0): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = h / 2f
        setColor(fill)
        setSize(w, h)
        if (stroke != 0) setStroke(strokePx, stroke)
    }
    return StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_checked), pill(SkyPalette.GOLD))
        addState(intArrayOf(), pill(SkyPalette.SURFACE_RAISED, SkyPalette.MUTED))
    }
}

/** Единая точка стиля всех Switch приложения. */
fun Switch.styleDarkGoldSwitch() {
    thumbDrawable = context.darkGoldSwitchThumb()
    trackDrawable = context.darkGoldSwitchTrack()
    minimumWidth = context.dp(52)
}

fun Context.stack(vertical: Boolean = true) = LinearLayout(this).apply {
    orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
}

fun LinearLayout.put(child: View, top: Int = 0, w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f) {
    addView(child, LinearLayout.LayoutParams(w, h, weight).apply { topMargin = context.dp(top) })
}

/**
 * Карта смысловых пунктов приложения на официальные filled Material Icons
 * 24dp (Apache-2.0, google/material-design-icons, res/drawable/ic_*.xml).
 * Stroke-paths и самодельный рендер удалены в 0.3.18: каждая запись — только
 * ссылка на VectorDrawable-ресурс с fill-силуэтом, viewport 24x24, тинт кодом.
 * Неиспользуемые ранее SEND/RETRY/CLOUD/TUNE/ERROR в карту не перенесены.
 */
enum class Glyph(@androidx.annotation.DrawableRes val res: Int) {
    SETTINGS(R.drawable.ic_settings),
    BACK(R.drawable.ic_arrow_back),
    NEXT(R.drawable.ic_chevron_right),
    CLOSE(R.drawable.ic_close),
    MIC(R.drawable.ic_mic),
    PLAY(R.drawable.ic_play),
    STOP(R.drawable.ic_stop),
    CHECK(R.drawable.ic_check),
    ACCOUNT(R.drawable.ic_account),
    VOLUME(R.drawable.ic_volume_up),
    VOLUME_OFF(R.drawable.ic_volume_off),
    GRAPHIC_EQ(R.drawable.ic_graphic_eq),
    SMART_TOY(R.drawable.ic_smart_toy),
    PSYCHOLOGY(R.drawable.ic_psychology),
    ROOT(R.drawable.ic_shield),
    EXTENSION(R.drawable.ic_extension),
    SHARE(R.drawable.ic_share),
    PIP(R.drawable.ic_pip),
    REPLAY(R.drawable.ic_replay),
    ACCESSIBILITY(R.drawable.ic_accessibility),
    NOTIFICATIONS(R.drawable.ic_notifications),
    WIFI(R.drawable.ic_wifi),
    SCIENCE(R.drawable.ic_science),
    CAMERA(R.drawable.ic_camera),
    TOUCH(R.drawable.ic_touch),
    ARTICLE(R.drawable.ic_article),
    LOCK(R.drawable.ic_lock),
    PALETTE(R.drawable.ic_palette),
    SHAPE(R.drawable.ic_shapes),
    RESIZE(R.drawable.ic_resize),
    TIMER(R.drawable.ic_timer),
    RESET(R.drawable.ic_reset),
    MENU(R.drawable.ic_menu),
    TEXT(R.drawable.ic_text),
    HIGHLIGHT(R.drawable.ic_highlight),
    OPEN_IN_NEW(R.drawable.ic_open_in_new),
    SUBTITLES(R.drawable.ic_subtitles),
    DOWNLOAD(R.drawable.ic_download),
}

/**
 * Filled Material-иконка 24dp как ImageView с VectorDrawable-ресурсом.
 * Размер строго 24dp (вектор 24dp по центру бокса представления; бокс 48dp у
 * кликабельных BACK/SETTINGS — зона нажатия, не размер знака). Тинт:
 * fill==GOLD — тёмный на золоте; fill==GOLD_BRIGHT или любой иной цвет —
 * сам цвет (INK у шевронов/стрелок, GOLD_BRIGHT у строк, soft у кнопки
 * настроек на главном). Никакого stroke-рендера и alpha-угасания.
 */
fun Context.icon(symbol: Glyph, description: String? = null, fill: Int = Color.TRANSPARENT, click: (() -> Unit)? = null): View =
    ImageView(this).apply {
        setImageResource(symbol.res)
        // CENTER_INSIDE: знак не крупнее intrinsic 24dp и центрируется в
        // боксе любого размера. FIT_CENTER (0.3.20) масштабировал вектор
        // ПОД ВЕСЬ бокс 48dp — на скринах владельца стрелка/шестерёнка
        // раздувались до ~32dp; CENTER (до 0.3.20) не уменьшал знак в
        // маленьких боксах. CENTER_INSIDE даёт ровно 24dp везде.
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val tint = when (fill) {
            SkyPalette.GOLD -> SkyPalette.ON_GOLD
            Color.TRANSPARENT -> ink
            else -> fill
        }
        DrawableCompat.setTint(drawable.mutate(), tint)
        contentDescription = description
        if (click != null) {
            // Прозрачная подложка: сплошной ripple-круг action() на боксе 48dp
            // перекрывал глиф 24dp (скрины владельца 0.3.18: кремовый круг
            // вместо стрелки, серый круг вместо шестерёнки). Зона нажатия —
            // сам бокс 48dp, знак читается поверх прозрачного фона.
            action(Color.TRANSPARENT, click = click)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((SkyPalette.GOLD and 0xffffff) or 0x33000000),
                null, null)
        }
    }
