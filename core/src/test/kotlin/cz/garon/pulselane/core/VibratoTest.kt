package cz.garon.pulselane.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Task 4.5: a held tone with a ±30 cent vibrato is one note in the melody layer; a step of a semitone is new. */
class VibratoTest {
    private val rate = 11_025

    /** A 440 Hz tone with six harmonics from 1 s; [step] moves it up by that many semitones at 4 s. */
    private fun tone(vibratoCents: Double, step: Double = 0.0, seconds: Double = 7.0): FloatArray {
        var phase = 0.0
        return FloatArray((seconds * rate).toInt()) { n ->
            val t = n.toDouble() / rate
            if (t < 1.0) return@FloatArray 0f
            val pitch = 440 * 2.0.pow((if (t >= 4.0) step else 0.0) / 12) * 2.0.pow(vibratoCents / 1200 * sin(2 * PI * 6 * t))
            phase += 2 * PI * pitch / rate
            val attack = 1 - exp(-(t - 1.0) * 60)
            ((1..6).sumOf { h -> sin(h * phase) / h } * .2 * attack).toFloat()
        }
    }

    @Test fun `a vibrato of thirty cents adds no melody events to a held tone`() {
        val melody = AudioAnalyzer.analyze(tone(30.0), rate).melody.map { it.timeSeconds }
        assertTrue("melody events inside the held tone: $melody", melody.none { it in 1.3..6.8 })
    }

    @Test fun `a semitone step under the same vibrato is still a melody event`() {
        val melody = AudioAnalyzer.analyze(tone(30.0, step = 1.0), rate).melody.map { it.timeSeconds }
        assertTrue("melody events: $melody", melody.any { it in 3.9..4.15 })
        assertTrue("only the step is new: $melody", melody.none { it in 1.3..3.8 || it in 4.3..6.8 })
    }
}
