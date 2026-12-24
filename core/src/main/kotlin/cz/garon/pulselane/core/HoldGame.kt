package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Endpoint counts are separate from visual notes. This is not the app's legacy GameResult. */
data class HoldGameResult(
    val score: Int, val accuracyPercent: Double, val maxCombo: Int, val medal: Medal,
    val perfectPlusCount: Int, val perfectCount: Int, val greatCount: Int, val missCount: Int,
    val strayTapCount: Int, val totalNotes: Int, val totalJudgements: Int, val completed: Boolean,
) {
    fun asGameResult() = GameResult(score, accuracyPercent, maxCombo, medal, perfectPlusCount, perfectCount,
        greatCount, missCount, strayTapCount, totalNotes, completed)

    val judgedEndpoints: Int get() = perfectPlusCount + perfectCount + greatCount + missCount
}

/**
 * Gameplay session for tile heads, held tails and directional gestures on the audio timeline.
 *
 * A hold has the normal graded head and one full-weight completion endpoint. There are no
 * ticks and no timed release. Keeping contact through end is enough; UP exactly at/after end
 * preserves completion. Releasing early or leaving the lane after a valid head deducts one
 * multiplier tier. Its tail earns GREAT at expiry. A completely missed hold still earns MISS; from v6 its end neither
 * breaks the combo and multiplier a second time nor counts as a miss to show ([releasedTailCount]).
 * Tail judgement occurs ONLY when advance's INPUT WATERMARK reaches its end, never on DOWN,
 * UP, MOVE or a renderer read. A caller must deliver every event earlier than that watermark
 * first. Older input is discarded, not used to revise an already committed score. Inputs for
 * each pointer (and overlapping same-lane head windows) must be delivered in time order.
 * Distinct pointers/lanes may arrive in either order inside the watermark grace period.
 *
 * At most two physical contacts are tracked, including unowned tap/stray contacts until UP.
 * Duplicate DOWN cannot hit again. MOVE receives the adapter's result of a fixed-lane spatial
 * test (e.g. original lane plus touch slop); it never transfers a hold to another lane/finger.
 * CANCEL forgets the pointer without a hit, miss or release (see [cancel]); an Android lifecycle interruption must
 * instead establish freeze's explicit contract before discarding pointer input. That native pause boundary is NOT solved here.
 *
 * freeze(t) means audio is already frozen at t and all earlier input has been delivered.
 * It advances to t, invalidates the input segment, and retains viable unfinished logical holds.
 * While frozen only regrip/releaseRegrip are accepted; neither scores. resume() breaks every
 * required hold without a distinct new pointer. Caller must resume audio from exactly t.
 * Old-segment UP/CANCEL cannot affect new contacts, even if Android reuses the pointer ID.
 *
 * advance is allocation-free with independent head/tail expiry cursors. Endpoint groups commit in time
 * order and use the group's pre-combo multiplier, including simultaneous heads/tails. Pure
 * tap canonical bytes and tap-score-v1 remain unchanged; legacy TapGame scoring is untouched.
 */
