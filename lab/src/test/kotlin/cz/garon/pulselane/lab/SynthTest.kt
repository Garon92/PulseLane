package cz.garon.pulselane.lab

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class SynthTest {
    @Test fun `fractional placement interpolates between samples`() {
        val buffer = DoubleArray(20)
        Synth.place(buffer, doubleArrayOf(1.0), 10.5 / Synth.RATE, 1.0)
        assertEquals(.5, buffer[10], 1e-9)
        assertEquals(.5, buffer[11], 1e-9)
        assertEquals(1.0, buffer.sum(), 1e-9)
    }

    @Test fun `songs are deterministic and their truth lies inside the audio`() {
        val a = Synth.band("x", 124.0, 20.0, setOf("kick", "snare", "hat", "lead60"), pad = true, seed = 7)
        val b = Synth.band("x", 124.0, 20.0, setOf("kick", "snare", "hat", "lead60"), pad = true, seed = 7)
        assertArrayEquals(a.pcm, b.pcm, 0f)
        assertEquals(.8f, a.pcm.maxOf { abs(it) }, 1e-6f)
        val beat = 60 / 124.0
        assertEquals(listOf(1.0, 1.0 + 2 * beat), a.truth.getValue("kick").take(2))
        assertEquals(1.0 + beat, a.truth.getValue("snare").first(), 1e-12)
        assertEquals(1.0 + beat * .75, a.truth.getValue("lead60").first(), 1e-12)
        assertTrue(a.truth.values.flatten().all { it > 0 && it < 20.0 - .2 })
        assertFalse(Synth.band("y", 124.0, 20.0, setOf("snare"), pad = false, seed = 8).pcm.contentEquals(
            Synth.band("y", 124.0, 20.0, setOf("snare"), pad = false, seed = 7).pcm))
    }

    @Test fun `a held note is silent around it and has no truth inside its sustain`() {
        val song = Synth.heldNote("v", vibratoCents = 30.0)
        assertEquals(listOf(1.0), song.truth.getValue("note"))
        assertTrue((0 until Synth.RATE).all { song.pcm[it] == 0f })
        assertTrue((9 * Synth.RATE + 10 until song.pcm.size).all { song.pcm[it] == 0f })
        assertTrue(song.pcm.maxOf { abs(it) } < 1f)
        assertEquals(1.3..8.8, song.sustain)
    }

    @Test fun `scores cover levels per layer and the hold on a held note`() {
        val rows = Synth.score(Synth.heldNote("held440"))
        val coverage = rows.filter { it.metric == "hold_coverage" }
        assertEquals(4, coverage.size)
        assertTrue(coverage.all { it.value in 0.0..1.0 })
        assertEquals(4, rows.count { it.metric == "kept" && it.part.endsWith(":note") })
    }

    @Test fun `tempo probe renders deterministic bars and finds a plain quarter kick`() {
        val patterns = SynthTempo.patterns()
        assertEquals(9, patterns.size)
        assertEquals(18, SynthTempo.TEMPI.size)
        val quarters = patterns.single { it.name == "Q1 kick4" }
        val pcm = SynthTempo.render(quarters, 120.0, 48.0, 7919L + 1200)
        assertArrayEquals(pcm, SynthTempo.render(quarters, 120.0, 48.0, 7919L + 1200), 0f)
        assertEquals(48 * 44100 / 4, pcm.size)
        val tempo = cz.garon.pulselane.core.AudioAnalyzer.analyze(pcm, Synth.RATE).tempo
        assertNotNull(tempo)
        assertEquals(1.0, tempo!!.bpm / 120.0, .03)
    }

    @Test fun `the structured song has six parts and two sample identical choruses`() {
        val song = Synth.structure(3)
        assertEquals(listOf("intro", "verse", "chorus", "verse", "chorus", "outro"), song.sections.map { it.name })
        assertEquals(41, song.downbeats.size)
        val (first, second) = song.sections.filter { it.name == "chorus" }
        val from = ((first.start + 1) * Synth.RATE).toInt()
        val shift = ((second.start - first.start) * Synth.RATE).toInt()
        val length = ((first.end - first.start - 1.5) * Synth.RATE).toInt()
        assertTrue((0 until length).all { song.pcm[from + it] == song.pcm[from + shift + it] })
        assertEquals(64, song.truth.getValue("kick").count { it >= first.start && it < first.end } +
            song.truth.getValue("kick").count { it >= second.start && it < second.end })
        val rows = Synth.score(song)
        assertEquals(4, rows.count { it.metric == "chorus_time_j12" })
        assertTrue(rows.filter { it.metric == "stage_boundaries" }.all { it.value == 4.0 })
    }

    @Test fun `swing and tempo ramp place their hits where intended`() {
        val swing = Synth.swing(1)
        assertEquals(160, swing.truth.getValue("hat").size)
        assertEquals(1.0 + 2 * .5 / 3, swing.truth.getValue("hat")[1], 1e-12)
        val ramp = Synth.tempoRamp(1).truth.getValue("kick") + Synth.tempoRamp(1).truth.getValue("snare")
        val intervals = ramp.sorted().zipWithNext { a, b -> b - a }
        assertEquals(.6, intervals.first(), 1e-9)
        assertTrue(intervals.zipWithNext().all { (a, b) -> b < a })
        assertTrue(intervals.last() > 60 / 130.5 && intervals.last() < 60 / 128.0)
    }

    @Test fun `nearest gives the signed distance to the closest event`() {
        assertEquals(-.4, Synth.nearest(listOf(1.0, 2.0), 1.4)!!, 1e-12)
        assertEquals(.1, Synth.nearest(listOf(1.0, 2.0), 1.9)!!, 1e-12)
        assertNull(Synth.nearest(emptyList(), 1.0))
    }

    /** Analysis v30: a snare under a sounding soft lead keeps its own primary onset, and the lead keeps one at its entry. */
    @Test fun `a snare under a sounding soft lead and the lead itself are both primary onsets`() {
        for (name in listOf("band124_lead20", "band124_lead60")) {
            val song = Synth.cases().first { it.name == name }
            val primary = cz.garon.pulselane.core.AudioAnalyzer.analyze(song.pcm, cz.garon.pulselane.core.CanonicalPcm.RATE).onsets.map { it.timeSeconds }.sorted()
            fun found(layer: String) = song.truth.getValue(layer).count { Meta.nearestDistance(primary, it) <= .020 }.toDouble() / song.truth.getValue(layer).size
            assertTrue("$name snare ${found("snare")}", found("snare") >= .90)
            val lead = song.truth.keys.single { it.startsWith("lead") }
            assertTrue("$name $lead ${found(lead)}", found(lead) >= .85)
        }
    }
}
