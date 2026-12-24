package cz.garon.pulselane.core

/**
 * Task 5.3: a repeated part plays its motif again. Every later occurrence of a part (the analysis's parts with the same
 * label) takes the note times and lanes of the first occurrence, bar by bar: a place in a bar is the share of the bar,
 * so a tempo drift between the occurrences does not matter, and places match within [MATCH].
 * - A note time of the later occurrence at the place of a note time of the first takes its lanes (the same lane, or
 *   the same two lanes of a double hit).
 * - A note time of the later occurrence where the first has none, but an attack it chose not to play ([attacks]), is
 *   dropped: the same music keeps the motif's selection, unless that would leave a rest of [REST] or more. Where the
 *   first has no attack at all, the music differs there (a variation, or bars that do not repeat note for note), and
 *   the note stays as it is.
 * - A place where the first has a note time and the later none gets a note on an attack the level could have played
 *   there, if one is within [MATCH] and keeps the level's spacing [gap] from its neighbours; never in silence, never
 *   off a measured event.
 * Each further occurrence then adds one step of escalation to the motif, the steps adding up (the third occurrence has
 * the second's step and its own), in an order that keeps the motif recognisable:
 * - from the second occurrence, a single note on a bar's first beat becomes a double hit with a neighbouring lane where
 *   the level plays double hits at that stage ([chordsFrom]) and the hand has [CHORD_GAP] since the previous note;
 * - from the third, the last note of the occurrence becomes a swipe ([finish], after the gestures);
 * - from the fourth, a pickup leads into the first beat of every four-bar phrase: a note on an attack the level could
 *   play within half a beat before it, keeping the spacing, in a lane the downbeat leaves free;
 * - from the fifth, the lanes are mirrored (left and right swap).
 * The two-thumb pass after this one still repairs whatever a copied pattern makes unplayable next to its new neighbours.
 */
internal object MotifMemory {
    const val MATCH = .030
    /** The motif drops no note whose neighbours would then be this far apart (the shortest rest that counts as a hole). */
    const val REST = 2.0
    /** A double hit added for escalation needs this long since the previous note (as the generator's own double hits). */
    const val CHORD_GAP = .18
    /**
     * A swipe added for escalation needs this long before the next note and after the previous, as the generator's own
     * swipes (task 6.3; the next note in its lane can need longer, see [finish]).
     */
    const val SWIPE_AFTER = .25
    const val SWIPE_BEFORE = .19

    /**
     * The notes, the note times this pass dropped and added (for the generator's trace), and the times whose lanes make
     * the motif (in a first occurrence that later ones copy, copied from it, mirrored, or a double hit of its
     * escalation), which the lane planner keeps unless a thumb cannot play them (task 6.6).
     */
    class Result(val notes: List<Note>, val dropped: Set<Double>, val added: Set<Double>, val motif: Set<Double> = emptySet())

