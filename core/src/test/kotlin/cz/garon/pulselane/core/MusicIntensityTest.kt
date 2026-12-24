package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 5.4: the music's intensity within the song. */
class MusicIntensityTest {
    @Test fun `busy and loud passages are intense, quiet and sparse ones are not`() {
        // 60 s: sparse and quiet, then 20 s busy and loud, then sparse and quiet again.
        val busy = 20.0..40.0
        val onsets = generateSequence(0.25) { it + .25 }.takeWhile { it < 60 }.filter { it in busy || (it * 4).toInt() % 8 == 0 }.map { Onset(it, .8) }.toList()
        val analysis = AudioAnalysis(60.0, "0".repeat(64), 11025, 120.0, onsets, emptyList(),
            energyDb = List(1200) { bin -> if (bin / 20.0 in busy) -12 else -30 })
        val intensity = MusicIntensity.of(analysis)
        // Thirteen points share the top rank there: 54 of 60.
        assertTrue(intensity.at(30.0)!! >= .85)
        assertTrue(intensity.at(5.0)!! < .4)
        assertTrue(intensity.at(55.0)!! < .4)
        for (t in listOf(0.0, 10.0, 30.0, 59.9)) assertTrue(intensity.at(t)!! in 0.0..1.0)
    }

    @Test fun `music that never changes is half intense and ranks share ties`() {
        val analysis = AudioAnalysis(30.0, "0".repeat(64), 11025, 120.0, (0 until 60).map { Onset(it * .5, .8) }, emptyList(),
            energyDb = List(600) { -20 })
        val intensity = MusicIntensity.of(analysis)
        assertEquals(.5, intensity.at(15.0)!!, .1)
        assertArrayEquals(doubleArrayOf(0.0, .625, .625, .25, 1.0), MusicIntensity.ranks(doubleArrayOf(1.0, 3.0, 3.0, 2.0, 4.0)), 1e-12)
        // A song shorter than two windows has no passages to compare.
        assertNull(MusicIntensity.of(AudioAnalysis(15.0, "0".repeat(64), 11025, null, emptyList(), emptyList())).at(2.0))
        assertNull(MusicIntensity.of(AudioAnalysis(0.0, "0".repeat(64), 11025, null, emptyList(), emptyList())).at(0.0))
    }
}
