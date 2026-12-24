package cz.garon.pulselane.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Task 4.5: a tremolo on a held tone changes only the level, so it adds no primary onsets; a new sound does. */
class TremoloTest {
    private val rate = 11_025

    /** A 440 Hz tone with six harmonics from 1 s with a 6 Hz tremolo, optionally a 660 Hz tone entering at 4 s. */
    private fun tone(depth: Double, newSoundAt: Double? = null): FloatArray = FloatArray(8 * rate) { n ->
        val t = n.toDouble() / rate
        if (t < 1.0) return@FloatArray 0f
        val attack = 1 - exp(-(t - 1.0) * 60)
        val tremolo = 1 - depth * .5 * (1 - cos(2 * PI * 6 * t))
        var value = (1..6).sumOf { h -> sin(2 * PI * 440 * h * t) / h } * .2 * attack * tremolo
        if (newSoundAt != null && t >= newSoundAt) value += (1..4).sumOf { h -> sin(2 * PI * 660 * h * t) / h } * .12 * (1 - exp(-(t - newSoundAt) * 80))
        value.toFloat()
    }

    @Test fun `a tremolo of twenty or forty percent adds no primary onsets to a held tone`() {
        for (depth in listOf(.2, .4)) {
            val onsets = AudioAnalyzer.analyze(tone(depth), rate).onsets.map { it.timeSeconds }
            assertTrue("depth $depth: $onsets", onsets.none { it in 1.3..7.8 })
        }
    }

    @Test fun `a new sound entering over the tremolo is still an onset`() {
        val onsets = AudioAnalyzer.analyze(tone(.4, newSoundAt = 4.0), rate).onsets.map { it.timeSeconds }
        assertTrue("onsets: $onsets", onsets.any { it in 3.95..4.06 })
    }
}
