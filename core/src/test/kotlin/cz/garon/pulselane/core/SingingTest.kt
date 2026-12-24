package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mapper v27: the singing layer from the network's curves, and what it does to the charts. */
class SingingTest {
    private val step = .01

    /** Curves of [seconds] at 10 ms: the voice at [level] in [sung], a triangle of the given height at every syllable. */
    private fun curves(seconds: Double, sung: List<ClosedFloatingPointRange<Double>>, syllables: Map<Double, Float>, level: Float = .95f): VocalNet.Curves {
        val frames = (seconds / step).toInt()
        val voice = FloatArray(frames) { i -> if (sung.any { i * step in it }) level else .05f }
        val start = FloatArray(frames)
        for ((time, height) in syllables) for (i in 0 until frames) {
            val near = 1 - kotlin.math.abs(i * step - time) / .025
            if (near > 0) start[i] = maxOf(start[i], (near * height).toFloat())
        }
        return VocalNet.Curves(voice, start)
    }

    @Test fun `a breath joins two stretches and a pause parts them`() {
        val layer = Singing.of(curves(12.0, listOf(1.0..3.0, 3.3..5.0, 6.0..8.0), mapOf(1.5 to .9f, 4.0 to .9f, 7.0 to .9f)), step, 12.0)
        assertEquals(2, layer.stretches.size)
        assertEquals(1.0, layer.stretches[0].startSeconds, .011)
        assertEquals(5.0, layer.stretches[0].endSeconds, .011)
        assertEquals(6.0, layer.stretches[1].startSeconds, .011)
    }

    @Test fun `a shout, an unsure voice and a voice without syllables are no singing`() {
        val shout = Singing.of(curves(6.0, listOf(2.0..2.5), mapOf(2.1 to .9f)), step, 6.0)
        assertTrue(shout.stretches.isEmpty() && shout.syllables.isEmpty())
        val unsure = Singing.of(curves(6.0, listOf(1.0..5.0), mapOf(2.0 to .9f, 3.0 to .9f), level = .7f), step, 6.0)
        assertTrue(unsure.stretches.isEmpty() && unsure.syllables.isEmpty())
        val synth = Singing.of(curves(6.0, listOf(1.0..5.0), mapOf(2.0 to .3f, 3.0 to .3f)), step, 6.0)
        assertTrue(synth.stretches.isEmpty() && synth.syllables.isEmpty())
    }

    @Test fun `syllables keep their time between the frames and their confidence`() {
        val layer = Singing.of(curves(6.0, listOf(1.0..5.0), mapOf(1.503 to .9f, 2.0 to .6f, 2.05 to .8f, 3.0 to .1f, 5.5 to .9f)), step, 6.0)
        // The one too close to a surer one, the one hardly heard and the one outside the singing are gone.
        assertEquals(listOf(1.503, 2.05), layer.syllables.map { it.timeSeconds }.map { Math.round(it * 1000) / 1000.0 }.map { if (kotlin.math.abs(it - 1.503) < .003) 1.503 else it })
        assertEquals(.8, layer.syllables[1].strength, .01)
    }

    private fun sung(vararg syllables: Pair<Double, Double>) = AudioAnalysis(20.0, "a".repeat(64), 11025, 120.0, emptyList(), emptyList(),
        singing = listOf(SungStretch(4.0, 12.0)), syllables = syllables.map { Onset(it.first, it.second) })

    @Test fun `a note belongs to a syllable from its consonant to just after the vowel`() {
        val rhythm = SungRhythm(sung(5.0 to .8, 6.0 to .3))
        assertNull(rhythm.at(2.0)); assertNull(rhythm.at(12.5))
        assertEquals(.8, rhythm.at(4.92)!!, 0.0)
        assertEquals(.8, rhythm.at(5.04)!!, 0.0)
        assertEquals(0.0, rhythm.at(4.88)!!, 0.0)
        assertEquals(0.0, rhythm.at(5.08)!!, 0.0)
        assertEquals(.3, rhythm.at(6.0)!!, 0.0)
        assertTrue(rhythm.starts(.8)); assertFalse(rhythm.starts(.3)); assertFalse(rhythm.starts(null))
        assertTrue(rhythm.held(0.0)); assertFalse(rhythm.held(.3)); assertFalse(rhythm.held(null))
    }

    @Test fun `singing lifts its syllables, lowers what lies inside them and leaves the rest alone`() {
        val rhythm = SungRhythm(sung(5.0 to .8))
        assertEquals(1.0, rhythm.weight(null), 0.0)
        assertTrue(rhythm.weight(0.0) < rhythm.weight(.25) && rhythm.weight(.25) < rhythm.weight(.8))
        assertTrue(rhythm.weight(0.0) < 1 && rhythm.weight(.8) > 1)
    }

    @Test fun `a sure syllable nothing lies on becomes an attack at the melody heard with it or at its vowel`() {
        val rhythm = SungRhythm(sung(5.0 to .8, 6.0 to .9, 7.0 to .9, 8.0 to .3))
        val missing = rhythm.missing(listOf(Onset(4.95, .5)), listOf(Onset(5.97, .4), Onset(9.0, .9)), emptyList())
        assertEquals(listOf(5.97, 7.0), missing.map { it.timeSeconds })
    }

    @Test fun `a syllable the lighter level plays stays an attack beside another one`() {
        val rhythm = SungRhythm(sung(5.0 to .9, 6.0 to .9, 7.0 to .9))
        val beside = listOf(Onset(4.93, .5), Onset(5.98, .5), Onset(6.95, .5))
        assertEquals(emptyList<Onset>(), rhythm.missing(beside, emptyList(), emptyList()))
        // The hat before 5.0 is another note; the one at 5.98 is the lighter level's own; nobody played 7.0.
        assertEquals(listOf(5.0), rhythm.missing(beside, emptyList(), emptyList(), lighter = listOf(5.0, 6.0)).map { it.timeSeconds })
    }

    @Test fun `a syllable where nothing else sounds has to be all but certain`() {
        val rhythm = SungRhythm(sung(5.0 to .65, 6.0 to .65, 7.0 to .65, 8.0 to .85))
        val missing = rhythm.missing(emptyList(), listOf(Onset(5.02, .4)), listOf(Onset(6.03, .2)))
        assertEquals(listOf(5.02, 6.0, 8.0), missing.map { it.timeSeconds })
    }
}
