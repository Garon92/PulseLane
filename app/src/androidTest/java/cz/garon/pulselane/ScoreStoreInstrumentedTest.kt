package cz.garon.pulselane

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.GameResult
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.TapGame
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real Android persistence, without audio or modifications to existing library records. */
@RunWith(AndroidJUnit4::class)
class ScoreStoreInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun concurrentStoresPreserveTheHigherRecordAfterReopening() = withChart { chart ->
        val best = result(chart, 4)
        val lower = result(chart, 2)
        val gate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val tasks = listOf(lower, best).map { value -> executor.submit<Boolean> {
                check(gate.await(5, TimeUnit.SECONDS))
                ScoreStore(context).save(chart, value)
            } }
            gate.countDown()
            tasks.forEach { it.get(15, TimeUnit.SECONDS) }
            val reopened = requireNotNull(ScoreStore(context.createPackageContext(context.packageName, 0)).best(chart))
            assertEquals(best.score, reopened.score)
            assertEquals(best.accuracyPercent, reopened.accuracy, 0.0)
            assertEquals(best.maxCombo, reopened.maxCombo)
            assertFalse("A lower later result cannot overwrite the record", ScoreStore(context).save(chart, lower))
            assertEquals(reopened, ScoreStore(context).best(chart))
        } finally { executor.shutdownNow() }
    }

    @Test fun changedChartCannotInheritARecordAndIncompleteRunCannotSave() = withChart { chart ->
        val store = ScoreStore(context)
        assertTrue(store.save(chart, result(chart, 4)))
        assertNull(store.best(chart.copy(variant = chart.variant + 1)))
        assertNull(store.best(chart.copy(algorithmVersion = "different-version")))
        assertNull(store.best(chart.copy(notes = chart.notes.map { it.copy(lane = (it.lane + 1) % 3) })))
        val incomplete = TapGame(chart).snapshot()
        assertThrows(IllegalArgumentException::class.java) { store.save(chart, incomplete) }
        assertEquals(TapGame.MAX_SCORE, store.best(chart)!!.score)
    }

    @Test fun interruptedWriteLeavesPreviousRecordReadable() = withChart { chart ->
        val store = ScoreStore(context)
        store.save(chart, result(chart, 2))
        val previous = store.best(chart)
        val file = AtomicFile(recordFile(chart))
        val unfinished = file.startWrite()
        unfinished.write("{\"score\":".toByteArray())
        unfinished.fd.sync()
        unfinished.close() // Simulate process loss before finishWrite, not a successful write.
        assertEquals(previous, ScoreStore(context).best(chart))
        assertTrue(store.save(chart, result(chart, 4)))
        assertEquals(TapGame.MAX_SCORE, ScoreStore(context).best(chart)!!.score)
    }

    private fun result(chart: Chart, hits: Int) = TapGame(chart).run {
        chart.notes.take(hits).forEach { tap(it.lane, it.timeSeconds) }
        finish()
    }

    /**
     * The owner's choice of 30. 11. 2026: maps that played by scoring v5 play by v6 (a missed hold breaks the combo once).
     * A v5 record stays the best and how far an attempt got stays known, until a v6 result beats it and replaces it.
     */
    @Test fun aRecordOfTheRulesBeforeStaysTheBestUntilBeaten() {
        val chart = Chart(5.0, Difficulty.NORMAL, "score-test-${UUID.randomUUID()}", ChartGenerator.ALGORITHM_VERSION, 0,
            120.0, listOf(Stage(0, 0.0, 5.0)), (1..4).map { Note(it.toDouble(), it % 3, 0) })
        val keys = ScoreStore.identities(chart)
        assertEquals("The current rules and the ones before", 2, keys.size)
        val records = File(context.filesDir, "records")
        val store = ScoreStore(context)
        try {
            check(records.isDirectory || records.mkdirs())
            // A v5 record and progress as 0.29.4 left them.
            File(records, "${keys[1]}.json").writeText(JSONObject().put("score", 300_000).put("accuracy", 80.0).put("maxCombo", 3)
                .put("medal", "NONE").put("playedAt", 1L).toString())
            File(records, "${keys[1]}.progress.json").writeText(JSONObject().put("furthestSeconds", 4.0).toString())
            assertEquals(300_000, store.best(chart)?.score)
            assertEquals("How far the old rules got", 4.0, requireNotNull(store.reach(chart, 1.0)), 0.0)
            assertFalse("A lower result does not replace it", store.save(chart, GameResult(200_000, 70.0, 2, Medal.NONE, 1, 1, 1, 1, 0, 4, true)))
            assertEquals(300_000, store.best(chart)?.score)
            assertTrue(store.save(chart, GameResult(400_000, 90.0, 4, Medal.NONE, 4, 0, 0, 0, 0, 4, true)))
            assertEquals(400_000, store.best(chart)?.score)
            assertTrue("The new record is kept under the new rules", File(records, "${keys[0]}.json").isFile)
            assertFalse("…and the old one is gone", File(records, "${keys[1]}.json").exists())
        } finally { store.remove(keys) }
    }

    private fun recordFile(chart: Chart) = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")

    private fun withChart(block: (Chart) -> Unit) {
        val chart = Chart(5.0, Difficulty.NORMAL, "score-test-${UUID.randomUUID()}", "score-test-v1", 0,
            120.0, listOf(Stage(0, 0.0, 5.0)), (1..4).map { Note(it.toDouble(), it % 3, 0) })
        try { block(chart) } finally { AtomicFile(recordFile(chart)).delete() }
    }
}
