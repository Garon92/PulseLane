package cz.garon.pulselane.core

import kotlin.math.*

/** A local rhythmic preference. Both halves of a neighbourhood must support the same
 * recurring phase; its only output is a ranking weight for existing audio events. */
internal class PhrasePulse(analysis: AudioAnalysis) {
    private data class Grid(val period: Double, val phase: Double)
    private val grids: List<Grid?>
    init {
        // Task 4.6: the period of the tracked beats (BeatTrust.pulsePeriod), folded into 0.24-0.48 s.
        val beat = BeatTrust.pulsePeriod(analysis)
        grids = if (beat == null || !(beat > 0) || analysis.onsets.none { it.definition != null }) emptyList() else {
            var period = beat
            while (period > .48) period /= 2.0
            while (period < .24) period *= 2.0
            val cycles = 2 * PI / period
            val anchors = (analysis.onsets + analysis.bass).sortedBy { it.timeSeconds }
            List(ceil(analysis.durationSeconds/4).toInt()) { bin ->
                val middle = bin*4.0+2
                val start = anchors.binarySearchBy(middle-5.0) { it.timeSeconds }.let { if (it < 0) -it-1 else it }
                val x = DoubleArray(2)
                val y = DoubleArray(2)
                val weights = DoubleArray(2)
                val occupied = arrayOf(mutableSetOf<Int>(),mutableSetOf<Int>())
                for (i in start until anchors.size) {
                    val a = anchors[i]
                    if (a.timeSeconds >= middle+5.0) break
                    val side = if (a.timeSeconds < middle) 0 else 1
                    val weight = sqrt(a.strength.coerceIn(0.0,1.0)) * (.35 + (a.definition ?: .5))
                    val phase = a.timeSeconds * cycles
                    x[side] += weight*StrictMath.cos(phase)
                    y[side] += weight*StrictMath.sin(phase)
                    weights[side] += weight
                    occupied[side] += floor(a.timeSeconds / period).toInt()
                }
                val stable = (0..1).all { occupied[it].size >= 4 && StrictMath.hypot(x[it],y[it]) > weights[it]*.38 }
                val agreement = x[0]*x[1]+y[0]*y[1]
                if (stable && agreement > .82*StrictMath.hypot(x[0],y[0])*StrictMath.hypot(x[1],y[1]))
                    Grid(period, StrictMath.atan2(y.sum(),x.sum()) / cycles) else null
            }
        }
    }

    fun weight(onset: Onset, difficulty: Difficulty, repeated: Boolean): Double {
        val definition = onset.definition ?: return 1.0
        val edgeWeight = .68 + .84 * definition
        val grid = grids.getOrNull((onset.timeSeconds/4).toInt()) ?: return edgeWeight
        val phase = (onset.timeSeconds-grid.phase)/grid.period
        val distance = abs(phase-round(phase))*grid.period
        if (distance < .035) return edgeWeight * (1.0 + .70*(1-distance/.035))
        if (repeated || definition >= .65) return edgeWeight
        val subdivision = difficulty >= Difficulty.HARD && abs(distance-grid.period/2) < .03
        return edgeWeight * if (subdivision) .93 else .67
    }
}
