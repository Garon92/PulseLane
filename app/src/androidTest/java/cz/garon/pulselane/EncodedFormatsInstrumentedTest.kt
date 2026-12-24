package cz.garon.pulselane

import android.content.Intent
import android.media.AudioTrack
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Actual container/codec -> import -> streaming AudioTrack. No network or acoustic-output claim. */
@RunWith(AndroidJUnit4::class)
class EncodedFormatsInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun aacM4aRetainsAttacksImportIdentityAndNativePlayback() = runFormat("aac-m4a")
    @Test fun opusWebmRetainsAttacksImportIdentityAndNativePlayback() = runFormat("opus-webm")
    @Test fun opusOggRetainsAttacksImportIdentityAndNativePlayback() = runFormat("opus-ogg")
    @Test fun flacRetainsAttacksImportIdentityAndNativePlayback() = runFormat("flac")

    private fun runFormat(id: String) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("silentAudioTests") == "true" && args.getString("encodedFormatsQa") == "true") {
            "Run only on the owned silent emulator with explicit encodedFormatsQa"
        }
        val owner = requireNotNull(args.getString("encodedFormatsOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val manifest = instrumentation.context.assets.open("encoded-formats/manifest.json").bufferedReader().use {
            JSONObject(it.readText())
        }
        val fixtures = manifest.getJSONArray("fixtures")
        val fixture = (0 until fixtures.length()).map(fixtures::getJSONObject).single { it.getString("id") == id }
        // Expectations are authored in the test, not inferred from the candidate decoder or mapper.
        val attacks = List(8) { 1.0 + it * .5 } + List(10) { 7.0 + it * .5 }
        val authored = manifest.getJSONArray("attack_seconds")
        assertEquals(attacks.size, authored.length())
        attacks.forEachIndexed { i, expected -> assertEquals(expected, authored.getDouble(i), 0.0) }
        val own = File(context.cacheDir, "encoded-format-${UUID.randomUUID()}").apply { check(mkdir()) }
        val source = File(own, "original.${fixture.getString("extension")}")
        val library = File(own, "library")
        val cache = File(own, "playback").apply { check(mkdir()) }
        val report = JSONObject().put("schema_version", 1).put("format", id).put("owner_token", owner)
            .put("scope", "Original encoded fixture; Android decode, analysis, import, streaming bytes and native AudioTrack EOF. No network/provider or acoustic-output proof.")
        var failure: Throwable? = null
        try {
            instrumentation.context.assets.open("encoded-formats/${fixture.getString("asset")}").use { input ->
                source.outputStream().use(input::copyTo)
            }
            val sourceSha = sha(source.readBytes())
            assertEquals(fixture.getString("sha256"), sourceSha)
            assertEquals(fixture.getLong("bytes"), source.length())
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.path)
                val audio = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                    .single { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                val trackMime = audio.getString(MediaFormat.KEY_MIME)
                // AOSP FLACExtractor decodes before exposing its track: audio/raw is
                // legitimate here. Source identity is still pinned to actual FLAC bytes.
                if (id == "flac") {
                    assertArrayEquals("fLaC".toByteArray(Charsets.US_ASCII), source.readBytes().copyOf(4))
                    assertTrue("FLAC track is encoded or extractor-decoded PCM", trackMime in setOf("audio/flac", "audio/raw"))
                } else assertEquals(fixture.getString("mime"), trackMime)
                assertEquals(48_000, audio.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertEquals(2, audio.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                report.put("input_format", audio.toString())
            } finally { extractor.release() }
            val repository = SongRepository(context, library)
            val imported = repository.importFile(source, "Original codec fixture $id")
            val storedSource = repository.audioFile(imported.id)
            assertArrayEquals("Imported source stays byte-identical", source.readBytes(), storedSource.readBytes())
            val pcm = AudioDecoder.decode(storedSource)
            assertEquals("Known authored duration", 12.5, pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, .060)
            assertTrue(pcm.all { it.isFinite() && abs(it) <= 1f })
            assertTrue("Actual signal decoded", pcm.maxOf { abs(it) } > .3f)
            val first = pcm.indexOfFirst { abs(it) > .10f }.toDouble() / AudioDecoder.SAMPLE_RATE
            assertEquals("Absolute first attack; no decoder-derived schedule offset", 1.0, first, .040)
            for ((from, until) in listOf(.1 to .8, 5.0 to 6.7, 11.9 to 12.3)) {
                val quiet = pcm.slice((from * AudioDecoder.SAMPLE_RATE).toInt() until (until * AudioDecoder.SAMPLE_RATE).toInt())
                assertTrue("Encoded rest $from..$until stays quiet", quiet.maxOf { abs(it) } < .003f)
            }
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            val evidence = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody).map { it.timeSeconds }
            val detected = attacks.count { expected -> evidence.any { abs(it - expected) <= .040 } }
            report.put("source_sha256", sourceSha).put("canonical_fingerprint", analysis.fingerprint)
                .put("duration_seconds", analysis.durationSeconds).put("first_attack_seconds", first)
                .put("detected_known_attacks", detected).put("expected_attacks", JSONArray(attacks))
            assertEquals("Detector must supply all known attacks", 18, detected)
            val fresh = ChartGenerator.generateAll(analysis)
            val restored = SongRepository(context, library).get(imported.id)
            assertEquals(Difficulty.entries.toSet(), restored.charts.keys)
            val charts = JSONArray(); report.put("charts", charts)
            for (level in Difficulty.entries) {
                val chart = restored.charts.getValue(level)
                assertEquals("Independent Android decode/regenerate $level", fresh.getValue(level).toCanonicalJson(), chart.toCanonicalJson())
                assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(analysis, level).toCanonicalJson())
                for (variant in listOf(0, 3)) {
                    val value = if (variant == 0) chart else ChartGenerator.generate(analysis, level, variant)
                    assertEquals(value.toCanonicalJson(), ChartGenerator.generate(analysis, level, variant).toCanonicalJson())
                    HoldGame.validateChart(value)
                    val heads = value.notes.map { it.timeSeconds }.distinct()
                    assertTrue("Nonempty $level/$variant", heads.isNotEmpty())
                    assertTrue("Every $level/$variant head belongs to an authored attack, including silence",
                        heads.all { actual -> attacks.any { abs(actual - it) <= .040 } })
                    val coverage = attacks.count { expected -> heads.any { abs(it - expected) <= .040 } }
                    if (level == Difficulty.EXTREME) assertTrue("Extreme preserves at least 16/18 attacks", coverage >= 16)
                    charts.put(JSONObject().put("difficulty", level.name).put("variant", variant)
                        .put("notes", value.notes.size).put("known_attack_coverage", coverage))
                }
            }
            val document = File(library, "${imported.id}/song.json")
            val savedDocument = document.readBytes()
            val duplicate = File(own, "renamed-download.bin").apply { writeBytes(source.readBytes()) }
            assertEquals("Same encoded bytes under another name deduplicate", imported.id, repository.importFile(duplicate).id)
            assertEquals(1, repository.list().size)
            assertArrayEquals("Current duplicate leaves stored map unchanged", savedDocument, document.readBytes())
            assertEquals(setOf(imported.id), library.list()!!.toSet())
            // Since task 2.1 the import also keeps the analysis for later mapper versions.
            assertEquals(setOf("audio.source", AnalysisStore.FILE_NAME, "song.json"), File(library, imported.id).list()!!.toSet())
            assertEquals(imported.originalFingerprint,
                AnalysisStore.decode(File(library, "${imported.id}/${AnalysisStore.FILE_NAME}").readBytes()).fingerprint)
            val cancelledRoot = File(own, "cancelled")
            try { SongRepository(context, cancelledRoot).importFile(source, cancelled = { true }); fail("Import must cancel") }
            catch (_: CancellationException) { /* No publication is allowed. */ }
            assertTrue(cancelledRoot.listFiles().orEmpty().isEmpty())
            val index = requireNotNull(PlaybackIndex.parse(restored.playbackMetadata))
            report.put("playback_index", index.json())
            PlayablePcmDecoder.prepare(storedSource, cache).use { reference ->
                assertEquals(48_000, reference.sampleRate)
                assertEquals(reference.preparationMode, index.mode)
                val preparedMetadata = JSONObject(reference.metadataJson)
                report.put("prepared_metadata", preparedMetadata)
                when (reference.preparationMode) {
                    PcmPreparationMode.DIRECT_KNOWN -> {
                        assertEquals(2, reference.channelCount)
                        assertTrue(preparedMetadata.isNull("compatibility_reason"))
                    }
                    PcmPreparationMode.COMPATIBILITY_MONO_V1 -> {
                        // Ogg exposes native stereo mask3 through the public Java-mask
                        // contract (stereo12). The existing conservative policy mixes mono;
                        // require that specific reason and independently prove every sample.
                        assertEquals("mask_conflicts_with_verified_channel_order", preparedMetadata.getString("compatibility_reason"))
                        assertEquals(1, reference.channelCount)
                        assertEquals(RawPcmEncoding.F32_LE, reference.encoding)
                    }
                }
                report.put("raw_stereo_pcm_or_exact_mean_verified", verifyRawDecoderFrames(storedSource, reference))
                    .put("playback_channels", reference.channelCount)
                    .put("stereo_preserved", reference.channelCount == 2)
                assertEquals(reference.frameCount, index.frames)
                assertEquals(12.5, reference.durationSeconds, .060)
                StreamingSongAudio(storedSource, cache, index).use { streamed ->
                    assertEquals(reference.layout.sampleRate, streamed.layout.sampleRate)
                    assertEquals(reference.layout.channelCount, streamed.layout.channelCount)
                    assertEquals(reference.layout.sourceEncoding, streamed.layout.sourceEncoding)
                    assertEquals(reference.layout.channelOrder, streamed.layout.channelOrder)
                    reference.openReader().use { expected -> streamed.openReader().use { actual ->
                        val digest = MessageDigest.getInstance("SHA-256")
                        val expectedBytes = ByteArray(997 * reference.bytesPerFrame)
                        val actualBytes = ByteArray(expectedBytes.size)
                        var frames = 0L
                        while (true) {
                            val count = expected.readFrames(expectedBytes, 997)
                            assertEquals(count, actual.readFrames(actualBytes, 997))
                            if (count == 0) break
                            val size = count * reference.bytesPerFrame
                            assertArrayEquals(expectedBytes.copyOf(size), actualBytes.copyOf(size))
                            digest.update(actualBytes, 0, size); frames += count
                        }
                        assertEquals(reference.frameCount, frames)
                        assertEquals(reference.pcmSha256, hex(digest.digest()))
                        for (frame in listOf(179L, reference.frameCount - 131, 48_317L)) {
                            expected.seekToFrame(frame); actual.seekToFrame(frame)
                            assertEquals(131, expected.readFrames(expectedBytes, 131))
                            assertEquals(131, actual.readFrames(actualBytes, 131))
                            assertArrayEquals(expectedBytes.copyOf(131 * reference.bytesPerFrame), actualBytes.copyOf(131 * reference.bytesPerFrame))
                        }
                    } }
                }
                // A fresh streaming producer exercises actual on-demand decoding during native playback.
                StreamingSongAudio(storedSource, cache, index).use { streamed ->
                    report.put("native_playback", exerciseNativeTail(streamed, reference, index.gain))
                }
                report.put("prepared_pcm_sha256", reference.pcmSha256).put("source_frames", reference.frameCount)
            }
            assertTrue("Prepared and streaming scratch removed", cache.list()!!.isEmpty())
            assertEquals(sourceSha, sha(storedSource.readBytes()))
            report.put("status", "passed").put("duplicate_id_preserved", true).put("cancelled_import_unpublished", true)
        } catch (problem: Throwable) {
            failure = problem; report.put("status", "failed").put("error", problem.toString())
        } finally {
            runCatching { check(own.deleteRecursively() && !own.exists()) }.onFailure {
                if (failure == null) failure = it else failure!!.addSuppressed(it)
            }
            report.put("owned_files_removed", !own.exists())
            if (failure != null) report.put("status", "failed")
            File(context.filesDir, "encoded-format-$id-report.json").writeText(report.toString(2))
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nEncoded format $id: $report\n") })
        }
        failure?.let { throw it }
    }

    /** Separate Android decode. No production compatibility converter creates the oracle. */
    private fun verifyRawDecoderFrames(source: File, reference: PlayablePcmAudioFile): Boolean {
        var frames = 0L
        reference.openReader().use { prepared ->
            AudioDecoder.visitBuffers(source, { false }) { data, format, _ ->
                assertEquals("The encoded stereo signal really decodes as two channels", 2, format.channels)
                assertEquals(48_000, format.sampleRate)
                val count = data.remaining() / format.bytesPerFrame
                val actual = ByteArray(count * reference.bytesPerFrame)
                assertEquals(count, prepared.readFrames(actual, count))
                if (reference.preparationMode == PcmPreparationMode.DIRECT_KNOWN) {
                    assertEquals(reference.encoding, format.encoding)
                    val raw = ByteArray(data.remaining()).also { data.get(it) }
                    assertArrayEquals("Every direct stereo PCM byte", raw, actual)
                } else {
                    assertEquals(SourceChannelMask(ChannelMaskDomain.JAVA_POSITION, 3), format.mask)
                    val raw = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                    val mixed = ByteBuffer.wrap(actual).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(count) {
                        val left = decodedSample(raw, format.encoding).coerceIn(-1.0, 1.0)
                        val right = decodedSample(raw, format.encoding).coerceIn(-1.0, 1.0)
                        val expected = ((left + right) / 2.0).toFloat()
                        assertEquals("Independent arithmetic mean at source frame $frames", expected.toRawBits(), mixed.int)
                        frames++
                    }
                }
                if (reference.preparationMode == PcmPreparationMode.DIRECT_KNOWN) frames += count
            }
            assertEquals(reference.frameCount, frames)
            assertEquals(0, prepared.readFrames(ByteArray(reference.bytesPerFrame), 1))
        }
        return true
    }

    private fun decodedSample(data: ByteBuffer, encoding: RawPcmEncoding): Double = when (encoding) {
        RawPcmEncoding.U8 -> ((data.get().toInt() and 255) - 128) / 128.0
        RawPcmEncoding.S16_LE -> data.short / 32768.0
        RawPcmEncoding.S24_LE -> ((data.get().toInt() and 255) or ((data.get().toInt() and 255) shl 8) or
            (data.get().toInt() shl 16)) / 8388608.0
        RawPcmEncoding.S32_LE -> data.int / 2147483648.0
        RawPcmEncoding.F32_LE -> data.float.toDouble().also { assertTrue(it.isFinite()) }
    }

    private fun exerciseNativeTail(streamed: StreamingSongAudio, reference: PlayablePcmAudioFile, gain: Double): JSONObject {
        val hostId = UUID.randomUUID().toString()
        var scenario: ActivityScenario<GameActivity>? = null
        var hostWorker: ExecutorService? = null
        var player: GuardedPcmAudioTrackPlayer? = null
        val completions = AtomicInteger()
        val callbacksOnMain = AtomicBoolean(true)
        var failure: Throwable? = null
        var result: JSONObject? = null
        try {
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, hostId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(hostId)
            await("foreground fixture", 10_000) { ui.onActivity {
                hostWorker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            val audio = GuardedPcmAudioTrackPlayer(streamed, object : GuardedPcmAudioTrackPlayer.Listener {
                override fun onCompletion(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) {
                    if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false)
                    completions.incrementAndGet()
                }
            }).also { player = it }
            fun healthy(label: String, condition: () -> Boolean) = await(label, 8_000) {
                check(audio.error == null) { "Native error: ${audio.error}" }
                check(!audio.attemptInvalid) { "Native interruption: ${audio.interruption}" }
                check(audio.state != GuardedPcmAudioTrackPlayer.State.CLOCK_UNAVAILABLE) { "Native timestamp unavailable" }
                condition()
            }
            audio.prepare()
            healthy("native ready") { audio.state == GuardedPcmAudioTrackPlayer.State.READY }
            val startFrame = 11L * streamed.sampleRate + 2_717 // Inside an attack even with the allowed 40ms codec offset.
            val request = audio.seekToFrame(startFrame)
            healthy("exact tail seek") { audio.positioned?.requestId == request }
            val prepared = reference.asPlaybackSource()
            val gained = object : PcmPlaybackSource by prepared { override val playbackGain = gain }
            val expectedPrefix = PcmOutputFrameReader.open(gained, 32).use { reader ->
                reader.seekToFrame(startFrame)
                val bytes = ByteArray(32 * gained.layout.outputBytesPerFrame)
                assertEquals(32, reader.readFrames(bytes, 32))
                assertTrue("Submitted prefix contains real decoded audio", bytes.take(32).any { it != 0.toByte() })
                hex(bytes.copyOf(32))
            }
            audio.play()
            healthy("native presentation advances") {
                audio.state == GuardedPcmAudioTrackPlayer.State.PLAYING &&
                    audio.snapshot.sourceWrittenFrames > streamed.sampleRate / 4 &&
                    audio.snapshot.playbackHeadFrames > (audio.snapshot.firstSourceNativeFrame ?: Long.MAX_VALUE) + streamed.sampleRate / 5
            }
            val running = audio.snapshot
            assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP, running.clockKind)
            assertEquals(startFrame, requireNotNull(running.firstWriteSourceFrame))
            assertEquals(expectedPrefix, running.firstWritePrefixHex)
            val native = readNative(audio)
            assertTrue(native.getLong("head_frames") >= running.playbackHeadFrames)
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, native.getInt("play_state"))
            assertEquals(streamed.sampleRate, native.getInt("sample_rate"))
            assertEquals(streamed.channelCount, native.getInt("channels"))
            healthy("native EOF") { audio.state == GuardedPcmAudioTrackPlayer.State.COMPLETED && completions.get() == 1 }
            val completed = audio.snapshot
            val end = requireNotNull(audio.completionAnchor)
            assertEquals(streamed.frameCount - startFrame, completed.sourceWrittenFrames)
            assertEquals(requireNotNull(completed.firstSourceNativeFrame) + streamed.frameCount - startFrame, end.endNativeFrame)
            assertTrue(end.observedHeadFrames >= end.endNativeFrame)
            assertEquals(streamed.durationSeconds, requireNotNull(audio.positionSeconds()), .000001)
            assertTrue(callbacksOnMain.get())
            assertEquals(GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.ACCEPTED, audio.outputNegotiation.status)
            result = JSONObject().put("source_start_frame", startFrame).put("native", native)
                .put("first_submitted_prefix_hex", completed.firstWritePrefixHex)
                .put("source_frames_submitted", completed.sourceWrittenFrames).put("native_eof_frame", end.endNativeFrame)
                .put("native_eof_observed_head", end.observedHeadFrames).put("epoch", end.epoch)
                .put("clock", completed.clockKind.name).put("completion_callbacks", completions.get())
        } catch (problem: Throwable) { failure = problem }
        finally {
            fun cleanup(action: () -> Unit) { runCatching(action).onFailure {
                if (failure == null) failure = it else failure!!.addSuppressed(it)
            } }
            cleanup { player?.release(); check(player?.awaitReleased(6_000) != false) }
            cleanup { scenario?.close(); check(hostWorker?.awaitTermination(5, TimeUnit.SECONDS) != false) }
        }
        failure?.let { throw it }
        return requireNotNull(result).put("native_worker_joined", true)
    }

    private fun readNative(player: GuardedPcmAudioTrackPlayer): JSONObject {
        val handler = field<Handler>(player, "worker")
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<JSONObject>?>()
        val command = Runnable {
            try { result.set(runCatching {
                val track = requireNotNull(field<AudioTrack?>(player, "track"))
                JSONObject().put("head_frames", track.playbackHeadPosition.toLong() and 0xffffffffL)
                    .put("play_state", track.playState).put("sample_rate", track.sampleRate).put("channels", track.channelCount)
            }) } finally { done.countDown() }
        }
        check(handler.post(command))
        try { check(done.await(2, TimeUnit.SECONDS)); return requireNotNull(result.get()).getOrThrow() }
        finally { handler.removeCallbacks(command) }
    }

    private fun await(label: String, milliseconds: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + milliseconds
        do { if (condition()) return; SystemClock.sleep(10) } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out: $label")
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
