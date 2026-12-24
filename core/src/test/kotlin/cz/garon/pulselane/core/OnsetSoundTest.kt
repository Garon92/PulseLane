package cz.garon.pulselane.core

import java.util.Random
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Task 6.1: every event says what it sounds like: which bands rose, how long it rings and roughly where its pitch is. */
class OnsetSoundTest {
    private fun sound(low: Double, mid: Double, high: Double, pitch: Double? = null) = OnsetSound(low, mid, high, .1, pitch)

    @Test fun `the role follows the band that rose most`() {
        assertEquals(StrikeRole.LOW, sound(.5, .3, .2).role)
        assertEquals(StrikeRole.HIGH, sound(.2, .35, .45).role)
        assertEquals(StrikeRole.MID, sound(.3, .4, .3).role)
        assertEquals(StrikeRole.MID, sound(.49, .07, .44).role)
    }

    @Test fun `the pitch moves by half a quarter octave or stays`() {
        assertEquals(PitchMove.UP, sound(0.0, 1.0, 0.0, 10.5).move(sound(0.0, 1.0, 0.0, 10.0)))
        assertEquals(PitchMove.DOWN, sound(0.0, 1.0, 0.0, 9.5).move(sound(0.0, 1.0, 0.0, 10.0)))
        assertEquals(PitchMove.SAME, sound(0.0, 1.0, 0.0, 10.4).move(sound(0.0, 1.0, 0.0, 10.0)))
        assertNull(sound(0.0, 1.0, 0.0, 10.0).move(sound(0.0, 1.0, 0.0)))
        assertNull(sound(0.0, 1.0, 0.0, 10.0).move(null))
    }

    @Test fun `kicks rise low, snares in the middle and hats high`() {
        val random = Random(11)
        // A kick sweeping from 125 to 55 Hz; a snare of low-passed noise over a 190 Hz body; a hat of differenced noise.
        val kick = { t: Double -> .8 * exp(-18 * t) * sin(2 * PI * (55 * t + 70 * (1 - exp(-30 * t)) / 30)) }
        var smooth = 0.0
        val snare = { t: Double -> smooth += .5 * (random.nextGaussian() - smooth); exp(-28 * t) * (.5 * smooth + .4 * sin(2 * PI * 190 * t)) }
        var previous = 0.0
        val hat = { t: Double -> val x = random.nextGaussian(); val y = x - previous; previous = x; .3 * exp(-80 * t) * y }
        for ((role, strike) in listOf(StrikeRole.LOW to kick, StrikeRole.MID to snare, StrikeRole.HIGH to hat)) {
            val hits = (0 until 20).map { 1.0 + it * .5 }
            val sounds = soundsAt(hits, render(hits, .15) { _, t -> strike(t) })
            assertTrue("$role found ${sounds.size} of ${hits.size}", sounds.size >= 18)
            assertTrue("$role: ${sounds.map { it.role }}", sounds.count { it.role == role } >= sounds.size * .9)
        }
    }

    @Test fun `a plucked note dies away quickly and a held one rings until it stops`() {
        val starts = (0 until 10).map { 1.0 + it * 1.5 }
        // The same tone, plucked (amplitude halving in 35 ms) or held for a second with a short release.
        val plucked = soundsAt(starts, render(starts, 1.3) { _, t -> .5 * exp(-20 * t) * tone(330.0, t) })
        val held = soundsAt(starts, render(starts, 1.3) { _, t -> .5 * min(1.0, t / .01) * (if (t < 1.0) 1.0 else exp(-40 * (t - 1))) * tone(330.0, t) })
        assertTrue("plucked ${plucked.map { it.decaySeconds }}", plucked.size >= 9 && plucked.all { it.decaySeconds < .15 })
        assertTrue("held ${held.map { it.decaySeconds }}", held.size >= 9 && held.all { it.decaySeconds in .85..1.15 })
    }

