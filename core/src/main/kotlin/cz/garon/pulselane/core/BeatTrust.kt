package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round

/**
 * Task 4.6: the one rule for trusting the tempo. A tracked beat is trusted when its confidence is at least
 * [CONFIDENT], that is three of four beats around it land on an attack. Time inside a beat whose both ends are
 * trusted has that beat's length as its local beat; the song has a typical beat, the median length of its trusted
 * beats (averaged over [SPAN] beats), when at least [SHARE] of its beats and at least [MIN_TRUSTED] beats are trusted.
 *
 * An analysis from before the tracked beats (format v1, tests) keeps the old rule: its constant tempo when the
 * estimate's confidence is at least [LEGACY_CONFIDENCE].
 */
object BeatTrust {
    const val CONFIDENT = .75
    const val SHARE = .5
    const val MIN_TRUSTED = 16
    /** The typical beat averages spans of this many trusted beats, so the onsets' jitter of a few ms cancels out. */
    private const val SPAN = 8
    private const val LEGACY_CONFIDENCE = .65
    /** An attack this close to a subdivision of its beat is on the pulse. */
    private const val PULSE = .027

    /**
     * The period [PhrasePulse] folds into its range: the median length of all tracked beats, trusted or not (that
     * preference checks its own phase locally), else the estimate's beat for an analysis without tracked beats.
     */
    fun pulsePeriod(analysis: AudioAnalysis): Double? {
        val lengths = analysis.beats.zipWithNext { a, b -> b.timeSeconds - a.timeSeconds }.sorted()
        if (lengths.isNotEmpty()) return lengths[lengths.size / 2]
        return analysis.tempo?.takeIf { analysis.beats.isEmpty() && it.bpm in 40.0..260.0 }?.let { 60.0 / it.bpm }
    }

    /** The median length of the trusted beats, or null when the song's beats are not trusted. */
    fun typicalBeat(analysis: AudioAnalysis): Double? =
        if (analysis.beats.isEmpty()) legacy(analysis)?.let { 60.0 / it.bpm } else typicalBeat(analysis.beats)

    /** The tempo of the typical beat, rounded to 0.01 BPM: what the analysis publishes as its estimated tempo. */
    fun typicalBpm(beats: List<Beat>): Double? = typicalBeat(beats)?.let { round(6000 / it) / 100 }

    private fun typicalBeat(beats: List<Beat>): Double? {
        val trusted = beats.count { it.confidence >= CONFIDENT }
        if (trusted < MIN_TRUSTED || trusted < SHARE * beats.size) return null
        for (span in intArrayOf(SPAN, 1)) {
            val lengths = (0 until beats.size - span).filter { i -> (i..i + span).all { beats[it].confidence >= CONFIDENT } }
                .map { i -> (beats[i + span].timeSeconds - beats[i].timeSeconds) / span }.sorted()
            if (lengths.isNotEmpty()) return lengths[lengths.size / 2]
        }
        return null
    }

    /** The tempo a chart publishes (the game's return after a pause counts in its beats): the typical beat's. */
    fun chartBpm(analysis: AudioAnalysis): Double? =
        if (analysis.beats.isEmpty()) analysis.estimatedBpm else typicalBpm(analysis.beats)

    /** The length of the trusted beat that contains [time], or null there. */
    fun beatAt(analysis: AudioAnalysis, time: Double): Double? {
        val beats = analysis.beats
        if (beats.isEmpty()) return typicalBeat(analysis)
        val k = trustedBeat(beats, time)
        return if (k < 0) null else beats[k + 1].timeSeconds - beats[k].timeSeconds
    }

    /** Whether [time] lies within [PULSE] of a subdivision of its trusted beat, as fine as the tempo grid's half step. */
    fun onPulse(analysis: AudioAnalysis, time: Double): Boolean {
        val tempo = analysis.tempo ?: return false
        if (analysis.beats.isEmpty()) return legacy(analysis) != null && AudioAnalyzer.gridDistance(time, tempo) <= PULSE
        return onPulse(analysis.beats, tempo, time)
    }

    /** [onPulse] for tracked [beats] of the tempo estimate [tempo], before the analysis is complete. */
    fun onPulse(beats: List<Beat>, tempo: TempoEstimate?, time: Double): Boolean {
        if (tempo == null || !(tempo.bpm > 0 && tempo.gridDivision > 0)) return false
        val k = trustedBeat(beats, time)
        if (k < 0) return false
        val length = beats[k + 1].timeSeconds - beats[k].timeSeconds
        val step = length / max(1, round(length / (60.0 / tempo.bpm / tempo.gridDivision / 2)).toInt())
        val offset = time - beats[k].timeSeconds
        return abs(offset - round(offset / step) * step) <= PULSE
    }

    /** Index k of the beat [k, k + 1] that contains [time] when both its ends are trusted, else -1. */
    private fun trustedBeat(beats: List<Beat>, time: Double): Int {
        val found = beats.binarySearchBy(time) { it.timeSeconds }
        val k = if (found >= 0) found else -found - 2
        if (k < 0 || k >= beats.size - 1) return -1
        return if (beats[k].confidence >= CONFIDENT && beats[k + 1].confidence >= CONFIDENT) k else -1
    }

    private fun legacy(analysis: AudioAnalysis): TempoEstimate? =
        analysis.tempo?.takeIf { it.confidence >= LEGACY_CONFIDENCE && it.bpm > 0 && it.gridDivision > 0 }
}
