package cz.garon.pulselane.lab

import cz.garon.pulselane.core.CanonicalPcm
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** Reads 16-bit PCM WAV, as written by `lame --decode`, into canonical 11 025 Hz mono PCM or full-rate mono samples. */
object WavReader {
    /** Mono samples (the mean of the channels) at the file's own rate. */
    class Mono(val samples: FloatArray, val rate: Int)

    fun canonical(path: Path): FloatArray {
        var pcm: CanonicalPcm? = null
        read(path, { rate, _ -> pcm = CanonicalPcm(rate) }) { pcm!!.add(it) }
        return pcm!!.finish()
    }

    fun mono(path: Path): Mono {
        var samples = FloatArray(0)
        var rate = 0
        var count = 0
        read(path, { fileRate, frames -> rate = fileRate; samples = FloatArray(frames.toInt()) }) { samples[count++] = it.toFloat() }
        return Mono(samples, rate)
    }

    private fun read(path: Path, start: (rate: Int, frames: Long) -> Unit, sample: (Double) -> Unit) = RandomAccessFile(path.toFile(), "r").use { input ->
        require(fourCC(input) == "RIFF") { "$path: expected a RIFF WAV" }
        readLE32(input)
        require(fourCC(input) == "WAVE") { "$path: expected a WAVE header" }
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var dataOffset = -1L
        var dataBytes = 0L
        while (input.filePointer + 8 <= input.length()) {
            val chunk = fourCC(input)
            val size = readLE32(input)
            val next = input.filePointer + size + (size and 1)
            require(next <= input.length() + 1) { "$path: truncated WAV chunk $chunk" }
            if (chunk == "fmt ") {
                require(size >= 16) { "$path: short WAV format chunk" }
                format = readLE16(input)
                channels = readLE16(input)
                rate = readLE32(input).toInt()
                readLE32(input)
                readLE16(input)
                bits = readLE16(input)
            } else if (chunk == "data") {
                dataOffset = input.filePointer
                dataBytes = size
            }
            input.seek(next)
        }
        require(format == 1 && bits == 16 && channels in 1..8 && rate in 8000..192000) {
            "$path: only 16-bit PCM WAV is supported (format $format, $bits bit, $channels channels, $rate Hz)"
        }
        val frameBytes = channels * 2
        require(dataOffset >= 0 && dataBytes > 0 && dataBytes % frameBytes == 0L) { "$path: invalid PCM data" }
        require(dataBytes / frameBytes <= rate * CanonicalPcm.MAX_SECONDS.toLong()) { "$path: audio exceeds ten minutes" }
        start(rate, dataBytes / frameBytes)
        val buffer = ByteArray((65536 / frameBytes) * frameBytes)
        var remaining = dataBytes
        input.seek(dataOffset)
        while (remaining > 0) {
            val bytes = minOf(buffer.size.toLong(), remaining).toInt()
            input.readFully(buffer, 0, bytes)
            var offset = 0
            while (offset < bytes) {
                var mono = 0.0
                for (channel in 0 until channels) {
                    val position = offset + channel * 2
                    val sample = ((buffer[position].toInt() and 255) or ((buffer[position + 1].toInt() and 255) shl 8)).toShort()
                    mono += sample / 32768.0 / channels
                }
                sample(mono)
                offset += frameBytes
            }
            remaining -= bytes
        }
    }

    private fun fourCC(input: RandomAccessFile): String {
        val bytes = ByteArray(4)
        input.readFully(bytes)
        return String(bytes, StandardCharsets.US_ASCII)
    }

    private fun readLE16(input: RandomAccessFile): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)

    private fun readLE32(input: RandomAccessFile): Long =
        (readLE16(input) or (readLE16(input) shl 16)).toLong() and 0xFFFF_FFFFL
}
