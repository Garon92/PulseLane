package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 2.5: records are keyed by scoring rules, so the mapper-to-scoring table must never drift. */
class ScoringVersionsTest {
    /**
     * Released mapper versions and the rules their charts and records use. Never change an entry; when
     * ChartGenerator.ALGORITHM_VERSION changes, add the new version with HoldGame.CURRENT_SCORING_VERSION. The one change:
     * the owner's choice of 30. 11. 2026 moved every v5 map to v6 (a missed hold breaks the combo once); v5 records stay
     * the best until beaten (ScoreStore.identities).
     */
    private val released = linkedMapOf(
        "sung-phrases-v27" to "tile-gesture-score-v6",
        "mixed-support-v26" to "tile-gesture-score-v6",
        "tempo-figures-v25" to "tile-gesture-score-v6",
        "fill-span-v24" to "tile-gesture-score-v6",
        "metric-levels-v23" to "tile-gesture-score-v6",
        "music-lanes-v22" to "tile-gesture-score-v6",
        "part-stages-v21" to "tile-gesture-score-v6",
        "content-seeds-v20" to "tile-gesture-score-v6",
        "expressive-tiers-v19" to "tile-gesture-score-v6",
        "grounded-bass-v18" to "tile-gesture-score-v4",
        "resilient-phrases-v17" to "tile-gesture-score-v4",
        "expressive-runs-v16" to "tile-gesture-score-v4",
        "local-grooves-v15" to "tile-gesture-score-v4",
        "rhythmic-hands-v14" to "tile-gesture-score-v4",
        "audible-phrases-v13" to "tile-gesture-score-v4",
        "articulated-phrases-v12" to "tile-gesture-score-v4",
        "balanced-layers-v11" to "tile-gesture-score-v4",
        "accent-phrases-v10" to "tile-gesture-score-v4",
        "percussion-phrases-v9" to "tile-gesture-score-v3",
        "thumb-phrases-v8" to "tile-gesture-score-v2",
        "phrase-gestures-v7" to "tile-gesture-score-v2",
    )

    @Test fun `the current mapper version gets the newest scoring rules`() {
        assertEquals(HoldGame.CURRENT_SCORING_VERSION, HoldGame.scoringVersionFor(chart(ChartGenerator.ALGORITHM_VERSION)))
        assertTrue("Add ${ChartGenerator.ALGORITHM_VERSION} to the released versions in ScoringVersionsTest and HoldGame",
            ChartGenerator.ALGORITHM_VERSION in released)
    }

    @Test fun `released mapper versions keep their scoring rules`() {
        for ((version, rules) in released) assertEquals(version, rules, HoldGame.scoringVersionFor(chart(version)))
    }

    @Test fun `unknown older charts fall back by their content`() {
        assertEquals("tile-gesture-score-v2", HoldGame.scoringVersionFor(chart("legacy", Note(1.0, 0, 0, swipe = Swipe.UP))))
        assertEquals(HoldGame.HOLD_SCORING_VERSION, HoldGame.scoringVersionFor(chart("legacy", Note(1.0, 0, 0, endTimeSeconds = 2.0))))
        assertEquals(TapGame.SCORING_VERSION, HoldGame.scoringVersionFor(chart("legacy", Note(1.0, 0, 0))))
    }

    private fun chart(version: String, vararg notes: Note) = Chart(5.0, Difficulty.HARD, "0".repeat(64), version, 0, null,
        listOf(Stage(0, 0.0, 5.0)), notes.toList().ifEmpty { listOf(Note(1.0, 0, 0)) })
}
