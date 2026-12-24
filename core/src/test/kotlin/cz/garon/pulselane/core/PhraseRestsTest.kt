package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 5.4: rests belong at the ends of phrases. */
class PhraseRestsTest {
    // Beats every half second, bars every two, one part from 0 s: phrases start at 0, 8, 16 and 24 s. Loud until 20 s.
    private val analysis = AudioAnalysis(32.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
        energyDb = List(640) { bin -> if (bin < 400) -12 else -90 }, beats = (0 until 64).map { Beat(it * .5, 1.0) },
        bars = (0 until 16).map { Bar(it * 2.0, .5) }, parts = listOf(SongPart(0.0, 32.0, 16, 0)))
    private val stages = listOf(Stage(0, 0.0, 32.0))

    private fun stream(from: Double, to: Double) = generateSequence(from) { it + .5 }.takeWhile { it <= to + 1e-9 }.map { Note(it, 0, 0) }.toList()

    @Test fun `rests are found and placed against the phrases`() {
        // Streams with rests 3.0 -> 5.0 (mid-phrase), 6.5 -> 8.0 (into the phrase at 8 s) and 20.5 -> 23.0 (silent).
        val notes = stream(1.0, 3.0) + stream(5.0, 6.5) + stream(8.0, 20.5) + stream(23.0, 25.0)
        val context = requireNotNull(PhraseRests.context(analysis))
        val rests = PhraseRests.rests(notes.map { it.timeSeconds }.distinct(), context, easy = false)
        assertEquals(listOf(3.0 to 5.0, 6.5 to 8.0, 20.5 to 23.0), rests.map { it.start to it.end })
        assertEquals(listOf(false, true, false), rests.map { it.intoPhrase })
        assertEquals(listOf(true, true, false), rests.map { it.audible })
        assertNull(PhraseRests.context(analysis.copy(bars = emptyList())))
    }

    @Test fun `the rest after a phrase's first note is inside the phrase`() {
        // Bar times a fraction of a millisecond after the notes that start the phrases (note times are whole milliseconds).
        val context = requireNotNull(PhraseRests.context(analysis.copy(bars = (0 until 16).map { Bar(it * 2.0 + .0004, .5) })))
        val after = PhraseRests.rests(listOf(6.0, 6.5, 7.0, 7.5, 8.0, 10.0, 10.5, 11.0, 11.5), context, easy = false)
        assertEquals(listOf(8.0 to 10.0), after.map { it.start to it.end })
        assertFalse(after.single().intoPhrase)
        // A phrase start more than a quarter beat after the rest's start still ends the rest.
        assertTrue(PhraseRests.rests(listOf(6.0, 6.5, 7.0, 7.5, 10.0, 10.5, 11.0, 11.5), context, easy = false).single().intoPhrase)
    }

    @Test fun `an audible rest in the middle of a phrase gets the strongest attack, rests into a phrase and silence do not`() {
        val notes = stream(1.0, 3.0) + stream(5.0, 6.5) + stream(8.0, 20.5) + stream(23.0, 25.0)
        val attacks = listOf(3.75 to .4, 4.0 to .6, 4.25 to .9, 7.25 to .9, 21.5 to .9)
        val result = PhraseRests.fill(notes, attacks, analysis, easy = false, gap = .1, stages = stages)
        // 4.0 is on a beat (0.6 x 1.2 = 0.72), 4.25 off it but stronger (0.9): 4.25 wins; the second pass fills the
        // rest that remains (3.0 -> 4.25) with 4.0.
        assertEquals(setOf(4.0, 4.25), result.added)
        val added = result.notes.single { it.timeSeconds == 4.25 }
        assertEquals(1, added.lane)
        assertTrue(result.notes.none { it.timeSeconds == 7.25 || it.timeSeconds == 21.5 })
        // Without an attack inside, nothing is invented.
        assertEquals(notes, PhraseRests.fill(notes, emptyList(), analysis, easy = false, gap = .1, stages = stages).notes)
    }
}
