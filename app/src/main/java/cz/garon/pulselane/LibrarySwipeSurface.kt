package cz.garon.pulselane

import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/** One horizontal gesture across the library. Until it wins, child buttons handle normal taps. */
internal class LibrarySwipeSurface(context: Context) : FrameLayout(context) {
    val deck = SleeveCarousel(context)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tracking = false
    private var captured = false
    private var downX = 0f
    private var downY = 0f
    /** Task 8.7: the finger's speed when it lets go decides how many songs a fling skips. */
    private var velocity: VelocityTracker? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            tracking = deck.interactive
            captured = false
            downX = event.x
            downY = event.y
            velocity?.recycle(); velocity = if (tracking) VelocityTracker.obtain() else null
        }
        if (!tracking) return super.dispatchTouchEvent(event)
        velocity?.addMovement(event)
        val dx = event.x - downX
        val dy = event.y - downY
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!captured && abs(dy) > slop && abs(dy) > abs(dx)) {
                    tracking = false
                } else if (!captured && deck.interactive && abs(dx) > slop && abs(dx) > 1.3f * abs(dy)) {
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                    deck.beginSwipe()
                    captured = true
                }
                if (captured) { deck.dragBy(dx); return true }
            }
            MotionEvent.ACTION_UP -> {
                tracking = false
                val speed = velocity?.run { computeCurrentVelocity(1000); xVelocity } ?: 0f
                velocity?.recycle(); velocity = null
                if (captured) {
                    deck.finishSwipe(dx, speed)
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                velocity?.recycle(); velocity = null
                if (captured) { deck.go(0); return true }
            }
        }
        return super.dispatchTouchEvent(event) || tracking
    }
}
