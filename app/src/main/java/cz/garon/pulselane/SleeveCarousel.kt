package cz.garon.pulselane

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.*

/**
 * A single draggable shelf. The selected sleeve is drawn with its neighbours, which peek in at the edges, smaller and
 * dimmer (task 8.7); a hard fling skips several songs ([stepsFor]).
 */
internal class SleeveCarousel(context: Context) : View(context) {
    var items: List<SongSleeve> = emptyList()
    var position = 0
    var cover: (SongSleeve) -> Bitmap? = { null }
    var select: (Int) -> Unit = {}
    var welcomeArtwork: Bitmap? = null
    var discOnly = false
    var interactive = true
    var ringStops = emptyList<Float>()
    private var ringProgress = 0f
    private var ringColor = MainActivity.GOLD
    private var ringPulse = 0f

    fun scoreRing(progress: Float, color: Int, pulse: Float) {
        ringProgress = progress
        ringColor = color
        ringPulse = pulse
        invalidate()
    }
    private var drag = 0f
    private var dragOrigin = 0f
    private var animator: ValueAnimator? = null
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val square = RectF()
    private val crop = Rect()
    private val clip = Path()
    private val d = resources.displayMetrics.density
    /** The distance between two sleeves: the neighbours' covers show [PEEK] of the width at the edges. */
    private val stride get() = max(1f, width * (.5f - PEEK) + sleeveSize() * .5f * (1f - SHRINK))
    private fun sleeveSize() = if (discOnly) discDiameter(width, height) else min(width * (if (items.size <= 1) .73f else .72f), height * .90f)
    init { isClickable = true; isFocusable = true }
    // Cancel a pending swipe when a search result or an import replaces the selection.
    fun show(sleeves: List<SongSleeve>, index: Int) {
        animator?.removeAllUpdateListeners()
        animator?.cancel()
        drag = 0f
        neighbour = 0
        position = index
        items = sleeves
        invalidate()
    }

