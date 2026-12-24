package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Task 5.1: the first beat of the bar among the tracked beats. */
class DownbeatTrackerTest {
    private val rate = 11025
    private val beat = .5
    private val start = 1.0
    private val bars = 16

    /** A kick on every beat and, when [chords], a chord held over each bar: C, F, G, Am. */
    private fun song(chords: Boolean): FloatArray {
        val pcm = FloatArray(((start + bars * 4 * beat + 1) * rate).toInt())
        val progression = listOf(listOf(261.63, 329.63, 392.0), listOf(349.23, 440.0, 523.25), listOf(392.0, 493.88, 587.33), listOf(220.0, 261.63, 329.63))
        for (b in 0 until bars) {
            for (k in 0 until 4) {
                val from = ((start + (b * 4 + k) * beat) * rate).toInt()
                for (i in 0 until (.15 * rate).toInt()) {
                    val t = i.toDouble() / rate
                    pcm[from + i] += (.5 * exp(-t * 25) * sin(2 * PI * (60 + 60 * exp(-t * 30)) * t)).toFloat()
                }
            }
            if (!chords) continue
            val from = ((start + b * 4 * beat) * rate).toInt()
            for (i in 0 until (4 * beat * rate).toInt()) {
                val t = i.toDouble() / rate
                val envelope = min(1.0, t / .02) * exp(-t * .5)
                pcm[from + i] += (.08 * envelope * progression[b % 4].sumOf { sin(2 * PI * it * t) }).toFloat()
            }
        }
        return pcm
    }

    @Test fun `the bar starts where the harmony changes`() {
        val pcm = song(chords = true)
        val found = DownbeatTracker.track(pcm, rate, AudioAnalyzer.analyze(pcm, rate)).map { it.timeSeconds }
        val truth = (0 until bars).map { start + it * 4 * beat }
        val hits = truth.count { t -> found.any { abs(it - t) <= .050 } }
        val correct = found.count { f -> truth.any { abs(it - f) <= .050 } }
        assertTrue("bar starts found $hits of ${truth.size}: $found", hits >= truth.size - 1)
        assertTrue("found bars on bar starts $correct of ${found.size}", correct >= found.size - 1)
    }

    @Test fun `equal beats give no confident bar phase`() {
        val pcm = song(chords = false)
        val bars = DownbeatTracker.track(pcm, rate, AudioAnalyzer.analyze(pcm, rate))
        assertTrue(bars.isNotEmpty())
        assertTrue("confidence ${bars.map { it.confidence }.distinct()}", bars.all { it.confidence < .15 })
    }
}
