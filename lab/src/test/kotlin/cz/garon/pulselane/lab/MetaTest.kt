package cz.garon.pulselane.lab

import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class MetaTest {
    @Test fun `transforms shift scale and add at most one sixteen bit step`() {
        val pcm = FloatArray(1000) { (.5 * sin(it / 10.0)).toFloat() }
        val shifted = Meta.apply(pcm, Meta.Transform("s", shiftSamples = 3))
        assertEquals(1003, shifted.size)
        assertTrue(shifted.take(3).all { it == 0f } && shifted[3] == pcm[0] && shifted.last() == pcm.last())
        assertEquals(pcm[100] * .25f, Meta.apply(pcm, Meta.Transform("g", gain = .25f))[100], 0f)
        val noisy = Meta.lsbNoise(pcm)
        assertTrue(noisy.indices.all { abs(noisy[it] - pcm[it]) <= 1 / 32768.0 + 1e-7 })
        assertTrue(noisy.indices.any { noisy[it] != pcm[it] })
        assertArrayEquals(noisy, Meta.lsbNoise(pcm), 0f)
    }

    @Test fun `jaccard matches one to one within the tolerance`() {
        assertEquals(.5, Meta.jaccard(listOf(1.0, 2.0, 3.0), listOf(1.005, 2.02, 3.0)), 1e-12)
        assertEquals(1.0, Meta.jaccard(emptyList(), emptyList()), 0.0)
        // One onset cannot match two.
        assertEquals(1 / 2.0, Meta.jaccard(listOf(1.0), listOf(.995, 1.005)), 1e-12)
        assertEquals("one of two beats keeps a counterpart within 12 ms", .5, Meta.kept(listOf(1.0, 2.0), listOf(1.011, 2.013), .012), 1e-12)
        assertTrue(Meta.hasNear(listOf(1.0, 2.0), 2.019, .020))
        assertFalse(Meta.hasNear(listOf(1.0, 2.0), 2.021, .020))
    }

    @Test fun `chart agreement removes the shift and compares lane sets`() {
        val base = chart(Note(1.0, 0, 0), Note(2.0, 0, 0), Note(2.0, 2, 0), Note(3.0, 1, 0))
        val shift = 64 / 11025.0
        val moved = chart(Note(1.0 + shift, 0, 0), Note(2.0 + shift, 0, 0), Note(2.0 + shift, 1, 0), Note(3.0 + shift, 1, 0))
        val (timeJaccard, lanes) = Meta.charts(base, moved, shift)
        assertEquals(1.0, timeJaccard, 1e-12)
        assertEquals(2 / 3.0, lanes!!, 1e-12)
    }

    @Test fun `an untouched click track is stable and every layer agrees with itself`() {
        val rate = 11025
        val pcm = FloatArray(12 * rate)
        for (beat in 1 until 22) {
            val start = (beat * .5 * rate).toInt()
            for (i in 0 until 800) pcm[start + i] = (.6 * exp(-i / 120.0) * sin(2 * PI * 180 * i / rate)).toFloat()
        }
        val rows = Meta.song("clicks", pcm)
        val onsets = rows.single { it.metric == "onsets" }.value
        assertTrue(onsets >= 18)
        assertEquals(onsets, rows.single { it.metric == "stable" }.value, 0.0)
        assertTrue(rows.filter { it.transform == "lsb" && it.metric == "onsets_j12" }.all { it.value == 1.0 })
        assertTrue(rows.filter { it.metric.endsWith("_heads_unstable") }.all { it.value == 0.0 })
        assertTrue(Meta.table(rows).any { it.startsWith("unstable primary onsets") })
    }

    @Test fun `a looped excerpt of a steady click track repeats its onsets exactly`() {
        val rate = 11025
        val pcm = FloatArray(60 * rate)
        for (beat in 2 until 118) {
            val start = (beat * .5 * rate).toInt()
            val gain = if (beat % 4 == 0) .7 else .35
            for (i in 0 until 800) pcm[start + i] = (gain * exp(-i / 120.0) * sin(2 * PI * 180 * i / rate)).toFloat()
        }
        val base = cz.garon.pulselane.core.AudioAnalyzer.analyze(pcm, rate)
        assertNotNull("the click track must have a trusted tempo", base.estimatedBpm)
        val rows = Meta.repeatedExcerpt("clicks", pcm, base)
        assertEquals(1.0, rows.single { it.metric == "onsets_j12" }.value, 1e-12)
        assertEquals(4, rows.count { it.metric.endsWith("_time_j12") })
        assertTrue(rows.all { it.transform == "repeat4x" && it.value in 0.0..1.0 })
    }

    private fun chart(vararg notes: Note) = Chart(5.0, Difficulty.NORMAL, "0".repeat(64), "fixture", 0, null,
        listOf(Stage(0, 0.0, 5.0)), notes.toList())

    @Test fun `a missed onset is told apart by how far its nearest counterpart is`() {
        assertEquals(.03, Meta.nearestDistance(listOf(1.0, 2.0), 1.97), 1e-12)
        assertEquals(.04, Meta.nearestDistance(listOf(1.0, 2.0), 1.04), 1e-12)
        assertEquals(Double.POSITIVE_INFINITY, Meta.nearestDistance(emptyList(), 1.0), 0.0)
        assertEquals(listOf("jitter", "merge", "vanished"), listOf(.03, .07, .2).map(Meta::missKind))
    }
}
