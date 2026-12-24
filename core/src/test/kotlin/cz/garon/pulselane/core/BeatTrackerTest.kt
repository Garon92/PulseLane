package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/** Task 4.6: beats followed through the song by dynamic programming. */
class BeatTrackerTest {
    @Test fun `steady pulses become the beats with full confidence`() {
        val pulses = (0 until 80).map { Onset(PHASE + it * .5, .8) }
        val beats = BeatTracker.track(pulses, 41.0, 120.0)
        assertEquals(pulses.map { it.timeSeconds }, beats.map { it.timeSeconds })
        assertTrue(beats.all { it.confidence == 1.0 })
        assertEquals(beats, BeatTracker.track(pulses.reversed(), 41.0, 120.0))
    }

    @Test fun `a smooth tempo change from 100 to 130 BPM keeps every beat`() {
        // Beats of a tempo rising linearly over 60 s, tracked with only the average period.
        val times = mutableListOf<Double>()
        var t = 1.0
        while (t < 61) { times += t; t += 60 / (100 + 30 * (t - 1) / 60) }
        for (bpm in listOf(110.0, 115.0, 120.0)) {
            assertEquals("tracked at $bpm", times, BeatTracker.track(times.map { Onset(it, .8) }, 62.0, bpm).map { it.timeSeconds })
        }
    }

    @Test fun `weaker hats between the beats do not pull the beats off the drums`() {
        val onsets = (0 until 80).flatMap { listOf(Onset(PHASE + it * .5, .9), Onset(PHASE + it * .5 + .25, .35)) }
        assertEquals((0 until 80).map { PHASE + it * .5 }, BeatTracker.track(onsets, 41.0, 120.0).map { it.timeSeconds })
    }

    @Test fun `a silent gap keeps the period without attacks and loses confidence`() {
        // Nothing sounds from 20 to 26 s: the beats go on at the period, but nothing in the gap supports them.
        val all = (0 until 80).map { PHASE + it * .5 }
        val pulses = all.filter { it < 20 || it > 26 }.map { Onset(it, .8) }
        val beats = BeatTracker.track(pulses, 41.0, 120.0)
        assertEquals(all.size, beats.size)
        assertTrue(beats.zip(all).all { (beat, time) -> abs(beat.timeSeconds - time) < .005 })
        val gap = beats.filter { it.timeSeconds > 20 && it.timeSeconds < 26 }
        assertEquals(12, gap.size)
        assertEquals(0.0, gap[6].confidence, 0.0)
        assertTrue(beats.filter { it.timeSeconds < 17.5 || it.timeSeconds > 28.5 }.all { it.confidence == 1.0 })
    }

    @Test fun `no beats without attacks or a usable tempo`() {
        val pulses = (0 until 20).map { Onset(PHASE + it * .5, .8) }
        assertTrue(BeatTracker.track(emptyList(), 10.0, 120.0).isEmpty())
        assertTrue(BeatTracker.track(pulses.take(3), 10.0, 120.0).isEmpty())
        assertTrue(BeatTracker.track(pulses, 10.0, Double.NaN).isEmpty())
        assertTrue(BeatTracker.track(pulses, Double.NaN, 120.0).isEmpty())
        // Leading and trailing beats without an attack are dropped: the beats span the attacks only.
        val beats = BeatTracker.track(pulses, 30.0, 120.0)
        assertEquals(pulses.first().timeSeconds, beats.first().timeSeconds, 0.0)
        assertEquals(pulses.last().timeSeconds, beats.last().timeSeconds, 0.0)
    }

    @Test fun `attacks of every layer support the beats without moving them`() {
        // Primary onsets on every second beat, a bass note on the others: the beats are the same, but supported.
        val primary = (0 until 40).map { Onset(PHASE + it * 1.0, .8) }
        val bass = (0 until 40).map { Onset(PHASE + .5 + it * 1.0, .6) }
        val alone = BeatTracker.track(primary, 41.0, 120.0).filter { it.timeSeconds < 39.2 }
        val supported = BeatTracker.track(primary, 41.0, 120.0, support = primary + bass).filter { it.timeSeconds < 39.2 }
        assertEquals(alone.map { it.timeSeconds }, supported.map { it.timeSeconds })
        assertTrue(alone.all { it.confidence < BeatTrust.CONFIDENT })
        assertTrue(supported.all { it.confidence == 1.0 })
    }

    @Test fun `every second beat is the beat when the beats between are filler`() {
        // Kick and snare on the beats at 100 BPM with weak hats between, tracked from twice the tempo.
        val beat = .6
        val onsets = (0 until 70).flatMap { i ->
            val t = PHASE + i * beat
            listOf(Onset(t, if (i % 2 == 0) .9 else .8, recurringStrike = i % 2 == 0), Onset(t + beat / 2, .3))
        }
        assertEquals((0 until 70).map { PHASE + it * beat }, BeatTracker.trackLevel(onsets, 43.0, 200.0).map { it.timeSeconds })
    }

    @Test fun `a backbeat and even pulses keep their level`() {
        fun spread(i: Int, low: Double, high: Double) = low + (high - low) * ((i * 7) % 11) / 10.0
        val beat = 60 / 124.0
        // The kick, a recurring strike, as weak as the hats and the snare much stronger: still every beat.
        val underratedKick = (0 until 80).flatMap { i ->
            val t = PHASE + i * beat
            listOf(if (i % 2 == 0) Onset(t, spread(i, .36, .46), recurringStrike = true) else Onset(t, spread(i, .63, .86)),
                Onset(t + beat / 2, spread(i + 3, .30, .50)))
        }
        assertEquals(80, BeatTracker.trackLevel(underratedKick, 41.0, 124.0).size)
        // A snare weaker than the kick, with swung hats.
        val weakerSnare = (0 until 80).flatMap { i ->
            val t = PHASE + i * .5
            listOf(if (i % 2 == 0) Onset(t, spread(i, .82, .93), recurringStrike = true) else Onset(t, spread(i, .62, .73)),
                Onset(t + 1.0 / 3, spread(i + 5, .26, .59)))
        }
        assertEquals(80, BeatTracker.trackLevel(weakerSnare, 41.0, 120.0).size)
        assertEquals(80, BeatTracker.trackLevel((0 until 80).map { Onset(PHASE + it * .5, .7) }, 41.0, 120.0).size)
    }

    private companion object {
        const val PHASE = .117
    }
}
