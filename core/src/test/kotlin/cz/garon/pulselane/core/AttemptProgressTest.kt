package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 8.2: the stage and time a failed attempt reached. */
class AttemptProgressTest {
    private val chart = Chart(100.0, Difficulty.NORMAL, "0".repeat(64), "fixture", 0, null,
        listOf(Stage(0, 0.0, 30.0), Stage(1, 30.0, 50.0), Stage(2, 50.0, 70.0), Stage(3, 70.0, 85.0), Stage(4, 85.0, 100.0)),
        listOf(Note(10.0, 0, 0)), window = SongWindow(5.0, 95.0))

    @Test fun `the stage and the seconds played of the play window`() {
        assertEquals(AttemptProgress(1, 5, 0.0, 90.0), AttemptProgress.of(chart, 2.0))
        assertEquals(AttemptProgress(2, 5, 25.0, 90.0), AttemptProgress.of(chart, 30.0))
        assertEquals(AttemptProgress(3, 5, 59.0, 90.0), AttemptProgress.of(chart, 64.0))
        assertFalse(AttemptProgress.of(chart, 64.0).complete)
    }

    @Test fun `a completed attempt played the whole window`() {
        val done = AttemptProgress.completed(chart)
        assertEquals(AttemptProgress(5, 5, 90.0, 90.0), done)
        assertTrue(done.complete)
        // Past the window's end counts as the whole window.
        assertEquals(90.0, AttemptProgress.of(chart, 99.0).playedSeconds, 0.0)
    }
}
