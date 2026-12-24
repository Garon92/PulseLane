package cz.garon.pulselane

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.Button
import android.util.TypedValue
import kotlin.math.roundToInt

/** Keep the user's text scale as far as each control allows, including when a phone is turned sideways. */
internal fun android.widget.TextView.fitGameLabel(preferredSp: Int, lines: Int = 1) {
    includeFontPadding = false
    maxLines = lines
    val metrics = resources.displayMetrics
    val minPx = (11 * metrics.density).roundToInt()
    val maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, preferredSp.toFloat(), metrics).roundToInt()
    setAutoSizeTextTypeUniformWithConfiguration(minPx, maxOf(minPx + 1, maxPx), 1, TypedValue.COMPLEX_UNIT_PX)
}

internal object StageStyle {
    private fun dp(context: Context, value: Int) = (context.resources.displayMetrics.density * value + .5f).toInt()

    /** Localised colour behind the cover, with the same dark base under every song's controls. */
    fun backdrop(hue: Float, width: Int, height: Int) = GradientDrawable().apply {
        val wide = width > height
        gradientType = GradientDrawable.RADIAL_GRADIENT
        colors = intArrayOf(SleeveCarousel.color(hue, .62f, .43f),
            SleeveCarousel.color((hue + 18) % 360, .52f, .20f), AppLook.Buttons.BACKDROP_END)
        setGradientCenter(if (wide) .27f else .5f, if (wide) .47f else .32f)
        gradientRadius = maxOf(1f, if (wide) width * .49f else maxOf(width * .86f, height * .42f))
    }

    fun button(button: Button, fill: Int, textColor: Int, primary: Boolean = false, outline: Boolean = false, radiusDp: Int = 16) {
        val context = button.context
        val radius = dp(context, radiusDp).toFloat()
        val face = GradientDrawable().apply {
            cornerRadius = radius
            if (primary) {
                orientation = GradientDrawable.Orientation.TL_BR
                colors = AppLook.Buttons.PRIMARY_FACE.copyOf()
            } else {
                setColor(fill)
                if (outline) setStroke(dp(context, 1), AppLook.Buttons.OUTLINE)
            }
        }
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radius }
        val ripple = if (primary) AppLook.Buttons.PRIMARY_RIPPLE else AppLook.Buttons.RIPPLE
        button.background = RippleDrawable(ColorStateList.valueOf(ripple), face, mask)
        button.setPadding(0, 0, 0, 0)
        button.setTextColor(textColor)
        button.typeface = Typeface.create(if (primary) "sans-serif-black" else "sans-serif-medium", Typeface.NORMAL)
        button.letterSpacing = if (primary) .012f else 0f
    }
}
