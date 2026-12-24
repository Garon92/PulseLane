package cz.garon.pulselane.core

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class PercussionPlayTest {
    @Test fun offbeatHatsOverBassHaveMeasuredTimesAndSilenceStaysEmpty() {
        val rate = 11025
        val pcm = FloatArray(20 * rate)
        for (i in rate until 17 * rate) {
            val t = i.toDouble()/rate - 1
            val kick = t % .5
            val hat = (t + .25) % .5
            pcm[i] = (.6 * exp(-11*kick) * sin(2*PI*96*kick) +
                .012 * exp(-100*hat) * sin(2*PI*3000*hat)).toFloat()
        }
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        val hats = (0 until 31).map { 1.25 + it*.5 }
        val extras = analysis.percussion.map { it.timeSeconds }
        assertTrue(hats.count { t -> extras.any { abs(it-t) <= .018 } } >= 29)
        assertTrue(extras.all { t -> hats.any { abs(it-t) <= .018 } })
        val easy = ChartGenerator.generate(analysis, Difficulty.EASY)
        val extreme = ChartGenerator.generate(analysis, Difficulty.EXTREME)
        assertTrue(extreme.notes.count { n -> hats.any { abs(it-n.timeSeconds) <= .018 } } >= 24)
        assertTrue(easy.notes.none { n -> hats.any { abs(it-n.timeSeconds) <= .018 } })
        assertTrue(extreme.notes.none { it.timeSeconds < .95 || it.timeSeconds > 17.05 })
    }

    @Test fun handArcsWorkInEitherDirectionWithoutAcceptingATapOrTheWrongDirection() {
        for (dx in listOf(-13f, 13f)) {
            assertEquals(Swipe.DOWN, swipeDirection(Swipe.DOWN, dx, 10f, 9f))
            assertEquals(Swipe.UP, swipeDirection(Swipe.UP, dx, -10f, 9f))
        }
        assertNull(swipeDirection(Swipe.DOWN, 4f, 5f, 9f))
        assertEquals(Swipe.UP, swipeDirection(Swipe.DOWN, 2f, -32f, 9f))
        assertEquals(Swipe.RIGHT, swipeDirection(Swipe.DOWN, 32f, 3f, 9f))
        val game = current(Note(1.0,0,0,swipe=Swipe.DOWN))
        game.down(1,0,1.0,0,0)
        game.advance(1.25)
        assertEquals(Judgement.PERFECT_PLUS,game.swipe(1,Swipe.DOWN,1.26,0)?.judgement)
    }

    @Test fun recurringOffbeatSurvivesWhenAnIsolatedEquallyWeakTransientDoesNot() {
        val repeated = (32..38).map { it*.5 + .286 }
        val isolated = 12.286
        val attacks = (1 until 40).map { Onset(it*.5,1.0) } + (repeated+isolated).map { Onset(it,.22) }
        val source = AudioAnalysis(20.0,"8".repeat(64),11025,120.0,attacks,emptyList(),
            tempo = TempoEstimate(120.0,0.0,2,.85,false,emptyList()))
        val charts = ChartGenerator.generateAll(source)
        for ((level,chart) in charts) assertEquals(ChartGenerator.generate(source,level),chart)
        val times = charts.getValue(Difficulty.EXTREME).notes.map { it.timeSeconds }
        assertTrue(times.none { abs(it-isolated)<.001 })
        assertTrue(repeated.count { time -> times.any { abs(time-it)<.001 } } >= 3)
    }

    @Test fun laterTapCanExpireWhileAnEarlierArrowStillAcceptsALateThumb() {
        val chart = Chart(1.05, Difficulty.NORMAL,"0".repeat(64),ChartGenerator.ALGORITHM_VERSION,
            0,null,listOf(Stage(0,0.0,1.05)),listOf(Note(1.0,0,0,swipe=Swipe.DOWN),Note(1.02,1,0)))
        val run = HoldGame(chart)
        run.advance(1.19)
        assertNull(run.headJudgementAt(0))
        assertEquals(Judgement.MISS,run.headJudgementAt(1))
        run.down(1,0,1.22,0,0)
        val motionTime = 1.521
        assertTrue(chart.durationSeconds + run.postrollSeconds(.25) > motionTime + .25)
        assertEquals(Judgement.GREAT,run.swipe(1,Swipe.DOWN,motionTime,0)?.judgement)
    }

    @Test fun liftingAtTheVisibleRibbonEndEarnsFullCreditAndEarlierReleaseCostsOneTier() {
        fun release(delta: Double): HoldGame {
            val game = current(Note(1.0,1,0,2.0))
            val end = game.holdCompletionAt(0)
            assertEquals(1.925,end,1e-9)
            game.down(2,1,1.0,0,0)
            game.up(2,end+delta,0)
            game.advance(end)
            return game
        }
        assertEquals(Judgement.PERFECT_PLUS,release(0.0).tailJudgementAt(0))
        assertEquals(Judgement.GREAT,release(-.005).tailJudgementAt(0))
        assertEquals(0,release(-.005).missCount)
    }

    @Test fun fifthExtremeStageIsSlowerThanV9WithTheEasyOpeningIntact() {
        val stages = List(5) { Stage(it,10.0*it,10.0*(it+1)) }
        val travel = NoteTravel(Difficulty.EXTREME,stages)
        val finale = travel.distance(46.0) - travel.distance(45.0)
        assertTrue(finale in 1.24..1.30)
        assertEquals(.42,NoteTravel(Difficulty.EASY,stages).distance(1.0),1e-9)

    }

    @Test fun awardBoundariesUseTheDisplayedPointsAndOnlyExactMaximumGivesPerfectDiamond() {
        for (d in Difficulty.entries) {
            for ((percent,medal) in listOf(97 to Medal.GOLD,98 to Medal.PLATINUM,99 to Medal.DIAMOND,100 to Medal.DIAMOND_PERFECT)) {
                val boundary = d.scoreLimit*percent/100
                assertNotEquals(medal,d.medalAt(boundary-1))
                assertEquals(medal,d.medalAt(boundary))
            }
            assertEquals(d.scoreLimit-1,d.points(999_999))
            assertEquals(d.scoreLimit,d.points(1_000_000))
        }
        assertEquals(listOf(0,10000,17500,35000,47500),Difficulty.NORMAL.starThresholds())
        assertEquals(listOf(0,15000,37500,60000,71250),Difficulty.HARD.starThresholds())
    }

    private fun current(note: Note) = HoldGame(Chart(4.0,Difficulty.NORMAL,"0".repeat(64),
        ChartGenerator.ALGORITHM_VERSION,0,null,listOf(Stage(0,0.0,4.0)),listOf(note)))
}
