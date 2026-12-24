package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Regressions reduced from saved v14 development charts, checked independently. */
class ThumbRecoveryTest {
    @Test fun `centre hold cannot occupy the thumb needed by its next side tap`() {
        val notes = listOf(
            Note(143.476, 0, 3), Note(143.755, 0, 3),
            Note(143.935, 1, 3, 144.435), Note(144.184, 2, 3),
            Note(144.601, 1, 3), Note(145.009, 0, 3),
        )
        assertRepair(notes, Difficulty.HARD)
    }

    @Test fun `left hold release leaves recovery for centre then right`() {
        val notes = listOf(
            Note(359.393, 0, 4, 360.603), Note(359.649, 1, 4),
            Note(360.132, 2, 4), Note(360.614, 1, 4),
            Note(360.746, 2, 4), Note(360.950, 0, 4), Note(361.101, 1, 4),
        )
        assertRepair(notes, Difficulty.EXTREME)
    }

    @Test fun `right hold release leaves recovery for centre then left and a later swipe`() {
        val notes = listOf(
            Note(143.151, 2, 4, 143.625), Note(143.441, 1, 4),
            Note(143.735, 1, 4), Note(143.882, 0, 4), Note(144.022, 1, 4),
            Note(144.312, 2, 4, swipe = Swipe.LEFT),
        )
        assertRepair(notes, Difficulty.EXTREME)
    }

    @Test fun `near-tail centre tap does not steal the next left tap thumb`() {
        val notes = listOf(
            Note(121.071, 2, 3, 121.571), Note(121.322, 0, 3),
            Note(121.580, 1, 3), Note(121.733, 0, 3),
            Note(121.916, 2, 3), Note(122.116, 1, 3),
        )
        assertRepair(notes, Difficulty.EXTREME)
    }

    @Test fun `a third attack during two holds regains a thumb without moving its time`() {
        val notes = listOf(Note(1.0, 0, 0, 3.0), Note(1.0, 2, 0, 3.0),
            Note(1.5, 1, 0), Note(1.8, 0, 0), Note(2.1, 2, 0))
        assertRepair(notes, Difficulty.EXTREME)
    }

    @Test fun `an already reachable musical hold keeps its tail`() {
        val notes = listOf(Note(1.0, 0, 0, 2.0), Note(1.4, 2, 0),
            Note(1.8, 2, 0), Note(2.2, 0, 0))
        assertTrue(feasible(notes, Difficulty.EXTREME))
        val arranged = ThumbRecovery.arrange(notes, Difficulty.EXTREME, BeatGrid.constant(.5))
        assertEquals(2.0, arranged.first().endTimeSeconds!!, 0.0)
        assertValid(notes, arranged, Difficulty.EXTREME)
    }

    @Test fun `a head no thumb can reach is left out instead of failing the song`() {
        // Task 4.8: both thumbs are still recovering at 1.1 s (Extreme recovery 165 ms); that head goes, the rest stays.
        val notes = listOf(Note(1.0, 0, 0), Note(1.05, 2, 0), Note(1.1, 1, 0), Note(2.0, 1, 0))
        val arranged = ThumbRecovery.arrange(notes, Difficulty.EXTREME, BeatGrid.constant(.5))
        assertEquals(listOf(1.0, 1.05, 2.0), arranged.map { it.timeSeconds })
        assertTrue(feasible(arranged, Difficulty.EXTREME))
    }

    private fun assertRepair(notes: List<Note>, difficulty: Difficulty) {
        assertFalse("The recorded regression must fail the independent oracle", feasible(notes, difficulty))
        val arranged = ThumbRecovery.arrange(notes, difficulty, BeatGrid.constant(.5))
        assertValid(notes, arranged, difficulty)
        assertEquals(arranged, ThumbRecovery.arrange(notes, difficulty, BeatGrid.constant(.5)))
    }

    private fun assertValid(before: List<Note>, after: List<Note>, difficulty: Difficulty) {
        assertEquals(before.map { it.timeSeconds to it.stage }.distinct(),
            after.map { it.timeSeconds to it.stage }.distinct())
        assertEquals(after.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), after)
        assertTrue("No third thumb or insufficient recovery: $after", feasible(after, difficulty))
        for (head in after) {
            assertFalse(head.lane == 0 && head.swipe == Swipe.LEFT)
            assertFalse(head.lane == 2 && head.swipe == Swipe.RIGHT)
            val tail = head.endTimeSeconds ?: continue
            assertTrue(tail > head.timeSeconds)
            assertTrue("No new or extended musical hold", before.any {
                it.timeSeconds == head.timeSeconds && it.endTimeSeconds != null && tail <= it.endTimeSeconds + 1e-9
            })
            assertTrue("No head in the held lane", after.none {
                it !== head && it.lane == head.lane && it.timeSeconds >= head.timeSeconds && it.timeSeconds < tail
            })
        }
    }

    /** The shared exhaustive two-thumb search (ChartInvariants), with unshifted recovery for [difficulty]. */
    private fun feasible(notes: List<Note>, difficulty: Difficulty): Boolean =
        ChartInvariants.twoThumbs(notes, TwoThumbs.recovery(difficulty)) == null
}
