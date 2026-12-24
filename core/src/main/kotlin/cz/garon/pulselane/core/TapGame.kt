package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class Judgement(internal val accuracyUnits: Int) {
    PERFECT_PLUS(1000), PERFECT(800), GREAT(500), MISS(0),
}

/** Thresholds apply to the normalized score of a completed run, without hidden gates. */
enum class Medal {
    NONE, BRONZE, SILVER, GOLD, PLATINUM, DIAMOND, DIAMOND_PERFECT;

    companion object {
        // Old charts retain their original scoring contract and readable record names.
        internal fun legacy(score: Int) = when {
            score >= 990_000 -> DIAMOND
            score >= 950_000 -> PLATINUM
            score >= 850_000 -> GOLD
            score >= 700_000 -> SILVER
            score >= 500_000 -> BRONZE
            else -> NONE
        }
    }
}

/** Positive delta means late; negative delta means early, in the caller's calibrated audio timeline. */
data class HitEvent(val noteIndex: Int, val lane: Int, val judgement: Judgement, val deltaSeconds: Double)

data class GameResult(
    val score: Int,
    val accuracyPercent: Double,
    val maxCombo: Int,
    val medal: Medal,
    val perfectPlusCount: Int,
    val perfectCount: Int,
    val greatCount: Int,
    val missCount: Int,
    val strayTapCount: Int,
    val totalNotes: Int,
    val completed: Boolean,
) {
    val judgedNotes: Int get() = perfectPlusCount + perfectCount + greatCount + missCount
}

/**
 * Thread-confined tap/double-tap judgement, independent of drawing and wall clocks.
 *
 * [tap] receives the original input timestamp mapped onto the calibrated audio timeline.
 * [advance] receives an INPUT WATERMARK: a time before which the caller no longer expects
 * delayed input. For example, a UI may advance to audioTime - 0.100 while delivering all
 * MotionEvents using their own timestamps. Advancing cannot be undone; a committed miss
 * is never resurrected. Rendering can freely use the current audio time instead.
 *
 * A hit always takes the earliest eligible pending note in that lane, not the nearest one.
 * Tap delivery itself does not advance the watermark, so delayed events can arrive out of
 * order across lanes within its grace period. Within a lane, deliver overlapping-window
 * inputs in timestamp order to keep their earliest-note assignment unambiguous.
 * [advance] is allocation-free and visits each note once.
 *
 * Timing weights are 100%, 80%, 50%, and 0%. A group of simultaneous notes uses the
 * multiplier present before that group: x1, x2 after 10 consecutive notes, x3 after 20,
 * x4 after 30. A group containing a miss resets combo after awarding its successful notes.
 * Groups commit in chart order once every member is judged. For fixed per-note judgements,
 * resolution/pointer order cannot change score, combo, or maximum combo. Individual note
 * feedback is immediate.
 *
 * Score = perfect-run-normalized weighted points * totalNotes / (totalNotes + strayTaps),
 * rounded to [MAX_SCORE]. Accuracy uses timing weights over judgedNotes + strayTaps.
 * Unmatched taps during the song count as strays: they earn nothing and lower both values,
 * without ending the song or altering note combo. Unmatched pre-roll taps before zero are
 * ignored. [finish] marks pending notes missed and freezes the run; merely judging the last
 * note does not finish it, so taps during the outro still count. Restart uses a new instance.
 */
class TapGame(chart: Chart) {
    val totalNotes = chart.notes.size
    private val times = DoubleArray(totalNotes)
    private val lanes = IntArray(totalNotes)
    private val outcomes = IntArray(totalNotes) { PENDING }
    private val laneIndices: Array<IntArray>
    private val laneCursors = IntArray(3)
    private val groupStarts: IntArray
    private val perfectWeightedUnits: Long
    private var nextExpiryIndex = 0
    private var nextGroup = 0
    private var lastWatermark = -Double.MAX_VALUE
    private var weightedUnits = 0L
    private var timingUnits = 0L

