package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 5.4: the first note after a long rest. */
class RestEntryTest {
    private val beats = (0 until 40).map { it * .5 }
    private val stages = listOf(Stage(0, 0.0, 20.0))

    @Test fun `a weak off-beat first note gives way to the strongest attack on a beat`() {
        // Rest 2.0 -> 5.25 s; the first note at 5.25 is off the beat and weak, the attack at 5.5 is on a beat and strong.
        val notes = listOf(Note(2.0, 0, 0), Note(5.25, 2, 0, swipe = Swipe.UP), Note(6.0, 1, 0))
        val attacks = listOf(2.0 to .8, 5.25 to .3, 5.5 to .9, 6.0 to .7)
        val result = RestEntry.apply(notes, attacks, beats, .1, stages)
        assertEquals(listOf(2.0, 5.5, 6.0), result.notes.map { it.timeSeconds })
        assertEquals(setOf(5.25), result.dropped)
        assertEquals(setOf(5.5), result.added)
        val entry = result.notes.single { it.timeSeconds == 5.5 }
        assertEquals(2, entry.lane)
        assertNull(entry.swipe)
    }

    @Test fun `a strong first note on a beat stays and becomes a plain tap`() {
        val notes = listOf(Note(1.0, 0, 0), Note(4.0, 1, 0, endTimeSeconds = 4.6), Note(4.0, 2, 0), Note(5.0, 0, 0))
        val attacks = listOf(1.0 to .8, 4.0 to .9, 4.5 to .95, 5.0 to .7)
        val result = RestEntry.apply(notes, attacks, beats, .1, stages)
        // 4.0 is on a beat and at least 80 % as strong as 4.5: it stays, as one plain note.
        assertEquals(listOf(1.0, 4.0, 5.0), result.notes.map { it.timeSeconds })
        val entry = result.notes.single { it.timeSeconds == 4.0 }
        assertNull(entry.endTimeSeconds)
        assertTrue(result.dropped.isEmpty() && result.added.isEmpty())
    }

    @Test fun `short rests and entries without room stay as they are`() {
        val short = listOf(Note(1.0, 0, 0), Note(2.75, 1, 0))
        assertEquals(short, RestEntry.apply(short, listOf(1.0 to .5, 2.75 to .2, 3.0 to .9), beats, .1, stages).notes)
        // The on-beat attack at 5.5 would come within the spacing of the note at 5.55.
        val crowded = listOf(Note(2.0, 0, 0), Note(5.25, 1, 0), Note(5.55, 2, 0))
        val result = RestEntry.apply(crowded, listOf(2.0 to .5, 5.25 to .2, 5.5 to .9, 5.55 to .4), beats, .1, stages)
        assertEquals(listOf(2.0, 5.25, 5.55), result.notes.map { it.timeSeconds })
    }
}