    /**
     * [notes] are heads in time order without gestures yet; [attacks] the times of the level's candidate attacks;
     * [chordsFrom] the first stage at which the level plays double hits (null: never).
     */
    fun apply(notes: List<Note>, analysis: AudioAnalysis, attacks: List<Double>, gap: Double, stages: List<Stage>,
              chordsFrom: Int? = null, sung: SungRhythm = SungRhythm(analysis)): Result {
        val bars = analysis.bars.map { it.timeSeconds }.sorted()
        val repeated = analysis.parts.groupBy { it.label }.values.filter { it.size > 1 }
        if (bars.size < 2 || repeated.isEmpty() || notes.isEmpty()) return Result(notes, emptySet(), emptySet())
        val groups = notes.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toList()
        val sortedAttacks = attacks.sorted()
        fun barEnd(index: Int) = bars.getOrNull(index + 1) ?: (bars[index] + (bars[index] - bars[index - 1]))
        val lanes = HashMap<Double, List<Int>>()
        val sources = HashSet<Double>()
        val fills = sortedMapOf<Double, List<Int>>()
        val dropped = hashSetOf<Double>()
        fun near(sorted: List<Double>, time: Double): Double? =
            sorted.getOrNull(lowerBound(sorted, time - MATCH))?.takeIf { it <= time + MATCH }
        for (occurrences in repeated) {
            val first = occurrences.first()
            val firstBar = bars.binarySearch(first.startSeconds).takeIf { it >= 0 } ?: continue
            for (later in occurrences.drop(1)) {
                val laterBar = bars.binarySearch(later.startSeconds).takeIf { it >= 0 } ?: continue
                val count = minOf(first.bars, later.bars, bars.size - firstBar, bars.size - laterBar)
                for (k in 0 until count) {
                    val a = firstBar + k
                    val b = laterBar + k
                    for (i in lowerBound(times, bars[a]) until lowerBound(times, barEnd(a))) {
                        val share = (times[i] - bars[a]) / (barEnd(a) - bars[a])
                        val expected = bars[b] + share * (barEnd(b) - bars[b])
                        val motif = groups.getValue(times[i]).map { it.lane }.sorted()
                        sources += times[i]
                        val j = lowerBound(times, expected - MATCH)
                        if (j < times.size && times[j] <= expected + MATCH && times[j] < later.endSeconds) {
                            if (times[j] !in lanes) lanes[times[j]] = motif
                            continue
                        }
                        val attack = near(sortedAttacks, expected)
                        // Mapper v27: the words of a later verse differ: no note goes inside one of its held syllables.
                        if (attack != null && attack < later.endSeconds && attack !in fills && !sung.held(sung.at(attack))) fills[attack] = motif
                    }
                    // Note times of the later bar without a note time at their place in the first bar.
                    for (j in lowerBound(times, bars[b]) until lowerBound(times, minOf(barEnd(b), later.endSeconds))) {
                        val share = (times[j] - bars[b]) / (barEnd(b) - bars[b])
                        val place = bars[a] + share * (barEnd(a) - bars[a])
                        // Mapper v27: nor does the motif take a note off a syllable of the later verse.
                        if (near(times, place) == null && near(sortedAttacks, place) != null && !sung.starts(sung.at(times[j])))
                            dropped += times[j]
                    }
                }
            }
        }
        dropped.removeAll(lanes.keys)
        if (lanes.isEmpty() && dropped.isEmpty() && fills.isEmpty()) return Result(notes, emptySet(), emptySet())
        // Added notes keep the level's spacing from every note that stays and from each other.
        val kept = times.filter { it !in dropped }.toMutableList()
        val added = mutableListOf<Double>()
        for (time in fills.keys) {
            val index = lowerBound(kept, time)
            val before = kept.getOrNull(index - 1)
            val after = kept.getOrNull(index)
            if ((before == null || time - before >= gap - 1e-9) && (after == null || after - time >= gap - 1e-9)) {
                kept.add(index, time)
                added += time
            }
        }
        // A dropped note whose absence would leave a rest of [REST] or more between the notes around it stays: the motif
        // must not open a hole in the music.
        for (time in dropped.sorted()) {
            val index = lowerBound(kept, time)
            val before = kept.getOrNull(index - 1) ?: continue
            val after = kept.getOrNull(index) ?: continue
            if (after - before >= REST) { kept.add(index, time); dropped -= time }
        }
        // Escalation, step one: from the second occurrence, double hits on the first beats of the bars.
        val downbeats = HashSet<Double>()
        for (occurrences in repeated) for (later in occurrences.drop(1)) {
            val laterBar = bars.binarySearch(later.startSeconds).takeIf { it >= 0 } ?: continue
            for (k in 0 until later.bars) {
                val start = bars.getOrNull(laterBar + k) ?: break
                near(kept, start)?.let { downbeats += it }
            }
        }
        val out = mutableListOf<Note>()
        val motif = HashSet<Double>()
        motif += sources.filter { it in groups && it !in dropped }
        for ((index, time) in kept.withIndex()) {
            val group = groups[time]
            val notesAt = if (group != null) {
                val copied = lanes[time]
                if (copied != null) motif += time
                copied?.map { lane -> group.first().copy(lane = lane) } ?: group
            } else {
                val stage = stages.lastOrNull { time >= it.startSeconds }?.index ?: 0
                motif += time
                fills.getValue(time).map { lane -> Note(time, lane, stage) }
            }
            val single = notesAt.singleOrNull()
            val previous = kept.getOrNull(index - 1)
            if (single != null && time in downbeats && chordsFrom != null && single.stage >= chordsFrom &&
                (previous == null || time - previous >= CHORD_GAP)) {
                val second = if (single.lane == 1) (if (lowerBound(bars, time) % 2 == 0) 0 else 2) else 1
                out += listOf(single.lane, second).sorted().map { lane -> single.copy(lane = lane) }
                motif += time
            } else out += notesAt
        }
        // Escalation, step four: from the fifth occurrence, mirrored lanes (left and right swap, the middle stays).
        val mirrored = repeated.flatMap { it.drop(4) }
        val escalated = out.map { note ->
            if (mirrored.any { note.timeSeconds >= it.startSeconds && note.timeSeconds < it.endSeconds }) note.copy(lane = 2 - note.lane) else note
        }.sortedWith(compareBy({ it.timeSeconds }, { it.lane })).toMutableList()
        // Escalation, step three: from the fourth occurrence, a pickup before the first beat of every four-bar phrase: a
        // note on the level's last attack within half a beat before it, in a lane the downbeat leaves free, if the
        // spacing allows and nothing plays there yet.
        for (occurrences in repeated) for (later in occurrences.drop(3)) {
            val laterBar = bars.binarySearch(later.startSeconds).takeIf { it >= 0 } ?: continue
            for (k in 0 until later.bars step 4) {
                val start = bars.getOrNull(laterBar + k) ?: break
                val headTimes = escalated.map { it.timeSeconds }
                val downbeat = near(headTimes, start) ?: continue
                val beat = (barEnd(laterBar + k) - start) / 4
                val pickup = sortedAttacks.getOrNull(lowerBound(sortedAttacks, downbeat - gap + 1e-9) - 1)
                    ?.takeIf { it >= downbeat - beat / 2 - 1e-9 } ?: continue
                val index = lowerBound(headTimes, pickup)
                val before = headTimes.getOrNull(index - 1)
                val after = headTimes.getOrNull(index)
                if ((before != null && pickup - before < gap - 1e-9) || (after != null && after - pickup < gap - 1e-9)) continue
                val occupied = escalated.filter { it.timeSeconds == downbeat }.map { it.lane }.toSet()
                val lane = if (1 !in occupied) 1 else if (0 !in occupied) 0 else 2
                val stage = stages.lastOrNull { pickup >= it.startSeconds }?.index ?: 0
                escalated.add(escalated.indexOfFirst { it.timeSeconds > pickup }.let { if (it < 0) escalated.size else it }, Note(pickup, lane, stage))
                added += pickup
            }
        }
        return Result(escalated, dropped, added.toSet(), motif)
    }

