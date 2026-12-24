package cz.garon.pulselane.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Physical source events are known: held partials have one entry, struck notes have six. */
class SustainedBassTest {
    @Test fun `one held harmonic bass tone does not become a train of repeated strikes`() {
        assertHeldToneHasNoRepeatedHeads(heldTone(55.0, 110.0))
    }

    @Test fun `beats between two held low pitches do not invent new instrumental attacks`() {
        // Both oscillators keep constant gain and frequency after the shared entry.
        // Interference changes their sum, but neither instrument starts another note.
        assertHeldToneHasNoRepeatedHeads(heldTone(65.0, 75.0))
    }

    @Test fun `slower beats between held bass pitches also remain one sustained entry`() {
        // These five beats per second are interference, with no envelope retrigger.
        assertHeldToneHasNoRepeatedHeads(heldTone(65.0, 70.0))
    }

    @Test fun `actual repeated bass attacks retain their timing at quiet and changing gain`() {
        val gains = listOf(
            List(6) { .12 },
            List(6) { .012 },
            listOf(.025, .035, .05, .07, .10, .14),
        )
        for (gain in gains) {
            val source = AudioAnalyzer.analyze(struckBass(gain), RATE)
            assertContainsAttacks(BASS_TIMES, source.onsets.map { it.timeSeconds }, .040)
            for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
                val chart = ChartGenerator.generate(source, difficulty)
                assertContainsAttacks(BASS_TIMES, headTimes(chart), .040)
                assertTrue("No heads during silence between the six real strikes",
                    chart.notes.all { note -> BASS_TIMES.any { abs(note.timeSeconds - it) <= .040 } })
                assertMeasured(source, chart)
                assertEquals(chart, ChartGenerator.generate(source, difficulty))
            }
        }
    }

    @Test fun `bass strikes and changing legato melody remain playable in the same mix`() {
        val samples = struckBass(List(6) { .12 })
        val pitches = listOf(330.0, 440.0, 392.0, 494.0, 349.0, 523.0, 392.0)
        val melodyTimes = pitches.indices.map { .5 + it }
        for (i in samples.indices) {
            val time = i.toDouble() / RATE
            for ((index, pitch) in pitches.withIndex()) {
                val elapsed = time - melodyTimes[index]
                if (elapsed >= 0 && elapsed < 1.05) {
                    // The 50 ms crossfade changes pitch without a fresh loud amplitude spike.
                    val envelope = minOf(1.0, elapsed / .05, (1.05 - elapsed) / .05).coerceAtLeast(0.0)
                    samples[i] = (samples[i] + .10 * envelope * sin(2 * PI * pitch * elapsed)).toFloat()
                }
            }
        }
        val source = AudioAnalyzer.analyze(samples, RATE)
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(source, difficulty)
            val heads = headTimes(chart)
            assertContainsAttacks(BASS_TIMES, heads, .040)
            val melodyHits = melodyTimes.count { time -> heads.any { abs(it - time) <= .070 } }
            assertTrue("The melodic voice must survive alongside the bass on $difficulty",
                melodyHits >= if (difficulty == Difficulty.EXTREME) 7 else 6)
            assertTrue(chart.notes.none { it.timeSeconds < .40 || it.timeSeconds > 7.70 })
            assertMeasured(source, chart)
        }
    }

    @Test fun `true bass pitch changes survive without a new loud amplitude attack`() {
        val pitches = listOf(55.0, 65.0, 73.0, 49.0)
        val entries = pitches.indices.map { .5 + 2 * it }
        for (gain in listOf(.08, .008)) {
            val samples = FloatArray(9 * RATE) { i ->
                val time = i.toDouble() / RATE
                var sample = 0.0
                for ((index, pitch) in pitches.withIndex()) {
                    val elapsed = time - entries[index]
                    if (elapsed >= 0 && elapsed < 2.05) {
                        val envelope = minOf(1.0, elapsed / .05, (2.05 - elapsed) / .05).coerceAtLeast(0.0)
                        sample += gain * envelope * sin(2 * PI * pitch * elapsed)
                    }
                }
                sample.toFloat()
            }
            val source = AudioAnalyzer.analyze(samples, RATE)
            for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
                val chart = ChartGenerator.generate(source, difficulty)
                assertContainsAttacks(entries, headTimes(chart), .070)
                assertTrue("Silence around the legato passage remains empty",
                    chart.notes.none { it.timeSeconds < .40 || it.timeSeconds > 8.70 })
                assertMeasured(source, chart)
                assertEquals(chart, ChartGenerator.generate(source, difficulty))
            }
        }
    }

    private fun assertHeldToneHasNoRepeatedHeads(samples: FloatArray) {
        val falseStrikes = InstrumentAccents.find(samples, RATE, bass = true)
            .filter { it.timeSeconds in .35..7.70 }
        assertTrue("No new attack exists inside the constant held tones: ${falseStrikes.map { it.timeSeconds }}",
            falseStrikes.isEmpty())
        val source = AudioAnalyzer.analyze(samples, RATE)
        assertTrue("The percussion layer must not reintroduce carrier cycles as attacks",
            source.percussion.none { it.timeSeconds in .35..7.70 })
        for (difficulty in Difficulty.entries) {
            val chart = ChartGenerator.generate(source, difficulty)
            assertTrue("$difficulty must not require fresh hits during a held sound: ${headTimes(chart)}",
                chart.notes.none { it.timeSeconds in .35..7.70 })
            assertTrue("Leading and trailing silence must stay empty",
                chart.notes.none { it.timeSeconds < .15 || it.timeSeconds > 7.85 })
            if (difficulty == Difficulty.EXTREME) {
                assertTrue("The real initial entry remains playable",
                    chart.notes.any { it.timeSeconds in .15.. .35 })
            }
            assertMeasured(source, chart)
        }
    }

    private fun heldTone(first: Double, second: Double) = FloatArray(8 * RATE) { i ->
        val time = i.toDouble() / RATE
        val envelope = minOf(1.0, (time - .2) / .05, (7.8 - time) / .05).coerceAtLeast(0.0)
        (.08 * envelope * (sin(2 * PI * first * time) + sin(2 * PI * second * time))).toFloat()
    }

    private fun struckBass(gains: List<Double>) = FloatArray(8 * RATE) { i ->
        val time = i.toDouble() / RATE
        var sample = 0.0
        for ((index, start) in BASS_TIMES.withIndex()) {
            val elapsed = time - start
            if (elapsed >= 0 && elapsed < .40) {
                val envelope = minOf(1.0, elapsed / .003) * exp(-elapsed / .07)
                sample += gains[index] * envelope *
                    (sin(2 * PI * 55 * elapsed) + .6 * sin(2 * PI * 110 * elapsed))
            }
        }
        sample.toFloat()
    }

    private fun assertContainsAttacks(expected: List<Double>, actual: Collection<Double>, tolerance: Double) {
        val missing = expected.filter { time -> actual.none { abs(it - time) <= tolerance } }
        assertTrue("Missing known physical entries: $missing; actual: $actual", missing.isEmpty())
    }

    private fun headTimes(chart: Chart) = chart.notes.map { it.timeSeconds }.toSet()

    private fun assertMeasured(source: AudioAnalysis, chart: Chart) {
        val measured = (source.onsets + source.percussion + source.bass + source.melody)
            .map { round(it.timeSeconds * 1000) / 1000 }.toSet()
        assertTrue("Chart heads must retain measured times", headTimes(chart).all { it in measured })
    }

    companion object {
        private const val RATE = 11025
        private val BASS_TIMES = (1..6).map { it.toDouble() }
    }
}
