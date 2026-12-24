package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Task 5.2: the parts of a song from its bars. */
class SongStructureTest {
    private val rate = 11025
    private val beat = .5
    private val start = 1.0

    /**
     * Parts of eight bars from 1 s at 120 BPM: A has a kick on 1 and 3, a noise snare on 2 and 4 and the chords C F G Am,
     * B a kick on every beat, clicks on the off-beats and the chords Dm Em F G, each chord held over its bar.
     */
    private fun song(plan: String): FloatArray {
        val bars = plan.length * 8
        val pcm = FloatArray(((start + bars * 4 * beat + 1) * rate).toInt())
        var noise = 0x2545F4914F6CDD1DL
        fun white(): Double { noise = noise * 6364136223846793005L + 1442695040888963407L; return ((noise ushr 11).toDouble() / (1L shl 53)) * 2 - 1 }
        val chords = mapOf(
            'A' to listOf(listOf(261.63, 329.63, 392.0), listOf(349.23, 440.0, 523.25), listOf(392.0, 493.88, 587.33), listOf(220.0, 261.63, 329.63)),
            'B' to listOf(listOf(293.66, 349.23, 440.0), listOf(329.63, 392.0, 493.88), listOf(349.23, 440.0, 523.25), listOf(392.0, 493.88, 587.33)))
        fun add(at: Double, seconds: Double, value: (Double) -> Double) {
            val from = (at * rate).toInt()
            for (i in 0 until (seconds * rate).toInt()) if (from + i in pcm.indices) pcm[from + i] += value(i.toDouble() / rate).toFloat()
        }
        for (b in 0 until bars) {
            val part = plan[b / 8]
            val bar = start + b * 4 * beat
            for (k in 0 until 4) {
                val at = bar + k * beat
                if (part == 'B' || k % 2 == 0) add(at, .15) { t -> .5 * exp(-t * 25) * sin(2 * PI * (60 + 60 * exp(-t * 30)) * t) }
                if (part == 'A' && k % 2 == 1) add(at, .15) { t -> .3 * exp(-t * 30) * white() }
                if (part == 'B') add(at + beat / 2, .03) { t -> .15 * exp(-t * 200) * white() }
            }
            val chord = chords.getValue(part)[b % 4]
            add(bar, 4 * beat) { t -> .08 * min(1.0, t / .02) * exp(-t * .5) * chord.sumOf { sin(2 * PI * it * t) } }
        }
        return pcm
    }

    @Test fun `parts start where the music changes and repeated parts share a label`() {
        val pcm = song("ABA")
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        val parts = SongStructure.split(pcm, rate, analysis)
        val bounds = parts.drop(1).map { it.startSeconds }
        assertEquals("parts $parts", 2, bounds.size)
        assertEquals(start + 8 * 4 * beat, bounds[0], .05)
        assertEquals(start + 16 * 4 * beat, bounds[1], .05)
        assertEquals(listOf(0, 1, 0), parts.map { it.label })
        assertEquals(parts, SongStructure.split(pcm, rate, analysis))
    }

    @Test fun `too few bars give no parts`() {
        val pcm = song("A")
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        assertTrue(SongStructure.split(pcm, rate, analysis.copy(bars = analysis.bars.take(SongStructure.MIN_BARS - 1))).isEmpty())
    }

    @Test fun `parts of 8 and 16 bars come first then 4 and 12 then the rest`() {
        assertEquals(0.0, SongStructure.misfit(8), 0.0)
        assertEquals(0.0, SongStructure.misfit(16), 0.0)
        assertTrue(SongStructure.misfit(4) > 0 && SongStructure.misfit(4) == SongStructure.misfit(12))
        assertTrue(SongStructure.misfit(6) > SongStructure.misfit(4))
        assertTrue(SongStructure.misfit(5) > SongStructure.misfit(6))
        assertTrue(SongStructure.misfit(1) > SongStructure.misfit(7))
    }
}