class HoldGame(private val chart: Chart) {
    val totalNotes = chart.notes.size
    val totalJudgements: Int
    val scoringVersion: String = scoringVersionFor(chart)
    private val headEndpoint = IntArray(totalNotes)
    private val tailEndpoint = IntArray(totalNotes) { -1 }
    private val viable = BooleanArray(totalNotes)
    private val needsRegrip = BooleanArray(totalNotes)
    private val endpointTimes: DoubleArray
    private val outcomes: IntArray
    private val tailExpiryOrder: IntArray
    private val groupStarts: IntArray
    private val perfectWeightedUnits: Long
    private val laneIndices: Array<IntArray>
    private val laneCursors = IntArray(3)
    private val pointerIds = IntArray(2) { -1 }
    private val pointerNotes = IntArray(2) { -1 }
    private val pointerTimes = DoubleArray(2)
    private val swipeStart = DoubleArray(2)
    private var headExpiryCursor = 0
    private var tailExpiryCursor = 0
    private var nextGroup = 0
    private var boostSteps = 0
    private val earlyTails: BooleanArray
    /** The note whose tail an endpoint is, or -1 for a head. */
    private val tailNote: IntArray
    private val tierLosses: IntArray
    /** v6 (the owner's choice of 30. 11. 2026): the end of a hold whose head was missed does not break the combo again. */
    private val releasedTails = scoringVersion == "tile-gesture-score-v6"
    private val relaxedControls = scoringVersion == "tile-gesture-score-v5" || releasedTails
    private val forgivingSwipes = relaxedControls || scoringVersion == "tile-gesture-score-v4"
    private val currentRules = forgivingSwipes || chart.algorithmVersion == ChartGenerator.PERCUSSION_VERSION
    private val swipeSeconds = if (relaxedControls) .450 else if (forgivingSwipes) .350 else .280
    private val expiryOrder = chart.notes.indices.sortedWith(compareBy<Int> {
        chart.notes[it].timeSeconds + headWindow(chart.notes[it])
    }.thenBy { it }).toIntArray()
    private val modernGrades = scoringVersion != TapGame.SCORING_VERSION
    private var watermark = -Double.MAX_VALUE
    private var latestInput = -Double.MAX_VALUE
    private var frozenTime = 0.0
    private var weightedUnits = 0L
    private var timingUnits = 0L

    var inputSegment: Long = 0; private set
    var isFrozen = false; private set
    var isComplete = false; private set
    var combo = 0; private set
    var maxCombo = 0; private set
    var perfectPlusCount = 0; private set
    var perfectCount = 0; private set
    var greatCount = 0; private set
    var missCount = 0; private set
    var strayTapCount = 0; private set
    var judgedEndpoints = 0; private set
    /** Misses at the end of a hold whose head was already missed (v6): counted, but no new mistake to show. */
    var releasedTailCount = 0; private set
    /** The misses a player made and the field shows: [missCount] without the released tails. */
    val shownMissCount: Int get() = missCount - releasedTailCount
    val multiplier: Int get() = multiplierFor(boostSteps)
    val score: Int get() {
        if (perfectWeightedUnits == 0L) return 0
        val weightedFraction = weightedUnits.toDouble() / perfectWeightedUnits
        val strayFraction = totalJudgements.toDouble() / (totalJudgements.toLong() + strayTapCount)
        return (TapGame.MAX_SCORE * weightedFraction * strayFraction).roundToInt().coerceIn(0, TapGame.MAX_SCORE)
    }
    val accuracyPercent: Double get() {
        val attempts = judgedEndpoints.toLong() + strayTapCount
        return if (attempts == 0L) 0.0 else timingUnits * 100.0 / (attempts * 1000.0)
    }

    init {
        validateChart(chart)
        data class Endpoint(val time: Double, val note: Int, val tail: Boolean)
        val endpoints = chart.notes.flatMapIndexed { index, note ->
            listOfNotNull(Endpoint(note.timeSeconds, index, false), note.endTimeSeconds?.let { Endpoint(holdEnd(note, it), index, true) })
        }.sortedWith(compareBy<Endpoint> { it.time }.thenBy { it.note }.thenBy { it.tail })
        totalJudgements = endpoints.size
        endpointTimes = DoubleArray(totalJudgements) { endpoints[it].time }
        earlyTails = BooleanArray(totalJudgements)
        tailNote = IntArray(totalJudgements) { -1 }
        outcomes = IntArray(totalJudgements) { PENDING }
        val groups = ArrayList<Int>()
        endpoints.forEachIndexed { i, endpoint ->
            if (endpoint.tail) { tailEndpoint[endpoint.note] = i; tailNote[i] = endpoint.note } else headEndpoint[endpoint.note] = i
            if (i == 0 || endpoint.time != endpointTimes[i - 1]) groups += i
        }
        groups += totalJudgements
        groupStarts = groups.toIntArray()
        tierLosses = IntArray(groupStarts.size)
        tailExpiryOrder = chart.notes.indices.filter { tailEndpoint[it] >= 0 }
            .sortedWith(compareBy<Int> { holdCompletionAt(it) }.thenBy { it }).toIntArray()
        laneIndices = Array(3) { lane -> chart.notes.indices.filter { chart.notes[it].lane == lane }.toIntArray() }
        var idealCombo = 0
        var maximum = 0L
        for (group in 0 until groupStarts.size - 1) {
            val size = groupStarts[group + 1] - groupStarts[group]
            maximum += 1000L * multiplierFor(idealCombo) * size
            idealCombo += size
        }
        perfectWeightedUnits = maximum
    }

