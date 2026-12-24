package cz.garon.pulselane

import org.json.JSONObject
import cz.garon.pulselane.core.TrackLoudness
import java.nio.ByteBuffer
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException

/** Frame count and output format are measured from actual decoder buffers once, alongside import. */
internal class PlaybackIndex(val layout: OutputLayout, val frames: Long, val mode: PcmPreparationMode, val gain: Double = 1.0) {
    init { require(gain.isFinite() && gain > 0 && gain <= 2.5); require(frames in 1..AudioDecoder.MAX_SECONDS.toLong() * layout.sampleRate) }
    fun json(): JSONObject = JSONObject().put("version", 2).put("gain", gain).put("rate", layout.sampleRate)
        .put("channels", layout.channelCount).put("encoding", layout.sourceEncoding.name)
        .put("mask", layout.sourceMask?.value ?: 0).put("frames", frames).put("mode", mode.name)

    class Measurement {
        private var policy = PcmCompatibilityPolicy(PcmPreparationMode.DIRECT_KNOWN)
        private var frames = 0L
        private var rate = 0
        private var meter: TrackLoudness? = null
        private var needsMonoPass = false
        fun add(buffer: ByteBuffer, format: DecodedPcmFormat) {
            val bytes = buffer.remaining()
            require(rate == 0 || rate == format.sampleRate)
            rate = format.sampleRate
            try { policy.accept(format) } catch (_: NeedsCompatibilityMono) {
                needsMonoPass = frames > 0
                policy = PcmCompatibilityPolicy(PcmPreparationMode.COMPATIBILITY_MONO_V1)
                policy.accept(format)
            }
            val loudness = meter ?: TrackLoudness(rate).also { meter = it }
            loudness.addPcm(buffer, format.channels, format.encoding.bytesPerSample, format.encoding == RawPcmEncoding.F32_LE,
                policy.mode == PcmPreparationMode.COMPATIBILITY_MONO_V1)
            require(bytes % format.bytesPerFrame == 0) { "Neúplný zvukový blok." }
            frames += bytes / format.bytesPerFrame
            require(frames <= AudioDecoder.MAX_SECONDS.toLong() * rate) { "Zatím podporujeme skladby do 10 minut." }
        }
        fun finish(source: File, cancelled: () -> Boolean): PlaybackIndex {
            val layout = requireNotNull(policy.layout) { "Soubor neobsahuje zvuk." }
            // If a later format change selects mono playback for the entire file, earlier direct
            // channels must be measured in that same mix. Ordinary MP3 imports need just one pass.
            val loudness = if (needsMonoPass) TrackLoudness(rate).also { mono ->
                AudioDecoder.visitBuffers(source, cancelled) { data, format, _ ->
                    mono.addPcm(data, format.channels, format.encoding.bytesPerSample,
                        format.encoding == RawPcmEncoding.F32_LE, mixToMono = true)
                }
            } else requireNotNull(meter)
            return PlaybackIndex(layout, frames, policy.mode, loudness.playbackGain())
        }
    }
    companion object {
        fun parse(value: String?): PlaybackIndex? = runCatching {
            val data = JSONObject(value ?: return null)
            require(data.getInt("version") == 2)
            val mask = data.getInt("mask").takeIf { it != 0 }?.let { SourceChannelMask(ChannelMaskDomain.JAVA_POSITION, it) }
            PlaybackIndex(OutputLayout.create(data.getInt("rate"), data.getInt("channels"),
                RawPcmEncoding.valueOf(data.getString("encoding")), mask), data.getLong("frames"),
                PcmPreparationMode.valueOf(data.getString("mode")), data.getDouble("gain"))
        }.getOrNull()
    }
}

/** The decoder runs a short distance ahead. Already played frames are seekable for pause and retry.
 * Only this open song has scratch audio, which is unlinked as soon as its consumers are released. */
internal class StreamingSongAudio(source: File, cache: File, private val index: PlaybackIndex) : PcmPlaybackSource, Closeable {
    override val playbackGain = index.gain
    override val layout = index.layout
    override val frameCount = index.frames
    private val scratch = File.createTempFile("play-stream-", ".pcm", cache)
    private val gate = Object()
    private var available = 0L
    private var wanted = 0L
    private var failure: Throwable? = null
    @Volatile private var closed = false
    private val producer = Thread({
        try {
            val policy = PcmCompatibilityPolicy(index.mode)
            var bytes = ByteArray(32768)
            RandomAccessFile(scratch, "rw").use { output ->
                AudioDecoder.visitBuffers(source, { closed }) { data, format, _ ->
                    val actual = policy.accept(format)
                    require(actual.sourceEncoding == layout.sourceEncoding && actual.channelOrder == layout.channelOrder && actual.sampleRate == sampleRate)
                    require(data.remaining() % format.bytesPerFrame == 0)
                    val frames = data.remaining() / format.bytesPerFrame
                    val count = frames * layout.sourceBytesPerFrame
                    if (bytes.size < count) bytes = ByteArray(count)
                    if (index.mode == PcmPreparationMode.COMPATIBILITY_MONO_V1)
                        CompatibilityMonoConverter.convert(data, format, frames, bytes)
                    else data.get(bytes, 0, count)
                    synchronized(gate) {
                        while (!closed && available > wanted + sampleRate * 2L) gate.wait()
                        if (closed) throw CancellationException()
                        check(available + frames <= frameCount) { "Délka přehrávaného souboru se změnila." }
                    }
                    output.write(bytes, 0, count)
                    synchronized(gate) { available += frames; gate.notifyAll() }
                }
                check(available == frameCount) { "Skladba skončila před očekávaným koncem." }
            }
        } catch (problem: Throwable) {
            synchronized(gate) { failure = problem; gate.notifyAll() }
        }
    }, "Pulse song decoder").apply { start() }

    override fun openReader(): PcmFrameReader {
        val input = RandomAccessFile(scratch, "r")
        return object : PcmFrameReader {
            private var cursor = 0L
            override fun seekToFrame(frame: Long) {
                require(frame in 0..frameCount)
                if (cursor != frame) { input.seek(frame * layout.sourceBytesPerFrame); cursor = frame }
            }
            override fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int): Int {
                val count = minOf(frameCount - cursor, maximumFrames.toLong()).toInt()
                require(count >= 0 && offset in 0..target.size && count <= (target.size - offset) / layout.sourceBytesPerFrame)
                synchronized(gate) {
                    wanted = maxOf(wanted, cursor + count)
                    gate.notifyAll()
                    while (!closed && failure == null && available < cursor + count) gate.wait()
                    check(!closed)
                    failure?.let { throw IllegalStateException("Přehrávání skladby se přerušilo.", it) }
                }
                input.readFully(target, offset, count * layout.sourceBytesPerFrame)
                cursor += count
                return count
            }
            override fun close() = input.close()
        }
    }

    override fun close() {
        synchronized(gate) { closed = true; gate.notifyAll() }
        producer.join()
        check(scratch.delete() || !scratch.exists())
    }
}
