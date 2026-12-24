package cz.garon.pulselane.core

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class CanonicalPcmTest {
    @Test fun `matches the frozen area average of the app decoder and the host checker bit for bit`() {
        var seed = 0x9E3779B97F4A7C15uL.toLong()
        for (rate in listOf(8000, 11025, 22050, 32000, 44100, 48000, 88200, 96000, 192000)) {
            for (channels in 1..3) {
                for (frames in listOf(0, 1, 3, rate / 7 + 5, rate + 1)) {
                    val pcm = ShortArray(frames * channels) {
                        seed = seed * 6364136223846793005L + 1442695040888963407L
                        (seed ushr 48).toInt().toShort()
                    }
                    val canonical = CanonicalPcm(rate)
                    for (frame in 0 until frames) {
                        var mono = 0.0
                        for (channel in 0 until channels) mono += pcm[frame * channels + channel] / 32768.0 / channels
                        canonical.add(mono)
                    }
                    val actual = canonical.finish()
                    val expected = reference(pcm, channels, rate)
                    assertEquals("rate $rate channels $channels frames $frames", expected.size, actual.size)
                    assertEquals(expected.map { it.toRawBits() }, actual.map { it.toRawBits() })
                }
            }
        }
    }

    @Test fun `one second at common rates gives the canonical sample count`() {
        for (rate in listOf(8000, 11025, 22050, 44100, 48000, 96000)) {
            val canonical = CanonicalPcm(rate)
            repeat(rate) { canonical.add(.5) }
            val samples = canonical.finish()
            assertTrue("rate $rate gave ${samples.size}", samples.size in CanonicalPcm.RATE..CanonicalPcm.RATE + 1)
            assertTrue(samples.all { abs(it - .5f) < 1e-6f })
        }
    }

    @Test fun `audio longer than the limit is refused instead of truncated`() {
        val canonical = CanonicalPcm(44100, maxSamples = 100)
        try {
            repeat(44100) { canonical.add(0.0) }
            fail("Accepted audio over the limit")
        } catch (expected: IllegalArgumentException) {}
        try { CanonicalPcm(999); fail("Accepted an unsupported rate") } catch (expected: IllegalArgumentException) {}
    }

    /** Verbatim loop of the former host checker scripts/LocalCorpusCheck.java and AudioDecoder.CanonicalPcm (0.19.1). */
    private fun reference(pcm: ShortArray, channels: Int, rate: Int): FloatArray {
        val frames = pcm.size / channels
        val output = FloatArray(ceil(frames * CanonicalPcm.RATE.toDouble() / rate).toInt() + 1)
        val interval = rate / CanonicalPcm.RATE.toDouble()
        var sum = 0.0
        var weight = 0.0
        var count = 0
        for (frame in 0 until frames) {
            var mono = 0.0
            for (channel in 0 until channels) mono += pcm[frame * channels + channel] / 32768.0 / channels
            var remaining = 1.0
            while (remaining > 1e-9) {
                val take = min(remaining, interval - weight)
                sum += mono * take; weight += take; remaining -= take
                if (weight >= interval - 1e-9) {
                    output[count++] = (sum / weight).toFloat(); sum = 0.0; weight = 0.0
                }
            }
        }
        if (weight > 1e-9) output[count++] = (sum / weight).toFloat()
        return output.copyOf(count)
    }
}