    var combo = 0; private set
    var maxCombo = 0; private set
    var perfectPlusCount = 0; private set
    var perfectCount = 0; private set
    var greatCount = 0; private set
    var missCount = 0; private set
    var strayTapCount = 0; private set
    var judgedNotes = 0; private set
    var isComplete = false; private set
    val multiplier: Int get() = multiplierFor(combo)

    val score: Int get() {
        if (perfectWeightedUnits == 0L) return 0
        val weightedFraction = weightedUnits.toDouble() / perfectWeightedUnits
        val strayFraction = totalNotes.toDouble() / (totalNotes.toLong() + strayTapCount)
        return (MAX_SCORE * weightedFraction * strayFraction).roundToInt().coerceIn(0, MAX_SCORE)
    }

    val accuracyPercent: Double get() {
        val attempts = judgedNotes.toLong() + strayTapCount
        return if (attempts == 0L) 0.0 else timingUnits * 100.0 / (attempts * 1000.0)
    }

    init {
        require(chart.durationSeconds.isFinite() && chart.durationSeconds >= 0) { "Invalid chart duration" }
        val counts = IntArray(3)
        val starts = IntArray(totalNotes + 1)
        var groupCount = 0
        var currentGroupSize = 0
        var currentLaneBits = 0
        chart.notes.forEachIndexed { index, note ->
            require(note.endTimeSeconds == null) { "TapGame cannot score a hold chart; use HoldGame" }
            require(note.timeSeconds.isFinite() && note.timeSeconds >= 0 && note.timeSeconds < chart.durationSeconds) { "Note outside chart duration" }
            require(note.lane in 0..2) { "Invalid note lane" }
            require(index == 0 || note.timeSeconds >= times[index - 1]) { "Notes must be sorted in time" }
            if (index == 0 || note.timeSeconds != times[index - 1]) {
                starts[groupCount++] = index
                currentGroupSize = 0
                currentLaneBits = 0
            }
            require(++currentGroupSize <= 2) { "Tap charts support at most two simultaneous notes" }
            require(currentLaneBits and (1 shl note.lane) == 0) { "Duplicate simultaneous lane" }
            currentLaneBits = currentLaneBits or (1 shl note.lane)
            times[index] = note.timeSeconds
            lanes[index] = note.lane
            counts[note.lane]++
        }
        starts[groupCount] = totalNotes
        groupStarts = starts.copyOf(groupCount + 1)
        laneIndices = Array(3) { IntArray(counts[it]) }
        counts.fill(0)
        for (index in lanes.indices) laneIndices[lanes[index]][counts[lanes[index]]++] = index

        var maximum = 0L
        var idealCombo = 0
        for (group in 0 until groupCount) {
            val size = groupStarts[group + 1] - groupStarts[group]
            maximum += 1000L * multiplierFor(idealCombo) * size
            idealCombo += size
        }
        perfectWeightedUnits = maximum
    }

    /** Read-only per-note state for renderers. Null means the note is still pending. */
    fun judgementAt(noteIndex: Int): Judgement? {
        val code = outcomes[noteIndex]
        return if (code == PENDING) null else Judgement.entries[code]
    }

    fun tap(lane: Int, songTimeSeconds: Double): HitEvent? {
        require(lane in 0..2) { "Invalid input lane" }
        require(songTimeSeconds.isFinite()) { "Input time must be finite" }
        if (isComplete) return null
        val indices = laneIndices[lane]
        while (laneCursors[lane] < indices.size && outcomes[indices[laneCursors[lane]]] != PENDING) laneCursors[lane]++
        var cursor = laneCursors[lane]
        while (cursor < indices.size) {
            val index = indices[cursor++]
            if (outcomes[index] != PENDING) continue
            val delta = songTimeSeconds - times[index]
            if (delta < -MISS_WINDOW_SECONDS - EPSILON) break
            // Leave older unresolved notes available for delayed input until advance commits them.
            if (delta > MISS_WINDOW_SECONDS + EPSILON) continue
            val error = abs(delta)
            val judgement = when {
                error <= PERFECT_PLUS_WINDOW_SECONDS + EPSILON -> Judgement.PERFECT_PLUS
                error <= PERFECT_WINDOW_SECONDS + EPSILON -> Judgement.PERFECT
                else -> Judgement.GREAT
            }
            resolve(index, judgement)
            commitResolvedGroups()
            return HitEvent(index, lane, judgement, delta)
        }
        if (songTimeSeconds >= 0 && strayTapCount < Int.MAX_VALUE) strayTapCount++
        return null
    }

