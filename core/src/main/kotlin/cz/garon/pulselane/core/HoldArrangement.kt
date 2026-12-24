package cz.garon.pulselane.core


/** Keep one thumb planted and give the other a readable, reachable phrase. */
internal object HoldArrangement {
    private const val RELEASE_ROOM = TwoThumbs.RELEASE_SECONDS
    private const val MIN_DURATION = TwoThumbs.MIN_HOLD_SECONDS

    /**
     * Where the hold at [i] of the sorted [notes] can last until: a chord, a gesture, or a fast fill needs both thumbs
     * again, so the hold ends on a subdivision of the song's beats (BeatGrid) before that passage and leaves room to lift.
     * Task 6.6: the lane planner plans with this end, before the hands are fitted below.
     */
    fun end(notes: List<Note>, i: Int, level: Difficulty, grid: BeatGrid?): Double {
        val head = notes[i]
        val originalEnd = head.endTimeSeconds ?: return head.timeSeconds
        val t = head.timeSeconds
        val pairedBefore = notes.getOrNull(i - 1)?.takeIf { it.timeSeconds == t }
        val pairedAfter = notes.getOrNull(i + 1)?.takeIf { it.timeSeconds == t }
        val partner = pairedBefore ?: pairedAfter
        val freeThumbGap = TwoThumbs.recovery(level)
        var end = originalEnd
        var j = i + if (pairedAfter == null) 1 else 2
        var previousTap = partner?.timeSeconds
        while (j < notes.size && notes[j].timeSeconds < originalEnd + RELEASE_ROOM) {
            val tap = notes[j]
            val previous = previousTap
            val conflict = when {
                tap.endTimeSeconds != null || tap.swipe != null ||
                    notes.getOrNull(j + 1)?.timeSeconds == tap.timeSeconds -> tap.timeSeconds
                previous != null && tap.timeSeconds - previous < freeThumbGap - 1e-9 -> previous
                else -> null
            }
            if (conflict != null) {
                end = minOf(end, BeatGrid.holdEnd(grid, conflict - RELEASE_ROOM))
                break
            }
            previousTap = tap.timeSeconds
            j++
        }
        return end
    }

    fun arrange(notes: List<Note>, level: Difficulty, stages: List<Stage>, grid: BeatGrid?): List<Note> {
        val result = notes.toMutableList()
        val travel = NoteTravel(level, stages, notes)
        for (i in result.indices) {
            val head = result[i]
            head.endTimeSeconds ?: continue
            val t = head.timeSeconds
            val pairedBefore = result.getOrNull(i - 1)?.takeIf { it.timeSeconds == t }
            val pairedAfter = result.getOrNull(i + 1)?.takeIf { it.timeSeconds == t }
            val partner = pairedBefore ?: pairedAfter
            val first = i + if (pairedAfter == null) 1 else 2
            val end = end(result, i, level, grid)
            if (end - t < MIN_DURATION) {
                result[i] = head.copy(endTimeSeconds = null)
                continue
            }
            var after = first
            while (after < result.size && result[after].timeSeconds < end + RELEASE_ROOM - 1e-9) after++
            val cue = partner ?: result.getOrNull(first)
            val readableCenter = head.lane == 1 && cue != null && cue.lane != 1 &&
                cue.timeSeconds <= end && cue.timeSeconds - t <= .50 &&
                travel.distance(cue.timeSeconds) - travel.distance(t) <= .43 &&
                (first until after).all { result[it].lane == cue.lane }

            if (readableCenter || partner != null) {
                // Preserve the two distinct lanes of a chord. If neither hand can
                // stay on the centre, both heads remain ordinary taps.
                result[i] = head.copy(endTimeSeconds = if (readableCenter) end else null)
                continue
            }

            fun edgeCost(edge: Int): Int {
                var cost = if (head.lane != 1 && head.lane != edge) 2 else 0
                for (k in first until after) if (result[k].lane == edge) cost += 2
                var k = i - 1
                while (k >= 0 && t - result[k].timeSeconds < .17) {
                    if (result[k].lane == edge) cost += 5
                    k--
                }
                return cost
            }
            val left = edgeCost(0)
            val right = edgeCost(2)
            val edge = when {
                left < right -> 0
                right < left -> 2
                head.lane != 1 -> head.lane
                else -> 2 * Math.floorMod(ChartGenerator.drawKey(head.timeSeconds) + head.stage, 2L).toInt()
            }
            result[i] = head.copy(lane = edge, endTimeSeconds = end)
            for (k in first until after) {
                val tap = result[k]
                if (tap.lane == edge) result[k] = tap.copy(lane = 1)
            }
        }
        return result
    }
}
