package com.skyphone.overlay.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.ImageView
import com.skyphone.overlay.R

/**
 * Фирменный логотип Skynet в приложении — картинка владельца
 * (drawable-nodpi/ic_brand_logo.png, 512x512: золотая эмблема
 * «телефон с звуковой волной» на чёрном фоне).
 *
 * Показывается через FIT_CENTER с фиксированным соотношением 1:1:
 * картинка никогда не растягивается под контейнер и не обрезается,
 * лишнее место остаётся фоном. Раньше здесь рисовался векторный знак
 * оригинала (Brand-дуги) — заменён по требованию владельца (0.3.15).
 * Маленькая иконка уведомлений (mark.xml) при этом остаётся монохромной:
 * полноцветную картинку туда ставить нельзя, её тинтит система.
 */
class Brand @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    @Suppress("UNUSED_PARAMETER") intro: Boolean = false,
) : ImageView(context, attrs, defStyleAttr) {

    init {
        setImageResource(R.drawable.ic_brand_logo)
        scaleType = ScaleType.FIT_CENTER
        adjustViewBounds = true
        contentDescription = null
        // квадратное соотношение сторон: FIT не даст растянуть картинку
        minimumWidth = 1
        minimumHeight = 1
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Принудительно 1:1 по меньшему ограничению — без растягивания.
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val side = when {
            wMode == MeasureSpec.UNSPECIFIED && hMode == MeasureSpec.UNSPECIFIED -> suggestedMinimumWidth
            wMode == MeasureSpec.UNSPECIFIED -> h
            hMode == MeasureSpec.UNSPECIFIED -> w
            else -> minOf(w, h)
        }
        val spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
        super.onMeasure(spec, spec)
    }
}