    private fun holdEnd(note: Note, tail: Double): Double {
        if (!currentRules) return tail
        // A thumb may lift as the ribbon enters the held head. Short holds must still
        // outlast the latest legal head touch, including on imported test charts.
        val readableBody = (tail - note.timeSeconds - TapGame.MISS_WINDOW_SECONDS).coerceAtLeast(0.0)
        return tail - min(.075, readableBody * .25)
    }

    fun holdCompletionAt(noteIndex: Int): Double = endpointTimes[tailEndpoint[noteIndex]]

    fun headJudgementAt(noteIndex: Int): Judgement? = judgement(headEndpoint[noteIndex])
    fun tailJudgementAt(noteIndex: Int): Judgement? = tailEndpoint[noteIndex].let { if (it < 0) null else judgement(it) }
    val hasRegrip: Boolean get() = isFrozen && needsRegrip.any { it }
    fun requiresRegrip(noteIndex: Int): Boolean = isFrozen && needsRegrip[noteIndex]
    fun isHoldViable(noteIndex: Int): Boolean = viable[noteIndex] && tailEndpoint[noteIndex] >= 0 && tailJudgementAt(noteIndex) == null
    fun ownerPointerIdAt(noteIndex: Int): Int? {
        require(noteIndex in chart.notes.indices)
        val slot = pointerNotes.indexOf(noteIndex)
        return if (slot < 0) null else pointerIds[slot]
    }

    fun down(pointerId: Int, lane: Int, songTimeSeconds: Double, segment: Long, target: Int? = null): HitEvent? {
        validateInput(pointerId, songTimeSeconds); require(lane in 0..2)
        if (!accepts(songTimeSeconds, segment) || isFrozen || pointerIds.contains(pointerId)) return null
        latestInput = maxOf(latestInput, songTimeSeconds)
        val slot = pointerIds.indexOf(-1)
        if (slot < 0) { stray(songTimeSeconds); return null }
        pointerIds[slot] = pointerId; pointerNotes[slot] = -1; pointerTimes[slot] = songTimeSeconds
        if (target != null) {
            if (target !in chart.notes.indices || chart.notes[target].lane != lane ||
                headJudgementAt(target) != null || target in pointerNotes) {
                stray(songTimeSeconds)
                return null
            }
            return startHead(slot, target, songTimeSeconds)
        }
        val occupied = pointerNotes.any { it >= 0 && chart.notes[it].lane == lane &&
            isHoldViable(it) && songTimeSeconds < holdCompletionAt(it) }
        if (occupied) { stray(songTimeSeconds); return null }
        val indices = laneIndices[lane]
        while (laneCursors[lane] < indices.size && outcomes[headEndpoint[indices[laneCursors[lane]]]] != PENDING) laneCursors[lane]++
        var cursor = laneCursors[lane]
        while (cursor < indices.size) {
            val index = indices[cursor++]
            if (outcomes[headEndpoint[index]] != PENDING) continue
            val delta = songTimeSeconds - chart.notes[index].timeSeconds
            if (delta < -headWindow(chart.notes[index]) - EPSILON) {
                val widestHeadWindow = if (relaxedControls) .230 else SWIPE_HEAD_WINDOW
                if (delta < -widestHeadWindow - EPSILON) break else continue
            }
            if (delta > headWindow(chart.notes[index]) + EPSILON) continue
            if (index !in pointerNotes) return startHead(slot, index, songTimeSeconds)
        }
        stray(songTimeSeconds)
        return null
    }

