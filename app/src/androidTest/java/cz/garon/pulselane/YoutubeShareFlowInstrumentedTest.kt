package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.SourceLink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt

/** Opt-in network QA of the user's single text-share flow, without calling the downloader directly. */
@RunWith(AndroidJUnit4::class)
class YoutubeShareFlowInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun sharedPublicVideoBecomesSelectedPlayableSong() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit owned YouTube share QA only", args.getString("youtubeShareQa") == "true")
        val owner = requireNotNull(args.getString("youtubeShareOwnerToken")) { "youtubeShareOwnerToken is required" }
        require(owner.matches(Regex("[a-f0-9]{32}"))) { "youtubeShareOwnerToken must be 32 lowercase hex characters" }
        val input = requireNotNull(args.getString("videoUrl")) { "videoUrl is required; there is no default network fixture" }
        val source = SourceLink.parse(input)
        val expectedSongs = args.getString("youtubeShareExpectedSongs")?.toInt() ?: 17
        require(expectedSongs >= 0)
        val timeoutSeconds = args.getString("youtubeShareTimeoutSeconds")?.toLong() ?: 240L
        require(timeoutSeconds in 30..600)
        val repository = SongRepository(context)
        val originals = repository.list().associateBy { it.id }
        assertEquals("Confirm the intended pre-existing library before starting network QA", expectedSongs, originals.size)
        assertTrue("Do not regenerate original charts during this import test", originals.values.all { song ->
            song.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION }
        })
        val originalFiles = libraryFiles()
        val initialStaging = stagingNames()
        val initialDownloads = downloadNames()
        val initialState = state()
        assertFalse("Do not interrupt another import", initialState.running)
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val previousSong = preferences.getString("song", null)
        val previousLevel = preferences.getString("level", null)
        val reportFile = File(context.filesDir, "youtube-share-flow-$owner-report.json")
        require(!reportFile.exists()) { "Use a fresh owner token; an earlier report must not be overwritten" }
        val report = JSONObject().put("status", "running").put("schema_version", 1).put("owner_token", owner)
            .put("canonical_url", source.canonicalUrl).put("video_id", source.videoId)
            .put("scope", "One ACTION_SEND text/plain through MainActivity, ImportService, actual network download, Android decoder, four stored maps and selected enabled Play button. GameActivity playback is not asserted.")
            .put("original_song_count", originals.size).put("original_song_ids", JSONArray(originals.keys.toList()))
            .put("original_file_sha256", JSONObject(originalFiles)).put("timeout_seconds", timeoutSeconds)
        reportFile.writeText(report.toString(2))
        val states = mutableListOf<ImportMonitor.State>()
        val observer: (ImportMonitor.State) -> Unit = { states.add(it) }
        var screen: ActivityScenario<MainActivity>? = null
        var ownedSong: OwnedSong? = null
        var failure: Throwable? = null
        val started = SystemClock.elapsedRealtime()

        fun pinCompletedSong(): OwnedSong? {
            val completedId = state().songId ?: return null
            if (completedId in originals) return null
            val added = repository.list().mapTo(mutableSetOf()) { it.id } - originals.keys
            require(added == setOf(completedId)) { "New library entries are not uniquely attributable to this single shared import: $added" }
            val song = repository.get(completedId)
            return OwnedSong(song.id, sha(repository.audioFile(song.id)), song.originalFingerprint,
                sha(File(context.filesDir, "songs/${song.id}/song.json"))).also { pin ->
                report.put("owned_new_song", JSONObject().put("id", pin.id).put("audio_sha256", pin.audioSha)
                    .put("pcm_fingerprint", pin.fingerprint).put("song_json_sha256", pin.metadataSha))
                reportFile.writeText(report.toString(2))
            }
        }

        try {
            instrumentation.runOnMainSync { (context.applicationContext as PulseApplication).imports.observe(observer) }
            val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Sdílená skladba\n$input")
            screen = ActivityScenario.launch<MainActivity>(intent)
            val activeScreen = requireNotNull(screen)
            await("single shared link reaches a terminal service state", timeoutSeconds * 1000) {
                val current = state()
                !current.running && current.revision > initialState.revision
            }
            val finished = state()
            val history = history(states)
            assertTrue("The actual import service ran", history.any { it.running })
            assertTrue("Only one user-shared job is in this batch", history.all { it.waiting == 0 })
            assertEquals("One share completes exactly one batch", initialState.revision + 1, finished.revision)
            assertNotNull("Shared import failed: ${finished.message}", finished.songId)
            assertFalse("Select a QA video not already present; this test needs a newly downloaded item", finished.songId in originals)
            ownedSong = requireNotNull(pinCompletedSong())
            val pin = requireNotNull(ownedSong)
            val song = repository.get(pin.id)
            val audio = repository.audioFile(pin.id)
            assertTrue(audio.length() in 1..AudioDecoder.MAX_FILE_BYTES)
            val pcm = AudioDecoder.decode(audio)
            assertTrue("Actual decoder produced finite audio", pcm.isNotEmpty() && pcm.all { it.isFinite() && abs(it) <= 1.01f })
            val peak = pcm.maxOf { abs(it) }.toDouble()
            val nonzeroFrames = pcm.count { abs(it) > .005f }
            assertTrue("A text reference or silence is not a completed audio import", nonzeroFrames > 0)
            val seconds = pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE
            assertTrue(seconds > 0 && seconds <= AudioDecoder.MAX_SECONDS)
            val measured = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            assertEquals("The four maps belong to the independently decoded audio", measured.fingerprint, song.originalFingerprint)
            assertEquals(Difficulty.entries.toSet(), song.charts.keys)
            val maps = JSONObject()
            for ((difficulty, chart) in song.charts) {
                assertEquals(measured.fingerprint, chart.fingerprint)
                assertEquals(ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
                assertEquals(seconds, chart.durationSeconds, .01)
                assertTrue("$difficulty is playable", chart.notes.isNotEmpty())
                HoldGame.validateChart(chart)
                maps.put(difficulty.name, JSONObject().put("notes", chart.notes.size)
                    .put("canonical_sha256", sha(chart.toCanonicalJson().toByteArray(Charsets.UTF_8))))
            }
            var shownTitle = ""
            await("downloaded song is selected and Hrát is enabled", 60_000) {
                var ready = false
                activeScreen.onActivity { activity ->
                    val selected = MainActivity::class.java.getDeclaredField("selected")
                        .apply { isAccessible = true }.get(activity) as LibrarySong?
                    val title = activity.findViewById<TextView>(R.id.selected_title)
                    val play = activity.findViewById<Button>(R.id.play_button)
                    ready = selected?.id == pin.id && play.isShown && play.isEnabled && title.text.isNotBlank()
                    if (ready) shownTitle = title.text.toString()
                }
                ready
            }
            assertEquals(pin.id, preferences.getString("song", null))
            assertEquals(setOf(pin.id), repository.list().mapTo(mutableSetOf()) { it.id } - originals.keys)
            report.put("service_message", finished.message).put("batch_revisions", finished.revision - initialState.revision)
                .put("source_bytes", audio.length()).put("decoded_seconds", seconds).put("pcm_frames", pcm.size)
                .put("nonzero_frames_over_0_005", nonzeroFrames).put("pcm_peak", peak)
                .put("pcm_rms", sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size))
                .put("independent_pcm_fingerprint", measured.fingerprint).put("maps", maps)
                .put("ui_selected_song_id", pin.id).put("ui_title", shownTitle).put("play_button_enabled", true)
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun cleanupStep(block: () -> Unit) {
                try { block() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            cleanupStep { screen?.close() }
            cleanupStep {
                if (state().running) instrumentation.runOnMainSync { ImportService.cancel(context) }
                await("owned import stops before removing its result", 30_000) { !state().running }
                instrumentation.waitForIdleSync()
                // Also recover a completed result if the assertion/UI phase failed after publication.
                if (ownedSong == null && state().revision > initialState.revision) ownedSong = pinCompletedSong()
                ownedSong?.let { pin ->
                    val current = repository.get(pin.id)
                    assertFalse(pin.id in originals)
                    assertEquals(pin.audioSha, sha(repository.audioFile(pin.id)))
                    assertEquals(pin.fingerprint, current.originalFingerprint)
                    assertEquals(pin.metadataSha, sha(File(context.filesDir, "songs/${pin.id}/song.json")))
                    repository.deleteSong(pin.id)
                    report.put("owned_song_removed", true)
                }
                assertEquals("Preserve every original audio, metadata and map byte", originalFiles, libraryFiles())
                assertEquals(initialStaging, stagingNames())
                assertEquals("Downloader must remove its temporary source directory", initialDownloads, downloadNames())
                report.put("original_library_preserved", true).put("temporary_imports_removed", true)
                    .put("final_song_count", repository.list().size)
            }
            cleanupStep {
                val observed = history(states)
                report.put("service_states", JSONArray().apply { observed.forEach { value ->
                    put(JSONObject().put("running", value.running).put("cancelling", value.cancelling)
                        .put("waiting", value.waiting).put("message", value.message)
                        .put("song_id", value.songId ?: JSONObject.NULL).put("revision", value.revision))
                } })
                instrumentation.runOnMainSync {
                    val monitor = (context.applicationContext as PulseApplication).imports
                    monitor.remove(observer)
                    if (!monitor.state.running) monitor.publish(initialState)
                }
                preferences.edit().putString("song", previousSong).putString("level", previousLevel).commit()
            }
            report.put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("status", if (failure == null) "passed" else "failed")
            failure?.let { report.put("error", "${it.javaClass.simpleName}: ${it.message}")
                .put("suppressed", JSONArray(it.suppressed.map { extra -> "${extra.javaClass.simpleName}: ${extra.message}" })) }
            reportFile.writeText(report.toString(2))
        }
        failure?.let { throw it }
    }

    private data class OwnedSong(val id: String, val audioSha: String, val fingerprint: String, val metadataSha: String)

    private fun state(): ImportMonitor.State {
        var result: ImportMonitor.State? = null
        instrumentation.runOnMainSync { result = (context.applicationContext as PulseApplication).imports.state }
        return requireNotNull(result)
    }

    private fun history(values: List<ImportMonitor.State>): List<ImportMonitor.State> {
        var result = emptyList<ImportMonitor.State>()
        instrumentation.runOnMainSync { result = values.toList() }
        return result
    }

    private fun await(reason: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do { if (condition()) return; SystemClock.sleep(100) } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out: $reason; last state=${state()}")
    }

    private fun libraryFiles(): Map<String, String> = File(context.filesDir, "songs").listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith('.') }.flatMap { directory ->
            directory.walkTopDown().filter { it.isFile }.map { it.relativeTo(directory.parentFile).path to sha(it) }.toList()
        }.toMap()
    private fun stagingNames() = File(context.filesDir, "songs").list().orEmpty().filter { it.startsWith(".import-") }.toSet()
    private fun downloadNames() = File(context.cacheDir, "youtube-imports").list().orEmpty().toSet()

    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) { val read = input.read(bytes); if (read < 0) break; digest.update(bytes, 0, read) }
        }
        return hex(digest.digest())
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
