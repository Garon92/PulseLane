package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

/** Task 4.1: onset times between frames, independent of where the 128-sample frames fall. */
class FineEnergyTest {
    private val rate = 11_025

    /** Decaying 330 Hz plucks at the given times over a quiet noise bed, deterministic. */
    private fun plucks(times: List<Double>, seconds: Double = 6.0, shiftSamples: Int = 0): FloatArray {
        return FloatArray((seconds * rate).toInt() + shiftSamples) { n ->
            // The noise belongs to the sound's own sample index, so a shifted copy is the same sound, later.
            val index = (n - shiftSamples).toLong()
            val hash = (index * 6364136223846793005L + 1442695040888963407L) * 2862933555777941757L
            val noise = if (index < 0) 0.0 else ((hash ushr 33).toDouble() / (1L shl 31) - .5) * .004
            val t = (n - shiftSamples).toDouble() / rate
            var value = noise
            for (start in times) if (t >= start) value += .5 * exp(-(t - start) * 14) * sin(2 * Math.PI * 330 * (t - start))
            value.toFloat()
        }
    }

    @Test fun `the fine envelope at every eighth point is the frame envelope`() {
        val pcm = plucks(listOf(.5, 1.27))
        val fine = FineEnergy(pcm, rate, 128)
        for (frame in 0 until (pcm.size + 127) / 128) {
            var squares = 0.0
            for (j in 0 until 128) { val v = pcm.getOrElse(frame * 128 - 64 + j) { 0f }.toDouble(); squares += v * v }
            assertEquals(sqrt(squares / 128), fine.level[frame * 8], 1e-12)
        }
    }

    @Test fun `a threshold crossing is interpolated between fine points`() {
        val ramp = FloatArray(4096) { (it / 4096.0).toFloat() }
        val fine = FineEnergy(ramp, rate, 128)
        val frame = 10
        val threshold = (fine.level[frame * 8 - 3] + fine.level[frame * 8 - 2]) / 2
        val time = requireNotNull(fine.crossing(fine.level, threshold, frame))
        assertTrue(time > (frame * 8 - 3) * fine.step && time < (frame * 8 - 2) * fine.step)
        // A coarse entry one frame later still finds the same crossing.
        assertEquals(time, requireNotNull(fine.crossing(fine.level, threshold, frame + 1)), 1e-12)
        assertNull(fine.crossing(fine.level, 2.0, frame))
    }

    @Test fun `the steepest rise moves with the sound, not with the frames`() {
        val base = FineEnergy(plucks(listOf(1.0)), rate, 128)
        val reference = requireNotNull(base.steepestRise(base.level, 80, 100))
        for (shift in listOf(16, 32, 48, 64, 96)) {
            val moved = FineEnergy(plucks(listOf(1.0), shiftSamples = shift), rate, 128)
            val time = requireNotNull(moved.steepestRise(moved.level, 80, 100))
            assertEquals("shift $shift", reference + shift.toDouble() / rate, time, 1e-9)
        }
    }

    @Test fun `analyzed onset times follow a sub-frame shift of the audio`() {
        val times = (0 until 10).map { .4 + it * .47 + (it % 3) * .013 }
        val base = AudioAnalyzer.analyze(plucks(times), rate).onsets.map { it.timeSeconds }
        assertTrue("found ${base.size} of ${times.size}", base.size >= times.size - 1)
        for (shift in listOf(16, 37, 64, 100)) {
            val moved = AudioAnalyzer.analyze(plucks(times, shiftSamples = shift), rate).onsets.map { it.timeSeconds - shift.toDouble() / rate }
            val errors = base.mapNotNull { t -> moved.minByOrNull { abs(it - t) }?.let { abs(it - t) } }
            // Frame timing alone moved onsets by up to a frame (11.6 ms); the fine timing keeps them within 3 ms.
            assertTrue("shift $shift: ${errors.map { (it * 1000).toInt() }}", errors.count { it <= .003 } >= base.size - 1)
        }
    }
}
