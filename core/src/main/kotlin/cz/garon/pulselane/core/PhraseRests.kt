package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 5.4: rests between note times and where they lie, and the pass that keeps rests out of the middle of a phrase.
 *
 * A rest is at least a beat long (two on Easy) and at least twice the median spacing of the eight note times around it,
 * so a steady stream is no rest. It is audible when most of its 50 ms bins (from 150 ms after its start to 50 ms before
 * its end) are within [AUDIBLE_DB] of the song's level (the 85th percentile of the bins above -86 dBFS), and it leads
 * into a phrase when a phrase start (a part start, or every fourth bar from one) lies more than a quarter beat after
 * its start and no later than a quarter beat after its end.
 */
object PhraseRests {
    const val AUDIBLE_DB = 15
    /** Rests filled again after a first fill splits them. */
    private const val PASSES = 2

    data class Rest(val start: Double, val end: Double, val audible: Boolean, val intoPhrase: Boolean)

    /** What the rests of one song are measured against; null without tracked beats and bar starts. */
    class Context internal constructor(val beats: List<Double>, val beat: Double, val phrases: List<Double>,
                                       private val db: List<Int>, private val reference: Int) {
        internal fun audible(start: Double, end: Double): Boolean {
            val from = ((start + .15) * 20).toInt().coerceIn(0, db.size)
            val to = ((end - .05) * 20).toInt().coerceIn(from, db.size)
            return to > from && (from until to).count { db[it] >= reference - AUDIBLE_DB } * 2 >= to - from
        }
    }

    fun context(analysis: AudioAnalysis): Context? {
        val beats = analysis.beats.map { it.timeSeconds }.sorted()
        val bars = analysis.bars.map { it.timeSeconds }.sorted()
        if (beats.size < 2 || bars.isEmpty()) return null
        val beat = median(beats.zipWithNext { a, b -> b - a })
        val starts = if (analysis.parts.isEmpty()) listOf(bars.first()) else analysis.parts.map { it.startSeconds }
        val phrases = starts.flatMap { start ->
            val first = bars.binarySearch(start).let { if (it < 0) -it - 1 else it }
            val end = analysis.parts.firstOrNull { it.startSeconds > start }?.startSeconds ?: Double.MAX_VALUE
            (first until bars.size step 4).map { bars[it] }.filter { it < end }
        }.sorted()
        val loud = analysis.energyDb.filter { it > -86 }.sorted()
        val reference = if (loud.isEmpty()) -72 else loud[(loud.size * .85).toInt()]
        return Context(beats, beat, phrases, analysis.energyDb, reference)
    }

    /** The rests between the sorted distinct note [times]. */
    fun rests(times: List<Double>, context: Context, easy: Boolean): List<Rest> {
        val minimum = context.beat * if (easy) 2 else 1
        val spacing = times.zipWithNext { a, b -> b - a }
        val out = mutableListOf<Rest>()
        for (i in spacing.indices) {
            val a = times[i]
            val b = times[i + 1]
            val around = (maxOf(0, i - 4) until minOf(spacing.size, i + 5)).filter { it != i }.map { spacing[it] }
            if (b - a < minimum - 1e-9 || (around.isNotEmpty() && b - a < 2 * median(around) - 1e-9)) continue
            out += Rest(a, b, context.audible(a, b), intoPhrase(context, a, b))
        }
        return out
    }

    /**
     * A phrase start lies more than a quarter beat after [start] and no later than a quarter beat after [end]. A phrase
     * start at the note itself belongs to that note: the rest after a phrase's first note is inside the phrase.
     */
    internal fun intoPhrase(context: Context, start: Double, end: Double): Boolean {
        val p = lowerBound(context.phrases, start + context.beat / 4 + 1e-9)
        return p < context.phrases.size && context.phrases[p] <= end + context.beat / 4
    }

    /** The notes, and the note times this pass added (for the generator's trace). */
    class Result(val notes: List<Note>, val added: Set<Double>)

    /**
     * An audible rest in the middle of a phrase gets a note on the strongest of the level's [attacks] (time and
     * strength; one on a tracked beat counts a fifth more) that keeps the spacing [gap] from both ends, in a lane neither
     * neighbour uses; never in silence, never off a measured event. Rests into a phrase stay: that is where they belong.
     */
    internal fun fill(notes: List<Note>, attacks: List<Pair<Double, Double>>, analysis: AudioAnalysis, easy: Boolean, gap: Double,
                      stages: List<Stage>): Result {
        val context = context(analysis) ?: return Result(notes, emptySet())
        var current = notes
        val added = hashSetOf<Double>()
        repeat(PASSES) {
            val groups = current.groupBy { it.timeSeconds }.toSortedMap()
            val fills = sortedMapOf<Double, Int>()
            for (rest in rests(groups.keys.toList(), context, easy)) {
                if (!rest.audible || rest.intoPhrase) continue
                val best = attacks.filter { it.first >= rest.start + gap - 1e-9 && it.first <= rest.end - gap + 1e-9 }
                    .maxByOrNull { (time, strength) -> strength * (if (onBeat(context.beats, time)) 1.2 else 1.0) } ?: continue
                val taken = (groups.getValue(rest.start) + groups.getValue(rest.end)).map { it.lane }.toSet()
                fills[best.first] = listOf(1, 0, 2).firstOrNull { it !in taken } ?: 1
            }
            if (fills.isEmpty()) return Result(current, added)
            current = (current + fills.map { (time, lane) -> Note(time, lane, stages.lastOrNull { time >= it.startSeconds }?.index ?: 0) })
                .sortedWith(compareBy({ it.timeSeconds }, { it.lane }))
            added += fills.keys
        }
        return Result(current, added)
    }

    private fun onBeat(beats: List<Double>, time: Double): Boolean {
        val k = lowerBound(beats, time)
        return listOfNotNull(beats.getOrNull(k - 1), beats.getOrNull(k)).any { abs(it - time) <= .035 }
    }

    private fun median(values: List<Double>): Double = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    private fun lowerBound(sorted: List<Double>, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
        return low
    }
}
