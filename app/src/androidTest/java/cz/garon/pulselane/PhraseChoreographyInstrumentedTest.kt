package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.ChartInvariants
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Note
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

/** Decode/import real encoded bytes; expected attacks come from the fixture's known score. */
@RunWith(AndroidJUnit4::class)
class PhraseChoreographyInstrumentedTest {
    @Test fun importedEncodedPhrasesKeepTimingDeterminismAndPlayableThumbRecovery() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val temporary = File(context.cacheDir, "phrase-choreography-${UUID.randomUUID()}")
        check(temporary.mkdir())
        try {
            for (name in listOf("pulse-fixture.wav", "pulse-fixture-cbr.mp3", "pulse-fixture-vbr.mp3")) {
                val audio = File(temporary, name)
                instrumentation.context.assets.open(name).use { input ->
                    audio.outputStream().use(input::copyTo)
                }
                val repository = SongRepository(context, File(temporary, "library-$name"))
                val imported = repository.importFile(audio)
                val pcm = AudioDecoder.decode(audio)
                val firstSample = pcm.indexOfFirst { abs(it) > .12f }
                assertTrue("$name has a decoded attack", firstSample >= 0)
                val first = firstSample.toDouble() / AudioDecoder.SAMPLE_RATE
                assertEquals("$name decoder start", .12, first, .08)
                // The original fixture score: 120 BPM, with extra half beats after 12s.
                val beats = List(60) { first + .5 * it }
                val references = beats + beats.drop(24).map { it + .25 }
                val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
                val fresh = ChartGenerator.generateAll(analysis)
                assertEquals(Difficulty.entries.toSet(), imported.charts.keys)
                for (difficulty in Difficulty.entries) {
                    val label = "$name / $difficulty"
                    val chart = repository.get(imported.id).charts.getValue(difficulty)
                    assertEquals("$label current mapper", ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
                    assertEquals("$label independent decoded regeneration",
                        chart.toCanonicalJson(), fresh.getValue(difficulty).toCanonicalJson())
                    assertEquals("$label deterministic single generation", chart.toCanonicalJson(),
                        ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                    assertEquals("$label stages", 5, chart.stages.size)
                    val heads = chart.notes.map { it.timeSeconds }.distinct()
                    assertTrue("$label nonempty", heads.isNotEmpty())
                    assertTrue("$label retains actual encoded attacks",
                        heads.all { time -> references.any { abs(it - time) <= .040 } })
                    if (difficulty == Difficulty.EXTREME)
                        assertTrue("$label retains the main pulse",
                            beats.count { beat -> heads.any { abs(it - beat) <= .040 } } >= 45)
                    assertThumbSchedule(chart, label)
                }
            }
        } finally {
            assertTrue("Remove this test's imported audio and maps", temporary.deleteRecursively())
        }
    }

    private data class Available(val left: Double, val right: Double)

    /** Exhaustive hand assignments, independent of the production lane selector. */
    private fun assertThumbSchedule(chart: Chart, label: String) {
        HoldGame.validateChart(chart)
        // The shared two-thumb model: a chart with a scroll pace recovers at its travel tier.
        val recovery = ChartInvariants.recovery(chart)
        var possible = setOf(Available(Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY))
        for ((time, notes) in chart.notes.groupBy { it.timeSeconds }) {
            assertTrue("$label two heads at most", notes.size <= 2)
            assertEquals("$label unique lanes", notes.size, notes.map { it.lane }.distinct().size)
            val next = mutableSetOf<Available>()
            fun assign(state: Available, index: Int, used: Int) {
                if (index == notes.size) {
                    next += state
                    return
                }
                val note: Note = notes[index]
                // Holding also reserves time to lift before another head. Swipes retain
                // the head recovery bound; gesture recognition has a separate deadline.
                val available = max(time + recovery, note.endTimeSeconds?.plus(.135) ?: time)
                if (note.lane <= 1 && used and 1 == 0 && time + 1e-8 >= state.left)
                    assign(state.copy(left = available), index + 1, used or 1)
                if (note.lane >= 1 && used and 2 == 0 && time + 1e-8 >= state.right)
                    assign(state.copy(right = available), index + 1, used or 2)
            }
            possible.forEach { assign(it, 0, 0) }
            assertTrue("$label has no feasible two-thumb continuation at $time", next.isNotEmpty())
            // Keep only nondominated availability pairs, without choosing one preferred hand.
            possible = next.filterTo(mutableSetOf()) { candidate ->
                next.none { other -> other != candidate && other.left <= candidate.left && other.right <= candidate.right }
            }
        }
    }
}
