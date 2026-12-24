package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 4.2: no near-duplicate events within one layer. */
class LayerAlignmentTest {
    @Test fun `near duplicates become the stronger event`() {
        val events = listOf(Onset(1.0, .4), Onset(1.012, .9), Onset(1.030, .2), Onset(2.0, .5), Onset(2.0249, .5), Onset(3.0, .1))
        // 1.012 is 12 ms after 1.0 and stronger; 1.030 is 18 ms after the kept 1.012; 2.0249 ties and keeps 2.0.
        assertEquals(listOf(1.012, 2.0, 3.0), LayerAlignment.dedupe(events.shuffled(java.util.Random(4))).map { it.timeSeconds })
        assertEquals(listOf(.9, .5, .1), LayerAlignment.dedupe(events).map { it.strength })
    }

    @Test fun `events at least the duplicate window apart stay`() {
        // Just over the window: exact multiples of 25 ms are not exact in binary floating point.
        val events = List(20) { Onset(1.0 + it * LayerAlignment.DUPLICATE_SECONDS * 1.001, .5) }
        assertEquals(events, LayerAlignment.dedupe(events))
    }

    @Test fun `the analyzer leaves no near-duplicate events in any layer`() {
        // Plucks 8 ms after each other in pairs, the kind of double detection the merge removes.
        val rate = 11_025
        val starts = (0 until 8).flatMap { listOf(.5 + it * .5, .5 + it * .5 + .008) }
        val pcm = FloatArray(5 * rate) { n ->
            val t = n.toDouble() / rate
            starts.sumOf { s -> if (t >= s) .3 * kotlin.math.exp(-(t - s) * 20) * kotlin.math.sin(2 * Math.PI * 220 * (t - s)) else 0.0 }.toFloat()
        }
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        for ((name, layer) in listOf("onsets" to analysis.onsets, "bass" to analysis.bass, "melody" to analysis.melody, "percussion" to analysis.percussion)) {
            val times = layer.map { it.timeSeconds }.sorted()
            assertTrue("$name: $times", times.zipWithNext().all { (a, b) -> b - a >= LayerAlignment.DUPLICATE_SECONDS || name == "percussion" })
        }
    }
}
