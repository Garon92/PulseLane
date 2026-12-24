package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 6.5: lanes from the music: drums by their sound, the melody by its pitch, and nothing from the fingerprint. */
class MusicLanesTest {
    // Beats every half second, bars every two, one part: phrases start at 0, 8, 16 and 24 s.
    private fun analysis(onsets: List<Onset>, melody: List<Onset> = emptyList(), fingerprint: String = "0".repeat(64),
                         bass: List<Onset> = emptyList()) =
        AudioAnalysis(32.0, fingerprint, 11025, 120.0, onsets, emptyList(), melody = melody, bass = bass,
            beats = (0 until 64).map { Beat(it * .5, 1.0) }, bars = (0 until 16).map { Bar(it * 2.0, .5) },
            parts = listOf(SongPart(0.0, 32.0, 16, 0)))
    private fun kick(time: Double) = Onset(time, .8, sound = OnsetSound(.8, .15, .05, .1, null))
    private fun snare(time: Double) = Onset(time, .7, sound = OnsetSound(.2, .6, .2, .1, null))
    private fun hat(time: Double) = Onset(time, .5, sound = OnsetSound(.05, .15, .8, .05, null))
    private fun tone(time: Double, pitch: Double) = Onset(time, .6, sound = OnsetSound(.1, .8, .1, .2, pitch))

    @Test fun `a kick goes left, a snare right and hi-hats to the centre or the other side`() {
        // A rock beat in one phrase: kick, hat, snare, hat.
        val times = (0 until 16).map { it * .5 }
        val onsets = times.mapIndexed { i, t -> when (i % 4) { 0 -> kick(t); 2 -> snare(t); else -> hat(t) } }
        val lanes = MusicLanes.of(times, analysis(onsets))
        assertTrue(times.indices.filter { it % 4 == 0 }.all { lanes[it] == 0 })
        assertTrue(times.indices.filter { it % 4 == 2 }.all { lanes[it] == 2 })
        // A hi-hat takes the centre while it has less than a third of the notes, else the side used less: each lane ends
        // up with 28-38 % of the notes.
        for (lane in 0..2) assertEquals("lane $lane", .33, lanes.count { it == lane }.toDouble() / lanes.size, .05)
        // An odd variant swaps left and right; variants 2 and 3 put the hi-hats on the sides first.
        assertArrayEquals(lanes.map { 2 - it }.toIntArray(), MusicLanes.of(times, analysis(onsets), variant = 1))
        val sides = MusicLanes.of(times, analysis(onsets), variant = 2)
        assertFalse(lanes.contentEquals(sides))
        assertTrue(times.indices.filter { it % 4 == 0 }.all { sides[it] == 0 } && times.indices.filter { it % 4 == 2 }.all { sides[it] == 2 })
    }

    @Test fun `kicks keep one side within a phrase and the phrases share the sides out`() {
        // Kicks outnumber snares three to one in four phrases of eight seconds.
        val times = (0 until 64).map { it * .5 }
        val onsets = times.mapIndexed { i, t -> if (i % 4 == 3) snare(t) else kick(t) }
        val lanes = MusicLanes.of(times, analysis(onsets))
        for (phrase in 0 until 4) {
            val inside = times.indices.filter { times[it] >= phrase * 8.0 && times[it] < phrase * 8.0 + 8 }
            val kicks = inside.filter { it % 4 != 3 }.map { lanes[it] }.toSet()
            val snares = inside.filter { it % 4 == 3 }.map { lanes[it] }.toSet()
            assertEquals("phrase $phrase: one side for the kicks", 1, kicks.size)
            assertEquals("phrase $phrase: the other for the snares", setOf(2 - kicks.single()), snares)
        }
        // Over the song both sides carry about the same.
        assertEquals(lanes.count { it == 0 }.toDouble(), lanes.count { it == 2 }.toDouble(), 16.0)
    }

    @Test fun `the melody moves right when it rises, left when it falls and stays on a repeated tone`() {
        val times = listOf(1.0, 1.5, 2.0, 2.5, 3.0, 3.5)
        val melody = times.zip(listOf(60.0, 62.0, 64.0, 64.0, 62.0, 60.0)).map { (t, p) -> tone(t, p) }
        assertArrayEquals(intArrayOf(0, 1, 2, 2, 1, 0), MusicLanes.of(times, analysis(melody, melody)))
        // The first melody note of a phrase starts at its pitch among the phrase's melody: the highest third goes right.
        val high = listOf(tone(9.0, 70.0), tone(9.5, 60.0), tone(10.0, 62.0))
        assertEquals(2, MusicLanes.of(listOf(9.0), analysis(high, high))[0])
    }

    @Test fun `a note inside a ringing held tone leaves its lane free`() {
        // A low tone at 1 s rings 2 s; bass notes at 1.5 and 2 s would take its lane and go to the centre instead, the one
        // at 3.5 s after it is left again.
        val held = Onset(1.0, .9, sound = OnsetSound(.8, .15, .05, 2.0, null))
        val bass = listOf(1.5, 2.0, 3.5).map { Onset(it, .8) }
        assertArrayEquals(intArrayOf(0, 1, 1, 0), MusicLanes.of(listOf(1.0, 1.5, 2.0, 3.5), analysis(listOf(held), bass = bass)))
    }

    @Test fun `the lanes depend on the music, not on the recording's fingerprint`() {
        val times = (0 until 24).map { it * .5 }
        val onsets = times.mapIndexed { i, t -> when (i % 3) { 0 -> kick(t); 1 -> hat(t); else -> snare(t) } }
        assertArrayEquals(MusicLanes.of(times, analysis(onsets)), MusicLanes.of(times, analysis(onsets, fingerprint = "f".repeat(64))))
    }

    @Test fun `the generator's lanes no longer follow the fingerprint`() {
        // The same rhythm with two fingerprints: every note both charts share sits in the same lane.
        val times = (0 until 120).map { 1.0 + it * .5 }
        val onsets = times.mapIndexed { i, t -> when (i % 4) { 0 -> kick(t); 2 -> snare(t); else -> hat(t) } }
        for (level in Difficulty.entries) {
            val a = ChartGenerator.generate(analysis(onsets), level).notes.associateBy({ it.timeSeconds to it.lane }, { it })
            val b = ChartGenerator.generate(analysis(onsets, fingerprint = "f".repeat(64)), level).notes
            val aTimes = a.keys.map { it.first }.toSet()
            val shared = b.filter { it.timeSeconds in aTimes }
            assertTrue("$level shares notes", shared.size >= 20)
            val same = shared.count { (it.timeSeconds to it.lane) in a }
            assertTrue("$level: $same of ${shared.size} shared notes keep their lane", same >= shared.size * .95)
        }
    }
}
