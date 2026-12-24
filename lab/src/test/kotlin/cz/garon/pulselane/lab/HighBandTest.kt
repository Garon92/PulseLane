package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Onset
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class HighBandTest {
    @Test fun `the bands follow the probe's 24 per octave ladder between 30 Hz and 17 kHz`() {
        val bands = HighBand.bands(2048, 44100)
        assertEquals("30 Hz rounds to bin 1", 1, bands.first().low)
        assertEquals("the ladder's top step below 17 kHz, 16.75 kHz, rounds to bin 778", 778, bands.last().high)
        for (pair in bands.zipWithNext()) {
            assertTrue(pair.first.low < pair.first.centre && pair.first.centre < pair.first.high)
            assertEquals("neighbouring bands share their edges", pair.first.centre, pair.second.low)
            assertEquals(pair.first.high, pair.second.centre)
        }
        val high = bands.filter { it.centre * 44100.0 / 2048 >= 6000 }
        assertTrue("about one and a half octaves of bands above 6 kHz: ${high.size}", high.size in 30..40)
        assertEquals(1.0, bands[10].weight(bands[10].centre), 0.0)
        assertEquals(0.0, bands[10].weight(bands[10].high + 1), 0.0)
    }

    @Test fun `the transform matches a direct DFT`() {
        val random = Random(7)
        val real = DoubleArray(16) { random.nextGaussian() }
        val imaginary = DoubleArray(16) { random.nextGaussian() }
        val expected = (0 until 16).map { k ->
            var re = 0.0
            var im = 0.0
            for (n in 0 until 16) {
                val angle = -2 * PI * k * n / 16
                re += real[n] * cos(angle) - imaginary[n] * sin(angle)
                im += real[n] * sin(angle) + imaginary[n] * cos(angle)
            }
            re to im
        }
        HighBand.Fft(16).transform(real, imaginary)
        for (k in 0 until 16) {
            assertEquals(expected[k].first, real[k], 1e-9)
            assertEquals(expected[k].second, imaginary[k], 1e-9)
        }
    }

    @Test fun `hat bursts over a steady tone give one peak each and the tone none`() {
        val rate = 44100
        val random = Random(11)
        val bursts = (0 until 9).map { 1.0 + it * .5 }
        val samples = FloatArray(6 * rate) { i ->
            val t = i.toDouble() / rate
            // Smooth edges: a cut tone splatters into the high bands like a hit.
            val fade = if (t < .3) .5 - .5 * cos(PI * t / .3) else if (t > 5.7) .5 + .5 * cos(PI * (t - 5.7) / .3) else 1.0
            (.3 * fade * sin(2 * PI * 220 * t)).toFloat()
        }
        for (start in bursts) {
            val first = (start * rate).toInt()
            for (i in 0 until (.03 * rate).toInt()) samples[first + i] += (.3 * exp(-i / (.008 * rate)) * random.nextGaussian()).toFloat()
        }
        val peaks = HighBand.peaks(HighBand.onsetFunction(samples, rate))
        assertEquals("one peak per burst: $peaks", bursts.size, peaks.size)
        for ((peak, burst) in peaks.zip(bursts)) assertTrue("peak $peak for the burst at $burst", abs(peak - burst) <= .02)
    }

    @Test fun `coverage counts the peaks no event of each layer set reaches within 35 ms`() {
        val analysis = AudioAnalysis(10.0, "0".repeat(64), 11025, null, listOf(Onset(1.01, .5)), emptyList(),
            percussion = listOf(Onset(2.03, .5)), melody = listOf(Onset(3.0, .5)))
        val peaks = listOf(1.0, 2.0, 3.0, 4.0)
        val same = HighBand.coverage(peaks, analysis, 0.0)
        assertEquals(4, same.peaks)
        assertEquals(3, same.noPrimary)
        assertEquals(2, same.noPrimaryOrPercussion)
        assertEquals(1, same.noLayer)
        val moved = HighBand.coverage(peaks, analysis, .5)
        assertEquals(listOf(4, 4, 4), listOf(moved.noPrimary, moved.noPrimaryOrPercussion, moved.noLayer))
        assertEquals("a peak 36 ms away is not covered", 1, HighBand.coverage(listOf(1.046), analysis, 0.0).noPrimary)
    }

    @Test fun `the lag finds how much later the other decoder plays the same sound`() {
        val random = Random(3)
        val wav = FloatArray(25 * 11025) { random.nextGaussian().toFloat() }
        val later = FloatArray(wav.size) { i -> if (i >= 37) wav[i - 37] else 0f }
        val earlier = FloatArray(wav.size) { i -> if (i + 50 < wav.size) wav[i + 50] else 0f }
        val first = HighBand.lag(wav, later)
        assertEquals(37, first.samples)
        assertTrue(first.correlation > .99)
        assertEquals(-50, HighBand.lag(wav, earlier).samples)
    }
}
