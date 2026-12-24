package cz.garon.pulselane

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.TapGame
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Real AtomicFile publication failure, isolated from the library and existing records. */
@RunWith(AndroidJUnit4::class)
class ScoreStorePublicationInstrumentedTest {
    @Test fun nonemptyPublicationTargetCannotBeAcknowledgedAsSaved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = UUID.randomUUID().toString()
        val parent = File(context.filesDir, "record-publication-test-$token")
        check(parent.mkdir()) { "Refusing an existing publication fixture: $parent" }
        check(parent.canonicalFile == File(context.filesDir.canonicalFile, parent.name))
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir(): File = parent
        }
        val chart = Chart(5.0, Difficulty.NORMAL, "record-publication-$token", "record-publication-test-v1", 0,
            120.0, listOf(Stage(0, 0.0, 5.0)), (1..4).map { Note(it.toDouble(), it % 3, 0) })
        val result = TapGame(chart).run {
            chart.notes.forEach { tap(it.lane, it.timeSeconds) }
            finish()
        }
        assertTrue(result.completed)
        assertEquals(TapGame.MAX_SCORE, result.score)
        val records = File(parent, "records")
        check(records.mkdir())
        val target = File(records, "${ScoreStore.identity(chart)}.json")
        check(target.mkdir())
        val sentinelName = "do-not-delete.txt"
        val sentinelBytes = "original nonempty directory $token".toByteArray(Charsets.UTF_8)
        File(target, sentinelName).writeBytes(sentinelBytes)
        var verified = false
        try {
            // API35 writes .new then logs the failed rename over a nonempty directory.
            // API29 may move that directory to .bak and leave it after finishWrite.
            // Neither unfinished publication is an acknowledged completed record.
            assertThrows("Publication failure must propagate, not return true: $parent", IllegalStateException::class.java) {
                ScoreStore(isolated).save(chart, result)
            }
            // Do not call best/openRead here: its recovery can change the evidence.
            val sentinels = listOf(File(target, sentinelName), File(target.path + ".bak/$sentinelName"))
                .filter { it.isFile }
            assertEquals("The original sentinel survives exactly once: $parent", 1, sentinels.size)
            assertArrayEquals(sentinelBytes, sentinels.single().readBytes())
            val candidates = listOf(target, File(target.path + ".new")).filter { it.isFile }
            assertEquals("Post-commit error must preserve the candidate bytes: $parent", 1, candidates.size)
            val saved = JSONObject(candidates.single().readText(Charsets.UTF_8))
            assertEquals(result.score, saved.getInt("score"))
            assertEquals(result.accuracyPercent, saved.getDouble("accuracy"), 0.0)
            assertEquals(result.maxCombo, saved.getInt("maxCombo"))
            assertEquals(result.medal.name, saved.getString("medal"))
            assertTrue(saved.getLong("playedAt") > 0L)
            verified = true
        } finally {
            // Cleanup only the exclusive fixture after checks; retain a failed case.
            if (verified) assertTrue("Owned publication fixture cleanup", parent.deleteRecursively())
        }
    }
}
