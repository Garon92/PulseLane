package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 5.4: after a rest longer than [REST] s the music comes back with a strong note on a beat, played as a plain tap.
 * The entry is the strongest of the level's attacks ([attacks], time and strength) that lie on a tracked beat (within
 * [ON_BEAT]) up to a beat before or after the first note after the rest; it keeps the first note when that is on a beat
 * and at least [KEEP] as strong. Notes between the rest and a later entry go, a new entry keeps the level's spacing
 * [gap] from the note after it (else nothing changes), and the entry loses its hold, swipe and second lane.
 */
internal object RestEntry {
    const val REST = 2.0
    const val ON_BEAT = .035
    const val KEEP = .8

    /** The notes, and the note times this pass dropped and added (for the generator's trace). */
    class Result(val notes: List<Note>, val dropped: Set<Double>, val added: Set<Double>)

    fun apply(notes: List<Note>, attacks: List<Pair<Double, Double>>, beats: List<Double>, gap: Double, stages: List<Stage>): Result {
        if (notes.isEmpty() || beats.size < 2) return Result(notes, emptySet(), emptySet())
        val groups = notes.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toMutableList()
        val strength = attacks.groupBy({ it.first }, { it.second }).mapValues { (_, values) -> values.max() }
        val onBeat = attacks.filter { (time, _) -> nearest(beats, time)?.let { abs(it - time) <= ON_BEAT } == true }.sortedBy { it.first }
        val beat = beats.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        val dropped = hashSetOf<Double>()
        val added = hashSetOf<Double>()
        val entries = hashSetOf<Double>()
        var i = 1
        while (i < times.size) {
            val first = times[i]
            if (first - times[i - 1] <= REST) { i++; continue }
            val own = strength[first] ?: 0.0
            val firstOnBeat = nearest(beats, first)?.let { abs(it - first) <= ON_BEAT } == true
            val best = onBeat.filter { it.first >= first - beat - 1e-9 && it.first <= first + beat + 1e-9 && it.first - times[i - 1] > REST }
                .maxByOrNull { it.second }
            val entry = if (best == null || (firstOnBeat && own >= KEEP * best.second)) first else best.first
            if (entry != first) {
                // Everything from the first note up to the entry goes; the entry needs the spacing to the note after it.
                val removed = times.filter { it >= first && it < entry }
                val after = times.firstOrNull { it > entry }
                if (entry !in groups && after != null && after - entry < gap - 1e-9) { entries += first; i++; continue }
                for (time in removed) { times.remove(time); dropped += time }
                if (entry !in groups) {
                    val lane = groups.getValue(first).first().lane
                    val stage = stages.lastOrNull { entry >= it.startSeconds }?.index ?: 0
                    groups[entry] = listOf(Note(entry, lane, stage))
                    times.add(times.indexOfFirst { it > entry }.let { if (it < 0) times.size else it }, entry)
                    added += entry
                }
            }
            entries += entry
            i = times.indexOf(entry) + 1
        }
        val out = times.flatMap { time ->
            val group = groups.getValue(time)
            if (time in entries) listOf(group.first().copy(endTimeSeconds = null, swipe = null)) else group
        }
        return Result(out, dropped - added, added)
    }

    private fun nearest(sorted: List<Double>, time: Double): Double? {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < time) low = mid + 1 else high = mid }
        return listOfNotNull(sorted.getOrNull(low - 1), sorted.getOrNull(low)).minByOrNull { abs(it - time) }
    }
}
