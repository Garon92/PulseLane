package cz.garon.pulselane.core

import kotlin.math.*

/** Keep a sound's audible entry and its later strength peak as separate measurements. */
internal class AttackTiming(
    private val level: DoubleArray,
    private val bright: DoubleArray,
    private val bands: Array<DoubleArray>,
    private val step: Double,
    /** Task 4.1: the same envelopes on a fine grid, to date an entry between frames; null keeps frame times. */
    private val fine: FineEnergy? = null,
) {
    private data class Entry(val frame: Int, val floor: Double, val highFloor: Double, val levelEnters: Boolean, val brightEnters: Boolean)
    private val entries = mutableListOf<Entry>()
    private val lookback = max(1, (.145 / step).roundToInt())

    private val levelFloor = max(1e-8, (level.maxOrNull() ?: 0.0) * .002)
    private val brightFloor = max(1e-8, (bright.maxOrNull() ?: 0.0) * .002)
    private val bassFloor = .03 * (bands.maxOfOrNull { it[0] } ?: 0.0)

    init {
        // A quiet consonant above a steady accompaniment is often clearer in the high band.
        // Require a resolved front and prior background in that same band.
        val history = max(5, (.093 / step).roundToInt())
        val scratch = DoubleArray(history)
        fun threshold(signal: DoubleArray, frame: Int, minimum: Double): Double {
            for (j in 0 until history) scratch[j] = signal[frame-history-1+j]
            scratch.sort()
            val median = scratch[history/2]
            val upper = scratch[(history*3/4).coerceAtMost(history-1)]
            return maxOf(minimum, median * 1.85, upper + 2.2 * (upper - scratch[history/4]))
        }
        for (i in history+1 until level.size-2) {
            val floor = threshold(level, i, levelFloor)
            val highFloor = threshold(bright, i, brightFloor)
            fun enters(s: DoubleArray, threshold: Double): Boolean =
                s[i] > threshold && s[i-1] <= threshold && s[i+1] >= threshold * .90 &&
                    max(s[i+1],s[i+2]) >= threshold * 1.18
            val levelEnters = enters(level, floor)
            val brightEnters = enters(bright, highFloor)
            if (!levelEnters && !brightEnters) continue
            if (entries.isEmpty() || (i-entries.last().frame)*step >= .055) entries += Entry(i, floor, highFloor, levelEnters, brightEnters)
        }
    }

    /**
     * Each event dated at its audible entry. With [rise] (a fine envelope of the event's own band, task 4.1), the
     * time then moves to where that envelope's power crosses a quarter of its local rise ([RISE_FRACTION]).
     */
    fun align(events: List<Onset>, shortAttack: Boolean = false, rise: DoubleArray? = null): List<Onset> {
        val result = mutableListOf<Onset>()
        var first = 0
        for (event in events) {
            val frame = (event.timeSeconds / step).roundToInt().coerceIn(0, level.lastIndex)
            while (first < entries.size && entries[first].frame < frame-lookback) first++
            var entry: Entry? = null
            var sounding: Entry? = null
            for (k in first until entries.size) {
                val lead = entries[k]
                if (lead.frame > frame+1) break
                val distance = frame-lead.frame
                // A delayed kick under an already sounding word earns its own attack.
                if (distance*step > (if (shortAttack) .040 else .050) && bassAttack(frame)) continue
                if (distance*step > .045 && (shortAttack || !continues(lead,frame) || !clearLead(lead, frame))) continue
                // So does a snare or a hat under a sounding tone (analysis v30); the tone's own entry then gets an onset too,
                // since a slow tone may have no detection of its own and was found only through the hit moved to its entry.
                if (distance*step > (if (shortAttack) .040 else .050) && brightAttack(frame)) { if (sounding == null) sounding = lead; continue }
                entry = lead
                break
            }
            sounding?.let { tone ->
                val located = (if (fine == null) null else entryTime(tone)) ?: tone.frame * step
                result += event.copy(timeSeconds = rise?.let { quarterRise(it, located) } ?: located, definition = 1.0, recurringStrike = false)
            }
            val definition = if (entry != null) 1.0 else definition(frame)
            if (!event.recurringStrike && entry == null && definition < .24 && isRelease(frame)) continue
            // An event with an audible entry is dated there: with fine envelopes at the crossing, whichever frame the event
            // fell in; with frame envelopes, as before, the earlier of the event's and the entry's frame. Without an entry the
            // event keeps its own time (analysis v28): moving it to the start of its slope made 2.1 % of the primary onsets
            // unstable under a shift of a few samples, for half a point of annotated F1.
            val located = if (entry == null) event.timeSeconds else {
                val anchor = entry.frame.coerceAtMost(frame)
                val crossing = if (fine == null) null else entryTime(entry)
                when {
                    crossing != null -> min(event.timeSeconds, crossing)
                    anchor == frame -> event.timeSeconds
                    else -> anchor * step
                }
            }
            val time = rise?.let { quarterRise(it, located) } ?: located
            val note = event.copy(timeSeconds = time, definition = if (event.recurringStrike) max(.68, definition) else definition)
            // Alignment can place a vowel and its consonant on the same entry. Retain the
            // strongest measured accent there. Independent rapid strikes keep their own times.
            result += note
        }
        return result.sortedBy { it.timeSeconds }.groupBy { it.timeSeconds }.values.map { group ->
            group.maxBy { it.strength }
        }
    }

    private fun clearLead(entry: Entry, end: Int): Boolean {
        // If both instruments were already loud, an earlier rise in one band alone cannot date
        // a different instrument. A consonant or a new pitched attack must emerge above its bed.
        val prior = max(0,entry.frame-8) until entry.frame-1
        val start = entry.frame..min(entry.frame+2,end)
        val bed = prior.sumOf { level[it] } / prior.count()
        val sibilance = prior.sumOf { bright[it] } / prior.count()
        val power = start.maxOf { level[it] }
        return power > bed*2.20 || (power > bed*1.22 && start.maxOf { bright[it] } > sibilance*3.0)
    }

    private fun continues(entry: Entry, end: Int): Boolean {
        var lowFrames = 0
        for (i in entry.frame+1 until end) {
            if (level[i] < entry.floor * .82 && bright[i] < entry.highFloor * .82) {
                if (++lowFrames >= 2) return false
            } else lowFrames = 0
        }
        return true
    }

    /** A sharp rise of the bright envelope at [frame], more than 2.8 times its low just before, as [bassAttack] in the bass. */
    private fun brightAttack(frame: Int): Boolean {
        if (frame < 5) return false
        val prior = (frame-5..frame-2).minOf { bright[it] }
        val now = (frame..min(frame+2, bright.lastIndex)).maxOf { bright[it] }
        return now > brightFloor && now > prior * 2.8
    }

    private fun bassAttack(frame: Int): Boolean {
        if (frame < 5) return false
        fun low(i: Int) = bands[i][0]
        val prior = (frame-5..frame-2).minOf(::low)
        val now = (frame..min(frame+2, level.lastIndex)).maxOf(::low)
        return now > bassFloor && now > prior * 2.8 &&
            now > .65 * bands[frame][1] && now > .65 * (bands[frame][2] + bands[frame][3])
    }

    /** Spectral leakage at the end of a loud vowel can look like a weak new attack.
     * A pitched or percussive sound emerging in another band still gets through. */
    private fun isRelease(frame: Int): Boolean {
        if (frame < 8 || frame + 2 >= level.size) return false
        val before = frame-8..frame-4
        val after = frame..min(frame+3,level.lastIndex)
        val previousLevel = before.sumOf { level[it] } / before.count()
        val nextLevel = after.sumOf { level[it] } / after.count()
        if (nextLevel > previousLevel * .72) return false
        val previousHigh = before.sumOf { bright[it] } / before.count()
        if (after.sumOf { bright[it] } / after.count() > previousHigh * 1.12) return false
        return (0..5).none { band ->
            val past = before.sumOf { bands[it][band] } / before.count()
            val next = after.sumOf { bands[it][band] } / after.count()
            next > 1.65*past && next > previousLevel*.08
        }
    }

    /**
     * Task 4.1: the time the power of [signal] crosses a share of its rise around [time] (from the quietest point up to
     * two frames before to the loudest up to one and a half frames after), [riseShare] of the rise's length. A sudden
     * attack crosses a quarter of the rise a quarter window early (about 3 ms); since analysis v29 a longer rise is dated
     * at a smaller share, because a bowed or blown attack reached a quarter of its power about 10 ms after its annotated
     * onset (docs/DECISIONS.md); null without a clear rise.
     */
    private fun quarterRise(signal: DoubleArray, time: Double): Double? {
        val fine = fine ?: return null
        val rise = fine.riseAround(signal, time) ?: return null
        return fine.powerFraction(signal, rise, riseShare((rise.peak - rise.valley) * fine.step))
    }

    /** When the entry's level or bright envelope first crossed its floor, between frames (task 4.1). */
    private fun entryTime(entry: Entry): Double? {
        val fine = fine ?: return null
        val times = listOfNotNull(
            if (entry.levelEnters) fine.crossing(fine.level, entry.floor, entry.frame) else null,
            if (entry.brightEnters) fine.crossing(fine.bright, entry.highFloor, entry.frame) else null)
        return times.minOrNull()
    }

    /**
     * For a gradual, continuous rise, keep the first substantial step out of the local valley: the frame and the
     * level it crossed, or the frame itself with no level when there is no such slope.
     */

    /** Contrast against the sound already present before the putative accent. */
    private fun definition(frame: Int): Double {
        if (frame < 4) return .8
        fun contrast(s: DoubleArray): Double {
            val end = min(frame+2,s.lastIndex)
            val before = (max(0,frame-6)..frame-2).sumOf { s[it] } / min(5,frame-1)
            val peak = (frame..end).maxOf { s[it] }
            return ((peak-before)/(peak+1e-8)).coerceIn(0.0,1.0)
        }
        return max(contrast(level),contrast(bright))
    }

    companion object {
        /** The share of a short local power rise that dates an onset (task 4.1, chosen on the development half). */
        const val RISE_FRACTION = .25
        /** Rises up to this long keep [RISE_FRACTION]; a longer one gets a share falling with its length (analysis v29). */
        const val SHORT_RISE_SECONDS = .015
        /** The smallest share, as a part of [RISE_FRACTION]: a rise of 37.5 ms or more is dated at a tenth of its power. */
        const val SLOWEST_SHARE = .4

        /** The share of a rise of [seconds] that dates its onset. */
        fun riseShare(seconds: Double): Double = RISE_FRACTION * (SHORT_RISE_SECONDS / seconds).coerceIn(SLOWEST_SHARE, 1.0)
    }
}
