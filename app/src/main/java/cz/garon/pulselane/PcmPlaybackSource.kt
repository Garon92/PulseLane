package cz.garon.pulselane

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import cz.garon.pulselane.core.SongWindow
import kotlin.math.roundToLong
import kotlin.math.roundToInt

/** Append-order frames at the original decoded rate. The owner, not this view, owns cache deletion. */
internal interface PcmPlaybackSource {
    val layout: OutputLayout
    val frameCount: Long
    val playbackGain: Double get() = 1.0
    val sampleRate: Int get() = layout.sampleRate
    val channelCount: Int get() = layout.channelCount
    val durationSeconds: Double get() = frameCount.toDouble() / sampleRate
    /** Reader bytes are the prepared file's source encoding/width, not necessarily AudioTrack bytes. */
    fun openReader(): PcmFrameReader
}

/** Gameplay coordinates start at the first retained frame. The source file stays untouched. */
internal class SongPlayback(private val source: PcmPlaybackSource, window: SongWindow?) : PcmPlaybackSource {
    override val layout = source.layout
    override val playbackGain = source.playbackGain
    private val first = ((window?.start ?: 0.0) * sampleRate).roundToLong().coerceIn(0, source.frameCount)
    override val frameCount = (window?.let { (it.end * sampleRate).roundToLong() } ?: source.frameCount)
        .coerceIn(first, source.frameCount) - first

    override fun openReader(): PcmFrameReader {
        val input = source.openReader()
        return object : PcmFrameReader {
            private var cursor = 0L
            override fun seekToFrame(frame: Long) {
                require(frame in 0..frameCount)
                cursor = frame
            }
            override fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int): Int {
                input.seekToFrame(first + cursor)
                val count = input.readFrames(target, minOf(maximumFrames.toLong(), frameCount - cursor).toInt(), offset)
                cursor += count
                return count
            }
            override fun close() = input.close()
        }
    }
}

/** Very short entry for tracks which start on a hit. A slightly longer release softens cut tails. */
internal class SongFade(rate: Int, private val frames: Long) {
    private val attack = minOf((rate * .035).roundToLong(), frames / 3).coerceAtLeast(1)
    private val release = minOf((rate * .18).roundToLong(), frames / 3).coerceAtLeast(1)
    fun affects(first: Long, count: Int) = first < attack || first + count > frames - release
    fun gain(frame: Long): Double {
        val t = minOf(frame.toDouble() / attack, (frames - 1 - frame).toDouble() / release).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }
}

/** Thread-confined, complete-frame IO. EOF is zero; partial/truncated input is an error. */
internal interface PcmFrameReader : Closeable {
    fun seekToFrame(frame: Long)
    fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int = 0): Int
}

internal fun PcmAudioFile.asPlaybackSource(): PcmPlaybackSource {
    val owner = this
    require(sampleRate in 8_000..48_000 && channelCount in 1..2)
    val fixedLayout = OutputLayout.create(sampleRate, channelCount, RawPcmEncoding.S16_LE)
    require(bytesPerFrame == fixedLayout.sourceBytesPerFrame)
    return object : PcmPlaybackSource {
        override val layout = fixedLayout
        override val frameCount = owner.frameCount
        override fun openReader(): PcmFrameReader {
            val input = owner.openReader()
            return object : PcmFrameReader {
                override fun seekToFrame(frame: Long) = input.seekToFrame(frame)
                override fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int) = input.readFrames(target, maximumFrames, offset)
                override fun close() = input.close()
            }
        }
    }
}

internal fun PlayablePcmAudioFile.asPlaybackSource(): PcmPlaybackSource {
    val owner = this
    require(layout.sampleRate == sampleRate && layout.channelCount == channelCount &&
        layout.sourceEncoding == encoding && layout.sourceBytesPerFrame == bytesPerFrame)
    return object : PcmPlaybackSource {
        override val layout = owner.layout
        override val frameCount = owner.frameCount
        override fun openReader(): PcmFrameReader {
            val input = owner.openReader()
            return object : PcmFrameReader {
                override fun seekToFrame(frame: Long) = input.seekToFrame(frame)
                override fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int) = input.readFrames(target, maximumFrames, offset)
                override fun close() = input.close()
            }
        }
    }
}

/** Runs only on the existing disk worker. One source frame produces exactly one sink frame. */
internal class PcmOutputFrameReader private constructor(private val input: PcmFrameReader,
    val layout: OutputLayout, private val capacityFrames: Int, private val gain: Double, private val fade: SongFade?) : PcmFrameReader {
    private val converter = PcmOutputConverter(layout)
    private val raw = if (layout.sourceEncoding == RawPcmEncoding.S16_LE) null
        else ByteArray(capacityFrames * layout.sourceBytesPerFrame)
    private var closed = false

    private var frame = 0L
    override fun seekToFrame(frame: Long) { check(!closed); input.seekToFrame(frame); this.frame = frame }
    override fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int): Int {
        check(!closed)
        require(offset in 0..target.size && maximumFrames >= 0 &&
            maximumFrames <= (target.size - offset) / layout.outputBytesPerFrame)
        val requested = minOf(maximumFrames, capacityFrames)
        val bytes = raw
        val count = if (bytes == null) input.readFrames(target, requested, offset) else {
            val read = input.readFrames(bytes, requested)
            check(read in 0..requested)
            converter.convert(bytes, 0, read, target, offset)
            read
        }
        check(count in 0..requested)
        val edge = fade?.takeIf { it.affects(frame, count) }
        if ((gain != 1.0 || edge != null) && count > 0) {
            val out = ByteBuffer.wrap(target).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                val multiplier = gain * (edge?.gain(frame + i) ?: 1.0)
                val base = offset + i * layout.outputBytesPerFrame
                for (channel in 0 until layout.channelCount) {
                    if (layout.sourceEncoding == RawPcmEncoding.S16_LE) {
                        val at = base + channel * 2
                        out.putShort(at, (out.getShort(at) * multiplier).roundToInt().coerceIn(-32768, 32767).toShort())
                    } else {
                        val at = base + channel * 4
                        out.putFloat(at, (out.getFloat(at) * multiplier).coerceIn(-1.0, 1.0).toFloat())
                    }
                }
            }
        }
        frame += count
        return count
    }
    override fun close() { if (!closed) { closed = true; input.close() } }

    companion object {
        /** All allocation/opening occurs on the disk worker; failed construction cannot leak a reader. */
        fun open(source: PcmPlaybackSource, capacityFrames: Int): PcmOutputFrameReader {
            require(capacityFrames in 1..2048)
            val input = source.openReader()
            try { return PcmOutputFrameReader(input, source.layout, capacityFrames, source.playbackGain,
                if (source is SongPlayback) SongFade(source.sampleRate, source.frameCount) else null) }
            catch (failure: Throwable) {
                runCatching { input.close() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }
}
