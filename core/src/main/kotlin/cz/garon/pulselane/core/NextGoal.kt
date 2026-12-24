package cz.garon.pulselane.core

/**
 * Task 8.2: after a completed attempt, the nearest reward above its points: the next star ([star], 1 is the first) of
 * [Difficulty.starThresholds] or the next medal of [Difficulty.medalThresholds], whichever lies closer, and the points
 * still [missing] to it. Null at the maximum, where nothing is left.
 */
data class NextGoal(val star: Int?, val medal: Medal?, val missing: Int) {
    companion object {
        fun of(level: Difficulty, points: Int): NextGoal? {
            val star = level.starThresholds().withIndex().firstOrNull { it.value > points }?.let { (index, threshold) ->
                NextGoal(index + 1, null, threshold - points)
            }
            val medal = level.medalThresholds.firstOrNull { it.first > points }?.let { (threshold, medal) -> NextGoal(null, medal, threshold - points) }
            return listOfNotNull(star, medal).minByOrNull { it.missing }
        }
    }
}
