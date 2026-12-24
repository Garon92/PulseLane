package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class NoteHeadLayoutTest {
    @Test fun `neighbor in only one lane limits the complete simultaneous row`() {
        val notes = listOf(Note(2.0, 0, 0), Note(2.0, 2, 0), Note(2.18, 0, 0))
        val centers = doubleArrayOf(1.0, 1.0, 1.12)
        val result = NoteHeadLayout.halfSpans(notes, centers, .15)
        assertEquals(result[0], result[1], 0.0)
        assertTrue(result[0] < .15)
        assertTrue(result[0] + result[2] < centers[2] - centers[0])
    }

    @Test fun `tap hold and arrow share one height and cannot keep a privileged large face`() {
        val taps = listOf(Note(2.0, 0, 0), Note(2.0, 2, 0), Note(2.2, 0, 0))
        val centers = doubleArrayOf(1.0, 1.0, 1.13)
        val expected = NoteHeadLayout.halfSpans(taps, centers, .15)
        for (kind in 0..2) {
            val notes = taps.mapIndexed { i, n -> when ((kind + i) % 3) {
                1 -> n.copy(endTimeSeconds = n.timeSeconds + .1)
                2 -> n.copy(swipe = Swipe.UP)
                else -> n
            } }
            assertArrayEquals(expected, NoteHeadLayout.halfSpans(notes, centers, .15), 0.0)
        }
    }

    @Test fun `dense connected rows respect all previous and following lane neighbors`() {
        val notes = (0..80).flatMap { i -> listOf(Note(1.0 + i * .17, i % 3, i / 17),
            Note(1.0 + i * .17, (i + 1) % 3, i / 17)) }
        val centers = DoubleArray(notes.size) { notes[it].timeSeconds * .72 }
        val depths = NoteHeadLayout.halfSpans(notes, centers, .2)
        assertLayout(notes, centers, depths, .2)
        // Swapping each chord's lane order must not alter any physical head's result.
        val swapped = notes.chunked(2).flatMap { it.reversed() }
        val other = NoteHeadLayout.halfSpans(swapped, centers, .2)
        for (i in depths.indices) assertEquals(depths[i], other[i xor 1], 0.0)
    }

    @Test fun `full isolated heads and disjoint lanes are not shrunk by unrelated music`() {
        val notes = listOf(Note(1.0, 0, 0), Note(1.01, 1, 0), Note(1.02, 2, 0))
        assertArrayEquals(doubleArrayOf(.15, .15, .15),
            NoteHeadLayout.halfSpans(notes, doubleArrayOf(.5, .51, .52), .15), 0.0)
        assertTrue(NoteHeadLayout.halfSpans(emptyList(), doubleArrayOf(), .15).isEmpty())
    }

    @Test fun `close distinct timestamps are not rounded into a shared row`() {
        val notes = listOf(Note(1.0, 0, 0), Note(1.0005, 2, 0), Note(1.17, 0, 0))
        val result = NoteHeadLayout.halfSpans(notes, doubleArrayOf(.5, .5005, .67), .15)
        assertEquals(.15, result[1], 0.0)
        assertTrue(result[0] < result[1])
    }

    @Test fun `integrated speed changes and screen sizes preserve safe equal chords`() {
        val stages = (0..4).map { Stage(it, it * 4.0, (it + 1) * 4.0) }
        val notes = listOf(2.0, 3.9, 4.08, 7.9, 8.08, 11.9, 12.08, 15.9, 16.08, 18.0)
            .flatMapIndexed { i, time -> listOf(Note(time, i % 3, (time / 4).toInt()), Note(time, (i + 1) % 3, (time / 4).toInt())) }
        val before = notes.toList()
        for (level in Difficulty.entries) for (pace in listOf(.94, 1.0, 1.06)) {
            val travel = NoteTravel(level, stages, notes, pace)
            val centers = DoubleArray(notes.size) { travel.distance(notes[it].timeSeconds) }
            val originalCenters = centers.copyOf()
            for (full in listOf(.035, .08, .15, .22)) {
                val depths = NoteHeadLayout.halfSpans(notes, centers, full)
                assertLayout(notes, centers, depths, full)
                assertArrayEquals(depths, NoteHeadLayout.halfSpans(notes, centers, full), 0.0)
            }
            assertArrayEquals(originalCenters, centers, 0.0)
        }
        assertEquals(before, notes)
    }

    private fun assertLayout(notes: List<Note>, centers: DoubleArray, depths: DoubleArray, full: Double) {
        assertTrue(depths.all { it.isFinite() && it > 0 && it <= full })
        notes.indices.groupBy { notes[it].timeSeconds }.values.forEach { row ->
            for (i in row) assertEquals(depths[row.first()], depths[i], 0.0)
        }
        for (lane in 0..2) notes.indices.filter { notes[it].lane == lane }.zipWithNext().forEach { (a, b) ->
            assertTrue("lane=$lane at ${notes[b].timeSeconds}", depths[a] + depths[b] <= (centers[b] - centers[a]) * .96 + 1e-12)
        }
    }
}