    /** Returns newly committed misses. Repeated or older watermarks are harmless no-ops. */
    fun advance(songTimeSeconds: Double): Int {
        require(songTimeSeconds.isFinite()) { "Watermark must be finite" }
        if (isComplete || songTimeSeconds <= lastWatermark) return 0
        lastWatermark = songTimeSeconds
        val previousMissCount = missCount
        while (nextExpiryIndex < totalNotes) {
            if (outcomes[nextExpiryIndex] != PENDING) {
                nextExpiryIndex++
                continue
            }
            if (songTimeSeconds - times[nextExpiryIndex] <= MISS_WINDOW_SECONDS + EPSILON) break
            resolve(nextExpiryIndex++, Judgement.MISS)
        }
        commitResolvedGroups()
        return missCount - previousMissCount
    }

    fun finish(): GameResult {
        if (!isComplete) {
            for (index in outcomes.indices) if (outcomes[index] == PENDING) resolve(index, Judgement.MISS)
            commitResolvedGroups()
            isComplete = true
        }
        return snapshot()
    }

    fun snapshot(): GameResult {
        val currentScore = score
        val medal = if (isComplete && totalNotes > 0) Medal.legacy(currentScore) else Medal.NONE
        return GameResult(currentScore, accuracyPercent, maxCombo, medal, perfectPlusCount, perfectCount,
            greatCount, missCount, strayTapCount, totalNotes, isComplete)
    }

    private fun resolve(index: Int, judgement: Judgement) {
        check(outcomes[index] == PENDING)
        outcomes[index] = judgement.ordinal
        judgedNotes++
        timingUnits += judgement.accuracyUnits
        when (judgement) {
            Judgement.PERFECT_PLUS -> perfectPlusCount++
            Judgement.PERFECT -> perfectCount++
            Judgement.GREAT -> greatCount++
            Judgement.MISS -> missCount++
        }
    }

    private fun commitResolvedGroups() {
        while (nextGroup + 1 < groupStarts.size) {
            val start = groupStarts[nextGroup]
            val end = groupStarts[nextGroup + 1]
            for (index in start until end) if (outcomes[index] == PENDING) return
            val groupMultiplier = multiplierFor(combo)
            var missed = false
            for (index in start until end) {
                val judgement = Judgement.entries[outcomes[index]]
                weightedUnits += judgement.accuracyUnits.toLong() * groupMultiplier
                if (judgement == Judgement.MISS) missed = true
            }
            combo = if (missed) 0 else combo + end - start
            if (combo > maxCombo) maxCombo = combo
            nextGroup++
        }
    }

    companion object {
        const val SCORING_VERSION = "tap-score-v1"
        const val PERFECT_PLUS_WINDOW_SECONDS = 0.040
        const val PERFECT_WINDOW_SECONDS = 0.080
        const val MISS_WINDOW_SECONDS = 0.140
        const val MAX_SCORE = 1_000_000
        const val MULTIPLIER_STEP = 10
        const val MAX_MULTIPLIER = 4
        private const val PENDING = -1
        private const val EPSILON = 1e-9
        private fun multiplierFor(combo: Int): Int = 1 + min(MAX_MULTIPLIER - 1, combo / MULTIPLIER_STEP)
    }
}
