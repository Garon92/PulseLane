package cz.garon.pulselane.core

/**
 * Task 4.0: the one model of the player's two thumbs, shared by chart production (LanePlanner,
 * HoldArrangement, ThumbRecovery, ChartGenerator) and the checks (ChartInvariants and the tests). The left thumb
 * plays lane 0, the right lane 2, either the centre. A thumb is free again [recovery] after its last head and
 * [RELEASE_SECONDS] after the tail of a note it held.
 */
object TwoThumbs {
    /** A thumb that held a note is free again this long after the tail. */
    const val RELEASE_SECONDS = .135

    /** A hold shorter than this is played as a tap. */
    const val MIN_HOLD_SECONDS = .38

    private const val EPSILON = 1e-9
    private val RECOVERY = doubleArrayOf(.250, .215, .190, .165)

    /** Shortest time a thumb needs between two heads at a travel tier (ChartInvariants.effectiveTier). */
    fun recovery(tier: Difficulty): Double = RECOVERY[tier.ordinal]

    /** [recovery] by the tier's ordinal. */
    fun recovery(tier: Int): Double = RECOVERY[tier]

    /** When a thumb that plays a head at [time], holding it until [end] if it is a hold, can play again. */
    fun freeAt(time: Double, recovery: Double, end: Double?): Double =
        maxOf(time + recovery, end?.plus(RELEASE_SECONDS) ?: time)

    /** Whether a thumb that is free from [available] can play a head at [time]. */
    fun isFree(available: Double, time: Double): Boolean = time >= available - EPSILON
}