    /**
     * Escalation after the gestures, step two: from the third occurrence of a repeated part, its last note becomes a
     * swipe up (valid from every lane) when it is a single tap with room for the stroke.
     */
    /** [sameLaneRoom]: how long a swipe needs before the next note in its own lane (task 6.3). */
    fun finish(notes: List<Note>, analysis: AudioAnalysis, sameLaneRoom: Double = SWIPE_AFTER): List<Note> {
        val repeated = analysis.parts.groupBy { it.label }.values.filter { it.size > 2 }
        if (repeated.isEmpty() || notes.isEmpty()) return notes
        val times = notes.map { it.timeSeconds }.distinct()
        val swipes = HashSet<Double>()
        for (occurrences in repeated) for (later in occurrences.drop(2)) {
            val index = lowerBound(times, later.endSeconds) - 1
            val time = times.getOrNull(index)?.takeIf { it >= later.startSeconds } ?: continue
            val before = times.getOrNull(index - 1)
            val after = times.getOrNull(index + 1)
            if ((before == null || time - before >= SWIPE_BEFORE) && (after == null || after - time >= SWIPE_AFTER)) swipes += time
        }
        if (swipes.isEmpty()) return notes
        val counts = notes.groupingBy { it.timeSeconds }.eachCount()
        return notes.mapIndexed { i, note ->
            val sameLane = notes.drop(i + 1).firstOrNull { it.lane == note.lane }?.timeSeconds ?: Double.POSITIVE_INFINITY
            // Task 6.3: the way the melody goes into it, as every swipe.
            if (note.timeSeconds in swipes && counts.getValue(note.timeSeconds) == 1 && note.endTimeSeconds == null && note.swipe == null &&
                sameLane - note.timeSeconds >= sameLaneRoom - 1e-9) note.copy(swipe = SwipePlaces.wayAt(analysis, note.timeSeconds)) else note
        }
    }

    private fun lowerBound(sorted: List<Double>, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
        return low
    }
}
