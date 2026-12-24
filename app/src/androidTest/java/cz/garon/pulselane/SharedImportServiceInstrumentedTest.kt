package cz.garon.pulselane

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Exercises Android Activity -> foreground service -> external provider -> real decoder/library.
 * Provider export is test-only; this does not claim to test another app's URI-grant policy. */
@RunWith(AndroidJUnit4::class)
class SharedImportServiceInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val provider = Uri.parse("content://${SharedAudioFixtureProvider.AUTHORITY}")

    @Test fun coldSharedAudioSurvivesRecreationAndFinishesInBackgroundOnce() = guarded("cold", listOf(31)) { scope ->
        val uri = scope.uri(31, hold = true)
        val startRevision = state().revision
        // onCreate starts its normal asynchronous library reload before consuming this share.
        ActivityScenario.launch<MainActivity>(singleShare(uri, "audio/wav")).use { screen ->
            await("cold share reaches the service during initial library loading") { opens(uri) == 1 }
            screen.onActivity { activity ->
                assertEquals("Consuming a share preserves the launch action", Intent.ACTION_SEND, activity.intent.action)
                assertEquals("Consuming a share preserves the launch MIME type", "audio/wav", activity.intent.type)
            }
            assertTrue(state().running)
            assertEquals(0, state().waiting)
            screen.recreate()
            instrumentation.waitForIdleSync()
            assertTrue("Activity recreation must not cancel the service", state().running)
            assertEquals("Consumed cold intent must not be enqueued again", 1, opens(uri))
            screen.moveToState(Lifecycle.State.CREATED)
            release(uri)
            await("service completes while the Activity is stopped") { !state().running && state().revision > startRevision }
            val finished = state()
            val song = scope.assertSong(requireNotNull(finished.songId), 31)
            assertEquals(startRevision + 1, finished.revision)
            assertEquals(1, opens(uri))
            screen.moveToState(Lifecycle.State.RESUMED)
            awaitUi(screen, "completed shared song is selected") {
                it.findViewById<TextView>(R.id.selected_title).text.contains("Shared fixture 31") &&
                    it.findViewById<Button>(R.id.play_button).isEnabled
            }
            screen.recreate()
            awaitUi(screen, "selection survives recreation after completion") {
                it.findViewById<TextView>(R.id.selected_title).text.contains("Shared fixture 31")
            }
            assertEquals("No second batch after recreation", finished.revision, state().revision)
            assertEquals(1, opens(uri))
            assertEquals(setOf(song.id), scope.addedIds())
            scope.report.put("provider_opens", opens(uri)).put("song_id", song.id)
                .put("completed_while_stopped", true).put("batch_revisions", finished.revision - startRevision)
        }
    }

    @Test fun warmSharesDeduplicateQueueInOrderAndCancelOnlyUnfinishedSongs() = guarded("warm-queue-cancel", listOf(47, 59, 71)) { scope ->
        val first = scope.uri(47, hold = true)
        val second = scope.uri(59, hold = true)
        val third = scope.uri(71, hold = false)
        val startRevision = state().revision
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            var originalActivity: MainActivity? = null
            var originalLaunchIntent: Intent? = null
            // Send immediately, without waiting for the library's initial reload to finish.
            screen.onActivity { activity ->
                originalActivity = activity
                originalLaunchIntent = Intent(activity.intent)
                activity.startActivity(singleShare(first, "media/*").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            await("warm singleTop share opens the first stream") { opens(first) == 1 }
            // ActivityScenario filters lifecycle callbacks by the original intent, including
            // action/type/identifier. Replacing it with ACTION_MAIN loses subsequent callbacks.
            instrumentation.runOnMainSync {
                assertTrue("A warm share must preserve the Activity's original launch identity",
                    requireNotNull(originalLaunchIntent).filterEquals(requireNotNull(originalActivity).intent))
            }
            await("warm onNewIntent returns to RESUMED") { screen.state == Lifecycle.State.RESUMED }
            screen.onActivity { activity ->
                assertSame("Warm share must use onNewIntent", originalActivity, activity)
                activity.startActivity(singleShare(first, "audio/wav").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
                activity.startActivity(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE)
                    .setType("audio/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second, third, second))
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                        clipData = ClipData.newRawUri("audio", second).apply { addItem(ClipData.Item(third)) }
                    })
            }
            await("only the two unique new streams are queued") { state().running && state().waiting == 2 }
            await("multiple warm shares return to RESUMED") { screen.state == Lifecycle.State.RESUMED }
            screen.onActivity { activity ->
                assertSame(originalActivity, activity)
                assertTrue(requireNotNull(originalLaunchIntent).filterEquals(activity.intent))
            }
            assertEquals(1, opens(first))
            assertEquals(0, opens(second))
            assertEquals(0, opens(third))
            release(first)
            await("FIFO starts the second item after committing the first") { opens(second) == 1 && state().waiting == 1 }
            val completedId = requireNotNull(state().songId)
            scope.assertSong(completedId, 47)
            assertEquals(setOf(completedId), scope.addedIds())
            screen.onActivity { ImportService.cancel(it) }
            await("cancel clears waiting jobs while the active stream is still held") {
                state().cancelling && state().waiting == 0
            }
            release(second)
            await("cancelled batch finishes without a partial song") { !state().running && state().revision > startRevision }
            assertTrue(state().message.contains("zrušen", ignoreCase = true))
            assertEquals(completedId, state().songId)
            assertEquals(setOf(completedId), scope.addedIds())
            assertEquals(1, opens(first))
            assertEquals(1, opens(second))
            assertEquals("Queued third item is never opened", 0, opens(third))
            scope.report.put("first_opens", opens(first)).put("second_opens", opens(second))
                .put("third_opens", opens(third)).put("completed_before_cancel", completedId)
                .put("cancel_message", state().message)
        }
    }

    @Test fun malformedColdShareShowsNoImportAndIsNotRetriedOnRecreate() = guarded("malformed", emptyList()) { scope ->
        val initial = state()
        val bad = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "https://youtube.com.evil.example/watch?v=aB3_dE5-fG7")
        ActivityScenario.launch<MainActivity>(bad).use { screen ->
            awaitUi(screen, "library is usable after the rejected cold share") {
                it.findViewById<Button>(R.id.import_button).isEnabled
            }
            instrumentation.waitForIdleSync()
            assertEquals(initial, state())
            assertTrue(scope.addedIds().isEmpty())
            screen.recreate()
            awaitUi(screen, "recreated library remains usable") { it.findViewById<Button>(R.id.import_button).isEnabled }
            assertEquals("Bad shared text must never schedule a service batch", initial, state())
            assertTrue(scope.addedIds().isEmpty())
            scope.report.put("scheduled_batches", state().revision - initial.revision)
        }
    }

    @Test fun cancellingThenImmediatelyResharingTheSameBlockedUriStartsAFreshImport() = guarded("cancel-reshare", listOf(83)) { scope ->
        val uri = scope.uri(83, hold = true)
        val startRevision = state().revision
        ActivityScenario.launch<MainActivity>(singleShare(uri, "audio/wav")).use { screen ->
            await("original read is held in the external provider") { opens(uri) == 1 }
            screen.onActivity { activity ->
                ImportService.cancel(activity)
                activity.startActivity(singleShare(uri, "audio/wav").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            await("reshared URI is reserved as new work while the cancelled read is still active") {
                state().running && state().cancelling && state().waiting == 1
            }
            assertEquals(1, opens(uri))
            assertTrue(scope.addedIds().isEmpty())
            release(uri)
            await("new import completes after the old cancelled read unwinds") { !state().running && state().revision > startRevision }
            val completed = state()
            val song = scope.assertSong(requireNotNull(completed.songId), 83)
            assertEquals("The old read was cancelled and the fresh job opened its own stream", 2, opens(uri))
            assertEquals(setOf(song.id), scope.addedIds())
            assertEquals("Skladba je připravena ke hraní.", completed.message)
            assertFalse(completed.cancelling)
            scope.report.put("provider_opens", opens(uri)).put("song_id", song.id)
                .put("batch_revisions", completed.revision - startRevision)
        }
    }

    private fun singleShare(uri: Uri, mime: String) = Intent(context, MainActivity::class.java)
        .setAction(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("audio", uri) }

    private fun state(): ImportMonitor.State {
        var value: ImportMonitor.State? = null
        instrumentation.runOnMainSync { value = (context.applicationContext as PulseApplication).imports.state }
        return requireNotNull(value)
    }

    private fun opens(uri: Uri) = context.contentResolver.call(provider, "opens", uri.toString(), null)!!.getInt("count")
    private fun release(uri: Uri) { context.contentResolver.call(provider, "release", uri.toString(), null) }

    private fun await(reason: String, timeout: Long = 60_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out: $reason; state=${state()}")
    }

    private fun awaitUi(screen: ActivityScenario<MainActivity>, reason: String, condition: (MainActivity) -> Boolean) = await(reason) {
        var ready = false
        screen.onActivity { ready = condition(it) }
        ready
    }

    private inner class Scope(val report: JSONObject, seeds: List<Int>) {
        val repository = SongRepository(context)
        val original = repository.list().associateBy { it.id }
        private val originalFiles = snapshot()
        private val originalStaging = staging()
        private val temporary = File(context.cacheDir, "shared-service-${UUID.randomUUID()}").apply { check(mkdir()) }
        private val runId = UUID.randomUUID().toString()
        private val sourceHashes = mutableMapOf<Int, String>()
        private val fingerprints = mutableMapOf<Int, String>()

        init {
            assertTrue("Avoid changing existing maps during a sharing test", original.values.all { song ->
                song.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION }
            })
            for (seed in seeds) {
                val source = File(temporary, "$seed.wav").apply { writeBytes(SharedAudioFixtureProvider.wav(seed)) }
                sourceHashes[seed] = sha(source)
                fingerprints[seed] = AudioAnalyzer.analyze(AudioDecoder.decode(source), AudioDecoder.SAMPLE_RATE).fingerprint
            }
            report.put("original_song_count", original.size).put("source_sha256", JSONObject(sourceHashes.mapKeys { it.key.toString() }))
                .put("canonical_fingerprints", JSONObject(fingerprints.mapKeys { it.key.toString() }))
        }

        fun uri(seed: Int, hold: Boolean) = Uri.parse("$provider/$runId/$seed?hold=${if (hold) 1 else 0}")
        fun addedIds() = repository.list().mapTo(mutableSetOf()) { it.id } - original.keys

        fun assertSong(id: String, seed: Int): LibrarySong {
            assertFalse("Synthetic fixture must not resolve to an original song", id in original)
            val song = repository.get(id)
            assertEquals(sourceHashes.getValue(seed), sha(repository.audioFile(id)))
            assertEquals(fingerprints.getValue(seed), song.originalFingerprint)
            assertEquals(Difficulty.entries.toSet(), song.charts.keys)
            for (chart in song.charts.values) {
                assertEquals(ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
                assertEquals(12.0, chart.durationSeconds, .01)
                assertTrue("Every difficulty is actually playable", chart.notes.isNotEmpty())
                HoldGame.validateChart(chart)
            }
            return song
        }

        fun cleanup() {
            // Never remove another test's/user's newly added song merely because its ID is new.
            for (song in repository.list().filter { it.id !in original }) {
                if (song.originalFingerprint in fingerprints.values && sha(repository.audioFile(song.id)) in sourceHashes.values)
                    repository.deleteSong(song.id)
            }
            temporary.deleteRecursively()
            assertEquals("The original library and its exact audio/metadata bytes are preserved", originalFiles, snapshot())
            assertEquals("No partial import directories remain", originalStaging, staging())
            report.put("original_library_preserved", true).put("fixture_songs_removed", addedIds().isEmpty())
        }

        private fun snapshot(): Map<String, String> = File(context.filesDir, "songs").listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith('.') }.flatMap { directory ->
                directory.walkTopDown().filter { it.isFile }.map { it.relativeTo(directory.parentFile).path to sha(it) }.toList()
            }.toMap()
        private fun staging() = File(context.filesDir, "songs").list().orEmpty().filter { it.startsWith(".import-") }.toSet()
    }

    private fun guarded(name: String, seeds: List<Int>, block: (Scope) -> Unit) {
        val originalState = state()
        assertFalse("Do not interrupt another import", originalState.running)
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val previousSong = preferences.getString("song", null)
        val previousLevel = preferences.getString("level", null)
        val report = JSONObject().put("status", "running").put("case", name)
            .put("scope", "Real external synthetic WAV provider, Activity lifecycle, foreground queue and library import; no network download or foreign URI-grant-policy test")
        val reportFile = File(context.filesDir, "shared-import-service-$name-report.json")
        val scope = Scope(report, seeds)
        reportFile.writeText(report.toString(2))
        try {
            block(scope)
            report.put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            try {
                if (state().running) instrumentation.runOnMainSync { ImportService.cancel(context) }
                context.contentResolver.call(provider, "releaseAll", null, null)
                await("fixture service stops before cleanup", 20_000) { !state().running }
                instrumentation.waitForIdleSync()
                scope.cleanup()
                instrumentation.runOnMainSync { (context.applicationContext as PulseApplication).imports.publish(originalState) }
                preferences.edit().putString("song", previousSong).putString("level", previousLevel).commit()
            } catch (error: Throwable) {
                report.put("status", "failed").put("cleanup_error", "${error.javaClass.simpleName}: ${error.message}")
                throw error
            } finally { reportFile.writeText(report.toString(2)) }
        }
    }

    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
