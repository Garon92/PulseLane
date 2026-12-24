package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Task 4.4: the bass and melody layers do not depend on how loud the file is, and fill layers stay inside the main music. */
class TrackLevelTest {
    private val rate = 11025

    /** 20 s at 120 BPM: a kick on every beat, a bass note on every other beat and a melody note on every off-beat. */
    private fun band(gain: Double): FloatArray {
        val pcm = DoubleArray(20 * rate)
        val melody = doubleArrayOf(440.0, 494.0, 523.0, 587.0, 523.0, 494.0)
        for (k in 0 until 36) {
            val beat = 1.0 + k * .5
            val start = (beat * rate).toInt()
            for (i in 0 until (.15 * rate).toInt()) {
                val t = i.toDouble() / rate
                pcm[start + i] += .6 * sin(2 * PI * (50 + 80 * exp(-t / .02)) * t) * exp(-t / .05)
            }
            if (k % 2 == 0) for (i in 0 until (.45 * rate).toInt()) {
                val t = i.toDouble() / rate
                pcm[start + i] += .25 * sin(2 * PI * listOf(55.0, 73.4, 65.4)[(k / 2) % 3] * t) * minOf(1.0, t / .01) * exp(-t / .3)
            }
            val off = ((beat + .25) * rate).toInt()
            for (i in 0 until (.22 * rate).toInt()) {
                val t = i.toDouble() / rate
                pcm[off + i] += .12 * sin(2 * PI * melody[k % melody.size] * t) * minOf(1.0, t / .01) * exp(-t / .15)
            }
        }
        return FloatArray(pcm.size) { (pcm[it] * gain).toFloat() }
    }

    @Test fun `the song's level scales with the file and the layers do not`() {
        val loud = band(1.0)
        val level = AudioAnalyzer.trackLevel(loud)
        assertEquals(level / 4, AudioAnalyzer.trackLevel(band(.25)), level * 1e-6)
        val reference = AudioAnalyzer.analyze(loud, rate)
        assertTrue("the band has bass and melody events", reference.bass.size >= 10 && reference.melody.size >= 10)
        for (gain in listOf(.5, .25)) {
            val quiet = AudioAnalyzer.analyze(band(gain), rate)
            assertEquals("bass at gain $gain", reference.bass.map { it.timeSeconds }, quiet.bass.map { it.timeSeconds })
            assertEquals("melody at gain $gain", reference.melody.map { it.timeSeconds }, quiet.melody.map { it.timeSeconds })
        }
    }

    @Test fun `bass and melody neither lead into the main music nor trail after it`() {
        // Primary attacks from 6 to 20 s; melody events from 2 to 26 s, one a second (no two layers together, so no hole fill).
        val primary = (0 until 29).map { Onset(6.0 + it * .5, .8) }
        val melody = (0 until 25).map { Onset(2.0 + it * 1.0 + .25, .7) }
        val analysis = AudioAnalysis(30.0, "4a".repeat(32), rate, 120.0, primary, emptyList(), melody = melody)
        for (level in Difficulty.entries) {
            val times = ChartGenerator.generate(analysis, level).notes.map { it.timeSeconds }
            assertTrue("$level has notes", times.isNotEmpty())
            assertTrue("$level nothing before the first main attack: ${times.min()}", times.min() >= 6.0 - 1e-9)
            assertTrue("$level nothing after the last main attack: ${times.max()}", times.max() <= 20.0 + 1e-9)
        }
    }
}
