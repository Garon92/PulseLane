package cz.garon.pulselane

import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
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

/** One small fractional-rate fixture. No library, output device or existing test-scope change. */
@RunWith(AndroidJUnit4::class)
class Pcm48kCacheInstrumentedTest {
    @Test fun known48kStereoRetainsPartialCanonicalTailAcrossCacheBlocks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit48k PCM experiment", args.getString("pcm48kQa") == "true")
        val owner = requireNotNull(args.getString("pcm48kOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val own = File(parent, "pcm-48k-${UUID.randomUUID()}")
        check(own.mkdir() && own.canonicalFile == own)
        val cache = File(own, "cache")
        val source = File(own, "known-48000-stereo.wav")
        val wrapper = File(own, "wrapper.wav")
        val started = SystemClock.elapsedRealtime()
        val deadline = started + 30_000
        fun cancelled() = Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() >= deadline
        fun checkpoint() { if (cancelled()) throw CancellationException("48k fixture exceeded30s") }
        var failure: Throwable? = null
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner)
            .put("sample_rate", RATE).put("channels", 2).put("source_frames", FRAMES)
            .put("expected_canonical_samples", EXPECTED_CANONICAL).put("playback_performed", false)
        try {
            check(cache.mkdir())
            val expectedPcmSha = writeKnownWave(source)
            val expected = AudioDecoder.decode(source, ::cancelled)
            assertEquals(EXPECTED_CANONICAL, expected.size)
            PcmAudioDecoder.prepare(source, cache, ::cancelled).use { pcm ->
                assertEquals(RATE, pcm.sampleRate); assertEquals(2, pcm.channelCount)
                assertEquals(FRAMES.toLong(), pcm.frameCount); assertEquals(FRAMES * 4L, pcm.pcmBytes)
                assertEquals(expectedPcmSha, pcm.pcmSha256)
                // All independently defined native L/R frames, including every block boundary and last frame.
                pcm.openReader().use { reader ->
                    val bytes = ByteArray(4093 * 4)
                    var frame = 0
                    while (true) {
                        checkpoint()
                        val count = reader.readFrames(bytes, 4093)
                        if (count == 0) break
                        val words = ByteBuffer.wrap(bytes, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN)
                        repeat(count) {
                            val actualLeft = words.short; val actualRight = words.short
                            if (actualLeft != left(frame) || actualRight != right(frame)) fail("Known native L/R differs at frame $frame")
                            frame++
                        }
                    }
                    assertEquals(FRAMES, frame)
                }
                // Existing helper is otherwise unchanged: stream original-rate bytes in131-frame chunks.
                PcmAudioFileInstrumentedTest().wrapAsWave(pcm, wrapper)
                checkpoint()
                val actual = AudioDecoder.decode(wrapper, ::cancelled)
                assertEquals(EXPECTED_CANONICAL, actual.size)
                for (index in expected.indices) {
                    if (index % 4096 == 0) checkpoint()
                    if (expected[index].toRawBits() != actual[index].toRawBits())
                        fail("Canonical Float bits differ at sample$index")
                }
                report.put("status", "passed").put("canonical_samples", actual.size)
                    .put("all_native_lr_frames_exact", true).put("all_canonical_float_bits_exact", true)
                    .put("metadata", JSONObject(pcm.metadataJson))
            }
        } catch (problem: Throwable) {
            failure = problem; report.put("status", "failed").put("error", problem.toString())
        } finally {
            val cleanup = runCatching {
                check(own.canonicalFile == own && own.parentFile == parent)
                check(requireNotNull(own.list()).all { it in setOf("cache", source.name, wrapper.name) })
                if (cache.exists()) {
                    check(cache.canonicalFile == cache && OsConstants.S_ISDIR(Os.lstat(cache.path).st_mode))
                    requireNotNull(cache.listFiles()).forEach { PcmAudioDecoder.removeOwnedDirectory(it) }
                    check(cache.delete())
                }
                for (file in listOf(source, wrapper)) {
                    if (file.exists()) { PcmAudioDecoder.checkRegular(file); check(file.delete()) }
                }
                check(own.delete() && !own.exists())
            }
            cleanup.exceptionOrNull()?.let { problem ->
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            }
            if (failure != null) report.put("status", "failed").put("error", failure.toString())
            report.put("own_cache_removed", cleanup.isSuccess).put("own_cache_path", own.path)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM fractional: $report\n") })
        }
        failure?.let { throw it }
    }

    private fun writeKnownWave(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        FileOutputStream(file).use { output ->
            output.write(ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + FRAMES * 4).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(2).putInt(RATE).putInt(RATE * 4).putShort(4).putShort(16)
                .put("data".toByteArray()).putInt(FRAMES * 4).array())
            val block = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 0 until FRAMES) {
                block.putShort(left(frame)).putShort(right(frame))
                if (!block.hasRemaining() || frame == FRAMES - 1) {
                    output.write(block.array(), 0, block.position()); hash.update(block.array(), 0, block.position()); block.clear()
                }
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun left(frame: Int): Short = (((frame % 509) - 254) * 80).toShort()
    private fun right(frame: Int): Short = ((((frame * 13) % 521) - 260) * 70).toShort()
    private companion object {
        const val RATE = 48_000
        const val FRAMES = 96_017 // Not divisible by640:48k→11025 ratio is640/147.
        const val EXPECTED_CANONICAL = 22_054 // ceil(96017 *147 /640), including the final partial area.
    }
}
