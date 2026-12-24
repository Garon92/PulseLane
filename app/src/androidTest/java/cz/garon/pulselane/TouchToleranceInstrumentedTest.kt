package cz.garon.pulselane

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Actual Android View/MotionEvent routing with a fixed timestamp-to-song-time fixture.
 * No AudioTrack or listening claim: TilePlayInstrumentedTest covers the audio-clock path.
 * Expectations come from the receptor/input contract, not the projected tile dimensions.
 */
@RunWith(AndroidJUnit4::class)
class TouchToleranceInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun lateExtremeReceptorAcceptsPerfectAndGreatTouchesAcrossViewHeights() = onMain {
        for (height in listOf(480, 720)) for (offset in listOf(-.120, -.080, .080, .120)) {
            val h = Harness(listOf(Note(18.0, 1, 4)), height)
            val t = 18.0 + offset
            h.send(MotionEvent.ACTION_DOWN, t, listOf(h.pointer(10, .5f)))
            h.send(MotionEvent.ACTION_UP, t + .005, listOf(h.pointer(10, .5f)))
            assertEquals("height=$height offset=$offset", listOf(0), h.downTargets)
            assertEquals(if (abs(offset) <= .080) Judgement.PERFECT else Judgement.GREAT,
                h.session.headJudgementAt(0))
            assertEquals(0, h.session.strayTapCount)
        }
    }

    @Test fun lateExtremeArrowsKeepTheirDeclaredEarlyAndLateHeadWindows() = onMain {
        for (offset in listOf(-.200, -.120, -.080, .080, .120, .200)) {
            val h = Harness(listOf(Note(18.0, 1, 4, swipe = Swipe.UP)))
            val t = 18.0 + offset
            h.send(MotionEvent.ACTION_DOWN, t, listOf(h.pointer(10, .5f)))
            h.send(MotionEvent.ACTION_MOVE, t + .035, listOf(h.pointer(10, .5f, -14f)))
            h.send(MotionEvent.ACTION_UP, t + .040, listOf(h.pointer(10, .5f, -14f)))
            assertEquals("offset=$offset", listOf(0), h.downTargets)
            assertEquals(if (abs(offset) <= .140) Judgement.PERFECT_PLUS else Judgement.PERFECT,
                h.session.headJudgementAt(0))
            assertEquals(0, h.session.strayTapCount)
        }
    }

    @Test fun rapidTapsAndReservedArrowsChooseDistinctHeadsBeforeAudioConfirmation() = onMain {
        val taps = Harness(listOf(Note(18.0, 1, 4), Note(18.17, 1, 4)))
        for (t in listOf(17.92, 18.09)) {
            taps.send(MotionEvent.ACTION_DOWN, t, listOf(taps.pointer(10, .5f)))
            taps.send(MotionEvent.ACTION_UP, t + .005, listOf(taps.pointer(10, .5f)))
        }
        assertEquals(listOf(0, 1), taps.downTargets)
        assertEquals(Judgement.PERFECT, taps.session.headJudgementAt(0))
        assertEquals(Judgement.PERFECT, taps.session.headJudgementAt(1))
        assertEquals(0, taps.session.strayTapCount)

        for (deferred in listOf(false, true)) {
            val h = Harness(listOf(Note(18.0, 1, 4, swipe = Swipe.UP),
                Note(18.17, 1, 4, swipe = Swipe.UP)), deferred = deferred)
            h.send(MotionEvent.ACTION_DOWN, 18.0, listOf(h.pointer(10, .46f)))
            h.send(MotionEvent.ACTION_POINTER_DOWN, 18.04,
                listOf(h.pointer(10, .46f), h.pointer(11, .54f)), actionIndex = 1)
            assertEquals("deferred=$deferred", listOf(0, 1), h.downTargets)
            if (deferred) {
                assertNull(h.session.ownerPointerIdAt(0))
                assertNull(h.session.ownerPointerIdAt(1))
                h.flush()
            }
            assertEquals(10, h.session.ownerPointerIdAt(0))
            assertEquals(11, h.session.ownerPointerIdAt(1))
            h.send(MotionEvent.ACTION_MOVE, 18.065,
                listOf(h.pointer(10, .46f, -14f), h.pointer(11, .54f, -14f)))
            h.send(MotionEvent.ACTION_POINTER_UP, 18.070,
                listOf(h.pointer(10, .46f, -14f), h.pointer(11, .54f, -14f)), actionIndex = 1)
            h.send(MotionEvent.ACTION_UP, 18.075, listOf(h.pointer(10, .46f, -14f)))
            assertEquals(Judgement.PERFECT_PLUS, h.session.headJudgementAt(0))
            assertEquals(Judgement.PERFECT_PLUS, h.session.headJudgementAt(1))
            assertEquals(0, h.session.strayTapCount)
        }
    }

    @Test fun receptorPrefersEligibleHeadAndStillRejectsInvalidOrFarEarlyTouches() = onMain {
        val competing = Harness(listOf(Note(18.0, 1, 4), Note(18.3, 1, 4, swipe = Swipe.UP)))
        competing.send(MotionEvent.ACTION_DOWN, 18.08, listOf(competing.pointer(10, .5f)))
        competing.send(MotionEvent.ACTION_UP, 18.085, listOf(competing.pointer(10, .5f)))
        assertEquals(listOf(0), competing.downTargets)
        assertEquals(Judgement.PERFECT, competing.session.headJudgementAt(0))
        assertNull(competing.session.headJudgementAt(1))

        // Above the field is outside play since task 3.2: the touch does not hit and does not count.
        val above = Harness(listOf(Note(18.0, 1, 4)))
        val invalid = Pointer(10, above.view.width * .5f, above.view.height * .02f)
        above.send(MotionEvent.ACTION_DOWN, 18.0, listOf(invalid))
        above.send(MotionEvent.ACTION_UP, 18.005, listOf(invalid))
        assertEquals(emptyList<Int>(), above.downTargets)
        assertNull(above.session.headJudgementAt(0))
        assertEquals(0, above.session.strayTapCount)

        val early = Harness(listOf(Note(18.0, 1, 4)))
        early.view.showTime(17.5)
        // Read the actual rendered face solely to exercise the preserved direct-face path.
        val center = GameView::class.java.getDeclaredMethod("centerY", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(early.view, 0) as Float
        val face = Pointer(10, early.view.width * .5f, center)
        early.send(MotionEvent.ACTION_DOWN, 17.5, listOf(face))
        early.send(MotionEvent.ACTION_UP, 17.505, listOf(face))
        assertEquals(listOf(0), early.downTargets)
        assertEquals(Judgement.MISS, early.session.headJudgementAt(0))
        assertEquals(0, early.session.strayTapCount)
    }

    /**
     * Review of release J: with a touch offset a tap is judged earlier (or later) than it is drawn, and the receptor picks
     * its note by the judged time. Picked by the drawn time, a tap the judge takes found no note and counted as a stray.
     */
    @Test fun receptorPicksByTheJudgedTimeWhenATouchOffsetIsSet() = onMain {
        // Judged 60 ms earlier than drawn: a tap drawn 190 ms after the note is 130 ms late, inside the 140 ms window.
        val late = Harness(listOf(Note(18.0, 1, 4)), touchOffset = .06)
        late.send(MotionEvent.ACTION_DOWN, 18.19, listOf(late.pointer(10, .5f)))
        late.send(MotionEvent.ACTION_UP, 18.195, listOf(late.pointer(10, .5f)))
        assertEquals(listOf(0), late.downTargets)
        assertEquals(Judgement.GREAT, late.session.headJudgementAt(0))
        assertEquals(0, late.session.strayTapCount)

        // Judged 60 ms later than drawn: a tap drawn 190 ms before the note is 130 ms early, a hit as well.
        val early = Harness(listOf(Note(18.0, 1, 4)), touchOffset = -.06)
        early.send(MotionEvent.ACTION_DOWN, 17.81, listOf(early.pointer(10, .5f)))
        early.send(MotionEvent.ACTION_UP, 17.815, listOf(early.pointer(10, .5f)))
        assertEquals(listOf(0), early.downTargets)
        assertEquals(Judgement.GREAT, early.session.headJudgementAt(0))
        assertEquals(0, early.session.strayTapCount)

        // A fast pair still gives a slightly late tap its own, lower note: 18.15 drawn is 18.09 judged.
        val pair = Harness(listOf(Note(18.0, 1, 4), Note(18.17, 1, 4)), touchOffset = .06)
        pair.send(MotionEvent.ACTION_DOWN, 18.15, listOf(pair.pointer(10, .5f)))
        pair.send(MotionEvent.ACTION_UP, 18.155, listOf(pair.pointer(10, .5f)))
        assertEquals(listOf(0), pair.downTargets)
        assertEquals(Judgement.GREAT, pair.session.headJudgementAt(0))
        assertNull(pair.session.headJudgementAt(1))
        assertEquals(0, pair.session.strayTapCount)
    }

    @Test fun slightlyLateFastPairConsumesTheLowerPendingTileBeforeTheNextOne() = onMain {
        val h = Harness(listOf(Note(18.0, 1, 4), Note(18.17, 1, 4)))
        h.send(MotionEvent.ACTION_DOWN, 18.09, listOf(h.pointer(10, .5f)))
        h.send(MotionEvent.ACTION_UP, 18.095, listOf(h.pointer(10, .5f)))
        assertEquals(listOf(0), h.downTargets)
        assertEquals(Judgement.GREAT, h.session.headJudgementAt(0))
        assertNull(h.session.headJudgementAt(1))
        h.send(MotionEvent.ACTION_DOWN, 18.25, listOf(h.pointer(10, .5f)))
        h.send(MotionEvent.ACTION_UP, 18.255, listOf(h.pointer(10, .5f)))
        assertEquals(listOf(0, 1), h.downTargets)
        assertEquals(Judgement.PERFECT, h.session.headJudgementAt(1))
        assertEquals(0, h.session.missCount)
        assertEquals(0, h.session.strayTapCount)
    }

    /** Task 3.1: a pointer the system takes back is no hit, miss or release; a real lift still releases. */
    @Test fun cancelledPointersAreNoHitMissOrRelease() = onMain {
        val palm = Harness(listOf(Note(18.0, 0, 4, 19.0), Note(18.3, 2, 4)))
        val holder = palm.pointer(10, 1 / 6f)
        val other = palm.pointer(11, 5 / 6f)
        palm.send(MotionEvent.ACTION_DOWN, 18.0, listOf(holder))
        palm.send(MotionEvent.ACTION_POINTER_DOWN, 18.3, listOf(holder, other), actionIndex = 1)
        palm.send(MotionEvent.ACTION_POINTER_UP, 18.5, listOf(holder, other), actionIndex = 0, flags = MotionEvent.FLAG_CANCELED)
        palm.send(MotionEvent.ACTION_UP, 18.6, listOf(other))
        assertEquals(listOf(10 to TouchKind.DOWN, 11 to TouchKind.DOWN, 10 to TouchKind.CANCEL, 11 to TouchKind.UP), palm.touches)
        assertTrue("The cancelled finger did not release the hold", palm.session.isHoldViable(0))
        palm.session.advance(19.1)
        assertEquals(Judgement.PERFECT_PLUS, palm.session.tailJudgementAt(0))
        assertEquals(Judgement.PERFECT_PLUS, palm.session.headJudgementAt(1))
        assertEquals(0, palm.session.missCount)
        assertEquals(0, palm.session.strayTapCount)

        for (cancelled in listOf(true, false)) {
            val h = Harness(listOf(Note(18.0, 1, 4, 19.0)))
            val finger = h.pointer(10, .5f)
            h.send(MotionEvent.ACTION_DOWN, 18.0, listOf(finger))
            h.send(if (cancelled) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 18.5, listOf(finger))
            assertEquals(listOf(10 to TouchKind.DOWN, 10 to if (cancelled) TouchKind.CANCEL else TouchKind.UP), h.touches)
            h.session.advance(19.1)
            // A system cancel keeps the hold; lifting the finger early still shortens it.
            assertEquals(if (cancelled) Judgement.PERFECT_PLUS else Judgement.GREAT, h.session.tailJudgementAt(0))
            assertEquals(0, h.session.missCount)
        }
    }

    /** Task 3.2: edges, gaps between lanes and a third finger are not part of play; an empty lane still counts. */
    @Test fun offLaneTouchesAndAThirdFingerAreNotPartOfPlay() = onMain {
        val h = Harness(listOf(Note(18.0, 1, 4)))
        val receptor = h.view.height * .775f
        val xAt = GameView::class.java.getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        fun x(lane: Float) = xAt.invoke(h.view, lane, receptor) as Float
        val density = instrumentation.targetContext.resources.displayMetrics.density
        // A second before the note nothing is playable; near a playable note the gap belongs to it (see below).
        for ((id, x) in listOf(20 to x(0f) - 3 * density, 21 to x(1f), 22 to x(3f) + 3 * density)) {
            h.send(MotionEvent.ACTION_DOWN, 17.0, listOf(Pointer(id, x, receptor)))
            h.send(MotionEvent.ACTION_UP, 17.005, listOf(Pointer(id, x, receptor)))
        }
        assertEquals("Outer edges and the gap send nothing", emptyList<Pair<Int, TouchKind>>(), h.touches)
        assertEquals(0, h.session.strayTapCount)
        h.send(MotionEvent.ACTION_DOWN, 18.0, listOf(h.pointer(23, 1 / 6f)))
        h.send(MotionEvent.ACTION_UP, 18.005, listOf(h.pointer(23, 1 / 6f)))
        assertEquals("A tap into an empty lane still counts", 1, h.session.strayTapCount)
        assertNull(h.session.headJudgementAt(0))

        // Two thumbs hold; a third finger in the free lane used to count as a stray and end a strict run.
        val third = Harness(listOf(Note(18.0, 0, 4, 19.0), Note(18.0, 2, 4, 19.0)))
        val left = third.pointer(10, 1 / 6f)
        val right = third.pointer(11, 5 / 6f)
        val extra = third.pointer(12, .5f)
        third.send(MotionEvent.ACTION_DOWN, 18.0, listOf(left))
        third.send(MotionEvent.ACTION_POINTER_DOWN, 18.0, listOf(left, right), actionIndex = 1)
        third.send(MotionEvent.ACTION_POINTER_DOWN, 18.2, listOf(left, right, extra), actionIndex = 2)
        third.send(MotionEvent.ACTION_POINTER_UP, 18.25, listOf(left, right, extra), actionIndex = 2)
        assertTrue("The third finger sends nothing", third.touches.none { it.first == 12 })
        assertEquals(0, third.session.strayTapCount)
        assertTrue(third.session.isHoldViable(0) && third.session.isHoldViable(1))
    }

    /** Task 3.2: a few dp from a lane border the touch belongs to the neighbour when only it has a playable note. */
    @Test fun borderTouchesGoToTheOnlyPlayableNeighbour() = onMain {
        val density = instrumentation.targetContext.resources.displayMetrics.density
        fun tap(notes: List<Note>, x: (Harness) -> Float): Harness = Harness(notes).also { h ->
            val y = h.view.height * .775f
            h.send(MotionEvent.ACTION_DOWN, 18.0, listOf(Pointer(10, x(h), y)))
            h.send(MotionEvent.ACTION_UP, 18.005, listOf(Pointer(10, x(h), y)))
        }
        fun border(h: Harness) = GameView::class.java.getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(h.view, 1f, h.view.height * .775f) as Float
        val single = listOf(Note(18.0, 1, 4))

        for (x in listOf<(Harness) -> Float>({ border(it) - 3 * density }, { border(it) - 1 }, { border(it) })) {
            val h = tap(single, x)
            assertEquals("Inside lane 0 or in the gap, the touch goes to lane 1", Judgement.PERFECT_PLUS, h.session.headJudgementAt(0))
            assertEquals(0, h.session.strayTapCount)
        }
        val far = tap(single) { border(it) - 10 * density }
        assertNull("Farther inside lane 0 the touch stays there", far.session.headJudgementAt(0))
        assertEquals(1, far.session.strayTapCount)

        val both = tap(listOf(Note(18.0, 0, 4), Note(18.0, 1, 4))) { border(it) - 3 * density }
        assertEquals("The touched lane keeps its own note", Judgement.PERFECT_PLUS, both.session.headJudgementAt(0))
        assertNull(both.session.headJudgementAt(1))
        assertEquals(0, both.session.strayTapCount)
    }

    /**
     * The owner's report of 24. 11. 2026: outside the band at the hit line a tap counted only with the face under the
     * finger, with half a millimetre of slack at every speed, so taps on time a little off a fast note were strays. A face
     * also takes a touch it reaches within TouchTarget.REACH_SECONDS; farther from every face the lane is empty as before.
     */
    @Test fun aFaceTakesATouchItReachesWithinAMomentAndAnEmptyLaneStaysAStray() = onMain {
        // The finger waits below the face 20 ms early, or lands above it 120 ms early or 130 ms late.
        data class Case(val error: Double, val below: Boolean, val grade: Judgement, val moments: List<Double>)
        val cases = listOf(Case(-.02, true, Judgement.PERFECT_PLUS, listOf(.04, .08)), Case(-.12, false, Judgement.GREAT, listOf(.04, .08)),
            // Late and above the face, a touch farther away is back in the band at the line, which goes by time alone.
            Case(.13, false, Judgement.GREAT, listOf(.03)))
        for (case in cases) for (moment in case.moments) {
            val h = Harness(listOf(Note(18.0, 1, 4)))
            val t = 18.0 + case.error
            // Where the face's edge is that moment later (below) or was that moment earlier (above).
            val y = if (case.below) h.face(0, t + moment).bottom else h.face(0, t - moment).top
            val now = h.face(0, t)
            val label = "error=${case.error} below=${case.below} moment=$moment y=${y - h.hitY} face=${now.top - h.hitY}..${now.bottom - h.hitY}"
            assertTrue("Outside the band at the line: $label", abs(y - h.hitY) > h.band)
            assertTrue("Off the face and its slack: $label", if (case.below) y > now.bottom + 3 * h.density else y < now.top - 3 * h.density)
            val finger = Pointer(10, h.view.width * .5f, y)
            h.send(MotionEvent.ACTION_DOWN, t, listOf(finger))
            h.send(MotionEvent.ACTION_UP, t + .005, listOf(finger))
            if (moment < TouchTarget.REACH_SECONDS) {
                assertEquals(label, listOf(0), h.downTargets)
                assertEquals(label, case.grade, h.session.headJudgementAt(0))
                assertEquals(label, 0, h.session.strayTapCount)
            } else {
                assertEquals(label, listOf(-1), h.downTargets)
                assertNull(label, h.session.headJudgementAt(0))
                assertEquals(label, 1, h.session.strayTapCount)
            }
        }
    }

    /** Next to a face a touch can only become a hit: outside the note's window it is a stray and the note stays playable. */
    @Test fun aTouchNextToAFaceOutsideItsWindowIsAStrayAndNotAMiss() = onMain {
        val t = 18.0 - .25
        val near = Harness(listOf(Note(18.0, 1, 4)))
        val y = near.face(0, t + .03).bottom
        assertTrue(y > near.face(0, t).bottom + 3 * near.density && abs(y - near.hitY) > near.band)
        near.send(MotionEvent.ACTION_DOWN, t, listOf(Pointer(10, near.view.width * .5f, y)))
        near.send(MotionEvent.ACTION_UP, t + .005, listOf(Pointer(10, near.view.width * .5f, y)))
        assertEquals(listOf(-1), near.downTargets)
        assertNull(near.session.headJudgementAt(0))
        assertEquals(1, near.session.strayTapCount)
        assertEquals(0, near.session.missCount)
        // The note is still there for its own time.
        near.send(MotionEvent.ACTION_DOWN, 18.0, listOf(near.pointer(11, .5f)))
        near.send(MotionEvent.ACTION_UP, 18.005, listOf(near.pointer(11, .5f)))
        assertEquals(Judgement.PERFECT_PLUS, near.session.headJudgementAt(0))

        // On the face itself the judge still grades a touch that early, as before: the note is gone.
        val on = Harness(listOf(Note(18.0, 1, 4)))
        val centre = on.face(0, t).center
        on.send(MotionEvent.ACTION_DOWN, t, listOf(Pointer(10, on.view.width * .5f, centre)))
        on.send(MotionEvent.ACTION_UP, t + .005, listOf(Pointer(10, on.view.width * .5f, centre)))
        assertEquals(listOf(0), on.downTargets)
        assertEquals(Judgement.MISS, on.session.headJudgementAt(0))
        assertEquals(0, on.session.strayTapCount)
    }

    /**
     * Faces are compared with the finger as they were on screen at the touch (task 8.5), not as the last frame drew them:
     * a frame is drawn for a moment a little after it is made and a touch comes between two of them.
     */
    @Test fun facesAreWhereTheyWereOnScreenAtTheTouch() = onMain {
        val t = 18.0 - .02
        // The last frame shows the song 40 ms before the touch: by that frame the face would be 80 ms from the finger.
        val older = Harness(listOf(Note(18.0, 1, 4)))
        val below = Pointer(10, older.view.width * .5f, older.face(0, t + .04).bottom)
        assertTrue(below.y > older.face(0, t - .04).bottom + older.reach(0, t - .04, below = true) + 3 * older.density)
        older.send(MotionEvent.ACTION_DOWN, t, listOf(below), screen = t - .04)
        older.send(MotionEvent.ACTION_UP, t + .005, listOf(below), screen = t - .04)
        assertEquals(listOf(0), older.downTargets)
        assertEquals(Judgement.PERFECT_PLUS, older.session.headJudgementAt(0))
        assertEquals(0, older.session.strayTapCount)

        // The last frame is made for 40 ms after the touch: by it the face has gone 80 ms past the finger above it.
        val newer = Harness(listOf(Note(18.0, 1, 4)))
        val above = Pointer(10, newer.view.width * .5f, newer.face(0, t - .04).top)
        assertTrue(above.y < newer.face(0, t + .04).top - newer.reach(0, t + .04, below = false) - 3 * newer.density)
        assertTrue(abs(above.y - newer.hitY) > newer.band)
        newer.send(MotionEvent.ACTION_DOWN, t, listOf(above), screen = t + .04)
        newer.send(MotionEvent.ACTION_UP, t + .005, listOf(above), screen = t + .04)
        assertEquals(listOf(0), newer.downTargets)
        assertEquals(Judgement.PERFECT_PLUS, newer.session.headJudgementAt(0))
        assertEquals(0, newer.session.strayTapCount)
    }

    private data class Pointer(val id: Int, val x: Float, val y: Float)
    private data class Face(val center: Float, val half: Float) { val top get() = center - half; val bottom get() = center + half }

    /** [touchOffset]: the input offset in seconds; touches are judged that much earlier than they are drawn (task 8.11). */
    private inner class Harness(notes: List<Note>, heightDp: Int = 720, var deferred: Boolean = false, private val touchOffset: Double = 0.0) {
        val density = instrumentation.targetContext.resources.displayMetrics.density
        private val baseMillis = SystemClock.uptimeMillis()
        private var downMillis = baseMillis
        private val queued = mutableListOf<Pair<TileTouch, Long>>()
        val downTargets = mutableListOf<Int>()
        val touches = mutableListOf<Pair<Int, TouchKind>>()
        private val fixtureChart = createFixtureChart(notes)
        val session = HoldGame(fixtureChart)
        val view = GameView(instrumentation.targetContext).apply {
            val w = (360 * density).roundToInt()
            val h = (heightDp * density).roundToInt()
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
            bind(fixtureChart, session)
            acceptsInput = true
            inputSeconds = touchOffset
            onTouchTile = { touch, millis ->
                if (touch.kind == TouchKind.DOWN) downTargets += touch.target
                touches += touch.finger to touch.kind
                if (deferred) queued += touch to millis else commit(touch, millis)
            }
        }

        fun pointer(id: Int, xFraction: Float, yOffsetDp: Float = 0f) =
            Pointer(id, view.width * xFraction, view.height * .775f + yOffsetDp * density)

        val hitY get() = view.height * .775f
        private fun method(name: String, vararg types: Class<*>) = GameView::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true }
        private fun value(name: String) = GameView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(view)
        /** Half the height of the band around the hit line where a touch takes its note by time alone. */
        val band get() = max(24 * density, method("widthAt", Float::class.javaPrimitiveType!!).invoke(view, hitY) as Float * .25f)
        private fun distance(note: Int, time: Double): Double {
            view.showTime(time)
            return (value("centers") as DoubleArray)[note] - value("origin") as Double
        }
        private fun project(distance: Double) = method("project", Double::class.javaPrimitiveType!!).invoke(view, distance) as Float

        /** The face of [note] as the field draws it at the song's [time]. */
        fun face(note: Int, time: Double): Face {
            val distance = distance(note, time)
            return Face(project(distance), method("halfHeight", Int::class.javaPrimitiveType!!, Double::class.javaPrimitiveType!!).invoke(view, note, distance) as Float)
        }

        /** How far [note]'s face travels in TouchTarget.REACH_SECONDS from [time] on ([below]) or travelled up to it. */
        fun reach(note: Int, time: Double, below: Boolean): Float {
            val travel = value("travel") as NoteTravel
            val step = travel.distance(time + TouchTarget.REACH_SECONDS) - travel.distance(time)
            val distance = distance(note, time)
            return if (below) project(distance - step) - project(distance) else project(distance) - project(distance + step)
        }

        fun flush() {
            queued.forEach { (touch, millis) -> commit(touch, millis) }
            queued.clear()
            deferred = false
        }

        private fun commit(touch: TileTouch, millis: Long) {
            val time = (millis - baseMillis) / 1000.0 - touchOffset
            when (touch.kind) {
                TouchKind.DOWN -> session.down(touch.finger, touch.lane, time, session.inputSegment, touch.target)
                TouchKind.SWIPE -> session.swipe(touch.finger, requireNotNull(touch.direction), time, session.inputSegment)
                TouchKind.LEAVE -> session.move(touch.finger, false, time, session.inputSegment)
                TouchKind.UP -> session.up(touch.finger, time, session.inputSegment)
                TouchKind.CANCEL -> session.cancel(touch.finger, time, session.inputSegment)
            }
        }

        /** [screen]: the song time the last frame shows, for its own moment; the touch comes at [time]. */
        fun send(action: Int, time: Double, pointers: List<Pointer>, actionIndex: Int = 0, flags: Int = 0, screen: Double? = null) {
            if (screen == null) view.showTime(time) else view.showTime(screen, baseMillis + screen * 1000)
            val millis = baseMillis + (time * 1000).roundToLong()
            if (action == MotionEvent.ACTION_DOWN) downMillis = millis
            val properties = pointers.map { p -> MotionEvent.PointerProperties().apply {
                id = p.id; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }.toTypedArray()
            val coordinates = pointers.map { p -> MotionEvent.PointerCoords().apply {
                x = p.x; y = p.y; pressure = 1f; size = 1f
            } }.toTypedArray()
            val event = MotionEvent.obtain(downMillis, millis,
                action or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pointers.size,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private fun createFixtureChart(notes: List<Note>): Chart {
        // The same test APK can demonstrate the spatial failure on archived 0.16.
        // That runtime has the nine-field Chart; 0.17 adds optional scrollPace.
        // Read the installed core's version rather than an inlined compile-time value.
        val version = ChartGenerator::class.java.getField("ALGORITHM_VERSION").get(null) as String
        val constructor = Chart::class.java.constructors.single {
            it.parameterTypes.size in 9..10 && it.parameterTypes.first() == Double::class.javaPrimitiveType
        }
        val arguments = mutableListOf<Any?>(20.0, Difficulty.EXTREME, "9".repeat(64), version,
            0, 120.0, (0..4).map { Stage(it, it * 4.0, (it + 1) * 4.0) }, notes, null)
        if (constructor.parameterTypes.size == 10) arguments.add(null)
        return constructor.newInstance(*arguments.toTypedArray()) as Chart
    }

    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
}
