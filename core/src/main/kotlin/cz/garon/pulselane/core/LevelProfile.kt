package cz.garon.pulselane.core

/**
 * Task 4.0: everything the generator varies by difficulty, keyed by the difficulty the player chose.
 *
 * Charts with a scroll pace (every chart since the level shift) travel and recover one tier up. [tier] is that
 * tier, the one NoteTravel.forChart and ChartInvariants use too; the shared phrase, hold and thumb components
 * and the pattern seed still take it, so charts stay byte for byte the same as before this profile existed.
 */
internal class LevelProfile private constructor(
    val level: Difficulty,
    /** Extreme plays a denser variant of the Extreme tier with a higher effort budget. */
    val expert: Boolean,
    val intensity: Double,
    val baseDensity: Double,
    val minimumGap: Double,
    val burstGap: Double,
    val minimumAccent: Double,
    /** The accent an off-grid attack in busy music needs when no rhythm supports it. */
    val unconfirmedFloor: Double,
    /** The accent a run (consecutive short intervals) needs to count as a fill. */
    val runFillAccent: Double,
    /** The articulated accent a local figure needs to count as a fill. */
    val figureFillAccent: Double,
    /** Extra fill spacing at the start of the song, fading out by its end. */
    val openingRoom: Double,
    /** Spacing in continuously busy music. */
    val busyGap: Double,
    /**
     * Task 7.1: the share of the room [busyGap] keeps for the main pulse over [minimumGap] that stays at the calmest music;
     * it closes with the music's intensity, so Extreme plays the ornaments between the notes of Hard. Null keeps it whole.
     */
    val ornamentRoom: Double?,
    val percussion: Percussion,
    /** The first stage with double hits, or null for none. */
    val chordFromStage: Int?,
    /** Task 6.4: at most this share of a phrase's notes are double hits ([ChordPlaces]), with this room to the next note. */
    val chordShare: Double,
    val chordRoom: Double,
    /** Chance of a hold or swipe at the first and the last stage, and the rest between them in seconds. */
    val openingGesture: Double,
    val finalGesture: Double,
    val gestureRest: Double,
    /** Whether a centre note of a double hit may become a hold or swipe. */
    val pairedGestures: Boolean,
) {
    enum class Percussion {
        NONE,
        /** Upper-band subdivisions from the middle stage on, when at least moderately strong. */
        LATE_STRONG,
        ALL,
    }

    val tier: Difficulty get() = tierOf(level)

    companion object {
        /** The travel and recovery tier of a chart with a scroll pace: one level up, Extreme stays Extreme. */
        fun tierOf(level: Difficulty): Difficulty = when (level) {
            Difficulty.EASY -> Difficulty.NORMAL
            Difficulty.NORMAL -> Difficulty.HARD
            Difficulty.HARD, Difficulty.EXTREME -> Difficulty.EXTREME
        }

        fun of(level: Difficulty): LevelProfile = when (level) {
            Difficulty.EASY -> LevelProfile(level, expert = false, intensity = 1.0,
                baseDensity = .39, minimumGap = .23, burstGap = .22, minimumAccent = .32,
                unconfirmedFloor = .62, runFillAccent = .38, figureFillAccent = .38, openingRoom = 0.0, busyGap = .37, ornamentRoom = null,
                percussion = Percussion.NONE, chordFromStage = null, chordShare = 0.0, chordRoom = 0.0,
                openingGesture = .018, finalGesture = .10, gestureRest = 2.9, pairedGestures = false)
            Difficulty.NORMAL -> LevelProfile(level, expert = false, intensity = 1.0,
                baseDensity = .64, minimumGap = .175, burstGap = .155, minimumAccent = .19,
                unconfirmedFloor = .40, runFillAccent = .38, figureFillAccent = .28, openingRoom = 0.0, busyGap = .24, ornamentRoom = null,
                percussion = Percussion.LATE_STRONG, chordFromStage = 3, chordShare = .05, chordRoom = .30,
                openingGesture = .09, finalGesture = .43, gestureRest = 1.55, pairedGestures = true)
            Difficulty.HARD -> LevelProfile(level, expert = false, intensity = 1.0,
                baseDensity = .86, minimumGap = .12, burstGap = .123, minimumAccent = .10,
                unconfirmedFloor = .28, runFillAccent = .22, figureFillAccent = .28, openingRoom = .043, busyGap = .20, ornamentRoom = null,
                percussion = Percussion.ALL, chordFromStage = 1, chordShare = .10, chordRoom = .25,
                openingGesture = .23, finalGesture = .90, gestureRest = .80, pairedGestures = true)
            Difficulty.EXTREME -> LevelProfile(level, expert = true, intensity = 1.28,
                baseDensity = .97, minimumGap = .105, burstGap = .100, minimumAccent = .10,
                unconfirmedFloor = .28, runFillAccent = .22, figureFillAccent = .28, openingRoom = .020, busyGap = .160, ornamentRoom = .5,
                percussion = Percussion.ALL, chordFromStage = 1, chordShare = .14, chordRoom = .20,
                openingGesture = .23, finalGesture = .90, gestureRest = .80, pairedGestures = true)
        }
    }
}
