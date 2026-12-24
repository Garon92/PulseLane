package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class TempoEstimatorTest {
    @Test fun `fractional known tempos keep precise independent pulse timing`() {
        for (bpm in listOf(125.0, 130.0, 137.1)) {
            val times = pulseTimes(bpm, 60.0)
            val analysis = AudioAnalyzer.analyze(pulses(times, 60.0), RATE)
            val estimate = requireNotNull(analysis.tempo)
            assertNotNull("Confident regular tempo $bpm", analysis.estimatedBpm)
            assertTrue("$bpm estimated ${analysis.estimatedBpm}", octaveError(analysis.estimatedBpm!!, bpm) < 0.1)
            assertTrue("Confidence ${estimate.confidence}", estimate.confidence > 0.90)
            val period = 60 / estimate.bpm / estimate.gridDivision
            val phaseError = abs(PHASE - estimate.phaseSeconds - round((PHASE - estimate.phaseSeconds) / period) * period)
            assertTrue("Grid phase error $phaseError", phaseError < 0.015)
            assertEquals(times.size, analysis.onsets.size)
            assertTrue(times.indices.all { abs(times[it] - analysis.onsets[it].timeSeconds) < 0.035 })
            assertEquals(AudioAnalyzer.ANALYSIS_VERSION, analysis.analysisVersion)
        }
    }

    @Test fun `octave ambiguity is exposed instead of fabricated meter certainty`() {
        val times = pulseTimes(140.0, 45.0)
        val onsets = times.mapIndexed { index, time -> Onset(time, if (index % 2 == 0) 0.8 else 0.4) }
        val tempo = requireNotNull(TempoEstimator.estimate(onsets, 140.0))
        assertTrue(octaveError(tempo.bpm, 70.0) < 0.1)
        assertTrue(tempo.octaveAmbiguous)
        assertTrue(tempo.alternatives.any { abs(it.bpm / tempo.bpm - 0.5) < .01 || abs(it.bpm / tempo.bpm - 2) < .02 })
    }

    @Test fun `tracked beats keep the beat when weaker even eighths fit twice the tempo`() {
        // Task 4.6: the estimate fits the densest regular grid; BeatTracker.trackLevel decides the beat level.
        for (bpm in listOf(72.0, 96.0, 110.0)) {
            val beat = 60 / bpm
            val onsets = (0 until (40 / beat).toInt()).flatMap { listOf(Onset(PHASE + it * beat, .9), Onset(PHASE + it * beat + beat / 2, .35)) }
            for (seed in listOf(bpm, 2 * bpm)) {
                val estimate = requireNotNull(TempoEstimator.estimate(onsets, seed))
                val beats = BeatTracker.trackLevel(onsets, 41.0, estimate.bpm)
                assertEquals("$bpm BPM from seed $seed", beat, medianInterval(beats), .002)
                assertTrue("The beats are the strong attacks, not the hats", beats.all { b ->
                    abs(PHASE - b.timeSeconds - round((PHASE - b.timeSeconds) / beat) * beat) < .005 })
            }
        }
        // Equal attacks have no filler between them, so an even pulse keeps its own level.
        val even = pulseTimes(120.0, 40.0).map { Onset(it, .7) }
        assertEquals(.5, medianInterval(BeatTracker.trackLevel(even, 41.0, requireNotNull(TempoEstimator.estimate(even, 120.0)).bpm)), .002)
    }

    @Test fun `a backbeat stays the beat even when the onset strength underrates the kick or the snare`() {
        // Task 4.6: kick and snare alternate on the beats with hats between them; the beat is not the stronger drum
        // alone. Strengths as the analyzer measures the synthetic drums124 and swing120 songs.
        fun spread(i: Int, low: Double, high: Double) = low + (high - low) * ((i * 7) % 11) / 10.0
        // Analysis timing jitter of up to 2 ms; exact times would tie grids of different fineness.
        fun jitter(i: Int) = .001 * ((i * 3) % 5 - 2)
        val beat = 60 / 124.0
        val underratedKick = (0 until (40 / beat).toInt()).flatMap { i ->
            val t = PHASE + i * beat + jitter(i)
            listOf(if (i % 2 == 0) Onset(t, spread(i, .36, .46), recurringStrike = true) else Onset(t, spread(i, .63, .86)),
                Onset(t + beat / 2 + jitter(i + 2), spread(i + 3, .30, .50)))
        }
        val weakerSnare = (0 until 80).flatMap { i ->
            val t = PHASE + i * .5 + jitter(i)
            listOf(if (i % 2 == 0) Onset(t, spread(i, .82, .93), recurringStrike = true) else Onset(t, spread(i, .62, .73)),
                Onset(t + 1.0 / 3 + jitter(i + 2), spread(i + 5, .26, .59)))
        }
        for ((onsets, bpm) in listOf(underratedKick to 124.0, weakerSnare to 120.0)) {
            for (seed in listOf(bpm, bpm / 2)) {
                val estimate = requireNotNull(TempoEstimator.estimate(onsets, seed))
                assertEquals("$bpm BPM from seed $seed", 60 / bpm, medianInterval(BeatTracker.trackLevel(onsets, 41.0, estimate.bpm)), .003)
            }
        }
        assertEquals(3, requireNotNull(TempoEstimator.estimate(weakerSnare, 120.0)).gridDivision)
    }

    @Test fun `the beat is found on whichever sixteenth the first beat falls`() {
        // Task 4.6: sixteenth hats make twice the tempo with a sixteenth division fit best; the tracked beats find the
        // beat at whichever sixteenth of the fitted grid it sits.
        val bpm = 90.0
        val sixteenth = 60 / bpm / 4
        for (offset in 0..3) {
            val first = .037 + offset * sixteenth
            val onsets = (0 until (40 / (4 * sixteenth)).toInt()).flatMap { i ->
                val t = first + i * 4 * sixteenth
                listOf(Onset(t, .89, recurringStrike = i % 2 == 0)) + (1..3).map { Onset(t + it * sixteenth, .10 + .12 * ((3 * i + it) % 17) / 16) }
            }
            val estimate = requireNotNull(TempoEstimator.estimate(onsets, 2 * bpm))
            val beats = BeatTracker.trackLevel(onsets, 41.0, estimate.bpm)
            val beat = 60 / bpm
            assertEquals("first beat on sixteenth $offset", beat, medianInterval(beats), .002)
            assertTrue("Beat phase", beats.all { b -> abs(first - b.timeSeconds - round((first - b.timeSeconds) / beat) * beat) < .005 })
        }
    }

    @Test fun `swing retains a confident triplet subdivision without moving onsets`() {
        val onsets = buildList {
            for (beat in 0 until 100) {
                add(Onset(PHASE + beat * .5, .8))
                add(Onset(PHASE + beat * .5 + 1.0 / 3, .4))
            }
        }
        val original = onsets.toList()
        // Legacy interval voting can choose 90 for this rhythm, not its actual 120 beat.
        for (seed in listOf(90.0, 120.0, 180.0)) {
            val estimate = requireNotNull(TempoEstimator.estimate(onsets, seed))
            assertTrue("Seed $seed gives ${estimate.bpm}", octaveError(estimate.bpm, 120.0) < .1)
            assertEquals(3, estimate.gridDivision)
            assertTrue(estimate.confidence > .9)
            assertTrue("Keep competing triplet interpretation visible", estimate.alternatives.any {
                abs(it.bpm / estimate.bpm - 1.5) < .01 || abs(it.bpm / estimate.bpm - .75) < .01
            })
        }
        assertEquals(original, onsets)
    }

    @Test fun `swing PCM resolves interval voting ambiguity end to end`() {
        val times = buildList {
            for (beat in 0 until 100) {
                add(PHASE + beat * .5)
                add(PHASE + beat * .5 + 1.0 / 3)
            }
        }
        val strengths = times.indices.map { if (it % 2 == 0) .8 else .4 }
        val analysis = AudioAnalyzer.analyze(pulses(times, 51.0, strengths), RATE)
        val estimate = requireNotNull(analysis.tempo)
        assertNotNull(analysis.estimatedBpm)
        assertTrue("Swing BPM ${analysis.estimatedBpm}", octaveError(analysis.estimatedBpm!!, 120.0) < .1)
        assertEquals(3, estimate.gridDivision)
        assertEquals(times.size, analysis.onsets.size)
        assertTrue(times.indices.all { abs(times[it] - analysis.onsets[it].timeSeconds) < .035 })
    }

    @Test fun `two strong attacks with weak irregular background cannot imply a confident grid`() {
        val onsets = listOf(Onset(.117, 1.0), Onset(.617, 1.0)) + (0 until 13).map {
            Onset(2 + .631 * it + .1 * sin(1.713 * it), .026)
        }
        val estimate = requireNotNull(TempoEstimator.estimate(onsets, 120.0))
        assertTrue("Sparse weighted evidence ${estimate.confidence}", estimate.confidence < TempoEstimator.MIN_USABLE_CONFIDENCE)
        val concentrated = (0 until 16).map { Onset(.117 + it * .1, 1.0) } + (0 until 20).map {
            Onset(3 + .631 * it + .1 * sin(1.713 * it), .026)
        }
        val shortBurst = requireNotNull(TempoEstimator.estimate(concentrated, 120.0))
        assertTrue("Strong evidence must span time ${shortBurst.confidence}", shortBurst.confidence < TempoEstimator.MIN_USABLE_CONFIDENCE)
    }

    @Test fun `accelerating pulse train has no constant tempo but tracked beats that follow it`() {
        val duration = 60.0
        val initial = 90.0 / 60
        val acceleration = 60.0 / 60 / duration
        val times = generateSequence(0) { it + 1 }.map { beat ->
            PHASE + (-initial + sqrt(initial * initial + 2 * acceleration * beat)) / acceleration
        }.takeWhile { it < duration - .3 }.toList()
        val analysis = AudioAnalyzer.analyze(pulses(times, duration), RATE)
        assertNotNull("Keep candidate for diagnostics", analysis.tempo)
        assertTrue(analysis.tempo!!.confidence < TempoEstimator.MIN_USABLE_CONFIDENCE)
        // Task 4.6: no constant grid; the tracked beats follow the start of the acceleration at the estimate's period
        // and the published tempo is their typical beat. A change of 67 % is beyond one target period, so the end
        // loses its beats' trust instead of getting a false one.
        assertTrue("Beats on the early pulses", times.filter { it in 2.0..20.0 }.all { t -> analysis.beats.any { abs(it.timeSeconds - t) <= .035 } })
        assertTrue("Typical tempo ${analysis.estimatedBpm}", analysis.estimatedBpm!! in 90.0..150.0)
    }

    @Test fun `silence and insufficient evidence have no confident grid`() {
        val silence = AudioAnalyzer.analyze(FloatArray(RATE * 10), RATE)
        assertNull(silence.estimatedBpm)
        assertNull(silence.tempo)
        assertTrue(silence.onsets.isEmpty())
        assertNull(TempoEstimator.estimate(listOf(Onset(.1, .8), Onset(.6, .8)), 120.0))
    }

    @Test fun `ten minute pulse reference preserves narrow frequency peak and phase`() {
        val onsets = pulseTimes(137.1, 600.0).mapIndexed { index, time -> Onset(time, if (index % 4 == 0) .8 else .5) }
        assertTrue(onsets.size > 512) // Exercise the deterministic temporal search sample.
        val estimate = requireNotNull(TempoEstimator.estimate(onsets, 136.0))
        assertTrue("Long reference BPM ${estimate.bpm}", octaveError(estimate.bpm, 137.1) < .01)
        assertTrue(estimate.confidence > .99)
        val period = 60 / estimate.bpm / estimate.gridDivision
        val phaseError = abs(PHASE - estimate.phaseSeconds - round((PHASE - estimate.phaseSeconds) / period) * period)
        assertTrue("Long reference phase $phaseError", phaseError < .001)
    }

    @Test fun `refined grids include equivalent beats outside the initial search boundary`() {
        // Independently specified 156 BPM beat with weaker eighths: a 312/min grid.
        // Seed 152 misses 156 in its +/-3 search but can find 104/div3 and 78/div4.
        val onsets = pulseTimes(312.0, 60.0).mapIndexed { index, time -> Onset(time, if (index % 2 == 0) .8 else .4) }
        val estimates = listOf(152.0, 156.0).map { seed ->
            requireNotNull(TempoEstimator.estimate(onsets, seed))
        }
        for (estimate in estimates) {
            assertEquals("Complete family must include the accented beat", 156.0, estimate.bpm, .01)
            assertEquals(2, estimate.gridDivision)
            assertTrue(estimate.confidence > .99)
            assertTrue("Equivalent 104/div3 remains visible", estimate.alternatives.any { abs(it.bpm - 104) < .01 && it.gridDivision == 3 })
            assertTrue("Equivalent 78/div4 remains visible", estimate.alternatives.any { abs(it.bpm - 78) < .01 && it.gridDivision == 4 })
        }
        assertEquals("Search-boundary placement must not change the beat family", estimates[0].bpm, estimates[1].bpm, .0001)
    }

    @Test fun `tempo metadata is deterministic and never changes choreography`() {
        val onsets = (0 until 200).map { Onset(PHASE + it * .25, .7) }
        val first = TempoEstimator.estimate(onsets, 120.0)
        assertEquals(first, TempoEstimator.estimate(onsets.toList(), 120.0))
        val original = AudioAnalysis(60.0, "ab".repeat(32), RATE, 126.0, onsets, listOf(BoundaryCandidate(12.0, .8)))
        val refined = original.copy(estimatedBpm = 125.0, analysisVersion = AudioAnalyzer.ANALYSIS_VERSION, tempo = first)
        for (level in Difficulty.entries) {
            val before = ChartGenerator.generate(original, level)
            val after = ChartGenerator.generate(refined, level)
            assertEquals(before.notes, after.notes)
            assertEquals(before.stages, after.stages)
            assertNotEquals(before.toCanonicalJson(), after.toCanonicalJson())
        }
    }

    private fun medianInterval(beats: List<Beat>): Double {
        val intervals = beats.zipWithNext { a, b -> b.timeSeconds - a.timeSeconds }.sorted()
        return intervals[intervals.size / 2]
    }

    private fun pulseTimes(bpm: Double, duration: Double) = generateSequence(0) { it + 1 }
        .map { PHASE + it * 60 / bpm }.takeWhile { it < duration - .3 }.toList()

    private fun pulses(times: List<Double>, duration: Double, strengths: List<Double>? = null): FloatArray {
        val samples = FloatArray((duration * RATE).roundToInt())
        times.forEachIndexed { index, time ->
            val start = (time * RATE).roundToInt()
            val frequency = if (index % 2 == 0) 82.0 else 330.0
            val decay = if (index % 2 == 0) 24 else 40
            val strength = strengths?.get(index) ?: if (index % 4 == 0) .78 else .52
            for (offset in 0 until (RATE * .18).toInt()) {
                if (start + offset >= samples.size) break
                val t = offset.toDouble() / RATE
                val wave = sin(2 * PI * frequency * t) + .2 * sin(2 * PI * frequency * 1.73 * t)
                samples[start + offset] += (strength * min(1.0, t / .003) * exp(-decay * t) * wave / 1.2).toFloat()
            }
        }
        return samples
    }

    private fun octaveError(estimated: Double, expected: Double) = min(abs(estimated - expected), min(abs(estimated / 2 - expected), abs(estimated * 2 - expected)))

    companion object {
        private const val RATE = 11025
        private const val PHASE = .117
    }
}
