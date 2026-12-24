package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 4.0: the profile by chosen difficulty reproduces the old remapped tables, and one tier rule serves all. */
class LevelProfileTest {
    /** The generator's tables as they were before LevelProfile: indexed by the internally remapped tier. */
    private class OldTables(requested: Difficulty) {
        val tier = when (requested) {
            Difficulty.EASY -> Difficulty.NORMAL
            Difficulty.NORMAL -> Difficulty.HARD
            Difficulty.HARD, Difficulty.EXTREME -> Difficulty.EXTREME
        }
        val expert = requested == Difficulty.EXTREME
        val intensity = if (expert) 1.28 else 1.0
        val baseDensity = if (expert) .97 else doubleArrayOf(0.25, 0.39, 0.64, .86)[tier.ordinal]
        val minimumGap = if (expert) .105 else doubleArrayOf(0.51, 0.23, 0.175, 0.12)[tier.ordinal]
        val burstGap = if (expert) .100 else doubleArrayOf(.34, .22, .155, .123)[tier.ordinal]
        val minimumAccent = doubleArrayOf(.42, .32, .19, .10)[tier.ordinal]
        val unconfirmedFloor = when (tier) { Difficulty.EASY -> 0.0; Difficulty.NORMAL -> .62; Difficulty.HARD -> .40; Difficulty.EXTREME -> .28 }
        val runFill = when (tier) { Difficulty.EASY -> .55; Difficulty.NORMAL, Difficulty.HARD -> .38; Difficulty.EXTREME -> .22 }
        val figureFill = when (tier) { Difficulty.EASY -> .55; Difficulty.NORMAL -> .38; else -> .28 }
        fun openingRoom(progression: Double) =
            if (expert) .020 * (1.0 - progression) else if (tier == Difficulty.EXTREME) .043 * (1.0 - progression) else 0.0
        val busyGap = when (tier) { Difficulty.EASY -> minimumGap; Difficulty.NORMAL -> .37; Difficulty.HARD -> .24; Difficulty.EXTREME -> if (expert) .160 else .20 }
        val percussion = when (tier) {
            Difficulty.EXTREME -> LevelProfile.Percussion.ALL
            Difficulty.HARD -> LevelProfile.Percussion.LATE_STRONG
            else -> LevelProfile.Percussion.NONE
        }
        fun chord(stage: Int, progression: Double) = when (tier) {
            Difficulty.EASY, Difficulty.NORMAL -> 0.0
            Difficulty.HARD -> if (stage >= 3) 0.08 * progression else 0.0
            Difficulty.EXTREME -> if (stage >= 1) { if (expert) .16 + .20 * progression else .10 + .16 * progression } else 0.0
        }
        val openingGesture = doubleArrayOf(0.0, .018, .09, .23)[tier.ordinal]
        val finalGesture = doubleArrayOf(.025, .10, .43, .90)[tier.ordinal]
        val rest = doubleArrayOf(6.0, 2.9, 1.55, .80)[tier.ordinal]
        val paired = tier.ordinal >= Difficulty.HARD.ordinal
    }

    @Test fun `every value equals the old remapped table`() {
        for (level in Difficulty.entries) {
            val profile = LevelProfile.of(level)
            val old = OldTables(level)
            val values = listOf(profile.tier to old.tier, profile.expert to old.expert, profile.intensity to old.intensity,
                profile.baseDensity to old.baseDensity, profile.minimumGap to old.minimumGap, profile.burstGap to old.burstGap,
                profile.minimumAccent to old.minimumAccent, profile.unconfirmedFloor to old.unconfirmedFloor,
                profile.runFillAccent to old.runFill, profile.figureFillAccent to old.figureFill, profile.busyGap to old.busyGap,
                profile.percussion to old.percussion, profile.openingGesture to old.openingGesture,
                profile.finalGesture to old.finalGesture, profile.gestureRest to old.rest, profile.pairedGestures to old.paired)
            values.forEachIndexed { i, (now, before) -> assertEquals("$level value $i", before, now) }
            for (progression in listOf(0.0, .25, .5, 1.0)) {
                assertEquals("$level opening room", old.openingRoom(progression), profile.openingRoom * (1.0 - progression), 0.0)
                // Task 6.4: double hits are placed by the music (ChordPlaces), no longer drawn; the stages that may have
                // them are those where the old table gave them a chance.
                for (stage in 0..4) {
                    val allowed = profile.chordFromStage?.let { stage >= it } ?: false
                    assertEquals("$level double hits at stage $stage", old.chord(stage, 1.0) > 0.0, allowed)
                }
            }
        }
    }

    @Test fun `only Extreme closes the room for the main pulse with the intensity, for its ornaments`() {
        assertEquals(listOf(null, null, null, .5), Difficulty.entries.map { LevelProfile.of(it).ornamentRoom })
    }

    @Test fun `double hits take a larger share and less room on harder levels`() {
        val profiles = Difficulty.entries.map(LevelProfile::of)
        assertEquals(listOf(0.0, .05, .10, .14), profiles.map { it.chordShare })
        assertEquals(listOf(0.0, .30, .25, .20), profiles.map { it.chordRoom })
        // Every room leaves a thumb its recovery after both thumbs played.
        for (profile in profiles.drop(1)) assertTrue(profile.chordRoom >= TwoThumbs.recovery(profile.tier))
    }

    @Test fun `travel, invariants and the generator use one tier`() {
        val stages = listOf(Stage(0, 0.0, 10.0))
        for (level in Difficulty.entries) {
            val shifted = Chart(10.0, level, "ab".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null, stages, emptyList(), scrollPace = 1.0)
            val plain = shifted.copy(scrollPace = null)
            assertEquals(LevelProfile.tierOf(level).ordinal, ChartInvariants.effectiveTier(shifted))
            assertEquals(level.ordinal, ChartInvariants.effectiveTier(plain))
        }
        assertEquals(listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME, Difficulty.EXTREME),
            Difficulty.entries.map(LevelProfile::tierOf))
    }
}