    private fun startHead(slot: Int, index: Int, time: Double): HitEvent? {
        val note = chart.notes[index]
        val delta = time - note.timeSeconds
        val grade = timingGrade(delta, note)
        if (note.swipe != null && grade != Judgement.MISS) {
            pointerNotes[slot] = index
            swipeStart[slot] = time
            return null
        }
        if (note.endTimeSeconds != null && grade != Judgement.MISS) {
            viable[index] = true
            pointerNotes[slot] = index
        }
        resolve(headEndpoint[index], grade)
        commitGroups()
        return HitEvent(index, note.lane, grade, delta)
    }

    /** Keep the audio clock alive until even a late-started final stroke can finish or expire. */
    fun postrollSeconds(calibrationSeconds: Double): Double {
        val lastSwipe = chart.notes.lastOrNull { it.swipe != null } ?: return .5
        val deadline = lastSwipe.timeSeconds + headWindow(lastSwipe) + swipeSeconds + calibrationSeconds
        return maxOf(.5, deadline - chart.durationSeconds + .015)
    }

    private fun headWindow(note: Note) = when {
        relaxedControls && note.swipe != null -> .230
        relaxedControls && note.endTimeSeconds == null -> .160
        forgivingSwipes && note.swipe != null -> SWIPE_HEAD_WINDOW
        else -> TapGame.MISS_WINDOW_SECONDS
    }

    /** Spatial hit testing may use this tolerance; the audio-stamped input still owns grading. */
    fun headWindowSeconds(noteIndex: Int): Double = headWindow(chart.notes[noteIndex])

    private fun timingGrade(delta: Double, note: Note) = when {
        relaxedControls && note.swipe != null && abs(delta) <= .140 + EPSILON -> Judgement.PERFECT_PLUS
        relaxedControls && note.swipe != null && abs(delta) <= .200 + EPSILON -> Judgement.PERFECT
        abs(delta) <= TapGame.PERFECT_PLUS_WINDOW_SECONDS + EPSILON -> Judgement.PERFECT_PLUS
        abs(delta) <= TapGame.PERFECT_WINDOW_SECONDS + EPSILON -> Judgement.PERFECT
        abs(delta) <= headWindow(note) + EPSILON -> Judgement.GREAT
        else -> Judgement.MISS
    }

    fun swipe(pointerId: Int, direction: Swipe, time: Double, segment: Long): HitEvent? {
        val slot = acceptedPointer(pointerId, time, segment)
        if (slot < 0) return null
        val note = chart.notes.getOrNull(pointerNotes[slot]) ?: return null
        if (note.swipe == null) return null
        return finishSwipe(slot, direction == note.swipe && time - swipeStart[slot] <= swipeSeconds + EPSILON)
    }

    private fun finishSwipe(slot: Int, success: Boolean): HitEvent {
        val index = pointerNotes[slot]
        val note = chart.notes[index]
        val delta = swipeStart[slot] - note.timeSeconds
        val grade = if (success) timingGrade(delta, note) else Judgement.MISS
        resolve(headEndpoint[index], grade)
        pointerNotes[slot] = -1
        commitGroups()
        return HitEvent(index, note.lane, grade, delta)
    }

    /** False means stale/unknown; outside the assigned lane irreversibly breaks an unfinished hold. */
    fun move(pointerId: Int, insideAssignedLane: Boolean, songTimeSeconds: Double, segment: Long): Boolean {
        val slot = acceptedPointer(pointerId, songTimeSeconds, segment)
        if (slot < 0) return false
        if (!insideAssignedLane) breakBeforeEnd(slot, songTimeSeconds)
        return true
    }

