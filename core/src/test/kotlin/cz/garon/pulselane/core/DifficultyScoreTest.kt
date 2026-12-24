package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Test

class DifficultyScoreTest {
    @Test fun maximumDependsOnDifficultyAndEachChartDividesItsOwnBudget() {
        for ((d,limit) in Difficulty.entries.zip(listOf(25000,50000,75000,100000))) {
            assertEquals(limit,d.scoreLimit)
            assertEquals(limit/2,d.points(500000))
            for (n in listOf(2,80)) {
                val chart=Chart(n+1.0,d,"1".repeat(64),"v",0,null,listOf(Stage(0,0.0,n+1.0)),
                    (1..n).map { Note(it.toDouble(),it%3,0) })
                val game=HoldGame(chart)
                chart.notes.forEachIndexed { i,note ->
                    game.down(0,note.lane,note.timeSeconds,0,i); game.up(0,note.timeSeconds,0)
                }
                assertEquals(limit,d.points(game.finish().score))
            }
        }
    }
}
