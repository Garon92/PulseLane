package cz.garon.pulselane.core

import java.util.Locale
import kotlin.math.abs

/**
 * The one implementation of the rules a chart must satisfy (task 1.12). It replaces the copies
 * that used to live in HoldGame.validateChart, scripts/LocalCorpusCheck.java, scripts/audit-thumb-flow.py, the
 * instrumented corpus test and test oracles.
 *
 * [structure] is what every saved chart must pass before play (HoldGame.validateChart enforces it). The other
 * rules describe what the generator promises and are checked by tests and the lab: five contiguous stages,
 * minimum spacing between heads, the free thumb during holds, two-thumb playability and heads on measured events.
 * Each rule returns its violations; an empty list means the chart passes.
 */
object ChartInvariants {
    data class Violation(val rule: String, val timeSeconds: Double?, val detail: String) {
        override fun toString() = rule + (timeSeconds?.let { " at %.3f s".format(Locale.ROOT, it) } ?: "") + ": " + detail
    }

    /** A thumb that held a note is free again this long after the tail. */
    const val RELEASE_SECONDS = TwoThumbs.RELEASE_SECONDS
    private const val EPSILON = 1e-9

    /** A chart with a scroll pace was moved one level up for travel and recovery (see NoteTravel.forChart). */
    fun effectiveTier(chart: Chart): Int =
        if (chart.scrollPace == null) chart.difficulty.ordinal else LevelProfile.tierOf(chart.difficulty).ordinal

    /** Shortest time a thumb needs between two heads. */
    fun recovery(chart: Chart): Double = TwoThumbs.recovery(effectiveTier(chart))

    /** Shortest time between two distinct head times. */
    fun minimumGap(chart: Chart): Double = minimumGap(effectiveTier(chart))

    fun minimumGap(tier: Int): Double = doubleArrayOf(.215, .135, .100, .09)[tier]

    /** Every rule; heads on measured events only when the analysis is known. */
    fun all(chart: Chart, analysis: AudioAnalysis? = null): List<Violation> =
        structure(chart) + stages(chart) + spacing(chart) + holdPhrases(chart) + listOfNotNull(thumbs(chart)) +
            (analysis?.let { onEvents(chart, it) } ?: emptyList())

    /**
     * Playable structure, the rules saved charts are loaded with: finite duration, scroll pace 0.94-1.06, sorted
     * heads inside the song, lanes 0-2 without a repeated lane at one time, no note both hold and arrow, no head in
     * a held lane, hold tails after the late window and inside the song, at most two contacts at once. Stops at the
     * first broken note, since later notes cannot be judged reliably after it.
     */
    fun structure(chart: Chart): List<Violation> {
        val out = mutableListOf<Violation>()
        if (!(chart.durationSeconds.isFinite() && chart.durationSeconds >= 0)) out += Violation("duration", null, "${chart.durationSeconds}")
        val pace = chart.scrollPace
        if (!(pace == null || pace.isFinite() && pace in .94..1.06)) out += Violation("scroll pace", null, "$pace is outside 0.94-1.06")
        val holdEnd = DoubleArray(3) { -Double.MAX_VALUE }
        var index = 0
        while (index < chart.notes.size) {
            val time = chart.notes[index].timeSeconds
            if (!(time.isFinite() && time >= 0 && time < chart.durationSeconds)) return out + Violation("inside song", time, "head outside 0-${chart.durationSeconds} s")
            if (index > 0 && time < chart.notes[index - 1].timeSeconds) return out + Violation("sorted", time, "head before the previous one")
            var end = index
            var lanes = 0
            val activeHolds = holdEnd.count { it > time }
            while (end < chart.notes.size && chart.notes[end].timeSeconds == time) {
                val note = chart.notes[end++]
                if (note.endTimeSeconds != null && note.swipe != null) return out + Violation("gesture", time, "a note is both a hold and an arrow")
                if (note.lane !in 0..2 || lanes and (1 shl note.lane) != 0) return out + Violation("lanes", time, "lane ${note.lane} invalid or repeated at one time")
                if (holdEnd[note.lane] > time) return out + Violation("held lane", time, "a held lane cannot contain another head")
                lanes = lanes or (1 shl note.lane)
                note.endTimeSeconds?.let { tail ->
                    // Every legal late head must still precede the tail; no arbitrary musical threshold.
                    if (!(tail.isFinite() && tail - time > TapGame.MISS_WINDOW_SECONDS + EPSILON && tail <= chart.durationSeconds)) {
                        return out + Violation("hold tail", time, "tail $tail must follow the late window and end inside the song")
                    }
                    holdEnd[note.lane] = tail
                }
            }
            if (activeHolds + end - index > 2) return out + Violation("contacts", time, "more than two simultaneous contacts")
            index = end
        }
        return out
    }

