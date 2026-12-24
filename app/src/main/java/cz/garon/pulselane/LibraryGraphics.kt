package cz.garon.pulselane

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import cz.garon.pulselane.core.Chart
import kotlin.math.max
import kotlin.math.roundToInt

/** The three lanes form a tilted equalizer beside the wordmark. */
internal class PulseMark(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AppLook.Palette.LIME }
    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(width * .5f, height * .5f)
        canvas.skew(-.19f, 0f)
        val u = width / 32f
        fun bar(x: Float, y: Float, h: Float) = canvas.drawRoundRect(
            (x - 3) * u, (y - h) * u, (x + 3) * u, (y + h) * u, 2 * u, 2 * u, ink
        )
        bar(-9f, 1f, 7f)
        bar(0f, 0f, 14f)
        bar(9f, -1f, 9.5f)
        canvas.restore()
    }
}

/** A miniature density plot for the selected map. Each bar covers an equal span of playable time. */
internal class RhythmStrip(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var chart: Chart? = null
    private var bars = IntArray(0)
    private var colors = IntArray(0)
    private var peak = 1

    fun bind(value: Chart?) {
        if (chart === value) return
        chart = value
        rebuild()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuild()

    private fun rebuild() {
        val map = chart
        if (map == null || width <= 0 || map.playingDuration <= 0.0) {
            bars = IntArray(0)
            return
        }
        val count = (width / (4 * density)).roundToInt().coerceIn(1, 120)
        val start = map.window?.start ?: 0.0
        bars = IntArray(count)
        colors = IntArray(count)
        for (note in map.notes) {
            val position = (note.timeSeconds - start) / map.playingDuration
            if (position !in 0.0..1.0) continue
            val i = (position * count).toInt().coerceAtMost(count - 1)
            bars[i]++
            colors[i] = AppLook.Palette.STAGES.getOrElse(note.stage) { AppLook.Palette.MINT }
        }
        peak = max(1, bars.maxOrNull() ?: 0)
    }

    override fun onDraw(canvas: Canvas) {
        if (bars.isEmpty()) return
        val pitch = width.toFloat() / bars.size
        val radius = pitch * .30f
        val mid = height * .5f
        for (i in bars.indices) {
            val x = pitch * (i + .5f)
            val h = radius + (mid - radius) * bars[i] / peak
            ink.color = if (bars[i] == 0) AppLook.Palette.STAGE_TRACK else colors[i]
            canvas.drawRoundRect(x - radius, mid - h, x + radius, mid + h, radius, radius, ink)
        }
    }
}
