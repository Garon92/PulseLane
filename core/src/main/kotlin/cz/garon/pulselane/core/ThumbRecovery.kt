package cz.garon.pulselane.core

import kotlin.math.max

/** Final hand schedule, after holds have rearranged lanes. Times never change. */
internal object ThumbRecovery {
    fun arrange(notes: List<Note>, difficulty: Difficulty, grid: BeatGrid?): List<Note> {
        val recovery = TwoThumbs.recovery(difficulty)
        val available = DoubleArray(2) { Double.NEGATIVE_INFINITY }
        val lastHead = DoubleArray(2) { Double.NEGATIVE_INFINITY }
        val held = IntArray(2) { -1 }
        val result = ArrayList<Note>(notes.size)
        val groups = notes.groupBy { it.timeSeconds }.values.toList()
        for ((index, group) in groups.withIndex()) {
            val time = group.first().timeSeconds
            // Lane changes around a hold can force the previously free thumb.
            // If both are occupied, release the blocking sustain on an earlier
            // subdivision of the song's beats, or retain only its tap when too little remains.
            if (available.none { TwoThumbs.isFree(it, time) }) {
                for (hand in 0..1) {
                    val at = held[hand]
                    val hold = result.getOrNull(at) ?: continue
                    val end = hold.endTimeSeconds ?: continue
                    if (end + TwoThumbs.RELEASE_SECONDS <= time + 1e-9) continue
                    val tail = BeatGrid.holdEnd(grid, time - TwoThumbs.RELEASE_SECONDS)
                    val shortened = tail.takeIf { it - hold.timeSeconds >= TwoThumbs.MIN_HOLD_SECONDS }
                    result[at] = hold.copy(endTimeSeconds = shortened)
                    available[hand] = max(lastHead[hand] + recovery, shortened?.plus(TwoThumbs.RELEASE_SECONDS) ?: lastHead[hand])
                }
            }
            val free = (0..1).filter { TwoThumbs.isFree(available[it], time) }
            // Task 4.8: a head no thumb can reach in time is left out instead of failing the whole song.
            if (free.isEmpty()) continue
            val pair = group.size == 2 && free.size == 2
            val chosen = if (pair) group else listOf(group.first())
            for (note in chosen) {
                val candidates = free.filter { TwoThumbs.isFree(available[it], time) }
                val hand = if (pair) {
                    if (note.lane == chosen.first().lane) 0 else 1
                } else candidates.minBy { h ->
                    val reach = note.lane == 1 || note.lane == h * 2
                    val nextSide = groups.getOrNull(index + 1)?.firstOrNull()?.lane
                    // A centre hold is cued by the free thumb's next side note.
                    val cueConflict = note.endTimeSeconds != null && nextSide == h * 2
                    (if (reach) 0 else 8) + (if (cueConflict) 2 else 0)
                }
                val occupiedCenter = (0..1).any { h ->
                    h != hand && result.getOrNull(held[h])?.let { it.lane == 1 && (it.endTimeSeconds ?: -1.0) > time } == true
                }
                val lane = if ((note.lane == 1 && !occupiedCenter) || note.lane == hand * 2) note.lane else hand * 2
                val swipe = when {
                    lane == 0 && note.swipe == Swipe.LEFT -> Swipe.RIGHT
                    lane == 2 && note.swipe == Swipe.RIGHT -> Swipe.LEFT
                    else -> note.swipe
                }
                result += note.copy(lane = lane, swipe = swipe)
                lastHead[hand] = time
                available[hand] = TwoThumbs.freeAt(time, recovery, note.endTimeSeconds)
                held[hand] = if (note.endTimeSeconds != null) result.lastIndex else -1
            }
        }
        return result.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane })
    }
}
