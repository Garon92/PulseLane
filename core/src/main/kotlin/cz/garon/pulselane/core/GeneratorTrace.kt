package cz.garon.pulselane.core

/**
 * Task 1.14: an optional record of why the generator kept or dropped each attack it considered for one chart:
 * its layer, strength and the rule that decided. The trace only listens; a chart generated with a trace is the
 * same as one generated without (ChartGenerator.generate). Use a new trace for every chart.
 */
class GeneratorTrace {
    enum class Rule {
        /** The attack lies outside the song or before its first stage. */
        OUTSIDE_SONG,
        /** Off the tempo grid in busy music, without rhythmic support and below the difficulty's accent floor. */
        OFF_GRID_WEAK,
        /** Too weak against its neighbours in a busy phrase (accent below the stage's cutoff). */
        WEAK_IN_BUSY_PHRASE,
        /** Neither in the level's metric pool ([MetricLayers], task 7.1) nor needed by the coverage skeleton. */
        NOT_IN_POOL,
        /** Lost the spacing selection to stronger attacks closer than the required gap. */
        SPACING,
        /** Removed by the phrase effort budget. */
        EFFORT_LIMIT,
        /** Selected, but not in the final chart after the hand arrangement. */
        ARRANGEMENT,
        /** In the final chart; [Decision.note] says tap, hold, swipe or chord. */
        KEPT,
        /** Selected, but dropped in a repeated part whose first occurrence has no note at that place of the bar (task 5.3). */
        MOTIF,
        /** Selected, but dropped so that the music comes back after a long rest on a strong beat (task 5.4). */
        REST_ENTRY,
    }

    /**
     * One attack's outcome. [value] and [threshold] are the accent and the limit it missed for the two accent
     * rules; [salience] is the weight used by the spacing selection, for attacks that became candidates.
     */
    data class Decision(
        val timeSeconds: Double,
        val layer: String,
        val strength: Double,
        val rule: Rule,
        val salience: Double? = null,
        val value: Double? = null,
        val threshold: Double? = null,
        val note: String? = null,
    )

    private val byAttack = sortedMapOf<Int, Decision>()
    /** Task 5.5: notes the generator put on measured events that were none of its attacks (holes filled from the layers). */
    private val extra = mutableListOf<Decision>()

    /** Decisions by time, in the generator's attack order where times are equal. */
    val decisions: List<Decision> get() = (byAttack.values + extra).sortedBy { it.timeSeconds }

    val isEmpty: Boolean get() = byAttack.isEmpty() && extra.isEmpty()

    internal fun add(decision: Decision) { extra += decision }

    internal fun decide(attack: Int, decision: Decision) {
        byAttack[attack] = decision
    }

    internal fun update(attack: Int, rule: Rule, note: String? = null) {
        byAttack[attack] = requireNotNull(byAttack[attack]) { "No decision for attack $attack" }.copy(rule = rule, note = note)
    }
}
