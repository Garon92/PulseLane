package cz.garon.pulselane.core

import kotlin.math.max
import kotlin.math.min

/** Mapper v27: a stretch of the song where a voice sounds ([Singing]). */
data class SungStretch(val startSeconds: Double, val endSeconds: Double)

/**
 * Mapper v27: where the song is sung and where its syllables start, from the curves of [VocalNet]. A syllable's time is where
 * its vowel comes in, its strength how sure the network is; also doubtful ones are kept, because a doubtful syllable still
 * says more than none.
 */
internal object Singing {
    /** A voice is taken as sounding from this confidence on, and as going on until it falls below the second. */
    private const val VOICE_ON = .60f
    private const val VOICE_OFF = .35f
    /** A shorter silence between two stretches is a breath; a shorter stretch is an ad-lib or a mistake. */
    private const val BREATH_SECONDS = .40
    private const val SHORTEST_SECONDS = .80
    /** The least confidence of a stored syllable, and the least distance between two. */
    private const val SYLLABLE = .15f
    private const val SYLLABLE_GAP = .085
    /** A syllable may start this long before the voice is taken as sounding. */
    private const val LEAD_SECONDS = .10

    /**
     * A lead synthesizer or a piano can pass for a voice, but the network is less sure of it: a stretch counts as sung from
     * this mean confidence in the voice and this mean confidence in the surer half of its syllables.
     */
    private const val STRETCH_VOICE = .80
    private const val STRETCH_SYLLABLES = .50

    class Layer(val stretches: List<SungStretch>, val syllables: List<Onset>)

    fun of(curves: VocalNet.Curves, frameSeconds: Double, duration: Double): Layer {
        val stretches = mutableListOf<SungStretch>()
        val syllables = mutableListOf<Onset>()
        for (stretch in stretches(curves.voice, frameSeconds, duration)) {
            val from = (stretch.startSeconds / frameSeconds).toInt()
            val to = min(curves.voice.size, (stretch.endSeconds / frameSeconds).toInt())
            var voice = 0.0
            for (i in from until to) voice += curves.voice[i]
            if (voice < STRETCH_VOICE * (to - from)) continue
            val own = syllables(curves.start, stretch, frameSeconds, duration)
            val surer = own.map { it.strength }.sortedDescending().take(max(1, own.size / 2))
            if (surer.sum() < STRETCH_SYLLABLES * surer.size || surer.isEmpty()) continue
            stretches += stretch
            syllables += own
        }
        return Layer(stretches, syllables)
    }

    private fun stretches(voice: FloatArray, step: Double, duration: Double): List<SungStretch> {
        val found = mutableListOf<SungStretch>()
        var first = -1
        for (i in 0..voice.size) {
            val value = if (i < voice.size) voice[i] else 0f
            if (first < 0 && value >= VOICE_ON) {
                // Back to where the voice came in, below the level that proved it.
                first = i
                while (first > 0 && voice[first - 1] >= VOICE_OFF) first--
            } else if (first >= 0 && value < VOICE_OFF) {
                val start = first * step
                val end = min(duration, i * step)
                val last = found.lastOrNull()
                if (last != null && start - last.endSeconds < BREATH_SECONDS) found[found.lastIndex] = last.copy(endSeconds = end)
                else found += SungStretch(start, end)
                first = -1
            }
        }
        return found.filter { it.endSeconds - it.startSeconds >= SHORTEST_SECONDS }
            .map { SungStretch(rounded(it.startSeconds), rounded(it.endSeconds)) }
    }

    private fun syllables(start: FloatArray, stretch: SungStretch, step: Double, duration: Double): List<Onset> {
        val found = mutableListOf<Onset>()
        val from = max(1, ((stretch.startSeconds - LEAD_SECONDS) / step).toInt())
        val to = min(start.size - 2, (stretch.endSeconds / step).toInt())
        for (i in from..to) {
            val value = start[i]
            if (value < SYLLABLE || value < start[i - 1] || value <= start[i + 1]) continue
            val before = start[i - 1].toDouble()
            val after = start[i + 1].toDouble()
            // The top of the parabola through the peak and its neighbours: the time between the frames.
            val time = rounded(((i + .5 * (before - after) / (before - 2 * value + after)) * step).coerceIn(0.0, duration))
            val syllable = Onset(time, rounded(value.toDouble()))
            val last = found.lastOrNull()
            if (last == null || time - last.timeSeconds >= SYLLABLE_GAP) found += syllable
            else if (syllable.strength > last.strength) found[found.lastIndex] = syllable
        }
        return found
    }

    /** Thousandths: a note's own resolution, and short exact numbers in the stored analysis. */
    private fun rounded(value: Double): Double = Math.round(value * 1000) / 1000.0
}