    /** A non-empty chart with five contiguous stages covering the song, every note inside its own stage. */
    fun stages(chart: Chart): List<Violation> {
        val out = mutableListOf<Violation>()
        if (chart.notes.isEmpty()) out += Violation("notes", null, "empty chart")
        if (chart.stages.size != 5) out += Violation("stages", null, "${chart.stages.size} stages instead of 5")
        var end = 0.0
        for ((index, stage) in chart.stages.withIndex()) {
            if (stage.index != index || stage.startSeconds != end || !(stage.endSeconds > stage.startSeconds)) {
                out += Violation("stages", stage.startSeconds, "stage $index does not continue the previous one")
            }
            end = stage.endSeconds
        }
        if (chart.stages.isNotEmpty() && end != chart.durationSeconds) out += Violation("stages", end, "stages end at $end, not at ${chart.durationSeconds}")
        for (note in chart.notes) {
            val stage = chart.stages.getOrNull(note.stage)
            if (stage == null || note.timeSeconds < stage.startSeconds || note.timeSeconds >= stage.endSeconds) {
                out += Violation("note stage", note.timeSeconds, "note outside its stage ${note.stage}")
            }
        }
        return out
    }

    /** Distinct head times at least [minimumGap] apart. */
    fun spacing(chart: Chart): List<Violation> {
        val gap = minimumGap(chart)
        return chart.notes.map { it.timeSeconds }.distinct().zipWithNext()
            .filter { (a, b) -> b - a < gap - 1e-8 }
            .map { (a, b) -> Violation("spacing", b, "%.0f ms after the previous head, minimum %.0f ms".format(Locale.ROOT, (b - a) * 1000, gap * 1000)) }
    }

    /**
     * While a thumb holds a note (until 135 ms after its tail): other heads use other lanes and are plain taps,
     * the free thumb keeps its recovery, it stays on one side during a centre hold, and a centre hold gets an
     * early side cue (within 0.5 s and 0.43 travel units of its head).
     */
    fun holdPhrases(chart: Chart): List<Violation> {
        val out = mutableListOf<Violation>()
        val notes = chart.notes
        val travel = NoteTravel.forChart(chart)
        val gap = recovery(chart)
        for ((i, hold) in notes.withIndex()) {
            val tail = hold.endTimeSeconds ?: continue
            val time = hold.timeSeconds
            val from = if (i > 0 && notes[i - 1].timeSeconds == time) i - 1 else i + 1
            var first: Note? = null
            var previous: Note? = null
            for (j in from until notes.size) {
                if (j == i) continue
                val tap = notes[j]
                if (tap.timeSeconds >= tail + RELEASE_SECONDS - 1e-9) break
                if (tap.lane == hold.lane || tap.endTimeSeconds != null || tap.swipe != null) {
                    out += Violation("hold phrase", tap.timeSeconds, "a hold blocks another gesture or its lane")
                }
                previous?.let { if (tap.timeSeconds - it.timeSeconds < gap - 1e-9) out += Violation("hold phrase", tap.timeSeconds, "the free thumb must play a chord or a rapid fill") }
                if (first == null) first = tap
                if (hold.lane == 1 && first.lane != tap.lane) out += Violation("hold phrase", tap.timeSeconds, "side changes during a centre hold")
                previous = tap
            }
            if (hold.lane == 1) {
                val cue = first
                if (cue == null || cue.timeSeconds > tail || cue.timeSeconds - time > .50 + 1e-9 ||
                    travel.distance(cue.timeSeconds) - travel.distance(time) > .43 + 1e-9) {
                    out += Violation("hold phrase", time, "missing or late side cue for a centre hold")
                }
            }
        }
        return out
    }