    fun up(pointerId: Int, songTimeSeconds: Double, segment: Long): Boolean = release(pointerId, songTimeSeconds, segment)
    /**
     * A touch the system took back (palm rejection, a system gesture) is no hit, miss or release (task 3.1): the
     * pointer is forgotten, an owned hold stays held and an owned stroke waits for a new finger until its window ends.
     */
    fun cancel(pointerId: Int, songTimeSeconds: Double, segment: Long): Boolean {
        val slot = acceptedPointer(pointerId, songTimeSeconds, segment)
        if (slot < 0) return false
        // The clock may have passed the stroke's head while this finger owned it: advance leaves an owned head to the
        // stroke's own timer. Freed, it is an unjudged head like any other, so the expiry pass has to see it again;
        // otherwise nothing would ever judge it and the run could not end.
        if (chart.notes.getOrNull(pointerNotes[slot])?.swipe != null) headExpiryCursor = 0
        clearPointer(slot)
        return true
    }

    private fun release(pointerId: Int, time: Double, segment: Long): Boolean {
        val slot = acceptedPointer(pointerId, time, segment)
        if (slot < 0) return false
        breakBeforeEnd(slot, time)
        clearPointer(slot)
        return true
    }

    private fun acceptedPointer(pointerId: Int, time: Double, segment: Long): Int {
        validateInput(pointerId, time)
        if (!accepts(time, segment) || isFrozen) return -1
        val slot = pointerIds.indexOf(pointerId)
        if (slot < 0 || time < pointerTimes[slot]) return -1
        pointerTimes[slot] = time; latestInput = maxOf(latestInput, time)
        return slot
    }

    private fun breakBeforeEnd(slot: Int, time: Double) {
        val note = pointerNotes[slot]
        if (note >= 0 && chart.notes[note].swipe != null) {
            finishSwipe(slot, false)
        } else if (note >= 0 && time < holdCompletionAt(note)) {
            shortenHold(note, time); pointerNotes[slot] = -1
        }
    }

    // Apply a release once, in musical order even when another lane has uncommitted input.
    private fun shortenHold(note: Int, time: Double) {
        if (!viable[note]) return
        viable[note] = false
        earlyTails[tailEndpoint[note]] = true
        var group = nextGroup
        while (group < groupStarts.lastIndex && endpointTimes[groupStarts[group]] < time) group++
        if (group == nextGroup) dropTier() else tierLosses[group]++
    }

    private fun dropTier() {
        boostSteps = maxOf(0, (multiplier - 2) * TapGame.MULTIPLIER_STEP)
        combo = 0
    }

    /** Returns newly judged endpoints, never a render-time estimate. */
    var lastExpiredNote = -1; private set
    var lastCompletedHold = -1; private set

    fun advance(inputWatermarkSeconds: Double): Int {
        lastExpiredNote = -1
        lastCompletedHold = -1
        require(inputWatermarkSeconds.isFinite())
        if (isComplete || isFrozen || inputWatermarkSeconds <= watermark) return 0
        watermark = inputWatermarkSeconds
        val before = judgedEndpoints
        for (slot in pointerNotes.indices) {
            val note = chart.notes.getOrNull(pointerNotes[slot])
            if (note?.swipe != null && watermark - swipeStart[slot] > swipeSeconds + EPSILON) {
                lastExpiredNote = pointerNotes[slot]
                finishSwipe(slot, false)
            }
        }
        while (headExpiryCursor < totalNotes) {
            val note = expiryOrder[headExpiryCursor]
            if (outcomes[headEndpoint[note]] != PENDING) { headExpiryCursor++; continue }
            // Preserve the legacy subtraction/comparison, including its exact floating-point order.
            if (watermark - chart.notes[note].timeSeconds <= headWindow(chart.notes[note]) + EPSILON) break
            headExpiryCursor++
            if (note in pointerNotes) continue
            lastExpiredNote = note
            resolve(headEndpoint[note], Judgement.MISS); viable[note] = false
        }
        while (tailExpiryCursor < tailExpiryOrder.size) {
            val note = tailExpiryOrder[tailExpiryCursor]
            if (watermark < holdCompletionAt(note)) break
            tailExpiryCursor++
            val tail = tailEndpoint[note]
            val grade = when {
                viable[note] -> { lastCompletedHold = note; Judgement.PERFECT_PLUS }
                earlyTails[tail] -> Judgement.GREAT
                releasedTail(tail) -> { releasedTailCount++; Judgement.MISS }
                else -> { lastExpiredNote = note; Judgement.MISS }
            }
            resolve(tail, grade)
            viable[note] = false
            for (slot in pointerNotes.indices) if (pointerNotes[slot] == note) pointerNotes[slot] = -1
        }
        commitGroups()
        return judgedEndpoints - before
    }

