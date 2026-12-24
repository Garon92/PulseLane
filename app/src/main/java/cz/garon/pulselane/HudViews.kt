package cz.garon.pulselane

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import cz.garon.pulselane.core.TapGame
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Task 8.6: the stage as a ring in the game's top bar: one arc per stage, the stages played lit, the current one as far
 * as the song has come through it, its number inside. Drawing allocates nothing; a new value only redraws the ring.
 */
internal class StageRing(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-black", Typeface.NORMAL); textAlign = Paint.Align.CENTER }
    private val box = RectF()
    private val d = resources.displayMetrics.density
    private val caption = context.getString(R.string.stage).uppercase()
    private val accents = AppLook.Field.STAGE_ACCENTS
    private val numbers = Array(9) { (it + 1).toString() }
    private var stage = -1
    private var count = 5
    private var progress = 0f

    init { contentDescription = context.getString(R.string.stage) }

    /** [stage] from 0 (-1 before the song starts) of [count], [progress] through it from 0 to 1. */
    fun show(stage: Int, count: Int, progress: Float) {
        if (stage == this.stage && count == this.count && abs(progress - this.progress) < .004f) return
        if (stage != this.stage || count != this.count) contentDescription = if (stage < 0) context.getString(R.string.stage) else context.getString(R.string.stage_of, (stage + 1).toString(), count.toString())
        this.stage = stage
        this.count = count.coerceIn(1, numbers.size)
        this.progress = progress.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val stroke = 3f * d
        val size = min(width, height).toFloat()
        box.set((width - size) / 2 + stroke, (height - size) / 2 + stroke, (width + size) / 2 - stroke, (height + size) / 2 - stroke)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = stroke
        ink.strokeCap = Paint.Cap.ROUND
        val step = 360f / count
        val gap = if (count > 1) 13f else 0f
        for (k in 0 until count) {
            val start = -90f + k * step + gap / 2
            ink.color = AppLook.Hud.RING_TRACK
            c.drawArc(box, start, step - gap, false, ink)
            val fill = when { k < stage -> 1f; k == stage -> progress; else -> 0f }
            if (fill > 0f) {
                ink.color = accents[k % accents.size]
                c.drawArc(box, start, (step - gap) * fill, false, ink)
            }
        }
        ink.style = Paint.Style.FILL
        ink.color = MainActivity.MUTED
        ink.textSize = size * .16f
        c.drawText(caption, width / 2f, height / 2f - .09f * size, ink)
        ink.color = if (stage < 0) MainActivity.WHITE else accents[stage % accents.size]
        ink.textSize = size * .34f
        val text = if (stage in numbers.indices) numbers[stage] else "–"
        c.drawText(text, width / 2f, height / 2f + .23f * size, ink)
    }
}

/** One lit segment for each step towards the next multiplier. The bar stays full at maximum. */
internal class MeterBar(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gap = resources.displayMetrics.density * 2f
    var progress = 0f
        set(value) { val v = value.coerceIn(0f, 1f); if (field != v) { field = v; invalidate() } }

    override fun onDraw(c: Canvas) {
        val steps = TapGame.MULTIPLIER_STEP
        val pitch = (width + gap) / steps
        val radius = height / 3f
        val lit = (progress * steps).roundToInt()
        for (i in 0 until steps) {
            ink.color = if (i < lit) AppLook.Palette.LIME else AppLook.Hud.METER_TRACK
            c.drawRoundRect(i * pitch, 0f, (i + 1) * pitch - gap, height.toFloat(), radius, radius, ink)
        }
    }
}
