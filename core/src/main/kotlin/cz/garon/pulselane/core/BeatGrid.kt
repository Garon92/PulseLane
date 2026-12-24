package cz.garon.pulselane.core

/**
 * Task 4.6: where hold ends land, and task 4.7: where note times align. The tracked beats of the analysis, each
 * divided into halves (or finer), thirds when the tempo grid is triple (swing, triplets), and continued past the first
 * and the last beat by their intervals for [EXTEND] beats. A song without tracked beats has no grid ([of] gives null):
 * a hold then ends where its sound or its room ends, not on the raster of an assumed tempo.
 *
 * The divisions sit where the song plays them, not at equal parts of the beat: each one's position in the beat is the
 * median of the primary and percussion attacks within [MEASURE] of it over the trusted beats, re-centred three times
 * ([MIN_MEASURED] attacks at least, else the equal part). An off-beat that the detector times 15 ms before the middle
 * of beats on later-timed kick drums, or a swing played 60:40, then stays where it sounds.
 */
class BeatGrid private constructor(private val beats: DoubleArray, private val division: Int, phases: DoubleArray) {
    private val positions = DoubleArray((beats.size - 1) * division + 1).also { positions ->
        for (k in 0 until beats.size - 1) for (j in 0 until division)
            positions[k * division + j] = beats[k] + phases[j] * (beats[k + 1] - beats[k])
        positions[positions.size - 1] = beats.last()
    }

    /** The latest grid position at or before [time]; negative infinity before the grid. */
    fun floor(time: Double): Double {
        val index = lastAtOrBefore(positions, time)
        return if (index < 0) Double.NEGATIVE_INFINITY else positions[index]
    }

    /** The grid position nearest to [time]. */
    fun nearest(time: Double): Double {
        val index = lastAtOrBefore(positions, time)
        if (index < 0) return positions.first()
        if (index + 1 >= positions.size) return positions.last()
        return if (time - positions[index] <= positions[index + 1] - time) positions[index] else positions[index + 1]
    }

    /** The distance from [time] to the nearest grid position. */
    fun distance(time: Double): Double {
        val index = lastAtOrBefore(positions, time)
        val before = if (index >= 0) time - positions[index] else Double.POSITIVE_INFINITY
        val after = if (index + 1 < positions.size) positions[index + 1] - time else Double.POSITIVE_INFINITY
        return minOf(kotlin.math.abs(before), after)
    }

    /** The grid step (a beat's division) at [time]. */
    fun stepAt(time: Double): Double = beatAt(time) / division

    /** How many parts each beat has. */
    val divisions: Int get() = division

    /** Task 7.1: the part of its beat (0 the beat itself) of the grid position within [tolerance] of [time], or null. */
    fun divisionAt(time: Double, tolerance: Double): Int? {
        val index = lastAtOrBefore(positions, time)
        val nearest = listOf(index, index + 1).filter { it in positions.indices }.minByOrNull { kotlin.math.abs(positions[it] - time) }
            ?: return null
        return if (kotlin.math.abs(positions[nearest] - time) <= tolerance + 1e-9) nearest % division else null
    }

    /** The length of the beat that contains [time]. */
    fun beatAt(time: Double): Double {
        val k = lastAtOrBefore(beats, time).coerceIn(0, beats.size - 2)
        return beats[k + 1] - beats[k]
    }

    private fun lastAtOrBefore(sorted: DoubleArray, time: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] <= time + 1e-9) low = mid + 1 else high = mid
        }
        return low - 1
    }

    companion object {
        const val EXTEND = 16
        /** Attacks this close to a division measure its position. */
        private const val MEASURE = .025
        private const val MIN_MEASURED = 16

        /**
         * A hold end in whole milliseconds, never after [latest]: the latest grid position before it when the song
         * has a grid, else [latest] itself. Negative infinity when the grid has no position before it.
         */
        fun holdEnd(grid: BeatGrid?, latest: Double): Double {
            val target = grid?.floor(latest) ?: latest
            if (!target.isFinite()) return target
            val rounded = kotlin.math.round(target * 1000) / 1000
            return if (rounded <= latest) rounded else kotlin.math.round((target - .0005) * 1000) / 1000
        }

        /** The tracked beats divided into [duple] parts, or [triple] when the tempo grid is triple. */
        fun of(analysis: AudioAnalysis, duple: Int = 2, triple: Int = 3): BeatGrid? {
            val times = analysis.beats.map { it.timeSeconds }
            if (times.size < 2) return null
            val division = if ((analysis.tempo?.gridDivision ?: 2) % 3 == 0) triple else duple
            val first = times[1] - times[0]
            val last = times[times.size - 1] - times[times.size - 2]
            return BeatGrid(DoubleArray(times.size + 2 * EXTEND) { i ->
                when {
                    i < EXTEND -> times[0] - (EXTEND - i) * first
                    i >= EXTEND + times.size -> times.last() + (i - EXTEND - times.size + 1) * last
                    else -> times[i - EXTEND]
                }
            }, division, measuredPhases(analysis, division))
        }

        /** Beats every [beat] seconds from zero for [seconds], halved: a fixed raster for tests. */
        fun constant(beat: Double, seconds: Double = 600.0) =
            BeatGrid(DoubleArray((seconds / beat).toInt() + 1) { it * beat }, 2, doubleArrayOf(0.0, .5))

        private fun measuredPhases(analysis: AudioAnalysis, division: Int): DoubleArray {
            val beats = analysis.beats
            val attacks = (analysis.onsets + analysis.percussion).map { it.timeSeconds }.filter { it.isFinite() }.sorted()
            return DoubleArray(division) { j ->
                val equal = j.toDouble() / division
                if (j == 0) return@DoubleArray 0.0
                var phase = equal
                repeat(3) {
                    val found = mutableListOf<Double>()
                    for (k in 0 until beats.size - 1) {
                        if (beats[k].confidence < BeatTrust.CONFIDENT || beats[k + 1].confidence < BeatTrust.CONFIDENT) continue
                        val start = beats[k].timeSeconds
                        val length = beats[k + 1].timeSeconds - start
                        val center = start + phase * length
                        var i = attacks.binarySearch(center - MEASURE).let { if (it < 0) -it - 1 else it }
                        while (i < attacks.size && attacks[i] <= center + MEASURE) found += (attacks[i++] - start) / length
                    }
                    if (found.size < MIN_MEASURED) return@DoubleArray equal
                    found.sort()
                    phase = found[found.size / 2]
                }
                phase.coerceIn(equal - .5 / division, equal + .5 / division)
            }
        }
    }
}
