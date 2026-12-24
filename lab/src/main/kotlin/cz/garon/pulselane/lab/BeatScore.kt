package cz.garon.pulselane.lab

import kotlin.math.abs

/** Task 4.6: tracked beats against known beats, each beat matched at most once within [TOLERANCE]. */
internal object BeatScore {
    const val TOLERANCE = .035

    fun matches(tracked: List<Double>, truth: List<Double>): List<Pair<Double, Double>> {
        val pairs = mutableListOf<Pair<Double, Double>>()
        var j = 0
        for (time in tracked) {
            while (j < truth.size && truth[j] < time - TOLERANCE) j++
            if (j < truth.size && abs(truth[j] - time) <= TOLERANCE) { pairs += time to truth[j]; j++ }
        }
        return pairs
    }

    /** F-measure: twice the matches over all tracked and known beats. */
    fun f(tracked: List<Double>, truth: List<Double>): Double =
        if (tracked.isEmpty() || truth.isEmpty()) 0.0 else 2.0 * matches(tracked, truth).size / (tracked.size + truth.size)

    /** The best F when the tracked beats may be at twice or half the true tempo. */
    fun fAnyLevel(tracked: List<Double>, truth: List<Double>): Double {
        fun every(list: List<Double>, phase: Int) = list.filterIndexed { i, _ -> i % 2 == phase }
        return listOf(f(tracked, truth), f(every(tracked, 0), truth), f(every(tracked, 1), truth),
            f(tracked, every(truth, 0)), f(tracked, every(truth, 1))).max()
    }

    /** The tempo of the median interval between tracked beats. */
    fun trackedBpm(tracked: List<Double>): Double? =
        tracked.zipWithNext { a, b -> b - a }.sorted().let { if (it.isEmpty()) null else 60 / it[it.size / 2] }

    fun meanErrorMs(tracked: List<Double>, truth: List<Double>): Double? =
        matches(tracked, truth).takeIf { it.isNotEmpty() }?.map { abs(it.first - it.second) * 1000 }?.average()
}
