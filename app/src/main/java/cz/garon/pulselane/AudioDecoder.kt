package cz.garon.pulselane

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import cz.garon.pulselane.core.CanonicalPcm
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** Decodes without ever creating an audio output. Canonical analysis PCM is mono/11025 Hz. */
object AudioDecoder {
    const val SAMPLE_RATE = CanonicalPcm.RATE
    const val MAX_SECONDS = CanonicalPcm.MAX_SECONDS
    private const val UNREADABLE = "Tento soubor se nepodařilo otevřít jako zvuk."
    const val MAX_FILE_BYTES = 100L * 1024 * 1024

    fun decode(file: File, cancelled: () -> Boolean = { false }): FloatArray {
        return decodeForLibrary(file, cancelled).first
    }

    internal fun decodeForLibrary(file: File, cancelled: () -> Boolean): Pair<FloatArray, PlaybackIndex> {
        val samples = CanonicalStream()
        val index = PlaybackIndex.Measurement()
        visitBuffers(file, cancelled) { buffer, format, mediaFormat ->
            index.add(buffer, format)
            samples.append(buffer, mediaFormat)
        }
        return samples.finish() to index.finish(file, cancelled)
    }

    internal fun visitBuffers(file: File, cancelled: () -> Boolean,
        consume: (ByteBuffer, DecodedPcmFormat, MediaFormat) -> Unit) {
        require(file.length() in 1..MAX_FILE_BYTES) { "Soubor je prázdný nebo větší než 100 MB." }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            // Not audio at all, or a container the phone cannot open: the extractor says so only in English.
            try { extractor.setDataSource(file.absolutePath) } catch (problem: java.io.IOException) { throw IllegalStateException(UNREADABLE, problem) }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Soubor neobsahuje podporované audio.")
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                require(inputFormat.getLong(MediaFormat.KEY_DURATION) <= MAX_SECONDS * 1_000_000L) {
                    "Zatím podporujeme skladby do 10 minut."
                }
            }
            val decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (!outputDone) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                check(SystemClock.elapsedRealtime() - lastProgress < 20_000) { "Dekódování se zastavilo. Zkus jiný soubor." }
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = requireNotNull(decoder.getInputBuffer(index))
                        buffer.clear()
                        val count = extractor.readSampleData(buffer, 0)
                        if (count < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, count, extractor.sampleTime.coerceAtLeast(0), 0)
                            extractor.advance()
                        }
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    index >= 0 -> {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val buffer = requireNotNull(decoder.getOutputBuffer(index)).duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val format = decoder.getOutputFormat(index)
                                consume(buffer, PlayablePcmDecoder.decodedFormat(format), format)
                            }
                            outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            lastProgress = SystemClock.elapsedRealtime()
                        } finally {
                            decoder.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        } finally {
            codec?.let { runCatching { it.stop() }; it.release() }
            extractor.release()
        }
    }

    /** Mixes decoder buffers to mono; the canonical area average itself is [CanonicalPcm] in core. */
    private class CanonicalStream {
        private var pcm: CanonicalPcm? = null
        private var activeRate = 0
        private var sourceFrames = 0L

        fun append(buffer: ByteBuffer, format: MediaFormat) {
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(rate in 8000..192000 && channels in 1..8) { "Nepodporovaný vzorkovací formát." }
            require(activeRate == 0 || rate == activeRate) { "Změna vzorkovací frekvence uvnitř souboru není podporovaná." }
            activeRate = rate
            val target = pcm ?: CanonicalPcm(rate, SAMPLE_RATE * MAX_SECONDS).also { pcm = it }
            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            val bytes = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> error("Nepodporovaný PCM formát dekodéru.")
            }
            require(buffer.remaining() % (channels * bytes) == 0) { "Neúplný zvukový blok." }
            while (buffer.hasRemaining()) {
                sourceFrames++
                require(sourceFrames <= MAX_SECONDS.toLong() * rate) { "Zatím podporujeme skladby do 10 minut." }
                var mono = 0.0
                repeat(channels) {
                    val value = when (encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) / 128.0
                        AudioFormat.ENCODING_PCM_16BIT -> buffer.short / 32768.0
                        AudioFormat.ENCODING_PCM_FLOAT -> buffer.float.toDouble()
                        AudioFormat.ENCODING_PCM_32BIT -> buffer.int / 2147483648.0
                        else -> {
                            val raw = (buffer.get().toInt() and 255) or ((buffer.get().toInt() and 255) shl 8) or (buffer.get().toInt() shl 16)
                            raw / 8388608.0
                        }
                    }
                    require(value.isFinite()) { "Audio obsahuje neplatné vzorky." }
                    mono += value.coerceIn(-1.0, 1.0) / channels
                }
                try {
                    target.add(mono)
                } catch (tooLong: IllegalArgumentException) {
                    throw IllegalArgumentException("Zatím podporujeme skladby do 10 minut.", tooLong)
                }
            }
        }

        fun finish(): FloatArray = pcm?.finish() ?: FloatArray(0)
    }
}
