package cz.garon.pulselane

import android.media.AudioFormat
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
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.ceil

/** Existing Android decoder and new raw-format cache, no AudioTrack or library writes. */
@RunWith(AndroidJUnit4::class)
class PcmFormatsInstrumentedTest {
    @Test fun nativeFormatsRetainKnownChannelsAndCanonicalPartialTail() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit format preservation experiment", args.getString("pcmFormatsQa") == "true")
        val owner = requireNotNull(args.getString("pcmFormatsOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val own = File(parent, "pcm-formats-${UUID.randomUUID()}")
        check(own.mkdir() && own.canonicalFile == own)
        val cache = File(own, "cache")
        val source = File(own, "source.wav")
        val wrapped = File(own, "wrapped.wav")
        val started = SystemClock.elapsedRealtime()
        fun cancelled() = Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() - started >= 45_000
        fun checkpoint() { if (cancelled()) throw CancellationException("Format test exceeded45s") }
        val results = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner)
            .put("playback_performed", false).put("cases", results)
        var failure: Throwable? = null
        try {
            check(cache.mkdir())
            for (fixture in CASES) {
                checkpoint()
                val row = JSONObject().put("id", fixture.id).put("source_rate", fixture.rate)
                    .put("source_channels", fixture.channels).put("source_encoding", fixture.encoding)
                results.put(row)
                writeKnownSource(source, fixture)
                // This must pass before any claim that the new cache preserves this import format.
                val expected = AudioDecoder.decode(source, ::cancelled)
                row.put("baseline_decoded", true).put("canonical_samples", expected.size)
                assertEquals(ceil(FRAMES * AudioDecoder.SAMPLE_RATE.toDouble() / fixture.rate).toInt(), expected.size)
                FormatPcmAudioDecoder.prepare(source, cache, ::cancelled).use { pcm ->
                    row.put("metadata", JSONObject(pcm.metadataJson))
                    assertEquals(fixture.rate, pcm.sampleRate)
                    assertEquals(fixture.channels, pcm.channelCount)
                    assertEquals(FRAMES.toLong(), pcm.frameCount)
                    pcm.openReader().use { reader ->
                        val bytes = ByteArray(4093 * pcm.bytesPerFrame)
                        var frame = 0
                        while (true) {
                            checkpoint()
                            val count = reader.readFrames(bytes, 4093)
                            if (count == 0) break
                            val data = ByteBuffer.wrap(bytes, 0, count * pcm.bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
                            repeat(count) {
                                for (channel in 0 until pcm.channelCount) {
                                    val actual = sample(data, pcm.encoding)
                                    val known = word(frame, channel) / 128.0
                                    if (actual != known) fail("${fixture.id}: known sample differs at frame$frame channel$channel: $actual vs $known")
                                }
                                frame++
                            }
                        }
                        assertEquals(FRAMES, frame)
                    }
                    FileOutputStream(wrapped).use { output ->
                        output.write(header(pcm.sampleRate, pcm.channelCount, pcm.encoding, pcm.frameCount.toInt(), pcm.channelMask))
                        pcm.openReader().use { reader ->
                            val bytes = ByteArray(131 * pcm.bytesPerFrame)
                            while (true) {
                                checkpoint()
                                val count = reader.readFrames(bytes, 131)
                                if (count == 0) break
                                output.write(bytes, 0, count * pcm.bytesPerFrame)
                            }
                        }
                        if (pcm.pcmBytes % 2L != 0L) output.write(0)
                    }
                    val actual = AudioDecoder.decode(wrapped, ::cancelled)
                    assertEquals(expected.size, actual.size)
                    for (index in expected.indices) if (expected[index].toRawBits() != actual[index].toRawBits())
                        fail("${fixture.id}: canonical sample$index differs")
                    row.put("status", "passed").put("known_channel_samples_exact", true)
                        .put("canonical_float_bits_exact", true).put("metadata", JSONObject(pcm.metadataJson))
                }
                check(source.delete() && wrapped.delete() && cache.list()?.isEmpty() == true)
            }
            assertEquals(CASES.size, results.length())
            report.put("status", "passed")
        } catch (problem: Throwable) {
            failure = problem; report.put("status", "failed").put("error", problem.toString())
        } finally {
            val cleanup = runCatching {
                check(own.canonicalFile == own && own.parentFile == parent)
                check(requireNotNull(own.list()).all { it in setOf("cache", source.name, wrapped.name) })
                if (cache.exists()) {
                    check(cache.canonicalFile == cache)
                    requireNotNull(cache.listFiles()).forEach { FormatPcmAudioDecoder.removeOwnedDirectory(it) }
                    check(cache.delete())
                }
                for (file in listOf(source, wrapped)) if (file.exists()) { FormatPcmAudioDecoder.checkRegular(file); check(file.delete()) }
                check(own.delete() && !own.exists())
            }
            cleanup.exceptionOrNull()?.let { if (failure == null) failure = it else failure!!.addSuppressed(it) }
            if (failure != null) report.put("status", "failed").put("error", failure.toString())
            report.put("own_cache_removed", cleanup.isSuccess).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM formats: $report\n") })
        }
        failure?.let { throw it }
    }

    private fun writeKnownSource(file: File, fixture: Fixture) {
        FileOutputStream(file).use { output ->
            output.write(header(fixture.rate, fixture.channels, fixture.encoding, FRAMES, null))
            val data = ByteBuffer.allocate(4096 * fixture.channels * FormatPcmAudioDecoder.bytesPerSample(fixture.encoding)).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 0 until FRAMES) {
                for (channel in 0 until fixture.channels) {
                    val value = word(frame, channel)
                    when (fixture.encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> data.put((value + 128).toByte())
                        AudioFormat.ENCODING_PCM_16BIT -> data.putShort((value * 256).toShort())
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> { data.put(0); data.put(0); data.put(value.toByte()) }
                        AudioFormat.ENCODING_PCM_32BIT -> data.putInt(value * 16_777_216)
                        AudioFormat.ENCODING_PCM_FLOAT -> data.putFloat(value / 128.0f)
                        else -> error("Unknown fixture encoding")
                    }
                }
                if (!data.hasRemaining() || frame == FRAMES - 1) {
                    output.write(data.array(), 0, data.position()); data.clear()
                }
            }
            if (FRAMES * fixture.channels * FormatPcmAudioDecoder.bytesPerSample(fixture.encoding) % 2 != 0) output.write(0)
        }
    }
    private fun sample(data: ByteBuffer, encoding: Int): Double = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 255) - 128) / 128.0
        AudioFormat.ENCODING_PCM_16BIT -> data.short / 32768.0
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val low = data.get().toInt() and 255; val mid = data.get().toInt() and 255; val high = data.get().toInt()
            (low or (mid shl 8) or (high shl 16)) / 8388608.0
        }
        AudioFormat.ENCODING_PCM_32BIT -> data.int / 2147483648.0
        AudioFormat.ENCODING_PCM_FLOAT -> data.float.toDouble()
        else -> error("Unknown output encoding")
    }
    private fun header(rate: Int, channels: Int, encoding: Int, frames: Int, mask: Int?): ByteArray {
        val bits = FormatPcmAudioDecoder.bytesPerSample(encoding) * 8
        val frameBytes = channels * bits / 8
        val payload = frames * frameBytes
        val extensible = channels > 2
        val size = if (extensible) 68 else 44
        val type = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 3 else 1
        val output = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray()).putInt(size - 8 + payload + payload % 2).put("WAVEfmt ".toByteArray())
            .putInt(if (extensible) 40 else 16).putShort((if (extensible) 0xfffe else type).toShort())
            .putShort(channels.toShort()).putInt(rate).putInt(rate * frameBytes).putShort(frameBytes.toShort()).putShort(bits.toShort())
        if (extensible) {
            // This fixture is authored as FL,FR,FC,LFE,BL,BR (WAVE5.1 mask0x3f).
            // API35 WAVExtractor passes raw WAVE mask63 through MediaFormat; Java mask is252.
            require(channels == 6 && (mask == null || mask == 0 || mask == 0x3f || mask == AudioFormat.CHANNEL_OUT_5POINT1))
            val waveMask = 0x3f
            output.putShort(22).putShort(bits.toShort()).putInt(waveMask)
                .putInt(type).putShort(0).putShort(0x0010).put(byteArrayOf(0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71))
        }
        output.put("data".toByteArray()).putInt(payload)
        return output.array()
    }
    private fun word(frame: Int, channel: Int): Int = (frame * 17 + channel * 53) % 255 - 127
    private data class Fixture(val id: String, val rate: Int, val channels: Int, val encoding: Int)
    private companion object {
        const val FRAMES = 4097
        val CASES = listOf(
            Fixture("u8-mono-48k", 48000, 1, AudioFormat.ENCODING_PCM_8BIT),
            Fixture("s16-stereo-44k", 44100, 2, AudioFormat.ENCODING_PCM_16BIT),
            Fixture("s24-mono-48k", 48000, 1, AudioFormat.ENCODING_PCM_24BIT_PACKED),
            Fixture("s32-stereo-96k", 96000, 2, AudioFormat.ENCODING_PCM_32BIT),
            Fixture("f32-stereo-48k", 48000, 2, AudioFormat.ENCODING_PCM_FLOAT),
            Fixture("s16-six-channels-192k", 192000, 6, AudioFormat.ENCODING_PCM_16BIT),
            Fixture("s16-mono-8k", 8000, 1, AudioFormat.ENCODING_PCM_16BIT),
        )
    }
}
