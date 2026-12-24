package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class NoteTravelTest {
    @Test fun musicalPaceHasABoundedEffectWithoutCountingChordsAsFasterBeats() {
        val stages = listOf(Stage(0,0.0,30.0))
        fun notes(step: Double) = (0..12).map { Note(1.0 + it*step, 0, 0) }
        val fast = notes(.18)
        val slow = notes(.85)
        val next = NoteTravel(Difficulty.HARD,stages,slow)
        val quick = NoteTravel(Difficulty.NORMAL,stages,fast)
        val quiet = NoteTravel(Difficulty.NORMAL,stages,slow)
        val chords = fast.flatMap { listOf(it, it.copy(lane = 1)) }
        assertTrue(quick.distance(4.0) > quiet.distance(4.0))
        assertTrue(quick.distance(4.0) < next.distance(4.0))
        assertEquals(quick.distance(4.0),NoteTravel(Difficulty.NORMAL,stages,chords).distance(4.0), 1e-9)
    }

    @Test fun speedsIncreaseWithDifficultyAndStageAndJoinSmoothly() {
        val stages = listOf(Stage(0,0.0,10.0), Stage(1,10.0,40.0), Stage(2,40.0,40.8))
        fun speed(travel: NoteTravel, t: Double) = (travel.distance(t+.0001)-travel.distance(t))/.0001
        var previous = 0.0
        for (level in Difficulty.entries) {
            val travel = NoteTravel(level, stages)
            assertTrue(speed(travel, 2.0) > previous)
            previous = speed(travel, 2.0)
            assertTrue(speed(travel, 16.0) > previous)
            assertTrue(speed(travel, 40.75) > speed(travel, 16.0))
            for (join in listOf(8.4,10.0,11.6,39.6,40.0,40.4)) {
                assertEquals(speed(travel,join-.0002), speed(travel,join+.0002), .00025)
            }
            for (i in -100..500) assertTrue(travel.distance(i*.1+.001) > travel.distance(i*.1))
        }
    }
}
