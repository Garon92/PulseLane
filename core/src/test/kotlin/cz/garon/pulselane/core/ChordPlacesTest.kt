package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 6.4: double hits on the strongest accents of a phrase, on the beat, best where a low and a high strike meet. */
class ChordPlacesTest {
    // Beats every half second, bars every two, one part: phrases (four bars) start at 0, 8, 16 and 24 s.
    private fun analysis(onsets: List<Onset> = emptyList(), bass: List<Onset> = emptyList(), percussion: List<Onset> = emptyList(),
                         beats: List<Beat> = (0 until 64).map { Beat(it * .5, 1.0) }) =
        AudioAnalysis(32.0, "0".repeat(64), 11025, 120.0, onsets, emptyList(), percussion = percussion, bass = bass,
            beats = beats, bars = (0 until 16).map { Bar(it * 2.0, .5) }, parts = listOf(SongPart(0.0, 32.0, 16, 0)))
    private fun kick(time: Double) = Onset(time, .8, sound = OnsetSound(.8, .15, .05, .1, null))
    private fun hat(time: Double) = Onset(time, .6, sound = OnsetSound(.05, .15, .8, .05, null))
    private fun place(time: Double, strength: Double, stage: Int = 1) = ChordPlaces.Place(time, strength, stage)

    @Test fun `the strongest on-beat accent of a phrase, a low and a high strike together first`() {
        // One phrase (0-8 s) of notes every half second; strong ones at 2.0 and 3.0 s (on beats) and 2.75 s (off the beat).
        val places = (1..15).map { k -> val t = k * .5; place(t, when (t) { 2.75 -> 1.0; 3.0 -> .9; 2.0 -> .85; else -> .3 }) } +
            place(2.75, 1.0)
        val sorted = places.distinctBy { it.time }.sortedBy { it.time }
        // A kick and a hat together at 2.0 s: it wins over the stronger 3.0 s with a single band.
        val music = analysis(bass = listOf(kick(2.0)), percussion = listOf(hat(2.0)))
        assertEquals(setOf(2.0), ChordPlaces.of(sorted, music, share = .1, fromStage = 1, after = .2))
        // Without the meeting strikes the strongest on-beat accent wins; the off-beat 2.75 s never does.
        assertEquals(setOf(3.0), ChordPlaces.of(sorted, analysis(), share = .1, fromStage = 1, after = .2))
        assertFalse(2.75 in ChordPlaces.of(sorted, analysis(), share = 1.0, fromStage = 1, after = .2))
    }

    @Test fun `each phrase takes at most the level's share and the remainder carries on`() {
        // Four phrases of eight strong on-beat notes each, a second apart.
        val places = (0 until 32).map { place(it + .0, .9) }
        val chords = ChordPlaces.of(places, analysis(), share = .1, fromStage = 0, after = .2)
        // 0.8 per phrase: none in the first, then one in each of the next three phrases.
        assertEquals(listOf(0, 1, 1, 1), (0 until 4).map { phrase -> chords.count { it >= phrase * 8 && it < phrase * 8 + 8 } })
        // Only the strongest third of a phrase's notes qualifies (three of eight here).
        val mixed = (0 until 8).map { place(it + .0, .9 - it * .1) }
        assertEquals(setOf(0.0, 1.0, 2.0), ChordPlaces.of(mixed, analysis(), share = 1.0, fromStage = 0, after = .2))
    }

    @Test fun `quieter and earlier music takes fewer double hits`() {
        // The same phrase at progression 0 has half the allowance: 16 notes at a share of 0.25 give 2 instead of 4.
        val loud = (0 until 16).map { place(it * .5, .9) }
        val quiet = (0 until 16).map { ChordPlaces.Place(it * .5, .9, 1, progression = 0.0) }
        assertEquals(4, ChordPlaces.of(loud, analysis(), share = .25, fromStage = 0, after = .2).size)
        assertEquals(2, ChordPlaces.of(quiet, analysis(), share = .25, fromStage = 0, after = .2).size)
    }

    @Test fun `room around, the level's first stage, and no double hits on Easy`() {
        val places = listOf(place(1.0, .9), place(2.0, .9), place(2.15, .3), place(4.0, .9, stage = 0), place(6.0, .3))
        // 2.0 s has its next note 0.15 s later; 4.0 s lies before the first stage with double hits.
        assertEquals(setOf(1.0), ChordPlaces.of(places, analysis(), share = 1.0, fromStage = 1, after = .2))
        // A shorter room lets 2.0 s in; 2.15 s is neither strong nor 0.18 s after the note before it.
        assertEquals(setOf(1.0, 2.0), ChordPlaces.of(places, analysis(), share = 1.0, fromStage = 1, after = .1))
        assertTrue(ChordPlaces.of(places, analysis(), share = 1.0, fromStage = null, after = .2).isEmpty())
    }

    @Test fun `without trusted beats there is no beat to miss`() {
        val places = listOf(place(1.0, .5), place(2.25, .9), place(3.0, .5))
        assertEquals(emptySet<Double>(), ChordPlaces.of(places, analysis(), share = 1.0, fromStage = 0, after = .2))
        val unsure = analysis(beats = (0 until 64).map { Beat(it * .5, .5) })
        assertEquals(setOf(2.25), ChordPlaces.of(places, unsure, share = 1.0, fromStage = 0, after = .2))
    }
}
