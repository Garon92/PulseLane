package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlin.math.sin

/** Known new upper voices over a dominant, unchanged bass. PCM fixtures are fixed
 * independently of continuity thresholds and were measured through the frozen v17 analyzer. */
class BassContinuityTest {
    @Test fun `new 440Hz tone remains playable above a louder held bass`() = preservesNewVoice(440.0)

    @Test fun `new 1000Hz tone remains playable above a louder held bass`() = preservesNewVoice(1000.0)

    @Test fun `new 2000Hz tone remains playable above a louder held bass`() = preservesNewVoice(2000.0)

    private fun preservesNewVoice(pitch: Double) {
        val source = AudioAnalyzer.analyze(overlay(pitch), RATE)
        val measured = source.onsets + source.percussion + source.bass + source.melody
        assertTrue("$pitch Hz has a real independent entry at 2s even though bass dominates total power",
            measured.any { abs(it.timeSeconds - ENTRY) <= .040 })
        val measuredMilliseconds = measured.mapTo(hashSetOf()) { (it.timeSeconds * 1000).roundToLong() }
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            for (variant in listOf(0, 3)) {
                val chart = ChartGenerator.generate(source, difficulty, variant)
                val heads = chart.notes.map { it.timeSeconds }.distinct()
                assertEquals("$pitch Hz / $difficulty / $variant preserves the new voice as one attack",
                    1, heads.count { abs(it - ENTRY) <= .040 })
                assertTrue("Every head remains at a measured time",
                    heads.all { (it * 1000).roundToLong() in measuredMilliseconds })
                HoldGame.validateChart(chart)
                assertEquals(chart, ChartGenerator.generate(source, difficulty, variant))
            }
        }
    }

    private fun overlay(pitch: Double) = FloatArray(4 * RATE) { index ->
        val time = index.toDouble() / RATE
        val age = time - ENTRY
        val envelope = if (age >= 0.0 && age <= .15) minOf(1.0, age / .008) * exp(-12 * age) else 0.0
        (.5 * sin(2 * PI * 55 * time) +
            .1 * sin(2 * PI * pitch * maxOf(0.0, age)) * envelope).toFloat()
    }

    companion object {
        private const val RATE = 11025
        private const val ENTRY = 2.0
    }
}
