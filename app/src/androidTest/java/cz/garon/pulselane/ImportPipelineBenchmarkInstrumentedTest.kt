package cz.garon.pulselane

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.SourceLink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real downloads and real decoder/maps in an isolated library; no artificial timing delays.
 * Wall time is descriptive: network/cache/order variation can outweigh the actual overlap. */
@RunWith(AndroidJUnit4::class)
class ImportPipelineBenchmarkInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun realDownloadAndMapIntervalsComparePipelinedAndSerialExecution() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit network pipeline benchmark", args.getString("importPipelineQa") == "true")
        val owner = requireNotNull(args.getString("importPipelineOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        val urls = listOf("videoUrl", "videoUrl2").map { SourceLink.parse(requireNotNull(args.getString(it))).canonicalUrl }
        require(urls.distinct().size == 2) { "Two distinct explicitly chosen public videos are required" }
        val timeout = args.getString("importPipelineTimeoutSeconds")?.toLong() ?: 900L
        require(timeout in 60..1800)
        val folder = File(context.cacheDir, "pipeline-benchmark-$owner")
        require(!folder.exists() && folder.mkdir())
        val reportFile = File(context.filesDir, "import-pipeline-$owner-report.json")
        require(!reportFile.exists())
        val originalLibrary = libraryPins(File(context.filesDir, "songs"))
        val originalWork = File(context.cacheDir, "youtube-imports").list().orEmpty().toSet()
        val rounds = JSONArray()
        val report = JSONObject().put("status", "running").put("owner_token", owner)
            .put("scope", "Actual public network downloads and actual decoder/map imports through the production scheduler; isolated libraries, no playback or injected delays")
            .put("limitation", "Two sequential measurements are not a controlled network speed experiment. Report observed overlap and wall times; do not infer a universal speedup.")
            .put("download_interval", "EmbeddedAudioDownloader.download call including metadata/audio/cover; subsequent source SHA-256 work is excluded")
            .put("urls", JSONArray(urls)).put("rounds", rounds)
        fun save() = reportFile.writeText(report.toString(2))
        save()
        var safeToRemove = true
        try {
            // Remove runtime extraction/startup from the measured serial-vs-pipeline contrast.
            report.put("runtime", EmbeddedAudioDownloader.runtimeDiagnostics(context))
            val order = if (args.getString("importPipelineFirst") == "true") listOf(true, false) else listOf(false, true)
            report.put("execution_order", JSONArray(order.map { if (it) "pipeline" else "serial" }))
            val results = mutableMapOf<Boolean, Round>()
            for (prefetch in order) {
                val row = JSONObject().put("mode", if (prefetch) "pipeline" else "serial").put("status", "running")
                rounds.put(row); save()
                safeToRemove = false
                val result = runRound(urls, File(folder, if (prefetch) "pipeline" else "serial"), prefetch, timeout, row)
                safeToRemove = true
                results[prefetch] = result
                row.put("status", "passed"); save()
            }
            val serial = results.getValue(false)
            val pipeline = results.getValue(true)
            assertEquals("Canonical audio/map inputs must match before comparing timings", serial.identities, pipeline.identities)
            assertEquals("Serial control has no acquisition/map overlap", 0L, serial.overlapNanos)
            report.put("identical_canonical_audio_and_maps", true)
                .put("serial_wall_ms", serial.wallNanos / 1e6).put("pipeline_wall_ms", pipeline.wallNanos / 1e6)
                .put("observed_wall_ratio_serial_over_pipeline", serial.wallNanos.toDouble() / pipeline.wallNanos)
                .put("pipeline_overlap_ms", pipeline.overlapNanos / 1e6)
                .put("actual_overlap_observed", pipeline.overlapNanos > 0)
            assertTrue("This particular run must observe actual network/map phase overlap", pipeline.overlapNanos > 0)
            assertEquals(originalLibrary, libraryPins(File(context.filesDir, "songs")))
            assertEquals(originalWork, File(context.cacheDir, "youtube-imports").list().orEmpty().toSet())
            report.put("original_library_preserved", true).put("download_resources_removed", true).put("status", "passed")
        } catch (error: Throwable) {
            if (rounds.length() > 0) rounds.getJSONObject(rounds.length() - 1).let { last ->
                if (last.optString("status") == "running") last.put("status", "failed")
                safeToRemove = last.optBoolean("workers_stopped", safeToRemove)
            }
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            report.put("isolated_library_removed", safeToRemove && folder.deleteRecursively())
            save()
        }
    }

    private data class Span(val key: String, val stage: String, val start: Long, val end: Long)
    private data class Round(val wallNanos: Long, val overlapNanos: Long, val identities: Map<String, List<String>>)

    private fun runRound(urls: List<String>, folder: File, prefetch: Boolean, timeout: Long, row: JSONObject): Round {
        val repository = SongRepository(context, folder)
        val spans = CopyOnWriteArrayList<Span>()
        val completed = CopyOnWriteArrayList<Pair<String, Result<LibrarySong>>>()
        val downloaded = CopyOnWriteArrayList<File>()
        val downloadPins = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
        val downloading = AtomicInteger()
        val processing = AtomicInteger()
        val maxDownloading = AtomicInteger()
        val maxProcessing = AtomicInteger()
        val maxReady = AtomicInteger()
        val idle = CountDownLatch(1)
        val finishedAt = AtomicLong()
        val main = Handler(Looper.getMainLooper())
        lateinit var scheduler: ImportPipeline<String, DownloadedAudio, LibrarySong>
        val started = SystemClock.elapsedRealtimeNanos()
        instrumentation.runOnMainSync {
            scheduler = ImportPipeline(
                key = { it }, requiresPreparation = { true },
                prepare = { url, cancelled, progress ->
                    maxDownloading.accumulateAndGet(downloading.incrementAndGet(), ::maxOf)
                    val begin = SystemClock.elapsedRealtimeNanos()
                    var downloadEnded = begin
                    try {
                        val audio = try { EmbeddedAudioDownloader.download(context, url, cancelled, progress) }
                        finally { downloadEnded = SystemClock.elapsedRealtimeNanos() }
                        try {
                            downloaded.add(requireNotNull(audio.file.parentFile))
                            downloadPins[url] = audio.file.length() to sha(audio.file)
                            audio
                        } catch (error: Throwable) {
                            audio.close()
                            throw error
                        }
                    } finally {
                        spans.add(Span(url, "download", begin, downloadEnded))
                        downloading.decrementAndGet()
                    }
                },
                consume = { url, audio, cancelled, progress ->
                    maxProcessing.accumulateAndGet(processing.incrementAndGet(), ::maxOf)
                    val begin = SystemClock.elapsedRealtimeNanos()
                    try { repository.importDownloaded(requireNotNull(audio), cancelled, progress) }
                    finally {
                        spans.add(Span(url, "decode_analyze_maps_commit", begin, SystemClock.elapsedRealtimeNanos()))
                        processing.decrementAndGet()
                    }
                },
                dispatch = { action -> main.post { action() }; Unit },
                changed = { state -> maxReady.accumulateAndGet(state.prefetched, ::maxOf) },
                completed = { url, result -> completed.add(url to result) },
                idle = { finishedAt.set(SystemClock.elapsedRealtimeNanos()); idle.countDown() }, prefetch = prefetch,
            )
            scheduler.enqueue(urls)
        }
        try {
            assertTrue("Network pipeline completes within the explicit QA deadline", idle.await(timeout, TimeUnit.SECONDS))
            assertEquals(urls, completed.map { it.first })
            val identities = linkedMapOf<String, List<String>>()
            val songs = JSONArray()
            for ((url, result) in completed) {
                val song = result.getOrThrow()
                assertEquals(Difficulty.entries.toSet(), song.charts.keys)
                assertTrue(song.charts.values.all { it.notes.isNotEmpty() })
                identities[url] = listOf(song.originalFingerprint) + Difficulty.entries.map {
                    sha(song.charts.getValue(it).toCanonicalJson().toByteArray(Charsets.UTF_8))
                }
                val source = downloadPins.getValue(url)
                songs.put(JSONObject().put("url", url).put("source_bytes", source.first).put("source_sha256", source.second)
                    .put("pcm_and_map_identities", JSONArray(identities.getValue(url))))
            }
            assertEquals(1, maxDownloading.get())
            assertEquals(1, maxProcessing.get())
            assertTrue(maxReady.get() <= 1)
            assertTrue("Every prepared download owner is closed after its consumer", downloaded.none { it.exists() })
            val downloads = spans.filter { it.stage == "download" }
            val consumes = spans.filter { it.stage == "decode_analyze_maps_commit" }
            val overlap = downloads.sumOf { download -> consumes.sumOf { consume ->
                (minOf(download.end, consume.end) - maxOf(download.start, consume.start)).coerceAtLeast(0)
            } }
            row.put("wall_ms", (finishedAt.get() - started) / 1e6).put("overlap_ms", overlap / 1e6)
                .put("max_simultaneous_downloads", maxDownloading.get()).put("max_simultaneous_map_workers", maxProcessing.get())
                .put("max_prefetched", maxReady.get()).put("songs", songs)
                .put("phase_intervals_ms", JSONArray().apply { spans.sortedBy { it.start }.forEach { span ->
                    put(JSONObject().put("url", span.key).put("phase", span.stage)
                        .put("start", (span.start - started) / 1e6).put("end", (span.end - started) / 1e6))
                } })
            return Round(finishedAt.get() - started, overlap, identities)
        } finally {
            instrumentation.runOnMainSync { scheduler.cancel() }
            val stopped = idle.await(30, TimeUnit.SECONDS)
            instrumentation.runOnMainSync { scheduler.close() }
            val allStopped = stopped && downloading.get() == 0 && processing.get() == 0
            row.put("workers_stopped", allStopped)
            check(allStopped) { "Workers did not stop; isolated data must remain for diagnosis" }
        }
    }

    private fun libraryPins(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).path to sha(it) }
    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
        }
        return hex(digest.digest())
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
