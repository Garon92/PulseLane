package cz.garon.pulselane.core

/** Integrated lane speed, in visible track lengths. All tile geometry shares this clock. */
class NoteTravel(difficulty: Difficulty, stages: List<Stage>, notes: List<Note> = emptyList(), pace: Double? = null) {
    private val base = doubleArrayOf(.42, .54, .70, .87)[difficulty.ordinal] * (pace ?: chartPace(notes))

    private val stageGain = doubleArrayOf(.075, .085, .10, .115)[difficulty.ordinal]

    companion object {
        fun forChart(chart: Chart): NoteTravel {
            val shifted = chart.scrollPace != null
            val level = if (!shifted) chart.difficulty else LevelProfile.tierOf(chart.difficulty)
            return NoteTravel(level, chart.stages, chart.notes, chart.scrollPace)
        }

        internal fun chartPace(notes: List<Note>): Double {
            // Simultaneous heads and long rests do not describe how quickly the music moves.
            val gaps = notes.zipWithNext { a, b -> b.timeSeconds - a.timeSeconds }.filter { it in .08..2.0 }.sorted()
            if (gaps.size < 8) return 1.0
            val median = gaps[gaps.size / 2]
            return (1 + (.48 - median) * .16).coerceIn(.94, 1.06)
        }
    }
    private val starts = DoubleArray((stages.size - 1).coerceAtLeast(0)) { i ->
        val boundary = stages[i + 1].startSeconds
        boundary - minOf(1.6, (boundary - stages[i].startSeconds) / 2, (stages[i + 1].endSeconds - boundary) / 2)
    }
    private val widths = DoubleArray(starts.size) { i -> 2 * (stages[i + 1].startSeconds - starts[i]) }

    fun distance(time: Double): Double {
        var travel = time
        for (i in starts.indices) {
            val elapsed = time - starts[i]
            if (elapsed <= 0) break
            val width = widths[i]
            // Integral of smoothstep 3u²−2u³. Speed and acceleration meet at both ends.
            travel += stageGain * if (elapsed >= width) elapsed - width / 2
                else { val u = elapsed / width; width * u * u * u * (1 - u / 2) }
        }
        return base * travel
    }
}
