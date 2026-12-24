package cz.garon.pulselane.core

enum class Difficulty(val scoreLimit: Int) {
    EASY(25_000), NORMAL(50_000), HARD(75_000), EXTREME(100_000);

    /** Sessions and archived records use the same million-unit accuracy scale. */
    fun points(normalized: Int): Int = if (normalized >= TapGame.MAX_SCORE) scoreLimit else
        ((normalized.coerceIn(0, TapGame.MAX_SCORE).toLong() * scoreLimit + TapGame.MAX_SCORE / 2) / TapGame.MAX_SCORE).toInt().coerceAtMost(scoreLimit - 1)
    fun starThresholds(): List<Int> {
        val percents = if (this <= NORMAL) listOf(0, 20, 35, 70, 95) else listOf(0, 20, 50, 80, 95)
        return percents.map { scoreLimit * it / 100 }
    }

    val medalThresholds = listOf(
        scoreLimit * 97 / 100 to Medal.GOLD,
        scoreLimit * 98 / 100 to Medal.PLATINUM,
        scoreLimit * 99 / 100 to Medal.DIAMOND,
        scoreLimit to Medal.DIAMOND_PERFECT,
    )
    fun medalAt(points: Int): Medal = medalThresholds.lastOrNull { points >= it.first }?.second ?: Medal.NONE
}

data class Onset(val timeSeconds: Double, val strength: Double, val definition: Double? = null, val recurringStrike: Boolean = false,
                 /** Task 6.1: what the onset sounds like; null when unknown or when nothing rose. */
                 val sound: OnsetSound? = null)

/**
 * Task 6.1: what an onset sounds like, in rounded values so they are exact in the stored analysis. [low], [mid] and [high]
 * are the shares of its rise of spectral magnitude in the low (below 250 Hz), middle (250-3000 Hz) and high (3 kHz and
 * up) bands, in hundredths, summing to about 1. [decaySeconds] is how long the band that rose most stays above half its
 * rise, from the onset, in hundredths and at most [MAX_DECAY]. [pitch] is the centre of the rise over the quarter-octave
 * bands from 45 Hz (0) to 2.6 kHz (23), in tenths, or null when none of them rose.
 */
data class OnsetSound(val low: Double, val mid: Double, val high: Double, val decaySeconds: Double, val pitch: Double?) {
    /** The kind of strike the rise sounds like: low like a kick drum, high like a hi-hat, otherwise middle like a snare. */
    val role: StrikeRole get() = StrikeRole.of(low, high)

    /** The coarse move of pitch from [previous], an earlier event of the same layer; null when either pitch is unknown. */
    fun move(previous: OnsetSound?): PitchMove? {
        val from = previous?.pitch ?: return null
        val to = pitch ?: return null
        return when {
            to - from >= SAME_PITCH -> PitchMove.UP
            from - to >= SAME_PITCH -> PitchMove.DOWN
            else -> PitchMove.SAME
        }
    }

    companion object {
        const val LOW_ROLE = .5
        const val HIGH_ROLE = .45
        /** Half a quarter-octave band, a semitone and a half. */
        const val SAME_PITCH = .5
        const val MAX_DECAY = 4.0
    }
}

/** Task 6.1: a strike's role by its bands, like a kick drum (LOW), a snare (MID) or a hi-hat (HIGH). */
enum class StrikeRole {
    LOW, MID, HIGH;

    companion object {
        /** The role of a rise with these shares of the low and high bands (see [OnsetSound]). */
        fun of(low: Double, high: Double): StrikeRole = when {
            low >= OnsetSound.LOW_ROLE -> LOW
            high >= OnsetSound.HIGH_ROLE -> HIGH
            else -> MID
        }
    }
}

/** Task 6.1: the coarse move of pitch between two events of a layer. */
enum class PitchMove { UP, DOWN, SAME }

data class BoundaryCandidate(val timeSeconds: Double, val strength: Double)

/** An alternative metrical interpretation, not a second simultaneous beat track. */
data class TempoCandidate(val bpm: Double, val gridDivision: Int, val confidence: Double)

/**
 * A constant periodic grid, the densest regular one the onsets fit. phaseSeconds is in [0, 60 / bpm / gridDivision),
 * so it identifies a subdivision phase, not a beat or a bar; the beats and their level are the tracked beats of the
 * analysis (task 4.6). Confidence measures periodic evidence; it is not a calibrated probability.
 */
data class TempoEstimate(
    val bpm: Double,
    val phaseSeconds: Double,
    val gridDivision: Int,
    val confidence: Double,
    val octaveAmbiguous: Boolean,
    val alternatives: List<TempoCandidate>,
)

