package cz.garon.pulselane.core

/**
 * Task 4.2: no near-duplicate events within one layer. Timing can place two detections of one sound a few
 * milliseconds apart (an entry and a steepest rise, a consonant and its vowel); they become one event.
 *
 * Moving events of different layers onto one time was measured and rejected (docs/DECISIONS.md): bass and melody
 * events are about 8–11 ms earlier than the primary onset of the same moment, and snapping either way couples the
 * layers' jitter, so the shift stability of every layer drops (primary 0.74 → 0.64, melody 0.91 → 0.75).
 */
internal object LayerAlignment {
    /** Two events of one layer closer than this are one event. */
    const val DUPLICATE_SECONDS = .025

    /** Sorted events with near duplicates merged: the stronger stays, the earlier on a tie. */
    fun dedupe(events: List<Onset>, within: Double = DUPLICATE_SECONDS): List<Onset> {
        val kept = mutableListOf<Onset>()
        for (event in events.sortedBy { it.timeSeconds }) {
            val previous = kept.lastOrNull()
            if (previous != null && event.timeSeconds - previous.timeSeconds < within) {
                if (event.strength > previous.strength) kept[kept.lastIndex] = event
            } else kept += event
        }
        return kept
    }
}
