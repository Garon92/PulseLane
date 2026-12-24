package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class HoldArrangementTest {
    private val stages = listOf(Stage(0,0.0,4.0),Stage(1,4.0,8.0),Stage(2,8.0,12.0))
    private fun hold(t: Double = 2.0, lane: Int = 1, end: Double = t+1.25) =
        Note(t,lane,stages.last { it.startSeconds <= t }.index,end)
    private fun tap(t: Double, lane: Int) = Note(t,lane,stages.last { it.startSeconds <= t }.index)
    private fun arrange(vararg notes: Note, level: Difficulty = Difficulty.NORMAL): List<Note> {
        val arranged = HoldArrangement.arrange(notes.toList(),level,stages,BeatGrid.constant(.5))
        assertEquals(notes.map { it.timeSeconds },arranged.map { it.timeSeconds })
        HoldGame.validateChart(Chart(12.0,level,"0".repeat(64),ChartGenerator.ALGORITHM_VERSION,0,null,stages,arranged))
        return arranged
    }

    @Test fun isolatedLateOrCrossingCenterHoldsMoveToAnEdgeWithoutLosingAttacks() {
        for (following in listOf(emptyList(), listOf(tap(2.8,0)), listOf(tap(2.3,0),tap(2.8,2)))) {
            val arranged=arrange(hold(),*following.toTypedArray())
            val h=arranged.first()
            assertNotEquals(1,h.lane)
            assertEquals(3.25,h.endTimeSeconds!!,0.0)
            assertTrue(arranged.drop(1).all { it.lane != h.lane })
        }
    }

    @Test fun clearlyCuedCenterAllowsEitherHandAndSimultaneousChords() {
        for (side in listOf(0,2)) {
            val delayed=arrange(hold(),tap(2.3,side),tap(2.7,side))
            assertEquals(hold(),delayed.first())
            val pair=listOf(hold(),tap(2.0,side)).sortedBy { it.lane }
            val same=arrange(*(pair+tap(2.6,side)).toTypedArray(),level=Difficulty.HARD)
            assertTrue(hold() in same)
            val crossing=arrange(*(pair+tap(2.6,2-side)).toTypedArray(),level=Difficulty.HARD)
            assertTrue(crossing.none { it.endTimeSeconds != null })
        }
    }

    @Test fun previewDistanceUsesActualStageAndScrollSpeed() {
        assertEquals(1,arrange(hold(8.5),tap(8.93,0),level=Difficulty.EASY).first().lane)
        assertNotEquals(1,arrange(hold(8.5),tap(8.93,0),level=Difficulty.EXTREME).first().lane)
    }

    @Test fun reserveReleaseTimeBeforeChordsAndFastSingleThumbFills() {
        val dense=arrange(hold(lane=0),tap(2.45,1),tap(2.95,2),tap(3.05,1))
        assertTrue(dense.first().endTimeSeconds!! <= 2.95-.135)
        val chord=arrange(hold(lane=0),tap(2.8,0),tap(2.8,2))
        assertTrue(chord.first().endTimeSeconds!! <= 2.8-.135)
        val early=arrange(hold(lane=0),tap(2.35,1),tap(2.46,2))
        assertNull(early.first().endTimeSeconds)
    }
}
