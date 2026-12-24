package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Sparse passages may stay sparse; auxiliary spectral detections are not a quota of notes. */
class SupportEvidenceTest {
    @Test fun `weak recurring spectral texture does not fill the intro or outro`() {
        val primary = (0 until 8).map { Onset(12.0 + it * 2, .9, .75) }
        val quietTexture = listOf(1.0, 30.0).flatMap { start ->
            (0 until 14).map { index ->
                Onset(start + index * .5, if (index % 2 == 0) .30 else .34,
                    if (index % 2 == 0) .06 else .12)
            }
        }
        val clean = analysis(primary)
        for (textureInBass in listOf(false, true)) {
            val source = clean.copy(bass = if (textureInBass) quietTexture else emptyList(),
                melody = if (textureInBass) emptyList() else quietTexture)
            for (difficulty in Difficulty.entries) {
                val original = ChartGenerator.generate(clean, difficulty)
                val chart = ChartGenerator.generate(source, difficulty)
                assertEquals("Support cannot add padding or disturb primary heads on $difficulty",
                    original.toCanonicalJson(), chart.toCanonicalJson())
                assertTrue(chart.notes.none { it.timeSeconds < 12 || it.timeSeconds > 26 })
            }
        }
    }

    @Test fun `quiet well defined supporting notes remain available`() {
        val times = (0 until 14).map { 1.0 + it * .5 }
        val source = analysis(emptyList()).copy(melody = times.map { Onset(it, .32, .95) })
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(source, difficulty)
            assertTrue("Quiet clear notes must survive on $difficulty", heads(chart).containsAll(times))
            assertTrue(heads(chart).all { it in times })
            assertEquals(chart, ChartGenerator.generate(source, difficulty))
        }
    }

    @Test fun `strong pitch changes do not require a whole mix amplitude rise`() {
        val times = (0 until 14).map { 1.0 + it * .5 }
        val source = analysis(emptyList()).copy(melody = times.mapIndexed { index, time ->
            Onset(time, if (index % 2 == 0) .78 else .84, .02)
        })
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(source, difficulty)
            assertTrue("Pitch-only articulations must remain playable on $difficulty", heads(chart).containsAll(times))
            assertTrue(chart.notes.none { it.timeSeconds > 7.5 })
        }
    }

    @Test fun `missing legacy articulation evidence does not mean a rejected note`() {
        val times = (0 until 14).map { 1.0 + it * .5 }
        val source = analysis(emptyList()).copy(bass = times.map { Onset(it, .38) })
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(source, difficulty)
            assertTrue(heads(chart).containsAll(times))
        }
    }

    @Test fun `eligible support keeps its original spectral priority`() {
        val primary = (0 until 5).map { Onset(.2 + it * .3, .9, .75) }
        // Both isolated changes have enough evidence to qualify. The sharper
        // amplitude front must not displace the stronger spectral articulation
        // when this phrase has room for only one supporting note.
        val source = analysis(primary).copy(durationSeconds = 8.0,
            bass = listOf(Onset(2.0, .60, .20), Onset(4.0, .50, .90)))
        val selected = PhraseBalance.support(source, Difficulty.EASY, primary)
        assertEquals(listOf(2.0), selected.map { it.timeSeconds })
    }

    @Test fun `moderate soft pitch change needs no rhythmic repetition bonus`() {
        val source = analysis(emptyList()).copy(melody = listOf(Onset(3.5, .55, .10)))
        for (difficulty in listOf(Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(source, difficulty)
            assertEquals("A measured soft articulation can stand alone on $difficulty",
                setOf(3.5), heads(chart))
            assertEquals(chart, ChartGenerator.generate(source, difficulty))
        }
    }

    private fun analysis(onsets: List<Onset>) = AudioAnalysis(40.0, "79".repeat(32), 11025,
        null, onsets, emptyList(), "known-support-evidence")

    private fun heads(chart: Chart) = chart.notes.map { it.timeSeconds }.toSet()
}
