package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 8.5: a touch at the hit line takes its note by its own time. */
class TouchTargetTest {
    // A fast pair in lane 1, a note in lane 0 between them, and a later note in lane 1.
    private val notes = listOf(Note(1.00, 1, 0), Note(1.05, 0, 0), Note(1.10, 1, 0), Note(2.00, 1, 0))
    private fun pick(time: Double, available: (Int) -> Boolean = { true }) =
        TouchTarget.inReceptor(notes, 1, time, 0, notes.size, available) { .08 }

    @Test fun `a slightly late tap in a fast pair takes the lower note`() {
        assertEquals(0, pick(1.07))
        // Once that one is judged the next takes the tap.
        assertEquals(2, pick(1.07) { it != 0 })
    }

    @Test fun `other lanes, unavailable notes and times outside the window take nothing`() {
        assertEquals(-1, TouchTarget.inReceptor(notes, 2, 1.0, 0, notes.size, { true }) { .08 })
        assertEquals(-1, pick(1.5))
        assertEquals(-1, pick(1.0) { false })
        // The window's edge still counts.
        assertEquals(3, pick(1.92))
        assertEquals(-1, TouchTarget.inReceptor(notes, 1, 1.0, 1, 2, { true }) { .08 })
    }

    @Test fun `the touch time moves the time on screen by its distance, at most a tenth of a second`() {
        assertEquals(1.016, TouchTarget.songTime(1.0, 5000.0, 5016), 1e-12)
        assertEquals(.99, TouchTarget.songTime(1.0, 5000.0, 4990), 1e-12)
        assertEquals(1.1, TouchTarget.songTime(1.0, 5000.0, 5400), 1e-12)
        assertEquals(1.0, TouchTarget.songTime(1.0, Double.NaN, 5400), 0.0)
    }

    @Test fun `with an input offset the touch takes its note by the time it is judged at`() {
        // Judged 60 ms earlier than drawn, also when the touch came a frame after the time on screen.
        assertEquals(1.01, TouchTarget.songTime(1.07, Double.NaN, 0, .06), 1e-12)
        assertEquals(.956, TouchTarget.songTime(1.0, 5000.0, 5016, .06), 1e-12)
        // A tap drawn 70 ms before the last note is judged 130 ms before it, outside the window: nothing to take.
        assertEquals(-1, pick(TouchTarget.songTime(1.93, Double.NaN, 0, .06)))
        // A tap drawn 130 ms after it is judged 70 ms after it and takes it.
        assertEquals(3, pick(TouchTarget.songTime(2.13, Double.NaN, 0, .06)))
        // By the drawn time the same two touches would bind the other way round, against the judge.
        assertEquals(3, pick(TouchTarget.songTime(1.93, Double.NaN, 0)))
        assertEquals(-1, pick(TouchTarget.songTime(2.13, Double.NaN, 0)))
        // A negative offset judges later than drawn.
        assertEquals(3, pick(TouchTarget.songTime(1.87, Double.NaN, 0, -.06)))
    }

    /** The owner's report of 24. 11. 2026: taps that felt on time did not count; an empty lane must stay no hit. */
    @Test fun `a face takes a touch on it at any time and next to it only within its reach and window`() {
        // On the face, and within the slack for the finger, whatever the time: the judge grades it.
        assertTrue(TouchTarget.takes(-5f, 3f, 20f, -.5, .16))
        assertTrue(TouchTarget.takes(3f, 3f, 20f, .5, .16))
        // Next to the face as far as the reach, while the head window holds the touch; both edges still count.
        assertTrue(TouchTarget.takes(4f, 3f, 20f, .1, .16))
        assertTrue(TouchTarget.takes(23f, 3f, 20f, -.16, .16))
        assertFalse(TouchTarget.takes(4f, 3f, 20f, -.17, .16))
        assertFalse(TouchTarget.takes(23f, 3f, 20f, .161, .16))
        // Farther than the reach never, on time or not: an empty lane is no hit.
        assertFalse(TouchTarget.takes(23.5f, 3f, 20f, 0.0, .16))
        assertFalse(TouchTarget.takes(400f, 3f, 20f, 0.0, .16))
        // Without a reach only the face and its slack are left, as before the reach.
        assertTrue(TouchTarget.takes(3f, 3f, 0f, 0.0, .16))
        assertFalse(TouchTarget.takes(3.5f, 3f, 0f, 0.0, .16))
    }

    @Test fun `a touch taken next to a face is a hit for the judge, never a miss, for taps, holds and arrows`() {
        val chart = Chart(12.0, Difficulty.EXTREME, "a".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, 120.0,
            listOf(Stage(0, 0.0, 12.0)), listOf(Note(3.0, 1, 0), Note(5.0, 1, 0, 6.0), Note(8.0, 1, 0, swipe = Swipe.UP)))
        var taken = 0
        var refused = 0
        for (index in chart.notes.indices) for (step in -300..300) {
            val error = step / 1000.0
            val game = HoldGame(chart)
            // A gap inside the reach and outside the slack: only the head window decides.
            if (!TouchTarget.takes(10f, 3f, 20f, error, game.headWindowSeconds(index))) { refused++; continue }
            taken++
            val hit = game.down(7, 1, chart.notes[index].timeSeconds + error, game.inputSegment, index)
            assertNotEquals("note $index, $step ms", Judgement.MISS, hit?.judgement)
            assertEquals("note $index, $step ms", 0, game.missCount)
            assertEquals("note $index, $step ms", 0, game.strayTapCount)
            // A tap and a hold's head are graded at once; an arrow is held for its stroke.
            if (chart.notes[index].swipe == null) assertNotNull(hit) else assertEquals(7, game.ownerPointerIdAt(index))
        }
        // The three windows differ (160, 140 and 230 ms); each is taken whole and nothing beyond it.
        assertEquals(2 * 160 + 1 + 2 * 140 + 1 + 2 * 230 + 1, taken)
        assertEquals(3 * 601 - taken, refused)
    }

    @Test fun `the reach is a twentieth of a second`() {
        // Changing it changes which taps count for every player; docs/PRODUCT.md states the same number.
        assertEquals(.05, TouchTarget.REACH_SECONDS, 0.0)
        assertTrue(TouchTarget.REACH_SECONDS < TapGame.PERFECT_WINDOW_SECONDS)
    }

    @Test fun `the receptor never binds a note the judge refuses, whatever the input offset`() {
        val chart = Chart(8.0, Difficulty.NORMAL, "a".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, 120.0,
            listOf(Stage(0, 0.0, 8.0)), listOf(Note(3.0, 1, 0), Note(3.2, 1, 0), Note(5.0, 1, 0)))
        for (offsetMs in listOf(-250, -60, 0, 60, 250)) for (step in 0..500) {
            val drawn = 2.5 + step * .006
            val judged = TouchTarget.songTime(drawn, Double.NaN, 0, offsetMs / 1000.0)
            val game = HoldGame(chart)
            val picked = TouchTarget.inReceptor(chart.notes, 1, judged, 0, chart.notes.size,
                { game.headJudgementAt(it) == null }, game::headWindowSeconds)
            // What the judge does with the same touch when nothing was picked for it.
            val alone = HoldGame(chart).let { it.down(7, 1, judged, it.inputSegment) }
            assertEquals("offset $offsetMs ms, drawn $drawn", alone?.noteIndex ?: -1, picked)
            if (picked >= 0) assertNotEquals(Judgement.MISS, game.down(7, 1, judged, game.inputSegment, picked)?.judgement)
        }
    }
}