data class AudioAnalysis(
    val durationSeconds: Double,
    val fingerprint: String,
    val sampleRate: Int,
    val estimatedBpm: Double?,
    val onsets: List<Onset>,
    val boundaryCandidates: List<BoundaryCandidate>,
    // Missing fields in older stored analyses mean legacy/unknown, never high confidence.
    val analysisVersion: String = "onset-analysis-v1",
    val tempo: TempoEstimate? = null,
    val energyDb: List<Int> = emptyList(), // RMS in 50 ms bins, dBFS floored at -96.
    val percussion: List<Onset> = emptyList(), // Subdivision attacks corroborated between primary onsets.
    val bass: List<Onset> = emptyList(),
    val melody: List<Onset> = emptyList(),
    val window: SongWindow? = null,
    val playableFloorDb: Int? = null,
    val beats: List<Beat> = emptyList(), // Task 4.6: tracked beats, see BeatTracker.trackLevel.
    val bars: List<Bar> = emptyList(), // Task 5.1: the beats that start a bar, see DownbeatTracker.
    val parts: List<SongPart> = emptyList(), // Task 5.2: the song's parts, see SongStructure.
    val singing: List<SungStretch> = emptyList(), // Mapper v27: where a voice sounds, see Singing.
    val syllables: List<Onset> = emptyList(), // Mapper v27: where its syllables start; strength is the network's confidence.
)

/** Task 4.6: one tracked beat; confidence is the share of the beats around it that land on an attack. */
data class Beat(val timeSeconds: Double, val confidence: Double)

/**
 * Task 5.1: a tracked beat that starts a bar. Confidence is the lead of the chosen bar phase over the next best one in
 * its stretch of beats (0 when the stretch shows no preference), so every bar of a stretch shares it.
 */
data class Bar(val timeSeconds: Double, val confidence: Double)

/** Task 5.2: a part of the song, [bars] bars from [startSeconds] to [endSeconds]; parts with the same [label] repeat. */
data class SongPart(val startSeconds: Double, val endSeconds: Double, val bars: Int, val label: Int)

/** index is zero based; the last stage ends exactly at the audio duration. */
data class Stage(val index: Int, val startSeconds: Double, val endSeconds: Double)

enum class Swipe { LEFT, RIGHT, UP, DOWN }

/** A thumb may arc diagonally into the indicated direction. Reject clear wrong strokes
 * only after more travel, so a few initial pixels do not lock in a mistaken direction. */
fun swipeDirection(expected: Swipe, dx: Float, dy: Float, slop: Float): Swipe? {
    val horizontal = expected == Swipe.LEFT || expected == Swipe.RIGHT
    val along = when (expected) { Swipe.LEFT -> -dx; Swipe.RIGHT -> dx; Swipe.UP -> -dy; Swipe.DOWN -> dy }
    val cross = kotlin.math.abs(if (horizontal) dy else dx)
    if (along >= slop && along >= cross * .48f) return expected
    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) < slop * 3.0f) return null
    return if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
        if (dx < 0) Swipe.LEFT else Swipe.RIGHT
    } else if (dy < 0) Swipe.UP else Swipe.DOWN
}

data class Note(val timeSeconds: Double, val lane: Int, val stage: Int, val endTimeSeconds: Double? = null, val swipe: Swipe? = null)

data class Chart(
    val durationSeconds: Double,
    val difficulty: Difficulty,
    val fingerprint: String,
    val algorithmVersion: String,
    val variant: Int,
    val estimatedBpm: Double?,
    val stages: List<Stage>,
    val notes: List<Note>,
    val window: SongWindow? = null,
    val scrollPace: Double? = null,
) {
    val playingDuration: Double get() = window?.let { it.end - it.start } ?: durationSeconds
    /** A stable serialization useful for saved charts, reproducibility checks and diffs. */
    fun toCanonicalJson(): String = buildString {
        append("{\"algorithmVersion\":\"").append(algorithmVersion)
        append("\",\"fingerprint\":\"").append(fingerprint)
        append("\",\"difficulty\":\"").append(difficulty.name)
        append("\",\"variant\":").append(variant)
        append(",\"durationSeconds\":").append(durationSeconds)
        append(",\"estimatedBpm\":").append(estimatedBpm ?: "null")
        window?.let { append(",\"playStart\":").append(it.start).append(",\"playEnd\":").append(it.end) }
        scrollPace?.let { append(",\"scrollPace\":").append(it) }
        append(",\"stages\":[")
        stages.forEachIndexed { i, stage ->
            if (i > 0) append(',')
            append("{\"index\":").append(stage.index)
            append(",\"startSeconds\":").append(stage.startSeconds)
            append(",\"endSeconds\":").append(stage.endSeconds).append('}')
        }
        append("],\"notes\":[")
        notes.forEachIndexed { i, note ->
            if (i > 0) append(',')
            append("{\"timeSeconds\":").append(note.timeSeconds)
            append(",\"lane\":").append(note.lane)
            append(",\"stage\":").append(note.stage)
            note.endTimeSeconds?.let { append(",\"endTimeSeconds\":").append(it) }
            note.swipe?.let { append(",\"swipe\":\"").append(it.name).append('"') }
            append('}')
        }
        append("]}")
    }
}
