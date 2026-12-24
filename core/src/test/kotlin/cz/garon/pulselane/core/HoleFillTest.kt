package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 5.5: holes in audible music get notes where two layers sound together. */
class HoleFillTest {
    private val stages = listOf(Stage(0, 0.0, 10.0))
    private fun analysis(loud: Boolean, bass: List<Double>, melody: List<Double>, onsets: List<Double> = emptyList()) =
        AudioAnalysis(10.0, "0".repeat(64), 11025, null, onsets.map { Onset(it, .5) }, emptyList(),
            energyDb = List(200) { if (loud) -12 else -90 }, bass = bass.map { Onset(it, .5) }, melody = melody.map { Onset(it, .5) })

    @Test fun `a hole is broken at the places where two layers sound together`() {
        // Notes at 1 and 6 s; bass and melody meet at 2.0 and 3.5 s, the bass at 5.0 s sounds alone.
        val notes = listOf(Note(1.0, 0, 0), Note(6.0, 2, 0))
        val result = HoleFill.apply(notes, analysis(true, listOf(2.0, 3.5, 5.0), listOf(2.03, 3.52, 5.4)), false, false, .1, stages)
        assertEquals(setOf(2.0, 3.5), result.added.keys)
        assertEquals("bass", result.added.getValue(2.0).layer)
        // The bass event's time; a lane neither neighbour of the hole uses.
        assertEquals(listOf(1.0, 2.0, 3.5, 6.0), result.notes.map { it.timeSeconds })
        assertEquals(1, result.notes.single { it.timeSeconds == 2.0 }.lane)
    }

    @Test fun `an attack of the place goes first and the latest place before two seconds is taken`() {
        val notes = listOf(Note(1.0, 1, 0), Note(5.0, 1, 0))
        // Places at 1.5 (onset + bass) and 2.6 (onset 2.62 + melody 2.6): the latest before 3.0 s is 2.6, on the onset.
        val result = HoleFill.apply(notes, analysis(true, listOf(1.5), listOf(2.6), onsets = listOf(1.52, 2.62)), false, false, .1, stages)
        assertEquals(setOf(2.62), result.added.keys)
        assertEquals("onset", result.added.getValue(2.62).layer)
    }

    @Test fun `silence, a single layer and short rests get nothing`() {
        val notes = listOf(Note(1.0, 0, 0), Note(6.0, 2, 0))
        assertTrue(HoleFill.apply(notes, analysis(false, listOf(2.0, 3.5), listOf(2.03, 3.52)), false, false, .1, stages).added.isEmpty())
        assertTrue(HoleFill.apply(notes, analysis(true, listOf(2.0, 3.5, 5.0), emptyList()), false, false, .1, stages).added.isEmpty())
        val close = listOf(Note(1.0, 0, 0), Note(2.5, 2, 0))
        assertTrue(HoleFill.apply(close, analysis(true, listOf(2.0), listOf(2.03)), false, false, .1, stages).added.isEmpty())
    }

    @Test fun `the song's last twenty seconds stay as they are`() {
        val long = AudioAnalysis(100.0, "0".repeat(64), 11025, null, emptyList(), emptyList(), energyDb = List(2000) { -12 },
            bass = listOf(5.0, 82.0).map { Onset(it, .5) }, melody = listOf(5.02, 82.02).map { Onset(it, .5) })
        val notes = listOf(Note(3.0, 0, 0), Note(7.0, 1, 0), Note(80.0, 0, 0), Note(84.0, 1, 0))
        // 5.0 lies before the last 20 s (from 80 s), 82.0 inside them.
        assertEquals(setOf(5.0), HoleFill.apply(notes, long, false, false, .1, listOf(Stage(0, 0.0, 100.0))).added.keys)
    }

    @Test fun `the rest into a phrase start keeps a beat, two on Easy`() {
        // Beats every 0.5 s and bars every 2 s, so phrases start every 8 s; notes at 5 and 8 s, the second on a phrase start.
        val phrased = AudioAnalysis(40.0, "0".repeat(64), 11025, null, emptyList(), emptyList(), energyDb = List(800) { -12 },
            bass = listOf(6.0, 7.2).map { Onset(it, .5) }, melody = listOf(6.02, 7.22).map { Onset(it, .5) },
            beats = (0 until 80).map { Beat(it * .5, .5) }, bars = (0 until 20).map { Bar(it * 2.0, .5) })
        val notes = listOf(Note(5.0, 0, 0), Note(8.0, 2, 0))
        val stage = listOf(Stage(0, 0.0, 40.0))
        // A note at 7.2 s leaves 0.8 s before the phrase: a beat, not the two Easy needs, so Easy keeps the 2 s rest.
        assertEquals(setOf(6.0, 7.2), HoleFill.apply(notes, phrased, false, false, .1, stage).added.keys)
        assertEquals(setOf(6.0), HoleFill.apply(notes, phrased, true, false, .1, stage).added.keys)
    }

    @Test fun `places need two different layers within fifty milliseconds`() {
        assertEquals(listOf(1.0, 3.02), HoleFill.places(listOf(listOf(3.02), listOf(1.0, 3.0), listOf(1.04, 2.0))))
        assertEquals(emptyList<Double>(), HoleFill.places(listOf(listOf(1.0, 1.02), emptyList(), emptyList())))
    }
}
