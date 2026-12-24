package cz.garon.pulselane.core

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mapper v27: the vocal network in plain Kotlin gives the numbers it was trained to give (docs/VOCALS.md). */
class VocalNetTest {
    private val clip = DeterminismProbe.clip()
    private val level = AudioAnalyzer.trackLevel(clip)

    /**
     * probe.py writes the expected values with the training program (PyTorch) whenever the network is exported. They are
     * compared before the last squashing (as log odds), where also a network that hears next to nothing has numbers to compare.
     */
    @Test fun `the network in the app hears what the training program heard`() {
        val curves = VocalNet.released.listen(clip, level)
        val lines = requireNotNull(VocalNetTest::class.java.getResourceAsStream("vocal-net-probe.txt")) { "No expected values" }
            .bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue("${lines.size} expected frames", lines.size >= 100)
        for (line in lines) {
            val (frame, voice, start) = line.split(" ")
            assertEquals("voice at frame $frame", voice.toDouble(), odds(curves.voice[frame.toInt()]), .01)
            assertEquals("syllable start at frame $frame", start.toDouble(), odds(curves.start[frame.toInt()]), .01)
        }
    }

    private fun odds(share: Float): Double = StrictMath.log(share / (1.0 - share))

    /** The network works in blocks of frames; where a block ends must not matter. */
    @Test fun `the same music gives the same numbers wherever the blocks end`() {
        val shift = 500 // Even: the spectra take the frames in pairs.
        val later = FloatArray(clip.size + shift * VocalNet.HOP).also { clip.copyInto(it, shift * VocalNet.HOP) }
        val here = VocalNet.released.listen(clip, level)
        val there = VocalNet.released.listen(later, level)
        // Away from the ends of the clip, where one has silence and the other nothing.
        val from = 140
        val to = here.voice.size - 140
        assertArrayEquals(here.voice.copyOfRange(from, to), there.voice.copyOfRange(from + shift, to + shift), 0f)
        assertArrayEquals(here.start.copyOfRange(from, to), there.start.copyOfRange(from + shift, to + shift), 0f)
    }

    @Test fun `silence and a band without a singer have no singing`() {
        val rate = CanonicalPcm.RATE
        val silence = VocalNet.released.listen(FloatArray(10 * rate), 0.0)
        assertTrue(Singing.of(silence, VocalNet.HOP.toDouble() / rate, 10.0).stretches.isEmpty())
        val analysis = AudioAnalyzer.analyze(clip, rate)
        assertTrue("singing in the probe clip: ${analysis.singing}", analysis.singing.isEmpty() && analysis.syllables.isEmpty())
    }

    @Test fun `a long song can be stopped while the network listens`() {
        var calls = 0
        class Stopped : RuntimeException()
        try {
            VocalNet.released.listen(clip, level) { if (++calls == 3) throw Stopped() }
        } catch (_: Stopped) {
            assertEquals(3, calls)
            return
        }
        throw AssertionError("The network never asked whether to go on ($calls calls)")
    }

    @Test fun `every frame has a confidence between nothing and certainty`() {
        val curves = VocalNet.released.listen(clip, level)
        assertEquals((clip.size + VocalNet.HOP - 1) / VocalNet.HOP, curves.voice.size)
        assertEquals(curves.voice.size, curves.start.size)
        assertTrue((curves.voice + curves.start).all { it in 0f..1f && abs(it).isFinite() })
    }
}
