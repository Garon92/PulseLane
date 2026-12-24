package cz.garon.pulselane

import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import cz.garon.pulselane.core.*
import kotlin.math.*

internal enum class TouchKind { DOWN, SWIPE, LEAVE, UP, CANCEL }
internal data class TileTouch(val kind: TouchKind, val finger: Int, val lane: Int, val target: Int, val direction: Swipe? = null)

/** Direct faces and a stable receptor band select targets; the audio clock grades them. */
class GameView(context: Context) : View(context) {
    internal var onTouchTile: ((TileTouch, Long) -> Unit)? = null
    var acceptsInput = false
        set(value) { if (!value) { contacts.clear(); pressed.fill(0) }; field = value }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val skyline = Path()
    private val railMarks = Path()
    private val contacts = SparseArray<Contact>()
    private data class Contact(val x: Float, val y: Float, val tile: Int, val lane: Int, var sent: Boolean = false)
    private val d = resources.displayMetrics.density
    private var chart: Chart? = null
    private var game: HoldGame? = null
    private var time = -3.0
    private var first = 0
    private var last = 0
    private var touchedY = FloatArray(0)
    private var touchedHalf = FloatArray(0)
    private var swipeDrag = FloatArray(0)
    private var swipeFade = LongArray(0)
    private var centers = DoubleArray(0)
    private var halfSpans = DoubleArray(0)
    private lateinit var travel: NoteTravel
    private var origin = 0.0
    private var stage = 0
    private var hitY = 0f
    private var top = 0f
    private val span get() = max(1f, hitY - top)
    private val accents = AppLook.Field.STAGE_ACCENTS
    private val stripe = AppLook.Field.LANE_STRIPE
    private var backdrop: Bitmap? = null
    private val backdropBounds = Rect()
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private lateinit var mist: Shader
    private lateinit var face: Shader
    private lateinit var holdFace: Shader
    private lateinit var arrowFace: Shader
    private var lineGlows = emptyArray<Shader>()
    private var band = 0f
    /** The last grade shown, in any lane. */
    private var judgementText = ""
    private val flash = LongArray(3)
    private val flashColor = IntArray(3)
    private val flashY = FloatArray(3)
    private val flashHalf = FloatArray(3)
    // Task 8.4: each lane shows its own grade and hint, so both notes of a double hit are graded on screen,
    // and a missed note leaves a mark on the hit line of its lane.
    private val labelText = Array(3) { "" }
    private val labelHint = Array(3) { "" }
    private val labelColor = IntArray(3)
    private val labelUntil = LongArray(3)
    private val missUntil = LongArray(3)
    /** Fingers on each lane and when the last one lifted: a touched lane glows at once and fades out after. */
    private val pressed = IntArray(3)
    private val released = LongArray(3)
    private var pressGlows = emptyArray<Shader>()
    /** Haptic ticks asked for; whether the phone vibrates follows its touch feedback setting (task 8.4). */
    internal var hapticTicks = 0; private set
    private var lastLane = 1
    /** Task 8.6: how long the streak is, in steps of [STREAK_STEPS]; the lanes glow more with every step. */
    private var streakTier = 0
    /** Task 8.6: a new stage shows its number for a moment. */
    private var stageText = ""
    private var stageUntil = 0L
    /** Task 8.5: the uptime in milliseconds at which [time] is on screen; NaN when unknown, then a touch takes [time]. */
    private var timeShownAt = Double.NaN
    /** Task 8.11: how much earlier than drawn a touch is judged (the input offset); the receptor picks its note by it. */
    var inputSeconds = 0.0
    private var failureStart = -1L
    private val failureLength = 680L
    fun animateFailure(): Long {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return 0
        failureStart = SystemClock.uptimeMillis()
        invalidate()
        return failureLength
    }
    /** Task 8.12: the grades and hints, read once (the grade width is measured while drawing). */
    private val perfectPlusText = context.getString(R.string.grade_perfect_plus)
    private val perfectText = context.getString(R.string.grade_perfect)
    private val greatText = context.getString(R.string.grade_great)
    private val missText = context.getString(R.string.grade_miss)
    private val strayText = context.getString(R.string.grade_stray)
    private val emptyLaneText = context.getString(R.string.hint_empty_lane)
    private val earlyText = context.getString(R.string.hint_early)
    private val lateText = context.getString(R.string.hint_late)
    private val missedNoteText = context.getString(R.string.miss_note)
    var lastFeedback = ""; private set

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.field_description)
    }

    fun bind(value: Chart, session: HoldGame) {
        chart = value
        game = session
        time = -3.0
        stage = 0
        first = 0
        last = 0
        travel = NoteTravel.forChart(value)
        centers = DoubleArray(value.notes.size) { i -> travel.distance(value.notes[i].timeSeconds) }
        val count = value.notes.size
        touchedY = FloatArray(count) { Float.NaN }
        touchedHalf = FloatArray(count)
        swipeDrag = FloatArray(count)
        swipeFade = LongArray(count)
        layoutHeads()
        flash.fill(0)
        failureStart = -1L
        labelUntil.fill(0); missUntil.fill(0); pressed.fill(0); released.fill(0)
        streakTier = 0; stageUntil = 0
        showTime(time)
    }

    /** Resolve a complete simultaneous row against neighbors in all its lanes. The fixed
     * depth then projects face, direct touch target and confirmation throughout approach. */
    private fun layoutHeads() {
        val notes = chart?.notes ?: return
        if (width == 0 || height == 0) return
        // Invert the projection at the judgement line to obtain the depth of a full face.
        val relative = (widthAt(hitY) * .51f / span).toDouble()
        val full = min(.22, 2 * relative / (1.47 + sqrt(max(0.0, 1.47*1.47 - 1.88*relative))))
        halfSpans = NoteHeadLayout.halfSpans(notes, centers, full)
    }

    /** [shownAtUptimeMillis]: when [value] is on screen (task 8.5), so a touch takes the song time it saw. */
    fun showTime(value: Double, shownAtUptimeMillis: Double = Double.NaN) {
        val map = chart ?: return
        if (map.stages.isEmpty()) return
        if (value < time) { first = 0; stage = 0 }
        time = value
        timeShownAt = shownAtUptimeMillis
        while (stage < map.stages.lastIndex && value >= map.stages[stage + 1].startSeconds) stage++
        origin = travel.distance(time)
        while (first < map.notes.size && (map.notes[first].endTimeSeconds ?: map.notes[first].timeSeconds) < time - .85) first++
        last = first
        while (last < centers.size && centers[last] - origin < 1.14) last++
        invalidate()
    }

    /** Rewinding a cancelled gesture restores its moving face; viable holds keep their grip. */
    fun resetPendingTouchVisuals() {
        val session = game ?: return
        for (i in touchedY.indices) {
            if (session.headJudgementAt(i) != null) continue
            touchedY[i] = Float.NaN
            touchedHalf[i] = 0f
            swipeDrag[i] = 0f
            swipeFade[i] = 0L
        }
        contacts.clear()
        pressed.fill(0)
        invalidate()
    }

    fun showHit(event: HitEvent?, lane: Int = event?.lane ?: -1, reason: String = "", holdTail: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val offset = event?.deltaSeconds ?: 0.0
        judgementText = when (event?.judgement) {
            Judgement.PERFECT_PLUS -> perfectPlusText
            Judgement.PERFECT -> perfectText
            Judgement.GREAT -> greatText
            Judgement.MISS -> missText
            null -> strayText
        }
        val hint = reason.ifEmpty {
            when {
                event == null -> emptyLaneText
                event.judgement == Judgement.PERFECT_PLUS -> ""
                offset < -.04 -> earlyText
                offset > .04 -> lateText
                else -> ""
            }
        }
        lastFeedback = listOf(judgementText, hint).filter { it.isNotEmpty() }.joinToString("  ·  ")
        val judgementColor = when (event?.judgement) {
            Judgement.PERFECT_PLUS -> AppLook.Field.PERFECT_PLUS
            Judgement.PERFECT -> AppLook.Field.PERFECT
            Judgement.GREAT -> AppLook.Field.GREAT
            else -> AppLook.Field.MISS
        }
        if (lane in 0..2) {
            if (event?.judgement == Judgement.MISS) missUntil[lane] = now + MISS_MARK_MS
            lastLane = lane
            val i = event?.noteIndex ?: -1
            val y = when {
                i !in centers.indices -> hitY
                touchedY[i].isFinite() -> touchedY[i]
                holdTail -> hitY
                else -> centerY(i)
            }
            flashY[lane] = y
            flashHalf[lane] = when {
                i !in centers.indices -> widthAt(y) * .24f
                touchedY[i].isFinite() -> touchedHalf[i]
                else -> halfHeight(i, centers[i] - origin)
            }
            if (i in centers.indices && chart?.notes?.get(i)?.swipe != null && touchedY[i].isFinite() && event?.judgement != Judgement.MISS)
                swipeFade[i] = now + SWIPE_FADE_MS
            flashColor[lane] = judgementColor
            flash[lane] = now + 245
        }
        val shown = if (lane in 0..2) lane else lastLane
        labelText[shown] = judgementText; labelHint[shown] = hint; labelColor[shown] = judgementColor
        labelUntil[shown] = now + LABEL_MS
        invalidate()
    }
    /** Task 8.6: the streak, notes in a row; the lanes glow from [STREAK_STEPS] on. */
    fun streak(combo: Int) {
        var tier = 0
        for (step in STREAK_STEPS) if (combo >= step) tier++
        if (tier != streakTier) { streakTier = tier; invalidate() }
    }

    /** Task 8.6: a new stage, [stage] from 0 of [count], shows its number in the field for a moment. */
    fun showStage(stage: Int, count: Int) {
        stageText = context.getString(R.string.stage_of, (stage + 1).toString(), count.toString())
        stageUntil = SystemClock.uptimeMillis() + STAGE_MS
        invalidate()
    }

    fun showMiss(index: Int = -1, lane: Int = chart?.notes?.getOrNull(index)?.lane ?: -1, reason: String = missedNoteText) {
        showHit(HitEvent(index,lane,Judgement.MISS,0.0),lane,reason)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        top = h * .065f
        hitY = h * .775f
        band = min(span * .066f, widthAt(hitY) * .24f)
        layoutHeads()
        fun gradient(colors: IntArray, y0: Float = 0f, y1: Float = h.toFloat()) =
            LinearGradient(0f, y0, 0f, max(y0 + 1, y1), colors, null, Shader.TileMode.CLAMP)
        mist = gradient(AppLook.Field.MIST, 0f, top * 2)
        // Composite the overlapping full-height gradients once per size, never on a stage or combo change.
        // At most about 8 MiB, even on a QHD display. Notes, feedback and hit targets keep native resolution.
        backdropBounds.set(0, 0, w, h)
        backdrop = if (w <= 0 || h <= 0) null else {
            val scale = min(1f, sqrt(2_097_152f / w / h))
            val bitmap = Bitmap.createBitmap(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(bitmap.width.toFloat() / w, bitmap.height.toFloat() / h)
            drawBackdrop(canvas, gradient(AppLook.Field.SKY), gradient(stripe),
                gradient(intArrayOf(AppLook.Palette.BACKGROUND and 0xffffff, AppLook.Palette.BACKGROUND), hitY + band))
            bitmap.apply { prepareToDraw() }
        }
        face = gradient(AppLook.Field.TILE, 0f, 1f)
        holdFace = gradient(AppLook.Field.HOLD, 0f, 1f)
        arrowFace = gradient(AppLook.Field.ARROW, 0f, 1f)
        // Static, mirrored equaliser at the vanishing point. No moving marks to mistake for notes.
        skyline.rewind()
        val spacing = max(4*d, w / 95f)
        for (i in 0..(w / (2 * spacing)).toInt()) {
            val x = i * spacing
            val pulse = abs(sin(i * .49f) * cos(i * .17f)) * .35f + .06f
            val half = top * pulse
            skyline.moveTo(w * .5f + x, top - half)
            skyline.lineTo(w * .5f + x, top + half)
            if (i > 0) {
                skyline.moveTo(w * .5f - x, top - half)
                skyline.lineTo(w * .5f - x, top + half)
            }
        }
        railMarks.rewind()
        for (i in 1..16) {
            val y = project(1.0 - i / 17.0)
            val x = xAt(-.08f, y)
            val length = widthAt(y) * (if (i % 4 == 0) .1f else .04f)
            railMarks.moveTo(x, y); railMarks.lineTo(x - length, y)
            railMarks.moveTo(w - x, y); railMarks.lineTo(w - x + length, y)
        }
        lineGlows = Array(accents.size) { k ->
            val rgb = accents[k] and 0xffffff
            gradient(intArrayOf(rgb, rgb or 0x17000000, rgb or 0x93000000.toInt(), rgb or 0x17000000, rgb),
                hitY - band, hitY + band)
        }
        // A column of the stage's colour rising from the hit line, strongest at the line.
        val reach = hitY - span * PRESS_REACH
        pressGlows = Array(accents.size) { k ->
            val rgb = accents[k] and 0xffffff
            LinearGradient(0f, reach, 0f, hitY + band,
                intArrayOf(rgb, rgb or 0x48000000, rgb or 0xd8000000.toInt(), rgb or 0x90000000.toInt()),
                floatArrayOf(0f, .45f, .86f, 1f), Shader.TileMode.CLAMP)
        }
    }

    /**
     * Back gestures start at the screen edges; next to the receptor they would cut through play. Both edges are
     * excluded around the receptor, within the system's limit of 200 dp per edge (task 3.1).
     */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        systemGestureExclusionRects = edgeGuards()
    }

    internal fun edgeGuards(): List<Rect> {
        val density = resources.displayMetrics.density
        val reach = (EDGE_GUARD_DP / 2 * density).toInt()
        val edge = (48 * density).toInt().coerceAtMost(width / 2)
        val y0 = (hitY.toInt() - reach).coerceAtLeast(0)
        val y1 = (hitY.toInt() + reach).coerceAtMost(height)
        if (width <= 0 || y1 <= y0) return emptyList()
        return listOf(Rect(0, y0, edge, y1), Rect(width - edge, y0, width, y1))
    }

    private fun project(delta: Double): Float {
        val z = (1.0 - delta).toFloat().coerceIn(-.18f, 1.6f)
        return top + span * z * (.53f + .47f * z)
    }

    private fun widthAt(y: Float) = width * (.685f + .295f * ((y - top) / span)) / 3f
    private fun xAt(lane: Float, y: Float) = width * .5f + (lane - 1.5f) * widthAt(y)
    private fun centerY(i: Int) = project(centers[i] - origin)
    private fun halfHeight(i: Int, distance: Double): Float {
        val y = project(distance)
        val dy = min(y - project(distance + halfSpans[i]), project(distance - halfSpans[i]) - y)
        // A pixel minimum must not inflate a dense row beyond its actual available room.
        return min(widthAt(y) * .51f, max(0f, dy))
    }

    private fun tileFace(c: Canvas, lane: Float, y: Float, half: Float, color: Int) {
        plate(c, lane+.035f, lane+.965f, y-half, y+half, min(widthAt(y)*.09f, 11*d), color)
    }

    // Rounded trapezoid follows the lane edges at both ends, even for tall tails.
    private fun plate(c: Canvas, left: Float, right: Float, y0: Float, y1: Float, radius: Float, color: Int, shader: Shader? = null) {
        if (y1 <= y0) return
        val a = xAt(left, y0); val b = xAt(right, y0)
        val e = xAt(left, y1); val f = xAt(right, y1)
        val r = min(radius, min((y1 - y0) * .4f, (b - a) * .4f))
        path.rewind()
        path.moveTo(a + r, y0); path.lineTo(b - r, y0); path.quadTo(b, y0, b, y0 + r)
        path.lineTo(f, y1 - r); path.quadTo(f, y1, f - r, y1); path.lineTo(e + r, y1)
        path.quadTo(e, y1, e, y1 - r); path.lineTo(a, y0 + r); path.quadTo(a, y0, a + r, y0)
        path.close()
        ink.color = color; ink.shader = shader
        c.drawPath(path, ink)
        ink.shader = null
    }

    private fun drawBackdrop(c: Canvas, sky: Shader, track: Shader, trackFade: Shader) {
        ink.style = Paint.Style.FILL
        ink.color = -1; ink.shader = sky; c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ink); ink.shader = null
        val bottom = height.toFloat() + 2
        plate(c, -.026f, 3.026f, top, bottom, 4*d, AppLook.Field.PLATE)
        for (lane in 0..2) {
            plate(c, lane + .006f, lane + .994f, top, bottom, 3*d, Color.WHITE, track)
            plate(c, lane + .006f, lane + .034f, top, bottom, d, AppLook.Field.LANE_EDGE)
            plate(c, lane + .966f, lane + .994f, top, bottom, d, AppLook.Field.LANE_EDGE)
        }
        plate(c, 1.006f, 1.994f, top, bottom, 3*d, AppLook.Field.LANE_CENTER)
        ink.color = Color.WHITE; ink.shader = trackFade
        c.drawRect(0f, hitY + band, width.toFloat(), bottom, ink); ink.shader = null
    }

    private fun drawTrack(c: Canvas, phase: Int, now: Long) {
        val accent = accents[phase]
        val rgb = accent and 0xffffff
        c.drawBitmap(backdrop ?: return, null, backdropBounds, backdropPaint)
        ink.style = Paint.Style.STROKE
        ink.color = rgb or 0x66000000
        ink.strokeWidth = d
        c.drawPath(railMarks, ink)
        ink.style = Paint.Style.FILL
        // Task 8.6: a long streak intensifies the glow just outside the two rails.
        val bottom = height.toFloat() + 2
        val spread = .065f + .018f * streakTier
        val tint = rgb or ((0x24 + STREAK_ALPHA[streakTier]) shl 24)
        plate(c, -spread, -.026f, top, bottom, d, tint)
        plate(c, 3.026f, 3f + spread, top, bottom, d, tint)
        plate(c, -.042f, -.026f, top, bottom, d, accent)
        plate(c, 3.026f, 3.042f, top, bottom, d, accent)
        // Three distinct pads share one exact centre line. The bright centre of a tap meets that line.
        for (lane in 0..2) {
            plate(c, lane + .035f, lane + .965f, hitY - band, hitY + band, 9*d, Color.WHITE, lineGlows[phase])
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 1.3f * d
            ink.color = rgb or 0x81000000.toInt()
            c.drawPath(path, ink)
            ink.style = Paint.Style.FILL
        }
        plate(c, .015f, 2.985f, hitY - 1.8f*d, hitY + 1.8f*d, d, -1)
        // Task 8.4: a touched lane lights up at once, under the notes, before its grade arrives with the audio clock.
        for (lane in 0..2) {
            val glow = pressLevel(lane, now)
            if (glow <= 0f) continue
            plate(c, lane + .009f, lane + .991f, hitY - span * PRESS_REACH, hitY + band, 3*d,
                Color.argb((255 * glow).toInt(), 255, 255, 255), pressGlows[phase])
            // The lane's piece of the hit line lights in the stage's colour.
            plate(c, lane + .03f, lane + .97f, hitY - 2.4f*d, hitY + 2.4f*d, d, rgb or ((255 * glow).toInt() shl 24))
        }
    }

    private val gradeTypeface=Typeface.create("sans-serif-black",Typeface.BOLD)
    private val shaderMatrix = Matrix()
    override fun onDraw(c: Canvas) {
        if (backdrop == null) return
        val now = SystemClock.uptimeMillis()
        val fail = if (failureStart >= 0) ((now - failureStart).toFloat() / failureLength).coerceIn(0f,1f) else -1f
        c.save()
        if (fail >= 0f) c.translate(sin(fail * 19f) * (1-fail) * (1-fail) * 3*d, 0f)
        // A practice chart contains only one stage, which keeps its original index and colour.
        val phase = (chart?.stages?.getOrNull(stage)?.index ?: stage).coerceAtLeast(0) % accents.size
        val accent = accents[phase]
        drawTrack(c, phase, now)
        val session = game
        val map = chart
        if (session == null || map == null) { c.restore(); return }
        c.save()
        c.clipRect(0f, top, width.toFloat(), height.toFloat())
        for (i in last - 1 downTo first) {
            val note = map.notes[i]
            val held = session.isHoldViable(i)
            if (held && time >= session.holdCompletionAt(i)) continue
            val fading = swipeFade[i] > now
            if (session.headJudgementAt(i) != null && !held && !fading) continue
            val grabbed = touchedY[i].isFinite() && (held || note.swipe != null)
            val y = if (grabbed) touchedY[i] else centerY(i)
            val w = widthAt(y)
            val half = if (grabbed) touchedHalf[i] else halfHeight(i, centers[i] - origin)
            val l = note.lane.toFloat()
            c.save()
            if (note.swipe != null && grabbed) {
                val life = if (fading) (swipeFade[i]-now).toFloat()/SWIPE_FADE_MS else 1f
                val launch = 1f - life
                val distance = swipeDrag[i] + w * 1.35f * launch * (2f - launch)
                val dx = when (note.swipe) { Swipe.LEFT -> -distance; Swipe.RIGHT -> distance; else -> 0f }
                val dy = when (note.swipe) { Swipe.UP -> -distance; Swipe.DOWN -> distance; else -> 0f }
                // All trail samples lie on the indicated axis, even for a diagonal thumb stroke.
                for (step in 1..5) {
                    val t = step / 6f
                    c.save()
                    c.translate(dx*t, dy*t)
                    tileFace(c,l,y,half, Color.argb((life*t*68).toInt(), 255, 108, 207))
                    c.restore()
                }
                c.translate(dx, dy)
                if (fading) {
                    val pad = 7*d
                    c.saveLayerAlpha(xAt(l,y+half)-pad, y-half-pad, xAt(l+1,y+half)+pad,
                        y+half+pad, (life*255).toInt())
                    postInvalidateOnAnimation()
                }
            }
            if (note.endTimeSeconds != null) {
                val tailDistance = travel.distance(session.holdCompletionAt(i)) - origin
                val tailY = project(tailDistance)
                // The last visible ribbon reaches the top edge of the captured face at completion.
                val end = (tailY - (if (held) half else halfHeight(i, tailDistance)) +
                    (if (held) y - hitY else 0f)).coerceAtLeast(top)
                plate(c, l + .22f, l + .78f, end, y, 6*d, if (held) Color.WHITE else AppLook.Field.HOLD_EDGE)
                plate(c, l + .25f, l + .75f, end + 3*d, y, 4*d, if (held) AppLook.Field.HOLD_EDGE else AppLook.Field.HOLD_FILL)
                plate(c, l + .46f, l + .54f, end + 3*d, y, 2*d, if (held) Color.WHITE else AppLook.Field.HOLD_CORE)
            }
            val r = min(w*.09f, 11*d)
            plate(c, l+.04f, l+.96f, y-half+4*d, y+half+5*d, r, AppLook.Field.TILE_SHADOW)
            tileFace(c,l,y,half,AppLook.Field.TILE_RIM)
            val tileShader = when {
                note.swipe != null -> arrowFace
                note.endTimeSeconds != null -> holdFace
                else -> face
            }
            shaderMatrix.setScale(1f, max(1f, 2*half)); shaderMatrix.postTranslate(0f, y-half)
            tileShader.setLocalMatrix(shaderMatrix)
            val inset = min(2*d, half*.25f)
            plate(c, l+.052f, l+.948f, y-half+inset, y+half-1.3f*inset, r, Color.WHITE, tileShader)
            if (half > 4*d) {
                ink.style = Paint.Style.STROKE
                ink.strokeWidth = d
                ink.color = AppLook.Field.HIGHLIGHT
                c.drawPath(path, ink)
                ink.style = Paint.Style.FILL
            }
            val x = xAt(l+.5f, y)
            if (note.swipe != null) {
                val size = min(w*.24f, half*.76f)
                c.save(); c.rotate(when(note.swipe) { Swipe.UP -> 0f; Swipe.RIGHT -> 90f; Swipe.DOWN -> 180f; else -> -90f }, x, y)
                val pulse = ((now % 490L) / 490f)
                for (step in 0..1) {
                    val lift = (pulse * .40f + step * .80f - .42f) * size
                    val cy = y - lift
                    path.rewind()
                    path.moveTo(x-size,cy+size*.28f); path.lineTo(x,cy-size*.42f); path.lineTo(x+size,cy+size*.28f)
                    path.lineTo(x+size,cy+size*.67f); path.lineTo(x,cy-size*.02f); path.lineTo(x-size,cy+size*.67f)
                    path.close()
                    ink.color = if (step==0) Color.WHITE else Color.argb((145+100*pulse).toInt(),255,242,248)
                    c.drawPath(path,ink)
                }
                c.restore()
            } else if (note.endTimeSeconds != null) {
                // A hollow grip becomes solid as soon as the hold is taken.
                val radius = min(w * .145f, half * .66f)
                ink.color = AppLook.Field.NOTE_INSET
                c.drawCircle(x, y, radius, ink)
                ink.color = Color.WHITE
                ink.style = Paint.Style.STROKE
                ink.strokeWidth = radius * .18f
                c.drawCircle(x, y, radius * .72f, ink)
                ink.style = Paint.Style.FILL
                if (held) c.drawCircle(x, y, radius * .38f, ink)
            } else {
                val h = min(half*.24f, w*.035f)
                plate(c, l+.18f,l+.82f,y-h*2.15f,y+h*2.15f,h*2,AppLook.Field.NOTE_INSET)
                plate(c, l+.22f,l+.78f,y-h,y+h,h,Color.WHITE)
            }
            if (fading && grabbed) c.restore()
            c.restore()
        }
        c.restore()
        ink.color = -1; ink.shader = mist
        c.drawRect(0f, 0f, width.toFloat(), top * 2, ink); ink.shader = null
        ink.color = (accent and 0xffffff) or 0x46000000
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 1.6f * d
        ink.strokeCap = Paint.Cap.ROUND
        c.drawPath(skyline, ink)
        ink.style = Paint.Style.FILL; ink.strokeCap = Paint.Cap.BUTT
        for (l in 0..2) if (now < flash[l]) {
            val life = (flash[l]-now)/245f
            val y = flashY[l]; val half = flashHalf[l]
            val color = flashColor[l] and 0x00ffffff
            c.save()
            tileFace(c,l.toFloat(),y,half,color or ((100*life).toInt() shl 24))
            // Stroke inward from the exact same rounded face, including its perspective and height.
            c.save()
            c.clipPath(path)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = (3f+4*life)*d
            tileFace(c,l.toFloat(),y,half,color or ((255*life).toInt() shl 24))
            ink.style = Paint.Style.FILL
            c.restore()
            c.restore()
        }
        // Task 8.4: a missed note leaves a red mark on the hit line of its lane, with a cross just under it.
        for (l in 0..2) if (now < missUntil[l]) {
            val life = (missUntil[l] - now).toFloat() / MISS_MARK_MS
            plate(c, l + .03f, l + .97f, hitY - 2.4f*d, hitY + 2.4f*d, d, Color.argb((235 * life).toInt(), 255, 78, 108))
            val x = xAt(l + .5f, hitY); val y = hitY + band * .55f; val s = min(widthAt(hitY) * .06f, 8*d)
            ink.style = Paint.Style.STROKE; ink.strokeWidth = 3*d; ink.strokeCap = Paint.Cap.ROUND
            ink.color = Color.argb((240 * life).toInt(), 255, 92, 120)
            c.drawLine(x - s, y - s, x + s, y + s, ink); c.drawLine(x - s, y + s, x + s, y - s, ink)
            ink.style = Paint.Style.FILL; ink.strokeCap = Paint.Cap.BUTT
        }
        // Task 8.6: a new stage's number, a moment in the middle of the field, fading out.
        if (now < stageUntil) {
            val fade = min(1f, (stageUntil - now) / (STAGE_MS * .4f))
            ink.typeface = gradeTypeface; ink.textAlign = Paint.Align.CENTER
            // On a short landscape field, leave the two lines of per-lane feedback clear.
            ink.textSize = minOf(30*d, width * .08f, span * .13f)
            val y = top + span * (if (span < 300*d) .51f else .42f)
            ink.style = Paint.Style.STROKE; ink.strokeWidth = 3*d; ink.strokeJoin = Paint.Join.ROUND
            ink.color = Color.argb((215 * fade).toInt(), 14, 19, 33)
            c.drawText(stageText, width * .5f, y, ink)
            ink.style = Paint.Style.FILL; ink.strokeJoin = Paint.Join.MITER
            ink.color = (accent and 0xffffff) or ((235 * fade).toInt() shl 24)
            c.drawText(stageText, width * .5f, y, ink)
        }
        // Task 8.4: grades over their lanes as translucent text with a soft outline instead of an opaque plate, so
        // the notes behind stay visible; one size for every lane, fitted to the longest grade.
        val labelY = top + span * .24f
        ink.typeface = gradeTypeface; ink.textAlign = Paint.Align.CENTER
        ink.textSize = minOf(24*d, width * .07f, span * .11f)
        ink.textSize *= min(1f, widthAt(labelY) * .92f / ink.measureText(perfectPlusText))
        val gradeSize = ink.textSize
        for (l in 0..2) if (now < labelUntil[l]) {
            val fade = min(1f, (labelUntil[l] - now) / (LABEL_MS * .35f))
            val x = xAt(l + .5f, labelY)
            ink.textSize = gradeSize
            ink.style = Paint.Style.STROKE; ink.strokeWidth = 3*d; ink.strokeJoin = Paint.Join.ROUND
            ink.color = Color.argb((215 * fade).toInt(), 14, 19, 33)
            c.drawText(labelText[l], x, labelY, ink)
            ink.style = Paint.Style.FILL; ink.strokeJoin = Paint.Join.MITER
            ink.color = (labelColor[l] and 0xffffff) or ((239 * fade).toInt() shl 24)
            c.drawText(labelText[l], x, labelY, ink)
            if (labelHint[l].isNotEmpty()) {
                ink.textSize = AppLook.Type.SMALL*d
                // Keep both hints legible on a chord, including narrow windows.
                ink.textSize *= min(1f, widthAt(labelY) * .96f / ink.measureText(labelHint[l]))
                ink.color = Color.argb((235 * fade).toInt(), 255, 255, 255)
                ink.setShadowLayer(3*d, 0f, d, Color.argb((200 * fade).toInt(), 0, 0, 0))
                c.drawText(labelHint[l], x, labelY + gradeSize * .75f + 6*d, ink)
                ink.clearShadowLayer()
            }
        }
        c.restore()
        if (fail >= 0f) {
            val y = flashY[lastLane]
            val x = xAt(lastLane + .5f, y)
            val eased = 1f - (1f - fail) * (1f - fail)
            c.drawColor(Color.argb((125 * eased).toInt(), 31, 9, 24))
            val intensity = (1f - fail)
            plate(c,lastLane+.02f,lastLane+.98f,top,height.toFloat(),4*d,
                Color.argb((65 * intensity).toInt(), 255, 83, 115))
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = d * (1f + intensity * 2f)
            ink.color = Color.argb((210 * intensity).toInt(),255,161,166)
            val radius = (10*d + eased * width * .45f)
            c.drawCircle(x, y, radius, ink)
            ink.style = Paint.Style.FILL
            for (i in 0 until 10) {
                val angle = (i * 2 * PI / 10) + .2
                val travel = eased * width * (.18f + i % 3 * .048f)
                val px = x + cos(angle).toFloat() * travel
                val py = y + sin(angle).toFloat() * travel + 14*d*fail*fail
                c.save(); c.rotate(i*37f + fail*80, px, py)
                ink.color = Color.argb((220 * intensity).toInt(),255,183 + i%3*19,170)
                c.drawRoundRect(px-3*d,py-1.4f*d,px+3*d,py+1.4f*d,d,d,ink)
                c.restore()
            }
            if (fail < 1f) postInvalidateOnAnimation()
        }
    }

    private fun laneAt(x: Float, y: Float) = floor((x-width*.5f)/widthAt(y)+1.5f).toInt().coerceIn(0,2)
    /** Inside a lane face: not above the field, not past the outer edges and not in a gap between lanes. */
    private fun insideLane(x: Float, y: Float, lane: Int) = y >= top && x >= xAt(lane+.015f,y) && x <= xAt(lane+.985f,y)
    private fun targetAt(x: Float, y: Float, lane: Int, at: Long): Int =
        if (y < top || x < xAt(lane+.015f,y) || x > xAt(lane+.985f,y)) -1 else noteIn(lane, y, at)

    /** The other lane across the nearest inner boundary, when the touch is within a few dp of it (task 3.2). */
    private fun neighbourAt(x: Float, y: Float): Int {
        val border = (1..2).minByOrNull { abs(x - xAt(it.toFloat(), y)) } ?: return -1
        if (y < top || abs(x - xAt(border.toFloat(), y)) > NEAR_BORDER_DP * d) return -1
        return if (x < xAt(border.toFloat(), y)) border else border - 1
    }

    /** The playable note of [lane] for a touch at height [y] at uptime [at] (milliseconds), or -1. */
    private fun noteIn(lane: Int, y: Float, at: Long): Int {
        val session = game ?: return -1
        val map = chart ?: return -1
        fun available(i: Int): Boolean {
            if (map.notes[i].lane != lane || session.headJudgementAt(i) != null ||
                session.ownerPointerIdAt(i) != null) return false
            // Audio timestamp confirmation may still be queued when another finger
            // arrives. Reserve the visible target immediately, before core ownership.
            for (j in 0 until contacts.size()) if (contacts.valueAt(j).tile == i) return false
            return true
        }
        // Task 8.5: the song time on screen at the touch; it is judged earlier by the input offset (task 8.11).
        val seen = TouchTarget.songTime(time, timeShownAt, at)
        val judged = seen - inputSeconds
        // The receptor stays usable when fast notes have small projected faces.
        // Rendering chooses a target only; the original audio-mapped event timestamp
        // still determines its grade in HoldGame.
        if (abs(y - hitY) <= max(24*d, widthAt(hitY)*.25f)) {
            // By the song time the touch is judged at, the lowest still-playable head first (TouchTarget).
            val target = TouchTarget.inReceptor(map.notes, lane, judged, first, last, ::available, session::headWindowSeconds)
            if (target >= 0) return target
        }
        // Elsewhere the touch has to be on a face, or next to one that reaches it within TouchTarget.REACH_SECONDS: faces
        // as they were on screen at the touch, and the way each of them travels in that time at its own place.
        val there = travel.distance(seen)
        val step = travel.distance(seen + TouchTarget.REACH_SECONDS) - there
        var nearest = -1
        var best = Float.MAX_VALUE
        for (i in first until last) {
            if (!available(i)) continue
            val distance = centers[i] - there
            val center = project(distance)
            val delta = abs(center-y)
            val outside = delta - halfHeight(i, distance)
            val slack = if (map.notes[i].swipe != null) 12*d else 3*d
            // Below a face the finger waits where it is going, above it where it has just been.
            val reach = if (y > center) project(distance - step) - center else center - project(distance + step)
            val priority = if (outside <= 0f) delta else height + outside
            if (priority < best && TouchTarget.takes(outside, slack, reach, judged - map.notes[i].timeSeconds, session.headWindowSeconds(i))) {
                nearest = i; best = priority
            }
        }
        return nearest
    }

    private fun motion(id: Int, x: Float, y: Float, at: Long, lifting: Boolean = false) {
        val contact = contacts[id] ?: return
        val note = chart?.notes?.getOrNull(contact.tile)
        if (note?.swipe != null) {
            val dx = x - contact.x
            val dy = y - contact.y
            if (contact.sent) return
            val expected = note.swipe!!
            val along = when (expected) { Swipe.LEFT -> -dx; Swipe.RIGHT -> dx; Swipe.UP -> -dy; Swipe.DOWN -> dy }
            swipeDrag[contact.tile] = along.coerceIn(0f, widthAt(contact.y)*.70f)
            invalidate()
            val slop = (widthAt(contact.y) * .055f).coerceIn(5*d, 7*d)
            val direction = swipeDirection(expected, dx, dy, slop) ?: return
            // Give a curved start time to turn into the intended stroke.
            if (direction != expected && !lifting) return
            contact.sent = true
            onTouchTile?.invoke(TileTouch(TouchKind.SWIPE,id,contact.lane,contact.tile,direction),at)
        } else if (!contact.sent && (note?.endTimeSeconds != null || game?.isFrozen == true || contact.tile == REGRIP) &&
            (x < xAt(contact.lane.toFloat(),y)-8*d || x > xAt(contact.lane+1f,y)+8*d)) {
            contact.sent = true
            onTouchTile?.invoke(TileTouch(TouchKind.LEAVE,id,contact.lane,contact.tile),at)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!acceptsInput) return true
        val p = event.actionIndex
        val id = event.getPointerId(p)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(p); val y = event.getY(p)
                var lane = laneAt(x,y)
                val inside = insideLane(x,y,lane)
                // A touch outside the lanes or a third finger is not part of play: no hit, stray or
                // miss, and it never ends a strict run. A tap into an empty lane still counts (task 3.2).
                if (contacts.size() >= FINGERS) return true
                val frozen = game?.isFrozen == true
                if (frozen && !inside) return true
                var tile = if (frozen) REGRIP else if (inside) targetAt(x,y,lane,event.eventTime) else -1
                // A few dp from a lane border a playable note takes the touch: in the gap the nearer lane's
                // first, inside a lane the neighbour's when the touched lane has none.
                val other = if (tile == -1) neighbourAt(x,y) else -1
                if (other >= 0) {
                    val own = if (inside) -1 else noteIn(lane, y, event.eventTime)
                    val across = if (own >= 0) -1 else noteIn(other, y, event.eventTime)
                    if (own >= 0) tile = own else if (across >= 0) { lane = other; tile = across }
                }
                if (tile == -1 && !inside) return true
                if (tile >= 0 && !touchedY[tile].isFinite()) {
                    touchedY[tile] = centerY(tile)
                    touchedHalf[tile] = halfHeight(tile, centers[tile] - origin)
                }
                contacts.put(id, Contact(x,y,tile,lane))
                onTouchTile?.invoke(TileTouch(TouchKind.DOWN,id,lane,tile),event.eventTime)
                press(lane)
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) {
                for (j in 0 until event.historySize) motion(event.getPointerId(i),event.getHistoricalX(i,j),event.getHistoricalY(i,j),event.getHistoricalEventTime(j))
                motion(event.getPointerId(i),event.getX(i),event.getY(i),event.eventTime)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0) forget(id, event.eventTime)
                else {
                    motion(id,event.getX(p),event.getY(p),event.eventTime,lifting = true)
                    contacts[id]?.let { onTouchTile?.invoke(TileTouch(TouchKind.UP,id,it.lane,it.tile),event.eventTime); release(it.lane) }
                    contacts.remove(id)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
            MotionEvent.ACTION_CANCEL -> IntArray(contacts.size()) { contacts.keyAt(it) }.forEach { forget(it, event.eventTime) }
        }
        return true
    }

    /** The system took this pointer back (palm rejection, a system gesture): no hit, miss or release (task 3.1). */
    private fun forget(id: Int, at: Long) {
        val contact = contacts[id] ?: return
        if (contact.tile in swipeDrag.indices) { swipeDrag[contact.tile] = 0f; invalidate() }
        contacts.remove(id)
        release(contact.lane)
        onTouchTile?.invoke(TileTouch(TouchKind.CANCEL,id,contact.lane,contact.tile),at)
    }

    /** Task 8.4: the lane lights up and a light haptic tick goes out as soon as a finger lands. */
    private fun press(lane: Int) {
        pressed[lane]++
        hapticTicks++
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        invalidate()
    }

    private fun release(lane: Int) {
        if (pressed[lane] > 0 && --pressed[lane] == 0) released[lane] = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun pressLevel(lane: Int, now: Long): Float = when {
        pressed[lane] > 0 -> 1f
        now < released[lane] + PRESS_FADE_MS -> (released[lane] + PRESS_FADE_MS - now).toFloat() / PRESS_FADE_MS
        else -> 0f
    }

    override fun performClick(): Boolean { super.performClick(); return true }
    private companion object {
        const val REGRIP = -2
        const val SWIPE_FADE_MS = 235L
        /** How long a grade stays over its lane, how long a missed note marks the hit line, how a lane glow fades. */
        const val LABEL_MS = 430L
        const val MISS_MARK_MS = 560L
        const val PRESS_FADE_MS = 140L
        /** How far above the hit line a touched lane glows, as a share of the field. */
        const val PRESS_REACH = .34f
        /** Task 8.6: streak lengths where the lanes glow more, and the glow's alpha at each step. */
        val STREAK_STEPS = intArrayOf(10, 25, 50, 100)
        val STREAK_ALPHA = intArrayOf(0, 0x30, 0x48, 0x64, 0x88)
        const val STAGE_MS = 1300L
        /** The height the system honours for gesture exclusion on each edge. */
        const val EDGE_GUARD_DP = 200
        /** Two thumbs; HoldGame keeps the same number of pointers. */
        const val FINGERS = 2
        /** How far from a lane border a touch can still belong to the neighbouring lane. */
        const val NEAR_BORDER_DP = 6f
    }
}
