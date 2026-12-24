package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 5.3: the motif memory and its escalation steps, on hand-made notes. */
class MotifMemoryTest {
    // Bars of two seconds from 0 s; parts A, A, A of two bars each.
    private val analysis = AudioAnalysis(14.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
        bars = (0 until 7).map { Bar(it * 2.0, .5) },
        parts = listOf(SongPart(0.0, 4.0, 2, 0), SongPart(4.0, 8.0, 2, 0), SongPart(8.0, 12.0, 2, 0)))
    private val stages = listOf(Stage(0, 0.0, 14.0))

    private fun motif(): List<Note> {
        // The first occurrence plays 0, 1 and 2.5 s in lanes 0, 2, 1; the later ones the same times in other lanes.
        val first = listOf(Note(0.0, 0, 0), Note(1.0, 2, 0), Note(2.5, 1, 0))
        return first + first.map { it.copy(timeSeconds = it.timeSeconds + 4, lane = 1) } + first.map { it.copy(timeSeconds = it.timeSeconds + 8, lane = 2) }
    }

    @Test fun `later occurrences take the lanes of the first`() {
        val result = MotifMemory.apply(motif(), analysis, emptyList(), .1, stages)
        val lanes = result.notes.groupBy { it.timeSeconds }.mapValues { (_, n) -> n.map { it.lane } }
        for (offset in listOf(4.0, 8.0)) {
            assertEquals(listOf(0), lanes[offset])
            assertEquals(listOf(2), lanes[1.0 + offset])
            assertEquals(listOf(1), lanes[2.5 + offset])
        }
    }

    @Test fun `from the second occurrence a first beat becomes a double hit where the level plays them`() {
        val result = MotifMemory.apply(motif(), analysis, emptyList(), .1, stages, chordsFrom = 0)
        val lanes = result.notes.groupBy { it.timeSeconds }.mapValues { (_, n) -> n.map { it.lane } }
        assertEquals(listOf(0), lanes[0.0])
        assertEquals(listOf(0, 1), lanes[4.0])
        assertEquals(listOf(0, 1), lanes[8.0])
        // Not on other beats, and not where the level plays no double hits.
        assertEquals(listOf(2), lanes[5.0])
        val none = MotifMemory.apply(motif(), analysis, emptyList(), .1, stages)
        assertTrue(none.notes.groupBy { it.timeSeconds }.values.all { it.size == 1 })
    }

    @Test fun `from the fourth occurrence a pickup leads into the phrase and from the fifth the lanes are mirrored`() {
        // Five occurrences of a two-bar part from 0 s; attacks a sixteenth before every first beat.
        val five = analysis.copy(bars = (0 until 11).map { Bar(it * 2.0, .5) }, parts = (0 until 5).map { SongPart(it * 4.0, it * 4.0 + 4, 2, 0) })
        val first = listOf(Note(0.0, 0, 0), Note(1.0, 2, 0), Note(2.5, 1, 0))
        val notes = (0 until 5).flatMap { n -> first.map { it.copy(timeSeconds = it.timeSeconds + 4 * n) } }
        val attacks = (0 until 5).map { it * 4.0 - .125 }.filter { it > 0 } + notes.map { it.timeSeconds }
        val result = MotifMemory.apply(notes, five, attacks, .1, stages)
        val lanes = result.notes.groupBy { it.timeSeconds }.mapValues { (_, n) -> n.map { it.lane } }
        // Pickups only before the fourth and fifth occurrences, in a lane the downbeat leaves free.
        assertEquals(listOf(11.875, 15.875), result.added.sorted())
        assertEquals(listOf(1), lanes[11.875])
        assertEquals(listOf(1), lanes[15.875])
        // The fifth occurrence mirrors the motif: lanes 0, 2, 1 become 2, 0, 1.
        assertEquals(listOf(listOf(2), listOf(0), listOf(1)), listOf(16.0, 17.0, 18.5).map { lanes[it] })
        assertEquals(listOf(listOf(0), listOf(2), listOf(1)), listOf(12.0, 13.0, 14.5).map { lanes[it] })
        // No pickup where it would come closer than the spacing to the note before it.
        val crowded = MotifMemory.apply(notes + Note(11.8, 2, 0), five, attacks, .1, stages)
        assertFalse(11.875 in crowded.added)
    }

    @Test fun `from the third occurrence its last note becomes a swipe`() {
        val notes = MotifMemory.apply(motif(), analysis, emptyList(), .1, stages).notes
        val finished = MotifMemory.finish(notes, analysis)
        assertEquals(listOf(10.5), finished.filter { it.swipe != null }.map { it.timeSeconds })
        // Task 6.3: the way the melody goes into it; without a melody there, down (a landing).
        assertEquals(Swipe.DOWN, finished.single { it.timeSeconds == 10.5 }.swipe)
        val rising = analysis.copy(melody = listOf(10.0, 10.5).mapIndexed { k, t -> Onset(t, .5, sound = OnsetSound(.1, .8, .1, .1, 10.0 + k)) })
        assertEquals(Swipe.UP, MotifMemory.finish(notes, rising).single { it.timeSeconds == 10.5 }.swipe)
        // Without room for the stroke it stays a tap.
        val crowded = MotifMemory.finish(notes + Note(10.6, 0, 0), analysis)
        assertTrue(crowded.none { it.swipe != null })
    }
}
