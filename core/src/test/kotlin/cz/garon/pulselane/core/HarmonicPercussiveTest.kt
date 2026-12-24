package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Task 7.3: held tones go to the harmonic part, hits to the percussive one. */
class HarmonicPercussiveTest {
    private val rate = 11025

    private fun silence(seconds: Double) = FloatArray((seconds * rate).toInt())

    /** A tone with two overtones from [from] for [length] seconds, with a 10 ms attack. */
    private fun tone(pcm: FloatArray, from: Double, length: Double, hz: Double, gain: Double = .3) {
        val start = (from * rate).toInt()
        for (i in 0 until (length * rate).toInt()) {
            val t = i.toDouble() / rate
            val envelope = minOf(1.0, t / .01)
            pcm[start + i] += (gain * envelope * (sin(2 * PI * hz * t) + .4 * sin(4 * PI * hz * t) + .2 * sin(6 * PI * hz * t))).toFloat()
        }
    }

    /** A 30 ms noise burst at [at], decaying in 8 ms; [bright] takes the difference of the noise (a hi-hat). */
    private fun hit(pcm: FloatArray, at: Double, seed: Long, bright: Boolean = false, gain: Double = .6) {
        val random = java.util.Random(seed)
        val start = (at * rate).toInt()
        var previous = 0.0
        for (i in 0 until (.03 * rate).toInt()) {
            val noise = random.nextGaussian()
            val value = if (bright) noise - previous else noise
            previous = noise
            pcm[start + i] += (gain * value * exp(-i.toDouble() / rate / .008)).toFloat()
        }
    }

    @Test fun `a held tone is harmonic and a noise hit percussive`() {
        val pcm = silence(6.0)
        tone(pcm, 1.0, 2.0, 440.0)
        for (k in 0 until 4) hit(pcm, 3.5 + k * .5, k.toLong())
        val parts = HarmonicPercussive.of(pcm, rate)
        assertTrue("tone onset", parts.harmonicShare(1.0)!! > .7)
        for (k in 0 until 4) assertTrue("hit $k", parts.harmonicShare(3.5 + k * .5)!! < .3)
        assertNull("nothing rises in silence", parts.harmonicShare(.5))
    }

    @Test fun `hits over a held tone stay percussive`() {
        val pcm = silence(6.0)
        tone(pcm, 1.0, 4.5, 220.0)
        val hits = listOf(2.0, 2.5, 3.0, 3.5)
        for ((k, at) in hits.withIndex()) hit(pcm, at, 10L + k)
        val parts = HarmonicPercussive.of(pcm, rate)
        assertTrue(parts.harmonicShare(1.0)!! > .7)
        for (at in hits) assertTrue("hit at $at: ${parts.harmonicShare(at)}", parts.harmonicShare(at)!! < .3)
    }

    @Test fun `the bands tell a low tone from a bright hit`() {
        val pcm = silence(4.0)
        tone(pcm, 1.0, 2.0, 110.0)
        hit(pcm, 3.2, 3L, bright = true)
        val parts = HarmonicPercussive.of(pcm, rate)
        val inTone = (1.5 / parts.frameSeconds).toInt()
        assertTrue(parts.harmonic(inTone, 0) > parts.harmonic(inTone, 2) * 5)
        assertTrue(parts.harmonic(inTone, 0) > parts.percussive(inTone, 0) * 5)
        val atHit = (3.2 / parts.frameSeconds).toInt() + 1
        assertTrue(parts.percussive(atHit, 2) > parts.percussive(atHit, 0))
        assertTrue(parts.percussive(atHit, 2) > parts.harmonic(atHit, 2))
    }

    @Test fun `the same samples give the same parts and a cancel stops the work`() {
        val pcm = silence(3.0)
        tone(pcm, .5, 1.0, 330.0)
        hit(pcm, 2.0, 7L)
        val a = HarmonicPercussive.of(pcm, rate)
        val b = HarmonicPercussive.of(pcm, rate)
        for (frame in 0 until a.frames) for (band in 0..2) {
            assertEquals(a.harmonic(frame, band), b.harmonic(frame, band), 0.0)
            assertEquals(a.percussive(frame, band), b.percussive(frame, band), 0.0)
        }
        assertThrows(CancellationException::class.java) { HarmonicPercussive.of(pcm, rate) { true } }
    }
}
