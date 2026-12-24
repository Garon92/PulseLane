package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 6.3: swipes where the music asks for one, the way the melody goes. */
class SwipePlacesTest {
    // Beats every half second, bars every two, two parts (0 and 16 s): phrases start at 0, 8, 16 and 24 s.
    private fun analysis(melody: List<Onset>, onsets: List<Onset>) = AudioAnalysis(32.0, "0".repeat(64), 11025, 120.0, onsets, emptyList(),
        beats = (0 until 64).map { Beat(it * .5, 1.0) }, bars = (0 until 16).map { Bar(it * 2.0, .5) },
        parts = listOf(SongPart(0.0, 16.0, 8, 0), SongPart(16.0, 32.0, 8, 1)), melody = melody)
    private fun pitched(time: Double, pitch: Double) = Onset(time, .5, sound = OnsetSound(.1, .8, .1, .1, pitch))

    @Test fun `the last strong note of a phrase swipes up into a rise and down otherwise`() {
        // Notes every second; the strong ones on the even seconds. The melody rises into 6 s and falls into 14 s.
        val times = (1..30).map { it.toDouble() }
        val notes = times.map { Note(it, it.toInt() % 3, 0) }
        val onsets = times.map { Onset(it, if (it.toInt() % 2 == 0) .9 else .3) }
        val melody = listOf(pitched(5.0, 10.0), pitched(6.0, 12.0), pitched(13.0, 12.0), pitched(14.0, 9.0))
        val ways = SwipePlaces.of(notes, analysis(melody, onsets), Difficulty.NORMAL)
        // Phrases 0-8, 8-16, 16-24, 24-: their last strong notes at 6, 14, 22 and 30 s.
        assertEquals(mapOf(6.0 to Swipe.UP, 14.0 to Swipe.DOWN, 22.0 to Swipe.DOWN, 30.0 to Swipe.DOWN),
            notes.indices.filter { ways[it] != null }.associate { notes[it].timeSeconds to ways[it] })
        // Easy swipes only at the ends of parts, and only notes that may take one count: without 14 s the first part's
        // last strong note (at least its median, 0.5 with the melody) is 13 s.
        val easy = SwipePlaces.of(notes, analysis(melody, onsets), Difficulty.EASY) { notes[it].timeSeconds != 14.0 }
        assertEquals(listOf(13.0, 30.0), notes.indices.filter { easy[it] != null }.map { notes[it].timeSeconds })
    }

    @Test fun `hard swipes at the end of a glide and on an isolated accent`() {
        // A dense run from 1 to 3 s with a falling glide ending at 2.5 s, and a lone strong note at 5 s.
        val run = (0..8).map { 1.0 + it * .25 }
        val notes = (run + 5.0 + listOf(9.0, 10.0, 11.0)).map { Note(it, 1, 0) }
        val onsets = notes.map { Onset(it.timeSeconds, if (it.timeSeconds == 5.0) 1.0 else .4) }
        val melody = listOf(pitched(2.0, 14.0), pitched(2.25, 12.0), pitched(2.5, 10.0))
        val ways = SwipePlaces.of(notes, analysis(melody, onsets), Difficulty.HARD)
        val at = notes.indices.filter { ways[it] != null }.associate { notes[it].timeSeconds to ways[it] }
        assertEquals(Swipe.DOWN, at[2.5])
        assertEquals(Swipe.DOWN, at[5.0])
        // Normal has neither.
        val normal = SwipePlaces.of(notes, analysis(melody, onsets), Difficulty.NORMAL)
        assertNull(normal[notes.indexOfFirst { it.timeSeconds == 2.5 }])
    }
}
