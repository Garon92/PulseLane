package cz.garon.pulselane

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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

/** Decode only, never audio output. One opt-in test; no library, records or preferences touched. */
@RunWith(AndroidJUnit4::class)
class PcmAudioFileInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun nativePcmCachePreservesExistingCanonicalAnalysisForWavCbrVbrAnd22050Stereo() {
        assumeTrue("Explicit PCM file experiment", InstrumentationRegistry.getArguments().getString("pcmFileQa") == "true")
        val root = File(context.cacheDir.canonicalFile, "pcm-file-test-${UUID.randomUUID()}")
        check(root.mkdir())
        val cache = File(root, "cache").apply { check(mkdir()) }
        val sentinel = File(root, "sentinel").apply { writeText("not a decoder-owned file") }
        var originalFailure: Throwable? = null
        try {
            for (name in listOf("pulse-fixture.wav", "pulse-fixture-cbr.mp3", "pulse-fixture-vbr.mp3")) {
                val source = File(root, name)
                try {
                    instrumentation.context.assets.open(name).use { input -> source.outputStream().use { input.copyTo(it) } }
                    verifyAlignment(source, cache, root)
                } finally { check(!source.exists() || source.delete()) }
                assertTrue(requireNotNull(cache.listFiles()).isEmpty())
            }

            val manual = File(root, "known-22050-stereo.wav")
            try {
                writeManualWave(manual)
                verifyAlignment(manual, cache, root, manual = true)
                var cancelledAfterWriting = false
                try {
                    PcmAudioDecoder.prepare(manual, cache) {
                        val written = requireNotNull(cache.listFiles()).any { File(it, "audio.pcm").length() > 0 }
                        if (written) cancelledAfterWriting = true
                        written
                    }.close()
                    fail("Mid-decode cancellation must not return a completed PCM file")
                } catch (_: CancellationException) { /* Expected only after actual output bytes existed. */ }
                assertTrue(cancelledAfterWriting)
                assertTrue(requireNotNull(cache.listFiles()).isEmpty())
                emit(JSONObject().put("case", "mid_decode_cancellation").put("cancelled_after_pcm_write", true)
                    .put("cache_empty", true).put("playback_performed", false))
            } finally { check(!manual.exists() || manual.delete()) }
            assertEquals("not a decoder-owned file", sentinel.readText())
        } catch (failure: Throwable) {
            originalFailure = failure
            throw failure
        } finally {
            val sentinelPreserved = runCatching { sentinel.isFile && sentinel.readText() == "not a decoder-owned file" }.getOrDefault(false)
            val cleanup = runCatching {
                check(root.canonicalFile == File(context.cacheDir.canonicalFile, root.name))
                check(root.deleteRecursively() && !root.exists()) // Only this test's new nonce directory.
            }
            emit(JSONObject().put("case", "cleanup").put("fixture_directory", root.path)
                .put("fixture_removed", cleanup.isSuccess).put("sentinel_preserved_before_cleanup", sentinelPreserved)
                .put("library_touched", false).put("playback_performed", false))
            cleanup.exceptionOrNull()?.let { failure ->
                if (originalFailure != null) originalFailure!!.addSuppressed(failure) else throw failure
            }
        }
    }

    private fun verifyAlignment(source: File, cache: File, root: File, manual: Boolean = false) {
        // Reference is the current production decoder, not a newly copied resampler.
        val expected = AudioDecoder.decode(source)
        val wrapper = File(root, "wrapped-${UUID.randomUUID()}.wav")
        try {
            PcmAudioDecoder.prepare(source, cache).use { pcm ->
                assertEquals(pcm.frameCount * pcm.channelCount * 2, pcm.pcmBytes)
                assertEquals(pcm.frameCount.toDouble() / pcm.sampleRate, pcm.durationSeconds, 0.0)
                val meta = JSONObject(pcm.metadataJson)
                assertTrue(meta.getBoolean("complete"))
                assertFalse(meta.getBoolean("additional_gapless_trim"))
                assertFalse(meta.getBoolean("resampled"))
                assertEquals(pcm.frameCount, meta.getLong("frame_count"))
                assertEquals(pcm.pcmBytes, meta.getLong("pcm_bytes"))
                val pts = File(pcm.directory, "buffers.tsv")
                assertEquals(meta.getLong("pts_bytes"), pts.length())
                var frame = 0L; var buffers = 0
                pts.bufferedReader().use { input ->
                    assertEquals("first_frame\tframe_count\tpresentation_time_us\tflags", input.readLine())
                    while (true) {
                        val line = input.readLine() ?: break
                        val fields = line.split('\t'); assertEquals(4, fields.size)
                        assertEquals(frame, fields[0].toLong())
                        val count = fields[1].toLong(); assertTrue(count > 0)
                        fields[2].toLong(); fields[3].toInt() // Diagnostic PTS/flags, never used to shift bytes.
                        frame += count; buffers++
                    }
                }
                assertEquals(pcm.frameCount, frame)
                assertEquals(meta.getInt("output_buffer_count"), buffers)
                pcm.openReader().use { reader ->
                    try { pcm.close(); fail("An open reader must retain its own PCM file") }
                    catch (_: IllegalStateException) { /* Expected; handle remains usable. */ }
                    reader.seekToFrame(pcm.frameCount)
                    assertEquals(0, reader.readFrames(ByteArray(pcm.bytesPerFrame), 1))
                }
                if (manual) {
                    assertEquals(22050, pcm.sampleRate); assertEquals(2, pcm.channelCount)
                    assertEquals(MANUAL_FRAMES.toLong(), pcm.frameCount)
                    pcm.openReader().use { reader ->
                        for (at in listOf(0, 123, MANUAL_FRAMES - 1, 1)) {
                            val bytes = ByteArray(4)
                            reader.seekToFrame(at.toLong()); assertEquals(1, reader.readFrames(bytes, 1))
                            val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                            assertEquals(left(at), samples.short); assertEquals(right(at), samples.short)
                        }
                    }
                }
                wrapAsWave(pcm, wrapper)
                // Re-wrap original-rate PCM without encoding/trim, then use the existing mono11k path.
                // Exact equality checks the existing canonical analysis across read block boundaries.
                // Raw stereo ordering is checked separately at known manual-fixture frame positions.
                val actual = AudioDecoder.decode(wrapper)
                assertEquals("Canonical sample count: ${source.name}", expected.size, actual.size)
                assertArrayEquals("Canonical samples: ${source.name}", expected, actual, 0f)
                val result = JSONObject().put("case", source.name).put("metadata", meta)
                    .put("canonical_samples", actual.size).put("canonical_raw_float_sha256", floatSha(actual))
                    .put("exact_canonical_equality", true).put("playback_performed", false)
                emit(result)
            }
        } finally { check(!wrapper.exists() || wrapper.delete()) }
    }

    internal fun wrapAsWave(pcm: PcmAudioFile, output: File) {
        FileOutputStream(output).use { stream ->
            stream.write(header(pcm.sampleRate, pcm.channelCount, pcm.frameCount))
            pcm.openReader().use { reader ->
                val bytes = ByteArray(131 * pcm.bytesPerFrame) // Deliberately unrelated to codec block sizes.
                var frames = 0L
                while (true) {
                    val count = reader.readFrames(bytes, 131)
                    if (count == 0) break
                    stream.write(bytes, 0, count * pcm.bytesPerFrame); frames += count
                }
                assertEquals(pcm.frameCount, frames)
            }
        }
        assertEquals(44 + pcm.pcmBytes, output.length())
    }
    private fun writeManualWave(file: File) {
        FileOutputStream(file).use { output ->
            output.write(header(22050, 2, MANUAL_FRAMES.toLong()))
            val block = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until MANUAL_FRAMES) {
                block.putShort(left(index)).putShort(right(index))
                if (!block.hasRemaining() || index == MANUAL_FRAMES - 1) {
                    output.write(block.array(), 0, block.position()); block.clear()
                }
            }
        }
    }
    private fun header(rate: Int, channels: Int, frames: Long): ByteArray {
        val bytes = Math.toIntExact(frames * channels * 2)
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
            .putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(bytes).array()
    }
    private fun floatSha(samples: FloatArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val word = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) { word.clear(); word.putInt(sample.toRawBits()); digest.update(word.array()) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun emit(result: JSONObject) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM file alignment: $result\n") })
    }
    private fun left(frame: Int): Short = (((frame % 251) - 125) * 100).toShort()
    private fun right(frame: Int): Short = ((((frame * 7) % 257) - 128) * 80).toShort()
    private companion object { const val MANUAL_FRAMES = 44117 }
}