    /** Caller precondition: native audio has stopped at t and all earlier input is delivered. */
    fun freeze(frozenTimeSeconds: Double): Long {
        require(frozenTimeSeconds.isFinite() && frozenTimeSeconds >= watermark && frozenTimeSeconds >= latestInput)
        check(!isComplete && !isFrozen && inputSegment < Long.MAX_VALUE)
        advance(frozenTimeSeconds)
        return freezeContacts(frozenTimeSeconds)
    }

    // After pause ACK and input drain, the transport still owns the scoring watermark.
    fun freezeContacts(time: Double): Long {
        check(!isComplete && !isFrozen)
        frozenTime = time
        isFrozen = true
        inputSegment++
        // A system/user pause is not a failed stroke. Its unjudged head is replayed
        // with a fresh pointer; all already resolved endpoints remain immutable.
        // A hold whose end the music had passed at [time] is over: the scoring clock, about 100 ms behind, judges that end
        // later without a new grip (review of 30. 11. 2026; it asked to grip a finished hold and broke it without one).
        for (i in needsRegrip.indices) needsRegrip[i] = isHoldViable(i) && holdCompletionAt(i) > time
        for (slot in pointerIds.indices) clearPointer(slot)
        return inputSegment
    }

    fun regrip(pointerId: Int, lane: Int, segment: Long): Boolean {
        require(pointerId >= 0 && lane in 0..2)
        if (!isFrozen || isComplete || segment != inputSegment || pointerIds.contains(pointerId)) return false
        val slot = pointerIds.indexOf(-1)
        if (slot < 0) return false
        val note = chart.notes.indices.firstOrNull { needsRegrip[it] && chart.notes[it].lane == lane } ?: return false
        if (pointerNotes.contains(note)) return false
        pointerIds[slot] = pointerId; pointerNotes[slot] = note; pointerTimes[slot] = frozenTime
        return true
    }

    /** A second pause discards touches acquired during the replay. The held notes still
     * get a fresh opportunity to be gripped at the next resume. */
    fun clearFrozenRegrips() {
        if (isFrozen) for (slot in pointerIds.indices) clearPointer(slot)
    }

    fun releaseRegrip(pointerId: Int, segment: Long): Boolean {
        require(pointerId >= 0)
        if (!isFrozen || isComplete || segment != inputSegment) return false
        val slot = pointerIds.indexOf(pointerId)
        if (slot < 0) return false
        clearPointer(slot)
        return true
    }

    fun resume() {
        check(isFrozen && !isComplete)
        for (note in needsRegrip.indices) {
            if (needsRegrip[note] && !pointerNotes.contains(note)) shortenHold(note, frozenTime)
            needsRegrip[note] = false
        }
        isFrozen = false
    }

    /** Begin input before every still-unjudged head, including a late head below the line.
     * Already scored notes are never restored. The transport handles its audible lead-in. */
    fun replayInputStart(): Double {
        check(isFrozen && !isComplete)
        val firstPending = chart.notes.indices.firstOrNull { outcomes[headEndpoint[it]] == PENDING }
            ?: return frozenTime
        return minOf(frozenTime, chart.notes[firstPending].timeSeconds - headWindow(chart.notes[firstPending]) - .040)
    }

    /** A new native playback segment may revisit pending heads without revisiting scores. */
    fun resumeAt(timeSeconds: Double) {
        check(isFrozen && !isComplete)
        require(timeSeconds.isFinite() && timeSeconds <= frozenTime)
        watermark = timeSeconds
        latestInput = timeSeconds
        // An owned stroke may already have crossed its head deadline before pause;
        // advance skipped it then. It is pending again and needs a fresh expiry pass.
        headExpiryCursor = 0
        for (slot in pointerIds.indices) if (pointerIds[slot] >= 0) pointerTimes[slot] = timeSeconds
        resume()
    }

