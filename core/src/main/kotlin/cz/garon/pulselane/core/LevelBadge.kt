package cz.garon.pulselane.core

/**
 * Task 8.1: what the library card shows for one difficulty of a song: the stars and the medal of its best record,
 * counted like the results screen (a star for every threshold of [Difficulty.starThresholds] reached, the medal of
 * [Difficulty.medalAt]), or that it has not been played. Without a record on the current map, the best record on the
 * previous map (task 2.3) still shows, marked as such, so a mapper update does not wipe the player's progress.
 */
data class LevelBadge(val played: Boolean, val stars: Int, val medal: Medal, val previousMap: Boolean) {
    companion object {
        const val STARS = 5
        val NOT_PLAYED = LevelBadge(false, 0, Medal.NONE, false)

        /** [points] is the best record on the current map in the difficulty's points, or null without one. */
        fun of(level: Difficulty, points: Int?, previous: PreviousBest?): LevelBadge = when {
            points != null -> LevelBadge(true, stars(level, points), level.medalAt(points), false)
            previous != null -> LevelBadge(true, stars(level, previous.points(level)), level.medalAt(previous.points(level)), true)
            else -> NOT_PLAYED
        }

        private fun stars(level: Difficulty, points: Int) = level.starThresholds().count { points >= it }.coerceAtMost(STARS)
    }
}
