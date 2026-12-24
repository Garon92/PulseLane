package cz.garon.pulselane.core

import java.util.Random
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class OnsetDetectorTest {
    @Test fun `local attenuation preserves independently timed attacks across tempos and sample rates`() {
        for (rate in listOf(11025, 44100)) for (bpm in listOf(90.0, 137.1, 190.0)) {
            val duration = 12.0
            val times = beatTimes(bpm, duration, .117, rate)
            val samples = pulses(times, duration, rate) { time -> if (time in 4.0..<8.0) .018 else 1.0 }
            val analysis = AudioAnalyzer.analyze(samples, rate)
            assertAttacks("$rate Hz / $bpm BPM", times, analysis.onsets)
            val quiet = analysis.onsets.filter { it.timeSeconds in 4.0..<8.0 }
            assertTrue(quiet.isNotEmpty())
            assertTrue("Quiet details must not acquire a full-strength accent", quiet.all { it.strength < .05 })
            assertEquals(AudioAnalyzer.ANALYSIS_VERSION, analysis.analysisVersion)
            assertEquals(ChartGenerator.ALGORITHM_VERSION, ChartGenerator.generate(analysis, Difficulty.NORMAL).algorithmVersion)
        }
    }

    @Test fun `uniform quiet gain preserves timing without normalizing playback or inventing attacks`() {
        val rate = 11025
        val times = beatTimes(137.1, 8.0, .031, rate)
        val analyses = listOf(1.0, .018, .005).map { gain ->
            AudioAnalyzer.analyze(pulses(times, 8.0, rate) { gain }, rate).also {
                assertAttacks("Uniform gain $gain", times, it.onsets)
            }
        }
        for (quiet in analyses.drop(1)) {
            for (index in times.indices) {
                assertTrue("Gain must not add timing drift", abs(quiet.onsets[index].timeSeconds - analyses[0].onsets[index].timeSeconds) <= 128.0 / rate)
            }
        }
    }

    @Test fun `digital silence dither and smooth stationary noise have no events or playable notes`() {
        for (rate in listOf(11025, 44100)) {
            val ditherRandom = Random(4321)
            val noiseRandom = Random(8675309)
            val dither = FloatArray(rate * 8) { ((ditherRandom.nextDouble() - ditherRandom.nextDouble()) / 32768).toFloat() }
            val duration = 12.0
            val noise = FloatArray((rate * duration).toInt()) { index ->
                val time = index.toDouble() / rate
                val envelope = min(1.0, min(time / 2, (duration - time) / 2)).coerceAtLeast(0.0)
                ((noiseRandom.nextDouble() * 2 - 1) * sqrt(3.0) * .01 * envelope).toFloat()
            }
            val controls = listOf(
                "empty" to floatArrayOf(), "one zero sample" to FloatArray(1),
                "20ms silence" to FloatArray((rate * .020).toInt()), "silence" to FloatArray(rate * 8),
                "16bit TPDF dither" to dither, "stationary noise with smooth edges" to noise,
            )
            for ((name, pcm) in controls) {
                val analysis = AudioAnalyzer.analyze(pcm, rate)
                assertTrue("$name at $rate Hz created ${analysis.onsets.size} onsets", analysis.onsets.isEmpty())
                assertNull("$name must not fabricate a tempo", analysis.estimatedBpm)
                for (difficulty in Difficulty.entries) {
                    assertTrue("$name created $difficulty notes", ChartGenerator.generate(analysis, difficulty).notes.isEmpty())
                }
            }
        }
    }

    @Test fun `isolated start and truncated end attacks stay aligned without padding events`() {
        for (rate in listOf(11025, 44100)) {
            val duration = .8
            for (requestedStart in listOf(0.0, .012, .117, duration - .1, duration - .03)) {
                val actualStart = (requestedStart * rate).roundToInt().toDouble() / rate
                val expected = listOf(actualStart)
                val analysis = AudioAnalyzer.analyze(pulses(expected, duration, rate), rate)
                assertAttacks("Edge attack $requestedStart s at $rate Hz", expected, analysis.onsets)
                assertTrue(analysis.onsets.all { it.timeSeconds.isFinite() && it.timeSeconds >= 0 && it.timeSeconds < duration })
            }
        }
    }

    @Test fun `quiet attacks do not fill a silent gap between actual pulses`() {
        val rate = 11025
        val times = beatTimes(120.0, 20.0, .117, rate).filter { it < 5 || it >= 15 }
        val analysis = AudioAnalyzer.analyze(pulses(times, 20.0, rate) { if (it >= 15) .018 else 1.0 }, rate)
        assertAttacks("Silent interior", times, analysis.onsets)
        assertTrue(analysis.onsets.none { it.timeSeconds in 5.0..<15.0 })
    }

    @Test fun `weak spectral fluctuation needs a measured rise while strong timbre retains spectral timing`() {
        // Independent feature-domain control: constant RMS has no amplitude attacks.
        // One strong spectral change is retained; a much weaker isolated fluctuation
        // may have high local salience but must not bypass the energy confirmation.
        val flux = DoubleArray(400)
        flux[30] = 1.0
        flux[200] = .015
        val rms = DoubleArray(flux.size) { .001 }
        val traces = mutableListOf<OnsetDetector.Trace>()
        val onsets = OnsetDetector.detect(flux, rms, .01, 4.0, trace = { traces += it })
        assertEquals(1, onsets.size)
        assertEquals(.30, onsets.single().timeSeconds, 1e-12)
        assertEquals(1.0, onsets.single().strength, 0.0)
        val weak = traces.single { it.sourceFrame == 200 }
        assertEquals(OnsetDetector.Gate.WEAK_WITHOUT_RISE, weak.gate)
        assertEquals(.015, weak.globalAccentStrength, 0.0)
        assertTrue(weak.localSalience > 1.0)
    }

    @Test fun `abrupt quiet nonce noise does not add an intro onset or hide known pulses`() {
        val rate = 22050
        val references = List(11) { index -> 0.6 + index * 0.5 }
        val fixedSeeds = listOf(0L, 1L, 42L, 123L, 9876L)
        for (seed in fixedSeeds) {
            val random = kotlin.random.Random(seed)
            val samples = FloatArray(rate * 6) { index ->
                val time = index.toDouble() / rate
                val phase = (time - 0.6) % 0.5
                val pulse = if (time >= 0.6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
                val value = pulse + random.nextDouble(-0.0005, 0.0005)
                // Original GameFlow WAV quantization, then actual PCM16 normalization.
                // Analyze at source rate: the production analyzer performs its usual
                // 22050 -> 11025 downsampling internally, without an external shift.
                ((value * 32767).toInt().toShort().toDouble() / 32768.0).toFloat()
            }
            val analysis = AudioAnalyzer.analyze(samples, rate)
            val early = analysis.onsets.filter { it.timeSeconds in 0.0..0.4 }
            assertTrue("Seed $seed: initial quiet noise created onsets $early", early.isEmpty())
            // Existing helper requires exactly eleven detections and chronological
            // 1:1 pairs within ±35 ms: none can satisfy two references or be ignored.
            assertAttacks("Abrupt quiet noise seed $seed", references, analysis.onsets)
        }
    }

    private fun assertAttacks(label: String, references: List<Double>, detected: List<Onset>) {
        // Strict chronological one-to-one matching: no detected onset may satisfy two references.
        assertEquals("$label count", references.size, detected.size)
        for (index in references.indices) {
            assertTrue("$label onset $index: reference ${references[index]}, detected ${detected[index].timeSeconds}",
                abs(references[index] - detected[index].timeSeconds) <= .035)
        }
    }

    private fun beatTimes(bpm: Double, duration: Double, phase: Double, rate: Int): List<Double> =
        generateSequence(0) { it + 1 }.map { phase + it * 60 / bpm }.takeWhile { it < duration - .3 }
            .map { (it * rate).roundToInt().toDouble() / rate }.toList()

    private fun pulses(
        times: List<Double>, duration: Double, rate: Int, gain: (Double) -> Double = { 1.0 },
    ): FloatArray {
        val samples = FloatArray((duration * rate).roundToInt())
        for ((index, time) in times.withIndex()) {
            val start = (time * rate).roundToInt()
            val frequency = doubleArrayOf(82.0, 330.0, 2700.0)[index % 3]
            val decay = doubleArrayOf(24.0, 40.0, 90.0)[index % 3]
            val amplitude = (if (index % 4 == 0) .78 else .52) * gain(time)
            for (offset in 0 until (rate * .18).toInt()) {
                if (start + offset >= samples.size) break
                val t = offset.toDouble() / rate
                val wave = sin(2 * PI * frequency * t) + .2 * sin(2 * PI * frequency * 1.73 * t)
                samples[start + offset] += (amplitude * min(1.0, t / .003) * exp(-decay * t) * wave / 1.2).toFloat()
            }
        }
        return samples
    }
}