    @Test fun `a held tone rings on under drums that die away`() {
        // A one-second tone every two seconds, an eighth of a beat after a beat, while a kick and a hat alternate every quarter
        // second; the tone's onsets ring about as long as the tone, not as short as the drums in its band.
        val random = java.util.Random(5)
        val starts = (0 until 8).map { 1.125 + it * 2.0 }
        val pcm = FloatArray(((starts.last() + 2.5) * RATE).toInt())
        for (k in 0 until ((starts.last() + 2.0) / .25).toInt()) {
            val at = (.5 + k * .25) * RATE
            for (i in 0 until (.12 * RATE).toInt()) {
                val t = i.toDouble() / RATE
                pcm[at.toInt() + i] += (if (k % 2 == 0) .5 * exp(-25 * t) * sin(2 * PI * (55 * t + 70 * (1 - exp(-30 * t)) / 30))
                    else .15 * exp(-60 * t) * random.nextGaussian()).toFloat()
            }
        }
        for (start in starts) for (i in 0 until (1.1 * RATE).toInt()) {
            val t = i.toDouble() / RATE
            pcm[(start * RATE).toInt() + i] += (.25 * min(1.0, t / .01) * (if (t < 1.0) 1.0 else exp(-60 * (t - 1))) * tone(440.0, t)).toFloat()
        }
        val analysis = AudioAnalyzer.analyze(pcm, RATE)
        val events = (analysis.onsets + analysis.melody).filter { it.sound != null }
        val decays = starts.mapNotNull { start -> events.minByOrNull { abs(it.timeSeconds - start) }?.takeIf { abs(it.timeSeconds - start) <= .03 }?.sound?.decaySeconds }
        assertTrue("found ${decays.size} of ${starts.size}", decays.size >= 7)
        assertTrue("decays $decays", decays.count { it in .8..1.2 } >= decays.size - 1)
    }

    @Test fun `the coarse pitch follows a melody up and down`() {
        // Plucked notes 0.4 s apart along a contour in semitones from E4, steps of three to five semitones.
        val contour = listOf(0, 4, 7, 12, 7, 4, 0, -5, 0, 5, 9, 5, 0)
        val starts = contour.indices.map { 1.0 + it * .4 }
        val pcm = render(starts, .38) { note, t -> .5 * exp(-6 * t) * tone(330.0 * 2.0.pow(contour[note] / 12.0), t) }
        val analysis = AudioAnalyzer.analyze(pcm, RATE)
        val events = (analysis.onsets + analysis.melody).filter { it.sound?.pitch != null }
        val found = starts.map { start -> events.minByOrNull { abs(it.timeSeconds - start) }?.takeIf { abs(it.timeSeconds - start) <= .03 }?.sound }
        val moves = (1 until contour.size).filter { found[it] != null && found[it - 1] != null }.map { i ->
            val truth = if (contour[i] > contour[i - 1]) PitchMove.UP else PitchMove.DOWN
            truth to found[i]!!.move(found[i - 1])
        }
        assertTrue("found ${moves.size} of ${contour.size - 1} steps", moves.size >= 10)
        assertTrue("moves $moves", moves.count { (truth, move) -> truth == move } >= moves.size * .8)
    }

    /** A harmonic tone with three partials. */
    private fun tone(hz: Double, t: Double) = sin(2 * PI * hz * t) + .5 * sin(4 * PI * hz * t) + .25 * sin(6 * PI * hz * t)

    /** The sound at every start for [length] seconds; the sound gets the index of its start and the time since it. */
    private fun render(starts: List<Double>, length: Double, sound: (Int, Double) -> Double): FloatArray {
        val pcm = FloatArray(((starts.last() + length + 1.5) * RATE).toInt())
        for ((note, start) in starts.withIndex()) for (i in 0 until (length * RATE).toInt())
            pcm[(start * RATE).toInt() + i] += (.6 * sound(note, i.toDouble() / RATE)).toFloat()
        return pcm
    }

    /** The sound of the primary or percussion event nearest each time, within 30 ms. */
    private fun soundsAt(times: List<Double>, pcm: FloatArray): List<OnsetSound> {
        val analysis = AudioAnalyzer.analyze(pcm, RATE)
        val events = (analysis.onsets + analysis.percussion).filter { it.sound != null }
        return times.mapNotNull { time -> events.minByOrNull { abs(it.timeSeconds - time) }?.takeIf { abs(it.timeSeconds - time) <= .03 }?.sound }
    }

    private companion object {
        const val RATE = 11025
    }
}