    /** No implicit advance: unsealed tails become MISS, so finish cannot bypass input drainage. */
    fun finish(): HoldGameResult {
        if (!isComplete) {
            for (endpoint in outcomes.indices) if (outcomes[endpoint] == PENDING) {
                if (releasedTail(endpoint)) releasedTailCount++
                resolve(endpoint, Judgement.MISS)
            }
            viable.fill(false); needsRegrip.fill(false)
            for (slot in pointerIds.indices) clearPointer(slot)
            commitGroups(); isComplete = true; isFrozen = false
        }
        return snapshot()
    }

    fun snapshot(): HoldGameResult = HoldGameResult(score, accuracyPercent, maxCombo,
        if (!isComplete || totalJudgements == 0) Medal.NONE else if (currentRules) chart.difficulty.medalAt(chart.difficulty.points(score)) else Medal.legacy(score),
        perfectPlusCount, perfectCount, greatCount, missCount, strayTapCount, totalNotes, totalJudgements, isComplete)

    private fun judgement(endpoint: Int): Judgement? = outcomes[endpoint].let { if (it == PENDING) null else Judgement.entries[it] }
    private fun clearPointer(slot: Int) { pointerIds[slot] = -1; pointerNotes[slot] = -1 }
    private fun accepts(time: Double, segment: Long) = !isComplete && segment == inputSegment && time >= watermark
    private fun validateInput(pointerId: Int, time: Double) { require(pointerId >= 0 && time.isFinite()) }
    private fun stray(time: Double) { if (time >= 0 && strayTapCount < Int.MAX_VALUE) strayTapCount++ }
    private fun resolve(endpoint: Int, grade: Judgement) {
        check(outcomes[endpoint] == PENDING)
        outcomes[endpoint] = grade.ordinal; judgedEndpoints++; timingUnits += grade.accuracyUnits
        when (grade) {
            Judgement.PERFECT_PLUS -> perfectPlusCount++
            Judgement.PERFECT -> perfectCount++
            Judgement.GREAT -> greatCount++
            Judgement.MISS -> missCount++
        }
    }
    /** v6: [endpoint] ends a hold whose head was missed; that mistake already broke the combo once. */
    private fun releasedTail(endpoint: Int): Boolean {
        if (!releasedTails) return false
        val note = tailNote[endpoint]
        return note >= 0 && outcomes[headEndpoint[note]] == Judgement.MISS.ordinal
    }
    private fun commitGroups() {
        while (nextGroup + 1 < groupStarts.size) {
            val start = groupStarts[nextGroup]; val end = groupStarts[nextGroup + 1]
            for (endpoint in start until end) if (outcomes[endpoint] == PENDING) return
            val factor = multiplier
            var missed = false
            var inaccurate = false
            var hits = 0
            for (endpoint in start until end) {
                val grade = Judgement.entries[outcomes[endpoint]]
                weightedUnits += grade.accuracyUnits.toLong() * factor
                if (grade == Judgement.MISS) { if (!releasedTail(endpoint)) missed = true }
                else if (!earlyTails[endpoint]) {
                    hits++
                    if (modernGrades && grade == Judgement.GREAT) inaccurate = true
                }
            }
            when {
                missed -> { combo = 0; boostSteps = 0 }
                inaccurate -> dropTier()
                else -> {
                    combo += hits
                    boostSteps = min((TapGame.MAX_MULTIPLIER - 1) * TapGame.MULTIPLIER_STEP, boostSteps + hits)
                }
            }
            maxCombo = maxOf(maxCombo, combo)
            nextGroup++
            repeat(tierLosses[nextGroup]) { dropTier() }
        }
    }

