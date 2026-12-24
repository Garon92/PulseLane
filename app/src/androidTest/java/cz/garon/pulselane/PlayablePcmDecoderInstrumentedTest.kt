package cz.garon.pulselane

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.ceil

/** Decode/cache only. Manual samples and frozen prior MP3 append hashes; no AudioTrack or analysis FFT. */
@RunWith(AndroidJUnit4::class)
class PlayablePcmDecoderInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var deadline = Long.MAX_VALUE
    private fun cancelled() = Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() >= deadline
    private fun checkpoint() { if (cancelled()) throw CancellationException("PCM compatibility test exceeded45s") }

    @Test fun actualBufferFormatsKeepManualFramesAndPriorMp3AxisWithOwnedCancellation() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit decode-only compatibility experiment", args.getString("pcmCompatibilityQa") == "true")
        check(Build.VERSION.SDK_INT == 35) // Prior MP3 raw hashes are pinned to this decoder experiment, not every vendor.
        val owner = requireNotNull(args.getString("pcmCompatibilityOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val own = File(parent, "pcm-compatibility-${UUID.randomUUID()}")
        check(own.mkdir() && own.canonicalFile == own)
        val cache = File(own, "cache")
        val source = File(own, "source.audio")
        val sentinel = File(own, "sentinel")
        val started = SystemClock.elapsedRealtime(); deadline = started + 45_000
        val rows = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("cases", rows)
            .put("playback_performed", false).put("library_or_records_touched", false)
        var failure: Throwable? = null
        try {
            check(cache.mkdir()); check(sentinel.createNewFile()); sentinel.writeText("owned sentinel, not decoder cache")
            for (fixture in MANUAL) {
                checkpoint()
                val row = JSONObject().put("id", fixture.id).put("authored_rate", fixture.rate)
                    .put("authored_channels", fixture.channels).put("authored_frames", FRAMES)
                    .put("authored_wave_mask", if (fixture.channels > 2) 0 else JSONObject.NULL)
                rows.put(row)
                writeWave(source, fixture)
                val originalSha = sha(source)
                if (fixture.channels == 3) {
                    // Prove this unspecified-layout source is accepted by the existing import decoder.
                    val canonical = AudioDecoder.decode(source, ::cancelled)
                    assertEquals(ceil(FRAMES * AudioDecoder.SAMPLE_RATE.toDouble() / fixture.rate).toInt(), canonical.size)
                    row.put("existing_import_decoder_accepted", true).put("canonical_sample_count", canonical.size)
                }
                PlayablePcmDecoder.prepare(source, cache, ::cancelled).use { pcm ->
                    val mono = fixture.channels == 3
                    assertEquals(fixture.rate, pcm.sampleRate); assertEquals(FRAMES.toLong(), pcm.frameCount)
                    assertEquals(if (mono) 1 else fixture.channels, pcm.channelCount)
                    assertEquals(if (mono) RawPcmEncoding.F32_LE else RawPcmEncoding.S16_LE, pcm.encoding)
                    assertEquals(if (mono) PcmPreparationMode.COMPATIBILITY_MONO_V1 else PcmPreparationMode.DIRECT_KNOWN, pcm.preparationMode)
                    val metadata = verifyMetadata(pcm, originalSha)
                    if (mono) assertEquals("layout_not_in_verified_direct_table", metadata.getString("compatibility_reason"))
                    else assertTrue(metadata.isNull("compatibility_reason"))
                    val formats = metadata.getJSONArray("format_events")
                    for (i in 0 until formats.length()) {
                        val format = formats.getJSONObject(i)
                        assertEquals(fixture.rate, format.getInt("sample_rate"))
                        assertEquals(fixture.channels, format.getInt("channels"))
                        assertEquals("S16_LE", format.getString("encoding"))
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var frame = 0
                    pcm.openReader().use { reader ->
                        val bytes = ByteArray(131 * pcm.bytesPerFrame)
                        while (true) {
                            checkpoint()
                            val count = reader.readFrames(bytes, 131)
                            if (count == 0) break
                            val data = ByteBuffer.wrap(bytes, 0, count * pcm.bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
                            repeat(count) {
                                if (mono) assertEquals("Manual mono frame$frame", MONO_BITS[frame % 8], data.int)
                                else for (channel in 0 until fixture.channels)
                                    assertEquals("Manual frame$frame channel$channel", fixture.words[frame % 8][channel], data.short.toInt())
                                frame++
                            }
                            digest.update(bytes, 0, count * pcm.bytesPerFrame)
                        }
                    }
                    assertEquals(FRAMES, frame); assertEquals(pcm.pcmSha256, hex(digest.digest()))
                    row.put("reader_edges", verifyReaderEdges(pcm) { at, bytes ->
                        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                        if (mono) assertEquals(MONO_BITS[(at % 8).toInt()], data.int)
                        else for (channel in 0 until fixture.channels)
                            assertEquals(fixture.words[(at % 8).toInt()][channel], data.short.toInt())
                    })
                    row.put("metadata", metadata).put("all_manual_frames_exact", true)
                }
                assertEquals(originalSha, sha(source)); assertTrue(cache.list()?.isEmpty() == true)
                row.put("source_sha256", originalSha).put("source_unchanged", true).put("cache_removed", true).put("status", "passed")
                check(source.delete())
            }
            for (fixture in MP3) {
                checkpoint()
                val row = JSONObject().put("id", fixture.name).put("reference", "run-cache-01 prior pcm-file-append-v1 raw output")
                rows.put(row)
                instrumentation.context.assets.open(fixture.name).use { input -> source.outputStream().use { input.copyTo(it) } }
                assertEquals(fixture.sourceSha, sha(source))
                PlayablePcmDecoder.prepare(source, cache, ::cancelled).use { pcm ->
                    assertEquals(PcmPreparationMode.DIRECT_KNOWN, pcm.preparationMode)
                    assertEquals(22050, pcm.sampleRate); assertEquals(1, pcm.channelCount)
                    assertEquals(RawPcmEncoding.S16_LE, pcm.encoding)
                    assertEquals(661500L, pcm.frameCount); assertEquals(30.0, pcm.durationSeconds, 0.0)
                    assertEquals(fixture.pcmSha, pcm.pcmSha256)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var frames = 0L
                    pcm.openReader().use { reader ->
                        val bytes = ByteArray(131 * pcm.bytesPerFrame)
                        while (true) {
                            checkpoint(); val count = reader.readFrames(bytes, 131)
                            if (count == 0) break
                            digest.update(bytes, 0, count * pcm.bytesPerFrame); frames += count
                        }
                    }
                    assertEquals(661500L, frames); assertEquals(fixture.pcmSha, hex(digest.digest()))
                    row.put("metadata", verifyMetadata(pcm, fixture.sourceSha)).put("reader_edges", verifyReaderEdges(pcm))
                        .put("prior_raw_frame_axis_and_all_bytes_exact", true)
                }
                assertEquals(fixture.sourceSha, sha(source)); assertTrue(cache.list()?.isEmpty() == true)
                row.put("source_unchanged", true).put("cache_removed", true).put("status", "passed")
                check(source.delete())
            }
            //44117 stereo frames exceed one WAV decoder block. Cancel only after a genuinely partial owned write.
            writeWave(source, MANUAL[1], 44117)
            val sourceSha = sha(source); val fullBytes = 44117L * 4
            var partial: File? = null; var partialBytes = 0L
            try {
                PlayablePcmDecoder.prepare(source, cache) {
                    if (cancelled()) true else {
                        val directories = requireNotNull(cache.listFiles())
                        check(directories.size <= 1)
                        val directory = directories.singleOrNull()
                        val bytes = directory?.let { File(it, "audio.pcm").length() } ?: 0L
                        if (directory != null && bytes in 1L until fullBytes && !File(directory, "metadata.json").exists()) {
                            check(directory.parentFile == cache && directory.canonicalFile == directory)
                            partial = directory; partialBytes = bytes; true
                        } else false
                    }
                }.use { fail("A partial-write cancellation returned a completed handle") }
            } catch (cancel: CancellationException) {
                // Codec/cache cleanup failures are not a successful cancellation, even if the own directory disappeared.
                if (cancel.suppressed.isNotEmpty()) throw cancel
                // Both assertions below distinguish the intended partial-write cancellation from the deadline.
            }
            assertNotNull("No actual partial-write cancellation was observed", partial)
            assertTrue(partialBytes in 1L until fullBytes && !requireNotNull(partial).exists())
            assertTrue(cache.list()?.isEmpty() == true); assertEquals(sourceSha, sha(source))
            rows.put(JSONObject().put("id", "cancel_after_owned_partial_write").put("status", "passed")
                .put("partial_pcm_bytes", partialBytes).put("full_pcm_bytes", fullBytes).put("partial_directory", partial!!.name)
                .put("partial_removed", true).put("cache_removed", true).put("source_unchanged", true).put("source_sha256", sourceSha))
            assertEquals(6, rows.length()); assertEquals("owned sentinel, not decoder cache", sentinel.readText())
            report.put("status", "passed")
        } catch (problem: Throwable) { failure = problem; report.put("status", "failed").put("error", problem.toString()) }
        finally {
            deadline = Long.MAX_VALUE
            val sentinelPreserved = runCatching { sentinel.isFile && sentinel.readText() == "owned sentinel, not decoder cache" }.getOrDefault(false)
            val cleanup = runCatching {
                check(own.canonicalFile == own && own.parentFile == parent)
                check(requireNotNull(own.list()).all { it in setOf("cache", source.name, sentinel.name) })
                if (cache.exists()) {
                    check(cache.canonicalFile == cache)
                    requireNotNull(cache.listFiles()).forEach(PlayablePcmDecoder::removeOwnedDirectory)
                    check(cache.delete())
                }
                for (file in listOf(source, sentinel)) if (file.exists()) { PlayablePcmDecoder.checkRegular(file); check(file.delete()) }
                check(own.delete() && !own.exists())
            }
            cleanup.exceptionOrNull()?.let { if (failure == null) failure = it else failure!!.addSuppressed(it) }
            if (failure != null) report.put("status", "failed").put("error", failure.toString())
            report.put("own_cache_removed", cleanup.isSuccess).put("sentinel_preserved_before_cleanup", sentinelPreserved)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM compatibility: $report\n") })
        }
        failure?.let { throw it }
    }

    private fun verifyMetadata(pcm: PlayablePcmAudioFile, sourceSha: String): JSONObject {
        val value = JSONObject(pcm.metadataJson)
        assertTrue(value.getBoolean("complete")); assertFalse(value.getBoolean("resampled"))
        assertFalse(value.getBoolean("additional_gapless_trim")); assertFalse(value.getBoolean("playback_performed"))
        assertEquals(sourceSha, value.getString("source_sha256")); assertEquals(pcm.pcmSha256, sha(File(pcm.directory, "audio.pcm")))
        assertEquals(pcm.frameCount, value.getLong("frame_count")); assertEquals(pcm.pcmBytes, value.getLong("pcm_bytes"))
        assertEquals(pcm.frameCount * pcm.bytesPerFrame, pcm.pcmBytes)
        assertEquals(pcm.durationSeconds, pcm.frameCount.toDouble() / pcm.sampleRate, 0.0)
        assertTrue(value.getString("format_evidence").contains("MediaCodec.getOutputFormat(bufferIndex)"))
        assertTrue(value.getLong("format_event_count") > 0); assertEquals(0L, value.getLong("format_events_omitted"))
        val pts = File(pcm.directory, "buffers.tsv"); assertEquals(value.getString("pts_sha256"), sha(pts))
        var frames = 0L; var buffers = 0
        pts.bufferedReader().use { input ->
            assertEquals("first_frame\tframe_count\tpresentation_time_us\tflags", input.readLine())
            while (true) {
                checkpoint(); val line = input.readLine() ?: break; val fields = line.split('\t')
                assertEquals(4, fields.size); assertEquals(frames, fields[0].toLong())
                val count = fields[1].toLong(); assertTrue(count > 0); fields[2].toLong(); fields[3].toInt()
                frames += count; buffers++
            }
        }
        assertEquals(pcm.frameCount, frames); assertEquals(value.getInt("output_buffer_count"), buffers)
        return value
    }

    private fun verifyReaderEdges(pcm: PlayablePcmAudioFile, known: ((Long, ByteArray) -> Unit)? = null): JSONArray {
        val rows = JSONArray()
        pcm.openReader().use { reader ->
            for (at in listOf(0L, 1L, pcm.frameCount - 1, 1L)) {
                reader.seekToFrame(at)
                assertEquals(at * pcm.bytesPerFrame, pcm.byteOffset(at))
                val bytes = ByteArray(2 * pcm.bytesPerFrame) { 0x55 }
                assertEquals(1, reader.readFrames(bytes, 1, pcm.bytesPerFrame))
                assertTrue(bytes.take(pcm.bytesPerFrame).all { it == 0x55.toByte() })
                val actual = bytes.copyOfRange(pcm.bytesPerFrame, bytes.size)
                known?.invoke(at, actual)
                rows.put(JSONObject().put("frame", at).put("raw_hex", hex(actual)))
                if (at == pcm.frameCount - 1) assertEquals(0, reader.readFrames(bytes, 1))
            }
            reader.seekToFrame(pcm.frameCount); assertEquals(0, reader.readFrames(ByteArray(pcm.bytesPerFrame), 1))
        }
        return rows
    }

    private fun writeWave(file: File, fixture: Manual, frames: Int = FRAMES) {
        val payload = frames * fixture.channels * 2; val extended = fixture.channels > 2
        val header = ByteBuffer.allocate(if (extended) 68 else 44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(header.capacity() - 8 + payload).put("WAVEfmt ".toByteArray())
            .putInt(if (extended) 40 else 16).putShort((if (extended) 0xfffe else 1).toShort())
            .putShort(fixture.channels.toShort()).putInt(fixture.rate).putInt(fixture.rate * fixture.channels * 2)
            .putShort((fixture.channels * 2).toShort()).putShort(16)
        if (extended) header.putShort(22).putShort(16).putInt(0) // WAVE unspecified channel order, not a guessed spatial mask.
            .putInt(1).putShort(0).putShort(0x0010).put(byteArrayOf(0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71))
        header.put("data".toByteArray()).putInt(payload)
        FileOutputStream(file).use { out ->
            out.write(header.array())
            val block = ByteBuffer.allocate(131 * fixture.channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 0 until frames) {
                for (sample in fixture.words[frame % 8]) block.putShort(sample.toShort())
                if (!block.hasRemaining() || frame == frames - 1) { out.write(block.array(), 0, block.position()); block.clear() }
            }
        }
        assertEquals((header.capacity() + payload).toLong(), file.length())
    }
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(65536)
        file.inputStream().use { input -> while (true) { checkpoint(); val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) } }
        return hex(digest.digest())
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private data class Manual(val id: String, val rate: Int, val channels: Int, val words: Array<IntArray>)
    private data class PriorMp3(val name: String, val sourceSha: String, val pcmSha: String)
    private companion object {
        const val FRAMES = 8195 // Deliberately unaligned with131-frame reader chunks and common codec blocks.
        val MONO_BITS = intArrayOf(0x3e800000, 0x3e800000, 0, 0xbe800000.toInt(), 0x3e800000, 0, 0xbe800000.toInt(), 0x3e800000)
        val MANUAL = listOf(
            Manual("known_mono_direct", 22050, 1, arrayOf(intArrayOf(0), intArrayOf(8192), intArrayOf(-8192), intArrayOf(32767),
                intArrayOf(-32768), intArrayOf(1), intArrayOf(-1), intArrayOf(16384))),
            Manual("known_stereo_direct", 44100, 2, arrayOf(intArrayOf(8192, -16384), intArrayOf(-8192, 16384), intArrayOf(0, 32767),
                intArrayOf(1, -32768), intArrayOf(32767, 0), intArrayOf(-32768, 1), intArrayOf(1234, -2345), intArrayOf(-4321, 5432))),
            // Independent exact Float answers above: .25,.25,0,-.25,.25,0,-.25,.25. No converter used to form them.
            Manual("three_channel_unspecified_to_mono", 48000, 3, arrayOf(intArrayOf(24576, 0, 0), intArrayOf(8192, 8192, 8192),
                intArrayOf(16384, -16384, 0), intArrayOf(-24576, 0, 0), intArrayOf(12288, 12288, 0), intArrayOf(0, 0, 0),
                intArrayOf(-12288, -12288, 0), intArrayOf(0, 0, 24576)))
        )
        // Pinned previously completed run-cache-01/samples.json; these are not computed by the candidate under test.
        val MP3 = listOf(
            PriorMp3("pulse-fixture-cbr.mp3", "0cab661ae5ce23457f527b7a278db9a0cb087374ead5613b834f984839b6a50c",
                "b2103a0e044ff3d259a4123fa12751bfd0dfa9e1d37088426adda5bbd1f49e5d"),
            PriorMp3("pulse-fixture-vbr.mp3", "dd448840460452bbdc719c47841c9b12a22e060a780378c2c7f5a45ce36600e9",
                "3c3a6e392da964dfc2f9266fddf92ea1f70cb60997562b69f51483e7ef2cf3fd")
        )
    }
}
