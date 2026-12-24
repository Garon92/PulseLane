package cz.garon.pulselane.core

import kotlin.math.max
import kotlin.math.min

/**
 * Practice of one stage ("trénink jedné fáze"): the stage's notes after a short run-up of the
 * music before it, and nothing after it. The game plays [Practice.window] of the recording and judges [Practice.chart];
 * a practice run saves no record.
 */
object StagePractice {
    /** Music before the stage, so its first note does not come straight out of the countdown. */
    const val RUN_UP_SECONDS = 3.0

    /** [window] in the original recording's time; [chart] in the window's time, as the game plays it. */
    data class Practice(val stage: Int, val window: SongWindow, val chart: Chart)

    /** Stage [stage] of a saved [chart] (original times), or null when there is no such stage or no note in it. */
    fun of(chart: Chart, stage: Int): Practice? {
        val bounds = chart.stages.firstOrNull { it.index == stage } ?: return null
        val playStart = chart.window?.start ?: 0.0
        val playEnd = chart.window?.end ?: chart.durationSeconds
        val start = max(playStart, bounds.startSeconds - RUN_UP_SECONDS)
        val end = min(playEnd, bounds.endSeconds)
        if (end <= max(start, bounds.startSeconds)) return null
        val notes = chart.notes.filter { it.timeSeconds >= bounds.startSeconds && it.timeSeconds < end }.map { note ->
            // A hold past the stage ends with it; one that would end inside its own late window becomes a tap.
            val tail = note.endTimeSeconds?.let { min(it, end) }
            val keep = tail != null && tail - note.timeSeconds > TapGame.MISS_WINDOW_SECONDS + 1e-6
            note.copy(timeSeconds = note.timeSeconds - start, endTimeSeconds = if (keep) tail!! - start else null)
        }
        if (notes.isEmpty()) return null
        val local = chart.copy(durationSeconds = end - start, window = null,
            stages = listOf(Stage(bounds.index, 0.0, end - start)), notes = notes)
        return Practice(stage, SongWindow(start, end), local)
    }

    /**
     * The stage of [chart] whose notes [game] (which plays [chart]) has missed most, a missed hold once (its end counts
     * only after a hit head), the earlier one of a tie; null without a miss. The results of a completed run offer its practice.
     */
    fun mostMissed(chart: Chart, game: HoldGame): Int? {
        require(game.totalNotes == chart.notes.size)
        val misses = IntArray(chart.stages.size)
        for ((i, note) in chart.notes.withIndex()) {
            val head = game.headJudgementAt(i)
            val count = (if (head == Judgement.MISS) 1 else 0) + (if (head != Judgement.MISS && game.tailJudgementAt(i) == Judgement.MISS) 1 else 0)
            if (count > 0 && misses.isNotEmpty()) misses[chart.stages.indexOfLast { note.timeSeconds >= it.startSeconds }.coerceAtLeast(0)] += count
        }
        val most = misses.maxOrNull()?.takeIf { it > 0 } ?: return null
        return chart.stages[misses.indexOfFirst { it == most }].index
    }
}