    companion object {
        private const val SWIPE_HEAD_WINDOW = .185
        const val HOLD_SCORING_VERSION = "tap-hold-auto-score-v2"
        private const val PENDING = -1
        private const val EPSILON = 1e-9
        /** The newest scoring rules, used by the current mapper version. */
        const val CURRENT_SCORING_VERSION = "tile-gesture-score-v6"

        /**
         * Scoring rules per mapper version. Records are keyed by them, so a released mapper version keeps its rules
         * forever, and the current mapper version always gets the newest rules (ScoringVersionsTest guards both).
         */
        fun scoringVersionFor(chart: Chart): String = when {
            // The owner's choice of 30. 11. 2026: every map that had v5 plays by v6 (a missed hold breaks the combo once);
            // their v5 records stay the best until beaten (ScoreStore.identities).
            chart.algorithmVersion == ChartGenerator.ALGORITHM_VERSION -> CURRENT_SCORING_VERSION
            // Release L (0.31.0-dev) froze sung-phrases-v27 with these rules.
            chart.algorithmVersion == ChartGenerator.SUNG_PHRASES_VERSION -> "tile-gesture-score-v6"
            // Release H (0.27.0-dev) froze mixed-support-v26 with these rules.
            chart.algorithmVersion == ChartGenerator.MIXED_SUPPORT_VERSION -> "tile-gesture-score-v6"
            // Release G (0.26.0-dev) froze tempo-figures-v25 with these rules.
            chart.algorithmVersion == ChartGenerator.TEMPO_FIGURES_VERSION -> "tile-gesture-score-v6"
            // Release F (0.25.0-dev) froze fill-span-v24 with these rules.
            chart.algorithmVersion == ChartGenerator.FILL_SPAN_VERSION -> "tile-gesture-score-v6"
            // Release E (0.24.0-dev) froze metric-levels-v23 with these rules.
            chart.algorithmVersion == ChartGenerator.METRIC_LEVELS_VERSION -> "tile-gesture-score-v6"
            // Release D (0.23.0-dev) froze music-lanes-v22 with these rules.
            chart.algorithmVersion == ChartGenerator.MUSIC_LANES_VERSION -> "tile-gesture-score-v6"
            // Release C (0.22.0-dev) froze part-stages-v21 with these rules.
            chart.algorithmVersion == ChartGenerator.PART_STAGES_VERSION -> "tile-gesture-score-v6"
            // Release B (0.21.0-dev) froze content-seeds-v20 with these rules.
            chart.algorithmVersion == ChartGenerator.CONTENT_SEEDS_VERSION -> "tile-gesture-score-v6"
            chart.algorithmVersion == ChartGenerator.EXPRESSIVE_TIERS_VERSION -> "tile-gesture-score-v6"
            chart.algorithmVersion in setOf(ChartGenerator.GROUNDED_BASS_VERSION, ChartGenerator.RESILIENT_VERSION, ChartGenerator.EXPRESSIVE_RUNS_VERSION, ChartGenerator.LOCAL_GROOVES_VERSION, ChartGenerator.RHYTHMIC_HANDS_VERSION, ChartGenerator.AUDIBLE_VERSION, ChartGenerator.ARTICULATED_VERSION, ChartGenerator.BALANCED_VERSION, ChartGenerator.ACCENT_VERSION) -> "tile-gesture-score-v4"
            chart.algorithmVersion == ChartGenerator.PERCUSSION_VERSION -> "tile-gesture-score-v3"
            chart.algorithmVersion == ChartGenerator.FIRST_GESTURE_VERSION || chart.algorithmVersion == ChartGenerator.THUMB_PHRASES_VERSION || chart.notes.any { it.swipe != null } -> "tile-gesture-score-v2"
            chart.notes.any { it.endTimeSeconds != null } -> HOLD_SCORING_VERSION
            else -> TapGame.SCORING_VERSION
        }
        private fun multiplierFor(combo: Int) = 1 + min(TapGame.MAX_MULTIPLIER - 1, combo / TapGame.MULTIPLIER_STEP)

        /** Playable structure of a saved chart; the rules live in [ChartInvariants.structure]. */
        fun validateChart(chart: Chart) {
            ChartInvariants.structure(chart).firstOrNull()?.let { throw IllegalArgumentException(it.toString()) }
        }
    }
}
