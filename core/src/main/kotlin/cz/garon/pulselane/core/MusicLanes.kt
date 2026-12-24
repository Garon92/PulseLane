package cz.garon.pulselane.core

/**
 * Task 6.5: the lane the music asks for at each note, before comfort; a function of the analysis, not of the PCM's
 * fingerprint. A note sounds like the primary onset at its time (within [NEAR]), or else like the layer that has an event
 * there. A low strike (a kick) goes to one side and a middle strike (a snare) to the other for four bars at a time: left
 * and right in the song's first four bars and every other four after them, the other way round in the rest (counted on
 * the song's own bars, so a phrase of four bars keeps its sides and a passage played again eight bars later turns the
 * same way), so kicks, which outnumber snares, do not crowd one lane. Without bars they stay left and right. A high strike (hi-hats, fills) goes to the centre while the centre has less than a third of the
 * phrase's notes so far, otherwise to the side the phrase has used less. A middle
 * strike on a pitched melody event follows the melody instead: the phrase's first such note takes the lane of its pitch
 * among the phrase's melody (the lowest quarter left, the highest quarter right), a rising note moves one lane right, a falling one
 * left, a repeated tone stays. A held tone ([HeldTones]) keeps its lane while it rings: a note inside it takes the next
 * lane instead, so the tone can be held. Phrases are those of [PhraseRests] (without bars the song is one phrase).
 * The explicit variant changes the arrangement within these rules: an odd one swaps left and right, and in variants 2
 * and 3 high strikes alternate the sides first and take the centre while the sides have two thirds. Comfort comes
 * after this: the generator moves a lane its thumb cannot reach in time.
 */
internal object MusicLanes {
    const val NEAR = .03

    /**
     * Task 6.6: how much each voice cares about its lane, for the planner ([LanePlanner]): a drum strike keeps its side, a
     * melody note its direction, a hi-hat goes wherever comfort wants it.
     */
    private enum class Voice(val weight: Double) { LOW(1.0), MID(1.0), HIGH(.3), MELODY(.6) }

    /**
     * The music's wish at each note: the [lanes] it asks for, how much it cares ([weights]) and the lane of a ringing held
     * tone it should leave free ([avoid], -1 for none).
     */
    class Desire(val lanes: IntArray, val weights: DoubleArray, val avoid: IntArray)

    /** The desired lane of each of the sorted distinct note [times] for the explicit [variant]. */
    fun of(times: List<Double>, analysis: AudioAnalysis, variant: Int = 0): IntArray = desire(times, analysis, variant).lanes

