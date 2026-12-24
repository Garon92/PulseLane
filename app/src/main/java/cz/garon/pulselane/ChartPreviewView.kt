package cz.garon.pulselane

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import cz.garon.pulselane.core.Chart

/** Static scrubbed chart inspection; deliberately has no clock, audio or simulated scoring. */
class ChartPreviewView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var chart: Chart? = null
    private var start = 0.0
    private val colors = AppLook.Preview.NOTES

    fun setChart(value: Chart?, from: Double) {
        chart = value; start = from
        contentDescription = value?.let { context.getString(R.string.preview_description, it.notes.size.toString(), it.difficulty.name) } ?: context.getString(R.string.preview_empty_description)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat(); val density = resources.displayMetrics.density
        val pad = 12 * density
        val lane = (w - pad * 2) / 3
        paint.shader = LinearGradient(0f, 0f, w, h, AppLook.Preview.BACKGROUND, null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(0f, 0f, w, h, 18 * density, 18 * density, paint)
        paint.shader = null
        repeat(3) { i ->
            val left = pad + i * lane
            paint.color = if (i == 1) AppLook.Preview.LANE_MIDDLE else AppLook.Preview.LANE
            canvas.drawRoundRect(left + 4 * density, pad, left + lane - 4 * density, h - pad, 9 * density, 9 * density, paint)
            paint.color = colors[i]; paint.alpha = 70
            canvas.drawRoundRect(left + 12 * density, h - 37 * density, left + lane - 12 * density, h - 33 * density, 2 * density, 2 * density, paint)
            paint.alpha = 255
        }
        val visible = chart?.notes.orEmpty().filter { it.timeSeconds >= start && it.timeSeconds < start + 6 }
        visible.forEach { note ->
            val x = pad + lane * note.lane
            val y = pad + ((note.timeSeconds - start) / 6 * (h - pad * 2 - 18 * density)).toFloat()
            note.endTimeSeconds?.let { end ->
                val tail = pad + ((end - start) / 6 * (h - pad * 2 - 18 * density)).toFloat()
                paint.color = colors[note.lane]; paint.alpha = 145
                canvas.drawRoundRect(x + lane * .39f, y, x + lane * .61f, tail.coerceAtMost(h - pad), 4*density, 4*density, paint)
            }
            paint.color = colors[note.lane]
            canvas.drawRoundRect(RectF(x + 10 * density, y, x + lane - 10 * density, y + 9 * density), 4 * density, 4 * density, paint)
            if (note.swipe != null) {
                paint.color = MainActivity.BG; paint.textAlign = Paint.Align.CENTER; paint.textSize = density * AppLook.Type.SMALL
                canvas.drawText(when (note.swipe) { cz.garon.pulselane.core.Swipe.RIGHT -> "→"; cz.garon.pulselane.core.Swipe.LEFT -> "←"; cz.garon.pulselane.core.Swipe.UP -> "↑"; else -> "↓" }, x + lane / 2, y + 9 * density, paint)
                paint.textAlign = Paint.Align.LEFT
            }
            paint.color = AppLook.Preview.NOTE_SHINE
            canvas.drawRoundRect(x + 14 * density, y + density, x + lane - 14 * density, y + 2 * density, density, density, paint)
        }
        if (chart == null || visible.isEmpty()) {
            paint.color = MainActivity.MUTED; paint.textSize = AppLook.Type.SMALL * density; paint.textAlign = Paint.Align.CENTER
            canvas.drawText(context.getString(if (chart == null) R.string.preview_empty else R.string.preview_no_notes), w / 2, h / 2, paint)
            paint.textAlign = Paint.Align.LEFT
        }
    }
}
