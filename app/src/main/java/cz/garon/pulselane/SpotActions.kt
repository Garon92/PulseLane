package cz.garon.pulselane

import android.content.Context
import android.graphics.Paint
import android.view.Gravity
import android.widget.TextView

/**
 * "Tohle místo nesedí" (task 3.6): the first tap marks the spot, the next one sends the marked spots through the
 * system share sheet. Shown as a quiet link so the pause panel and the results keep their own buttons in front.
 */
internal class SpotActions(private val mark: () -> Unit, private val share: () -> Unit) {
    fun link(context: Context, padding: Int) = TextView(context).apply {
        id = R.id.map_spot
        text = context.getString(R.string.spot_mark)
        textSize = AppLook.Type.SMALL.toFloat()
        gravity = Gravity.CENTER
        setTextColor(MainActivity.MUTED)
        paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
        setPadding(padding, padding, padding, padding)
        minHeight = (48 * resources.displayMetrics.density).toInt()
        isClickable = true; isFocusable = true
        var marked = false
        setOnClickListener {
            if (!marked) { mark(); marked = true; text = context.getString(R.string.spot_marked) } else share()
        }
    }
}