/**
 * Mapper v27: what the singing says about a note at a time. A player follows the words where somebody sings, so a note belongs
 * on the start of a syllable; one inside a held syllable reads as out of rhythm even on a beat.
 */
internal class SungRhythm(analysis: AudioAnalysis) {
    private val starts = analysis.singing.map { it.startSeconds }.toDoubleArray()
    private val ends = analysis.singing.map { it.endSeconds }.toDoubleArray()
    private val syllables = analysis.syllables.sortedBy { it.timeSeconds }
    private val times = syllables.map { it.timeSeconds }.toDoubleArray()

    /**
     * How sure it is that a syllable starts with a note at [time], 0 inside a held one; null where nobody sings. The note may
     * lie [EARLY] before the vowel (its consonant sounds already, and singers land a little behind the beat) or [LATE] after.
     */
    fun at(time: Double): Double? {
        val stretch = lowerBound(starts, time + LEAD + 1e-9) - 1
        if (stretch < 0 || time > ends[stretch]) return null
        var best = 0.0
        var k = lowerBound(times, time - LATE - 1e-9)
        while (k < times.size && times[k] <= time + EARLY + 1e-9) best = max(best, syllables[k++].strength)
        return best
    }

    /** How much the singing changes the weight of an attack heard with the syllable confidence [sung] ([at]). */
    fun weight(sung: Double?): Double = if (sung == null) 1.0 else HELD + (SYLLABLE - HELD) * min(1.0, sung / FULL)

    /** Whether a syllable surely starts there, or surely none does. */
    fun starts(sung: Double?): Boolean = sung != null && sung >= SURE
    fun held(sung: Double?): Boolean = sung != null && sung < DOUBT

    /**
     * The sure syllables none of [attacks] lies on, as attacks of their own: at the time of a bass or melody event heard with
     * the syllable where there is one ([events]), else at the vowel. Where not even a hat ([hats]) sounds with it, the network
     * is wrong more often at the same confidence, so a syllable on its own has to be all but certain.
     *
     * A heavier level often has a hat or a bass note beside a syllable that a [lighter] one plays; the syllable is an attack
     * there too, so that the heavier level keeps the note.
     */
    fun missing(attacks: List<Onset>, events: List<Onset>, hats: List<Onset>, lighter: List<Double> = emptyList()): List<Onset> {
        val taken = attacks.map { it.timeSeconds }.toDoubleArray().apply { sort() }
        val played = lighter.toDoubleArray().apply { sort() }
        val beside = hats.map { it.timeSeconds }.toDoubleArray().apply { sort() }
        val heard = events.sortedBy { it.timeSeconds }
        val heardTimes = heard.map { it.timeSeconds }.toDoubleArray()
        fun near(sorted: DoubleArray, time: Double): IntRange = lowerBound(sorted, time - EARLY - 1e-9) until lowerBound(sorted, time + LATE + 1e-9)
        fun same(sorted: DoubleArray, time: Double): Boolean =
            lowerBound(sorted, time - ChartGenerator.NEST - 1e-9) < lowerBound(sorted, time + ChartGenerator.NEST + 1e-9)
        return syllables.filter { it.strength >= SURE }.mapNotNull { syllable ->
            val strength = OWN_STRENGTH * min(1.0, syllable.strength / FULL)
            val event = near(heardTimes, syllable.timeSeconds).map { heard[it] }.maxByOrNull { it.strength }
            val attack = when {
                event != null -> event.copy(strength = max(event.strength, strength))
                syllable.strength >= ALONE || !near(beside, syllable.timeSeconds).isEmpty() -> Onset(syllable.timeSeconds, strength)
                else -> null
            }
            attack?.takeIf { near(taken, syllable.timeSeconds).isEmpty() || same(played, it.timeSeconds) && !same(taken, it.timeSeconds) }
        }
    }

    private fun lowerBound(sorted: DoubleArray, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
        return low
    }

    /** Set on the maps of 15 songs, each heard by a network that had not learned from it (docs/VOCALS.md, 22 Dec 2026). */
    private companion object {
        /** A note belongs to a syllable from this long before its vowel until this long after it. */
        const val EARLY = .09
        const val LATE = .05
        /** The first syllable of a stretch may start this long before the voice is taken as sounding. */
        const val LEAD = .10
        /** What an attack inside a held syllable weighs, and what one on a syllable weighs from the confidence [FULL] on. */
        const val HELD = .25
        const val SYLLABLE = 2.2
        const val FULL = .85
        /**
         * Of the attacks heard with this confidence or more nine in ten lie on a real syllable, below [DOUBT] one in five; a
         * syllable nothing else sounds with is as reliable only from [ALONE] on.
         */
        const val SURE = .65
        const val ALONE = .80
        const val DOUBT = .20
        /** The strength of an attack made of a syllable alone, that of a clear accent. */
        const val OWN_STRENGTH = .80
    }
}
