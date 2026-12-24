package cz.garon.pulselane

import android.os.SystemClock
import android.graphics.BitmapFactory
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** No AudioTrack, playback, host audio, or changes to the user's existing song library. */
@RunWith(AndroidJUnit4::class)
class EmbeddedDownloaderInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun packagedPythonQuickJsAndEjsExecuteOffline() {
        val result = EmbeddedAudioDownloader.runtimeDiagnostics(context)
        File(context.filesDir, "embedded-runtime-report.json").writeText(result.toString(2))
        val version = result.getString("python").split('.').map(String::toInt)
        assertTrue(version[0] == 3 && version[1] >= 11)
        assertEquals(EmbeddedAudioDownloader.YTDLP_VERSION, result.getString("ytDlp"))
        assertEquals("0.9.0", result.getString("ejs"))
        assertTrue(result.getBoolean("quickJsEjsLoaded"))
    }

    @Test fun cancellationTerminatesProcessGroupAndRemovesTemporaryWork() {
        EmbeddedAudioDownloader.runtimeDiagnostics(context)
        val before = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("runtime-check-") }.toSet()
        var childPid: Int? = null
        val started = SystemClock.elapsedRealtime()
        try {
            EmbeddedAudioDownloader.runtimeDiagnostics(context, cancelled = {
                val job = context.cacheDir.listFiles().orEmpty().firstOrNull { it.name.startsWith("runtime-check-") && it !in before }
                childPid = runCatching { File(job, "child.pid").readText().toInt() }.getOrNull() ?: childPid
                childPid != null || SystemClock.elapsedRealtime() - started > 25_000
            }, waitForCancellation = true)
            fail("Expected cancellation")
        } catch (_: CancellationException) { /* Expected typed cancellation, not generic download error. */ }
        assertNotNull("Cancellation reached an actual descendant", childPid)
        val deadline = SystemClock.elapsedRealtime() + 2_000
        fun running(): Boolean = runCatching { Os.kill(childPid!!, 0); true }.getOrDefault(false)
        while (running() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
        assertFalse("Python descendant exited", running())
        assertEquals(before, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("runtime-check-") }.toSet())
        assertTrue(Thread.getAllStackTraces().keys.none { it.name in setOf("youtube-output", "youtube-error") && it.isAlive })
    }

    @Test fun publicTestVideoDownloadsDecodesAndCommitsFourMaps() {
        val url = InstrumentationRegistry.getArguments().getString("videoUrl")
            // Official Blender Foundation CC-BY movie; confirmed finite 597 s, below our limit.
            ?: "https://www.youtube.com/watch?v=YE7VzlLtp-4"
        val own = File(context.cacheDir, "download-fixture-${UUID.randomUUID()}").apply { check(mkdir()) }
        val report = JSONObject().put("scope", "Real public network download, Android decoder, private library import; no audio playback")
        var downloadedParent: File? = null
        try {
            EmbeddedAudioDownloader.download(context, url, { false }, {}).use { audio ->
                downloadedParent = audio.file.parentFile
                val bytes = audio.file.length()
                assertTrue(bytes in 1..AudioDecoder.MAX_FILE_BYTES)
                val pcm = AudioDecoder.decode(audio.file)
                assertTrue("Finite playable PCM", pcm.isNotEmpty() && pcm.all { it.isFinite() && abs(it) <= 1.01f })
                assertTrue("Not a silent reference-only import", pcm.any { abs(it) > .005f })
                val duration = pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE
                assertTrue(duration > 0 && duration <= 600)
                val repository = SongRepository(context, File(own, "library"))
                assertNotNull("Known public video metadata supplies a downloaded thumbnail", audio.cover)
                val song = repository.importDownloaded(audio)
                assertEquals(Difficulty.entries.toSet(), song.charts.keys)
                assertTrue(song.charts.values.all { it.notes.isNotEmpty() })
                assertEquals(1, repository.list().size)
                assertEquals(bytes, repository.audioFile(song.id).length())
                assertArrayEquals(audio.file.readBytes(), repository.audioFile(song.id).readBytes())
                val storedCover = File(repository.audioFile(song.id).parentFile, SongCover.FILE_NAME)
                assertTrue(storedCover.length() in 1..SongCover.MAX_STORED_BYTES.toLong())
                val bitmap = requireNotNull(BitmapFactory.decodeFile(storedCover.path))
                try {
                    assertTrue(bitmap.width in 1..SongCover.MAX_EDGE && bitmap.height in 1..SongCover.MAX_EDGE)
                    report.put("thumbnailWidth", bitmap.width).put("thumbnailHeight", bitmap.height)
                        .put("thumbnailBytes", storedCover.length())
                } finally { bitmap.recycle() }
                report.put("bytes", bytes).put("extension", audio.file.extension).put("decodedSeconds", duration)
                    .put("maps", JSONObject().apply { song.charts.forEach { (d, c) -> put(d.name, c.notes.size) } })
            }
            assertFalse("Downloaded source cleaned after use", downloadedParent!!.exists())
            report.put("passed", true).put("temporarySourceRemoved", true)
        } catch (error: Throwable) {
            report.put("passed", false).put("error", error.message?.take(300))
            throw error
        } finally {
            own.deleteRecursively()
            File(context.filesDir, "embedded-download-report.json").writeText(report.toString(2))
        }
    }

    @Test fun youtubeSearchReturnsAtMostFiveFiniteMetadataChoicesWithoutAudioFiles() {
        val parent = File(context.cacheDir, "youtube-imports")
        val before = parent.listFiles().orEmpty().map { it.name }.toSet()
        var sawAudio = false
        val results = EmbeddedAudioDownloader.searchYouTube(context, "Blender Big Buck Bunny", cancelled = {
            parent.listFiles().orEmpty().filter { it.name !in before }.forEach { job ->
                if (job.walkTopDown().any { it.name.startsWith("audio.") }) sawAudio = true
            }
            false
        })
        assertTrue("A known public query has finite selectable results", results.isNotEmpty())
        assertTrue(results.size <= 5)
        assertEquals(results.size, results.map { it.videoId }.distinct().size)
        assertTrue(results.all { it.durationSeconds > 0 && it.durationSeconds <= 600 && it.title.isNotBlank() })
        results.forEach { value ->
            assertEquals(value.canonicalUrl, cz.garon.pulselane.core.SourceLink.parse(value.canonicalUrl).canonicalUrl)
            value.thumbnailUrl?.let { assertEquals(it, EmbeddedAudioDownloader.trustedThumbnailUrl(it, value.videoId)) }
        }
        assertFalse("Search is metadata only", sawAudio)
        assertEquals(before, parent.listFiles().orEmpty().map { it.name }.toSet())
        File(context.filesDir, "youtube-search-report.json").writeText(JSONObject().put("count", results.size)
            .put("audioFilesObserved", sawAudio).put("ownedWorkRemoved", true)
            .put("results", org.json.JSONArray(results.map { JSONObject().put("id", it.videoId)
                .put("title", it.title).put("duration", it.durationSeconds).put("thumbnail", it.thumbnailUrl) })).toString(2))
    }
}