    /** Two-thumb playability of the chart with its own recovery; null when playable. */
    fun thumbs(chart: Chart): Violation? = twoThumbs(chart.notes, recovery(chart))

    /**
     * Exhaustive two-thumb search: the left thumb plays lane 0, the right lane 2, either the centre. A thumb is
     * free [recovery] after its last head and [RELEASE_SECONDS] after a held tail. Non-dominated availability
     * states are kept, so no centre choice is committed early. Returns the first impossible head, or null.
     */
    fun twoThumbs(notes: List<Note>, recovery: Double): Violation? {
        var states = setOf(Double.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY)
        val activeHolds = mutableListOf<Note>()
        val groups = notes.sortedWith(compareBy<Note>({ it.timeSeconds }, { it.lane })).groupBy { it.timeSeconds }
        for ((time, group) in groups) {
            val lanes = group.map { it.lane }
            if (group.size > 2 || lanes.distinct().size != lanes.size || lanes.any { it !in 0..2 }) {
                return Violation("thumbs", time, "invalid simultaneous lane group $lanes")
            }
            activeHolds.removeAll { it.endTimeSeconds!! <= time + EPSILON }
            if (activeHolds.any { it.lane in lanes }) return Violation("thumbs", time, "head in an occupied hold lane")
            val choices = lanes.map { lane -> if (lane == 0) listOf(0) else if (lane == 2) listOf(1) else listOf(0, 1) }
            val assignments = choices.fold(listOf(emptyList<Int>())) { prefixes, hands -> prefixes.flatMap { p -> hands.map { p + it } } }
                .filter { it.distinct().size == it.size }
            val next = mutableSetOf<Pair<Double, Double>>()
            for (assignment in assignments) for (state in states) {
                val available = doubleArrayOf(state.first, state.second)
                if (assignment.any { !TwoThumbs.isFree(available[it], time) }) continue
                for ((note, hand) in group.zip(assignment)) {
                    available[hand] = TwoThumbs.freeAt(time, recovery, note.endTimeSeconds)
                }
                next += available[0] to available[1]
            }
            if (next.isEmpty()) return Violation("thumbs", time, "neither thumb assignment can recover")
            // Earlier availability for both thumbs dominates later availability for every future head.
            states = next.filter { s -> next.none { o -> o != s && o.first <= s.first && o.second <= s.second } }.toSet()
            activeHolds += group.filter { it.endTimeSeconds != null }
        }
        return null
    }

    /**
     * Every head on a measured event of the analysis, to the millisecond: a primary onset, a bass or melody
     * event, a syllable of the singing (mapper v27) or (from Hard up, effective tier) a percussion attack. No note in
     * silence or without audio support.
     */
    fun onEvents(chart: Chart, analysis: AudioAnalysis): List<Violation> {
        val layers = listOf(analysis.onsets, analysis.bass, analysis.melody, analysis.syllables) +
            if (effectiveTier(chart) >= Difficulty.HARD.ordinal) listOf(analysis.percussion) else emptyList()
        val observed = layers.flatten().map { Math.round(it.timeSeconds * 1000) }.toSet()
        // Task 4.7: an aligned note lies on the tracked beat grid within ChartGenerator.ALIGN of a measured event. The grid
        // is the one the generator aligns with, whose divisions are measured on the audible accents (ChartGenerator.generate).
        val events = layers.flatten().map { it.timeSeconds }.sorted()
        val fine = BeatGrid.of(analysis.audibleAccents(), duple = 4, triple = 6)
        fun aligned(time: Double): Boolean {
            if (fine == null || fine.distance(time) > .0006) return false
            val i = events.binarySearch(time).let { if (it < 0) -it - 1 else it }
            return listOfNotNull(events.getOrNull(i - 1), events.getOrNull(i)).any { abs(it - time) <= ChartGenerator.ALIGN + .0006 }
        }
        return chart.notes.filter { Math.round(it.timeSeconds * 1000) !in observed && !aligned(it.timeSeconds) }
            .map { Violation("on events", it.timeSeconds, "no measured event under this note, nor a beat subdivision next to one") }
    }
}
