package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 4.6: hold ends on the song's own tracked beats. */
class BeatGridTest {
    private fun analysis(beats: List<Double>, division: Int = 2) = AudioAnalysis(20.0, "0".repeat(64), 11025, null,
        emptyList(), emptyList(), tempo = TempoEstimate(120.0, 0.0, division, .9, false, emptyList()),
        beats = beats.map { Beat(it, 1.0) })

    @Test fun `beats divide into halves, or thirds in triple time, and continue past both ends`() {
        val duple = BeatGrid.of(analysis(listOf(1.0, 1.5, 2.1)))!!
        assertEquals(1.25, duple.floor(1.3), 1e-12)
        assertEquals(1.8, duple.floor(1.95), 1e-12)
        assertEquals(2.1, duple.floor(2.2), 1e-12)
        // Past the last beat the last interval (0.6 s) continues; before the first, the first one (0.5 s).
        assertEquals(2.4, duple.floor(2.5), 1e-12)
        assertEquals(.75, duple.floor(.9), 1e-12)
        assertEquals(.6, duple.beatAt(1.9), 1e-12)
        val triple = BeatGrid.of(analysis(listOf(1.0, 1.6, 2.2), division = 6))!!
        assertEquals(1.2, triple.floor(1.39), 1e-12)
        assertEquals(1.4, triple.floor(1.41), 1e-12)
    }

    @Test fun `a finer grid gives distances and steps for the alignment of task 4_7`() {
        val fine = BeatGrid.of(analysis(listOf(1.0, 1.5, 2.1)), duple = 4, triple = 6)!!
        assertEquals(.125, fine.stepAt(1.2), 1e-12)
        assertEquals(.15, fine.stepAt(1.7), 1e-12)
        assertEquals(.02, fine.distance(1.145), 1e-12)
        assertEquals(.03, fine.distance(1.68), 1e-12)
        assertEquals(0.0, fine.distance(1.5), 1e-12)
        val triple = BeatGrid.of(analysis(listOf(1.0, 1.6, 2.2), division = 3), duple = 4, triple = 6)!!
        assertEquals(.1, triple.stepAt(1.3), 1e-12)
    }

    @Test fun `without tracked beats there is no grid and a hold ends at its latest time`() {
        assertNull(BeatGrid.of(analysis(emptyList())))
        assertNull(BeatGrid.of(analysis(listOf(1.0))))
        assertEquals(3.142, BeatGrid.holdEnd(null, 3.142), 0.0)
    }

    @Test fun `a hold end is whole milliseconds and never after the latest allowed time`() {
        for (latest in listOf(180.6354, 180.6355, 12.0004999, 7.25)) {
            val end = BeatGrid.holdEnd(null, latest)
            assertTrue("$latest -> $end", end <= latest)
            assertEquals(end, Math.round(end * 1000) / 1000.0, 0.0)
        }
        val grid = BeatGrid.constant(.5)
        assertEquals(7.25, BeatGrid.holdEnd(grid, 7.4999), 0.0)
        assertEquals(Double.NEGATIVE_INFINITY, BeatGrid.holdEnd(BeatGrid.of(analysis(listOf(100.0, 100.5)))!!, 1.0), 0.0)
    }
}