    /** The music's wish for each of the sorted distinct note [times] for the explicit [variant]. */
    fun desire(times: List<Double>, analysis: AudioAnalysis, variant: Int = 0): Desire {
        val out = IntArray(times.size) { 1 }
        val weights = DoubleArray(times.size) { Voice.HIGH.weight }
        val avoid = IntArray(times.size) { -1 }
        if (times.isEmpty()) return Desire(out, weights, avoid)
        val mirrored = Math.floorMod(variant, 2) == 1
        val sidesFirst = Math.floorMod(variant / 2, 2) == 1
        val held = HeldTones.of(analysis)
        val primary = analysis.onsets.sortedBy { it.timeSeconds }
        val bass = analysis.bass.map { it.timeSeconds }.sorted()
        val percussion = analysis.percussion.map { it.timeSeconds }.sorted()
        val melody = analysis.melody.filter { it.sound?.pitch != null }.sortedBy { it.timeSeconds }
        val primaryTimes = primary.map { it.timeSeconds }
        val melodyTimes = melody.map { it.timeSeconds }
        fun nearest(sorted: List<Double>, time: Double): Int {
            val k = sorted.binarySearch(time).let { if (it < 0) -it - 1 else it }
            val best = listOf(k - 1, k).filter { it in sorted.indices }.minByOrNull { kotlin.math.abs(sorted[it] - time) } ?: return -1
            return if (kotlin.math.abs(sorted[best] - time) <= NEAR) best else -1
        }
        fun voice(time: Double): Voice {
            val m = nearest(melodyTimes, time)
            val p = nearest(primaryTimes, time)
            val role = if (p >= 0) primary[p].sound?.role else null
            return when {
                role == StrikeRole.LOW -> Voice.LOW
                role == StrikeRole.HIGH -> Voice.HIGH
                m >= 0 && (role == StrikeRole.MID || p < 0) -> Voice.MELODY
                role == StrikeRole.MID -> Voice.MID
                nearest(bass, time) >= 0 -> Voice.LOW
                nearest(percussion, time) >= 0 -> Voice.HIGH
                else -> Voice.HIGH
            }
        }

        val starts = PhraseRests.context(analysis)?.phrases.orEmpty()
        val bounds = listOf(Double.NEGATIVE_INFINITY) + starts + Double.POSITIVE_INFINITY
        val bars = analysis.bars.map { it.timeSeconds }.sorted()
        // The block of four bars a time lies in (bars before the first count as the first block).
        fun block(time: Double): Int = maxOf(0, bars.binarySearch(time).let { if (it < 0) -it - 2 else it }) / 4
        var phrase = 0
        var notes = 0
        val counts = IntArray(3)
        var kickSide = 0
        var lastLane = -1
        var melodyLane = -1
        var melodyPitch = 0.0
        var pitches = emptyList<Double>()
        var heldLane = -1
        var heldUntil = Double.NEGATIVE_INFINITY
        fun lessUsedSide() = when {
            counts[0] < counts[2] -> 0
            counts[2] < counts[0] -> 2
            else -> if (lastLane == 0) 2 else 0
        }
        for ((i, time) in times.withIndex()) {
            if (i == 0 || time >= bounds[phrase + 1]) {
                while (time >= bounds[phrase + 1]) phrase++
                notes = 0; counts.fill(0); melodyLane = -1
                pitches = melody.filter { it.timeSeconds >= bounds[phrase] && it.timeSeconds < bounds[phrase + 1] }.map { it.sound!!.pitch!! }.sorted()
            }
            val voice = voice(time)
            kickSide = if (block(time) % 2 == 0) 0 else 2
            var pitch = 0.0
            var lane = when (voice) {
                Voice.LOW -> kickSide
                Voice.MID -> 2 - kickSide
                Voice.HIGH -> if (sidesFirst) { if ((counts[0] + counts[2]) * 3 < 2 * (notes + 1)) lessUsedSide() else 1 }
                    else if (counts[1] * 3 < notes + 1) 1 else lessUsedSide()
                Voice.MELODY -> {
                    pitch = melody[nearest(melodyTimes, time)].sound!!.pitch!!
                    if (melodyLane < 0) {
                        // 0 for the phrase's lowest pitch, 1 for its highest.
                        val rank = if (pitches.size < 2) .5 else pitches.count { it < pitch }.toDouble() / (pitches.size - 1)
                        if (rank < .25) 0 else if (rank <= .75) 1 else 2
                    } else when {
                        pitch - melodyPitch >= OnsetSound.SAME_PITCH -> minOf(2, melodyLane + 1)
                        melodyPitch - pitch >= OnsetSound.SAME_PITCH -> maxOf(0, melodyLane - 1)
                        else -> melodyLane
                    }
                }
            }
            // A ringing held tone keeps its lane: the next lane takes this note (towards the centre, from it the less used side).
            val ringing = time < heldUntil - 1e-9
            if (ringing && lane == heldLane) lane = if (lane == 1) lessUsedSide() else 1
            if (ringing) avoid[i] = if (mirrored) 2 - heldLane else heldLane
            weights[i] = voice.weight
            held.ringAt(time)?.takeIf { it >= HeldTones.MIN_RING }?.let { heldLane = lane; heldUntil = time + it }
            if (voice == Voice.MELODY) { melodyLane = lane; melodyPitch = pitch }
            counts[lane]++
            notes++
            lastLane = lane
            out[i] = if (mirrored) 2 - lane else lane
        }
        return Desire(out, weights, avoid)
    }
}