    private var neighbour = 0
    val touchingNeighbour get() = neighbour != 0
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            neighbour = when {
                !interactive || abs(event.y - height / 2f) > sleeveSize() * .42f -> 0
                event.x < width * PEEK && position > 0 -> -1
                event.x > width * (1f - PEEK) && position < items.lastIndex -> 1
                else -> 0
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) neighbour = 0
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        if (!interactive || !touchingNeighbour) return super.performClick()
        go(neighbour)
        neighbour = 0
        return true
    }

    fun go(step: Int) {
        if (items.isEmpty()) return
        val next = (position + step).coerceIn(items.indices)
        animateTo(if (next == position) 0f else -(next - position) * stride, next)
    }
    private fun animateTo(offset: Float, next: Int) {
        animator?.removeAllUpdateListeners(); animator?.cancel()
        animator = ValueAnimator.ofFloat(drag, offset).apply {
            // A skip over several songs runs a little longer, so the sleeves it passes can be seen going by.
            duration = 190L + 80L * max(0, abs(next - position) - 1); interpolator = DecelerateInterpolator()
            addUpdateListener {
                drag = it.animatedValue as Float
                if (it.animatedFraction >= 1f) {
                    val changed = position != next
                    position = next; drag = 0f
                    animator = null
                    if (changed) select(next)
                }
                invalidate()
            }
            start()
        }
    }
    override fun onDetachedFromWindow() { animator?.cancel(); super.onDetachedFromWindow() }
    fun beginSwipe() {
        animator?.cancel()
        dragOrigin = drag
    }
    fun dragBy(dx: Float) {
        drag = (dragOrigin + dx).coerceIn(-stride, stride)
        if ((position == 0 && drag > 0) || (position == items.lastIndex && drag < 0)) drag *= .24f
        invalidate()
    }
    /** Ends a swipe that moved the shelf by [dx] and left the finger at [velocity] pixels a second. */
    fun finishSwipe(dx: Float, velocity: Float) {
        go(if (interactive) stepsFor(dx, velocity / d, stride) else 0)
    }
    fun discDiameter(w: Int, h: Int) = min(w*.69f, h*.76f)

    override fun onDraw(canvas: Canvas) {
        val size = sleeveSize()
        if (size < 1) return
        if (items.isEmpty()) {
            if (welcomeArtwork != null) {
                val center = height * .5f
                drawSleeve(canvas, width * .5f, center, size, null)
            }
            return
        }
        // The sleeves around the one at the centre now (a skip passes several), the nearest drawn last, on top.
        val step = stride
        val centre = position - drag / step
        val shown = (max(0, floor(centre).toInt() - 1)..min(items.lastIndex, ceil(centre).toInt() + 1))
            .sortedByDescending { abs((it - position) * step + drag) }
        for (i in shown) {
            val offset = (i-position)*step + drag
            val away = min(1f, abs(offset)/step)
            val s = size*(1f-SHRINK*away)
            val cx = width*.5f+offset
            if (away < .01f) { drawSleeve(canvas,cx,height*.5f,s,items[i]); continue }
            val layer = canvas.saveLayerAlpha(cx-s*.7f, height*.5f-s*.62f, cx+s*.75f, height*.5f+s*.62f, (255*(1f-DIM*away)).toInt())
            drawSleeve(canvas,cx,height*.5f,s,items[i])
            canvas.restoreToCount(layer)
        }
    }
    private fun drawSleeve(c: Canvas, cx: Float, cy: Float, s: Float, item: SongSleeve?) {
        val hue = (item?.hue ?: 168).toFloat()
        val vinyl = !discOnly && items.size <= 1
        val left = cx - s * (if (vinyl) .60f else .5f)
        val top = cy - s * .5f
        val radius = s * (if (discOnly) .5f else .067f)
        if (discOnly) {
            ink.style = Paint.Style.FILL
            ink.color = AppLook.Sleeve.SHADOW; c.drawCircle(cx,cy+3*d,s*.535f,ink)
            ink.color = AppLook.Sleeve.DISC_RIM; c.drawCircle(cx,cy,s*.528f,ink)
            ink.color = AppLook.Sleeve.DISC_FACE; c.drawCircle(cx,cy,s*.513f,ink)
            val ring = s * .57f
            val stroke = max(3*d,s*.052f)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = stroke + s*.022f
            ink.color = AppLook.Sleeve.RING_HALO
            c.drawCircle(cx,cy,ring,ink)
            ink.strokeWidth = stroke
            ink.color = AppLook.Sleeve.RING_TRACK
            c.drawCircle(cx,cy,ring,ink)
            val sweep = ringProgress*360f
            if (sweep > 0f) {
                ink.strokeCap = Paint.Cap.ROUND
                ink.color = ringColor
                ink.alpha = 58
                ink.strokeWidth = stroke*1.6f
                c.drawArc(cx-ring,cy-ring,cx+ring,cy+ring,-90f,sweep,false,ink)
                ink.color = ringColor
                ink.strokeWidth = stroke
                c.drawArc(cx-ring,cy-ring,cx+ring,cy+ring,-90f,sweep,false,ink)
                val tip = min(sweep,24f)
                ink.color = Color.WHITE
                ink.strokeWidth = stroke*.30f
                c.drawArc(cx-ring,cy-ring,cx+ring,cy+ring,-90f+sweep-tip,tip,false,ink)
                ink.strokeCap = Paint.Cap.BUTT
            }
            if (ringPulse > 0f) {
                ink.color = ringColor
                ink.alpha = (ringPulse*210).toInt()
                ink.strokeWidth = max(d,s*.022f*ringPulse)
                c.drawCircle(cx,cy,ring + s*(.035f+.052f*(1-ringPulse)),ink)
            }
            ink.style = Paint.Style.FILL
            for (stop in ringStops) {
                val a = stop*2*PI-PI/2
                val x = cx+ring*cos(a).toFloat()
                val y = cy+ring*sin(a).toFloat()
                ink.color = AppLook.Sleeve.STOP_EDGE
                c.drawCircle(x,y,s*.020f,ink)
                ink.color = if (stop <= ringProgress) Color.WHITE else AppLook.Sleeve.STOP_AHEAD
                c.drawCircle(x,y,s*.0125f,ink)
            }
            if (sweep > 0f) {
                val angle = (sweep-90f)*PI/180
                val x = cx+ring*cos(angle).toFloat()
                val y = cy+ring*sin(angle).toFloat()
                ink.color = ringColor
                ink.alpha = 90
                c.drawCircle(x,y,stroke*.91f,ink)
                ink.color = Color.WHITE
                c.drawCircle(x,y,stroke*.42f,ink)
            }
        } else if (vinyl) {
            val discX = cx + s * .11f
            ink.style = Paint.Style.FILL
            ink.color = AppLook.Sleeve.VINYL
            c.drawCircle(discX, cy, s * .49f, ink)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = max(1f, s * .002f)
            for (i in 0..21) {
                ink.color = if (i % 5 == 0) AppLook.Sleeve.GROOVE_BRIGHT else AppLook.Sleeve.GROOVE
                c.drawCircle(discX, cy, s * (.48f - i * .011f), ink)
            }
            // Two thin bands of reflected light, clipped to the vinyl by the arc itself.
            ink.color = AppLook.Sleeve.EDGE
            ink.strokeWidth = s * .19f
            val r = s * .39f
            c.drawArc(discX - r, cy - r, discX + r, cy + r, -26f, 9f, false, ink)
            c.drawArc(discX - r, cy - r, discX + r, cy + r, -14f, 2f, false, ink)
        }
        ink.style=Paint.Style.FILL
        square.set(left,top,left+s,top+s)
        clip.rewind(); clip.addRoundRect(square,radius,radius,Path.Direction.CW)
        c.save(); c.clipPath(clip)
        val bitmap = if (item == null) welcomeArtwork else cover(item)
        if (bitmap != null) {
            val side = min(bitmap.width,bitmap.height)
            val x = (bitmap.width-side)/2; val y = (bitmap.height-side)/2
            crop.set(x,y,x+side,y+side); ink.color=-1; c.drawBitmap(bitmap,crop,square,ink)
        } else {
            ink.color=color(hue,.60f,.39f); c.drawRect(square,ink)
            // An original printed sleeve for recordings without embedded cover art.
            val shift = (item?.title?.hashCode() ?: 0).and(31)/130f
            c.save(); c.rotate(-28f,left+s*.5f,cy)
            ink.style=Paint.Style.STROKE; ink.strokeWidth=s*.023f
            for (i in 0 until 20) {
                ink.color=color((hue + i*1.4f)%360,.48f,.55f+i*.018f)
                val r=s*(.10f+i*.041f)
                c.drawOval(left+s*(.24f+shift)-r,cy-s*.16f-r*.93f,left+s*(.24f+shift)+r,cy-s*.16f+r*.93f,ink)
            }
            ink.style=Paint.Style.FILL; c.restore()
            ink.color=AppLook.Sleeve.INITIALS; ink.typeface=Typeface.create("sans-serif-black",Typeface.NORMAL)
            val initials=item?.title?.split(" ")?.filter { it.isNotBlank() }?.take(2)?.joinToString("") { it.take(1).uppercase() }.orEmpty()
            // Task 8.7: on the round disc the corner is cut away, so the initials sit in its upper half.
            if (discOnly) { ink.textSize=s*.15f; ink.textAlign=Paint.Align.CENTER; c.drawText(initials.ifBlank { "PL" },cx,cy-s*.21f,ink) }
            else { ink.textSize=s*.19f; ink.textAlign=Paint.Align.LEFT; c.drawText(initials.ifBlank { "PL" },left+s*.07f,top+s*.92f,ink) }
        }
        if (discOnly) {
            ink.style = Paint.Style.FILL
            ink.color = AppLook.Sleeve.DISC_DIM
            c.drawCircle(cx,cy,s*.50f,ink)
            ink.color = AppLook.Sleeve.TITLE_BAND
            c.drawRoundRect(cx-s*.43f,cy-s*.15f,cx+s*.43f,cy+s*.15f,s*.14f,s*.14f,ink)
        }
        c.restore()
        ink.style=Paint.Style.STROKE; ink.strokeWidth=max(1f,s*.004f); ink.color=AppLook.Sleeve.EDGE
        c.drawRoundRect(square,radius,radius,ink); ink.style=Paint.Style.FILL
    }
    companion object {
        /** How much of the width the neighbours' covers show at each edge, how much smaller and how much dimmer they are. */
        const val PEEK = .09f
        const val SHRINK = .16f
        const val DIM = .50f
        /** A flick at least this fast (dp a second) changes the song however short it was. */
        const val FLING_DP = 500f
        /** From this speed a fling skips one more song for every further [SKIP_EVERY_DP], up to [MAX_SKIP] songs. */
        const val SKIP_FROM_DP = 1500f
        const val SKIP_EVERY_DP = 1500f
        const val MAX_SKIP = 5

        /**
         * Task 8.7: how many songs a swipe moves on, forward (to the left) positive. A slow drag moves one song when it went a
         * sixth of the way, a flick one, a hard fling several; a flick back against the drag keeps the song.
         */
        fun stepsFor(dx: Float, velocityDp: Float, stride: Float): Int {
            val speed = abs(velocityDp)
            if (speed >= FLING_DP && dx != 0f && sign(velocityDp) != sign(dx)) return 0
            val count = when {
                speed >= FLING_DP -> min(MAX_SKIP, 1 + ((speed - SKIP_FROM_DP).coerceAtLeast(0f) / SKIP_EVERY_DP).toInt())
                abs(dx) >= stride * .16f -> 1
                else -> 0
            }
            val way = if (speed >= FLING_DP) velocityDp else dx
            return if (way < 0) count else -count
        }

        fun color(hue: Float, saturation: Float, value: Float) = Color.HSVToColor(floatArrayOf(hue,saturation,value))
    }
}
