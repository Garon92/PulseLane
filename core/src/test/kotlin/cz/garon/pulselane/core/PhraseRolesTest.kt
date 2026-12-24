package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 6.1: one sound keeps one role in its phrase, different sounds keep their own, and phrases are separate. */
class PhraseRolesTest {
    // Beats every half second, bars every two, one part from 0 s: phrases start at 0, 8, 16 and 24 s.
    private val analysis = AudioAnalysis(32.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
        beats = (0 until 64).map { Beat(it * .5, 1.0) }, bars = (0 until 16).map { Bar(it * 2.0, .5) },
        parts = listOf(SongPart(0.0, 32.0, 16, 0)))

    private fun event(time: Double, low: Double, mid: Double, high: Double) = Onset(time, .5, sound = OnsetSound(low, mid, high, .1, null))

    @Test fun `a sound near a threshold keeps one role in its phrase`() {
        // A kick that measures a little either side of the low threshold, and a hat, in the phrase from 0 s.
        val kicks = (0 until 6).map { event(1.0 + it, if (it % 2 == 0) .53 else .48, if (it % 2 == 0) .37 else .42, .10) }
        val hats = (0 until 6).map { event(1.5 + it, .05, .30, .65) }
        val events = (kicks + hats).sortedBy { it.timeSeconds }
        assertEquals(setOf(StrikeRole.LOW, StrikeRole.MID), kicks.map { it.sound!!.role }.toSet())
        val roles = PhraseRoles.of(analysis, events)
        assertEquals(List(6) { StrikeRole.LOW }, events.indices.filter { events[it] in kicks }.map { roles[it] })
        assertEquals(List(6) { StrikeRole.HIGH }, events.indices.filter { events[it] in hats }.map { roles[it] })
    }

    @Test fun `each phrase has its own sound`() {
        // The phrase from 8 s mostly measures the same sound just under the threshold, so its one higher reading follows.
        val events = listOf(event(9.0, .46, .44, .10), event(10.0, .46, .44, .10), event(11.0, .52, .38, .10), event(12.0, .46, .44, .10),
            event(17.0, .52, .38, .10), event(18.0, .52, .38, .10), Onset(19.0, .5))
        assertEquals(listOf(StrikeRole.MID, StrikeRole.MID, StrikeRole.MID, StrikeRole.MID, StrikeRole.LOW, StrikeRole.LOW, null),
            PhraseRoles.of(analysis, events))
        // Without bars the whole song is one phrase.
        assertEquals(List(6) { StrikeRole.MID } + listOf(null), PhraseRoles.of(analysis.copy(bars = emptyList()), events))
    }
}
