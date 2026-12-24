package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 4.6: one rule for trusting the tempo. */
class BeatTrustTest {
    private val tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList())
    private fun analysis(beats: List<Beat>, estimate: TempoEstimate? = tempo, estimatedBpm: Double? = 120.0) =
        AudioAnalysis(60.0, "0".repeat(64), 11025, estimatedBpm, emptyList(), emptyList(), tempo = estimate, beats = beats)

    @Test fun `trusted beats give the local and the typical beat, untrusted ones none`() {
        // 40 beats of 0.5 s, then 40 beats of 0.6 s whose middle twelve have no attacks around them.
        val times = (0..40).map { it * .5 } + (1..40).map { 20 + it * .6 }
        val beats = times.mapIndexed { i, t -> Beat(t, if (i in 54..65) .25 else 1.0) }
        val song = analysis(beats)
        assertEquals(.5, BeatTrust.beatAt(song, 10.2)!!, 1e-12)
        assertEquals(.6, BeatTrust.beatAt(song, 21.0)!!, 1e-12)
        assertNull(BeatTrust.beatAt(song, 20 + 20 * .6))
        assertNull(BeatTrust.beatAt(song, 100.0))
        assertEquals(.5, BeatTrust.typicalBeat(song)!!, 1e-12)
        assertEquals(120.0, BeatTrust.chartBpm(song)!!, 0.0)
        // Fewer than half of the beats trusted: no typical beat and no published tempo.
        val shaky = analysis(beats.mapIndexed { i, b -> if (i % 3 == 0) b else b.copy(confidence = .5) })
        assertNull(BeatTrust.typicalBeat(shaky))
        assertNull(BeatTrust.chartBpm(shaky))
    }

    @Test fun `on the pulse means near a subdivision of the trusted beat as fine as the tempo grid`() {
        // Beats of 0.6 s tracked from a 200 BPM estimate with two divisions: subdivisions of 0.15 s.
        val song = analysis((0..40).map { Beat(1.0 + it * .6, 1.0) }, TempoEstimate(200.0, 0.0, 2, .9, false, emptyList()))
        assertTrue(BeatTrust.onPulse(song, 1.0 + .6 * 5 + .15 + .02))
        assertFalse(BeatTrust.onPulse(song, 1.0 + .6 * 5 + .04))
        assertFalse(BeatTrust.onPulse(song, .5))
    }

    @Test fun `an analysis without tracked beats keeps the old constant tempo rule`() {
        val legacy = analysis(emptyList())
        assertEquals(.5, BeatTrust.typicalBeat(legacy)!!, 1e-12)
        assertEquals(.5, BeatTrust.beatAt(legacy, 33.3)!!, 1e-12)
        assertEquals(120.0, BeatTrust.chartBpm(legacy)!!, 0.0)
        assertTrue(BeatTrust.onPulse(legacy, 10.25))
        val doubtful = analysis(emptyList(), tempo.copy(confidence = .6), null)
        assertNull(BeatTrust.typicalBeat(doubtful))
        assertNull(BeatTrust.chartBpm(doubtful))
        assertFalse(BeatTrust.onPulse(doubtful, 10.25))
    }
}
