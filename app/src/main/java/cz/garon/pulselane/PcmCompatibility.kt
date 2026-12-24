package cz.garon.pulselane

import java.io.Closeable
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Metadata is for this decoded output buffer, never the encoded input track. */
internal data class DecodedPcmFormat(val sampleRate: Int, val channels: Int, val encoding: RawPcmEncoding,
    val mask: SourceChannelMask?, val maskProvenance: String) {
    val bytesPerFrame: Int get() = channels * encoding.bytesPerSample
    fun validate() {
        require(sampleRate in 8_000..192_000 && channels in 1..8) { "Nepodporovaný vzorkovací formát." }
        require(maskProvenance.isNotBlank())
    }
}

internal enum class PcmPreparationMode { DIRECT_KNOWN, COMPATIBILITY_MONO_V1 }
internal class NeedsCompatibilityMono(val reason: String) : Exception(reason)

/** One policy instance per complete decode pass. Changed rate is never a compatibility retry. */
internal class PcmCompatibilityPolicy(val mode: PcmPreparationMode) {
    var firstFormat: DecodedPcmFormat? = null
        private set
    var layout: OutputLayout? = null
        private set

    fun accept(format: DecodedPcmFormat): OutputLayout {
        format.validate()
        val first = firstFormat
        require(first == null || first.sampleRate == format.sampleRate) { "Změna vzorkovací frekvence uvnitř souboru není podporovaná." }
        if (mode == PcmPreparationMode.COMPATIBILITY_MONO_V1) {
            if (first == null) firstFormat = format
            return layout ?: OutputLayout.create(format.sampleRate, 1, RawPcmEncoding.F32_LE).also { layout = it }
        }
        if (first != null) {
            if (format.channels != first.channels || format.encoding != first.encoding || format.mask != first.mask ||
                format.maskProvenance != first.maskProvenance) throw NeedsCompatibilityMono("decoded_format_changed_same_rate")
            return requireNotNull(layout)
        }
        // A single channel has no inter-channel ordering; its value is played as mono.
        val value = if (format.channels == 1) OutputLayout.create(format.sampleRate, 1, format.encoding)
        else {
            if (format.channels !in setOf(2, 6)) throw NeedsCompatibilityMono("layout_not_in_verified_direct_table")
            if (format.channels > 2 && format.mask == null) throw NeedsCompatibilityMono("multichannel_layout_unspecified")
            if (format.mask?.domain == ChannelMaskDomain.INDEX) throw NeedsCompatibilityMono("index_mask_is_not_spatial_provenance")
            val expected = when (format.channels) {
                2 -> if (format.mask?.domain == ChannelMaskDomain.NATIVE_POSITION) 0x3 else 0xc
                else -> if (format.mask?.domain == ChannelMaskDomain.NATIVE_POSITION) 0x3f else 0xfc
            }
            if (format.mask != null && format.mask.value != expected) throw NeedsCompatibilityMono("mask_conflicts_with_verified_channel_order")
            OutputLayout.create(format.sampleRate, format.channels, format.encoding, format.mask)
        }
        firstFormat = format; layout = value
        return value
    }
}

/** Only the typed metadata case is retried. IO/cancel/nonfinite/rate failures propagate unchanged. */
internal fun <T> prepareWithMonoFallback(checkCancelled: () -> Unit,
    direct: () -> T, mono: (String) -> T): T {
    checkCancelled()
    return try { direct() } catch (failure: NeedsCompatibilityMono) {
        // A failed codec/cache cleanup must never be converted into an apparently successful retry.
        if (failure.suppressed.isNotEmpty()) throw failure
        checkCancelled()
        mono(failure.reason)
    }
}

/** Exact frame-preserving compatibility transform; no interpolation, spatial weights or gain fitting. */
internal object CompatibilityMonoConverter {
    /** Consumes exactly [frames] complete source frames; source and output storage must not alias. */
    fun convert(source: ByteBuffer, format: DecodedPcmFormat, frames: Int, output: ByteArray, outputOffset: Int = 0): Int {
        format.validate()
        require(!source.hasArray() || source.array() !== output) { "Mono conversion requires distinct storage" }
        require(frames >= 0 && source.remaining() % format.bytesPerFrame == 0 &&
            frames <= source.remaining() / format.bytesPerFrame)
        require(outputOffset in 0..output.size && frames <= (output.size - outputOffset) / 4)
        val start = source.position()
        val input = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        // Check all requested float samples before publishing partial output or consuming input.
        if (format.encoding == RawPcmEncoding.F32_LE) {
            val validation = input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames * format.channels) { require(validation.float.isFinite()) { "Audio obsahuje neplatné vzorky." } }
        }
        val target = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN)
        target.position(outputOffset)
        repeat(frames) {
            var mono = 0.0
            repeat(format.channels) {
                val value = when (format.encoding) {
                    RawPcmEncoding.U8 -> ((input.get().toInt() and 255) - 128) / 128.0
                    RawPcmEncoding.S16_LE -> input.short / 32768.0
                    RawPcmEncoding.S24_LE -> ((input.get().toInt() and 255) or
                        ((input.get().toInt() and 255) shl 8) or (input.get().toInt() shl 16)) / 8388608.0
                    RawPcmEncoding.S32_LE -> input.int / 2147483648.0
                    RawPcmEncoding.F32_LE -> input.float.toDouble()
                }
                mono += value.coerceIn(-1.0, 1.0) / format.channels
            }
            target.putFloat(mono.toFloat())
        }
        source.position(start + frames * format.bytesPerFrame)
        return frames * 4
    }
}

/** Fixed-width prepared file. Reads/seek are frames even when the source decoder changed format. */
internal class PreparedPcmFrameReader(private val stream: RandomAccessFile, private val frameCount: Long,
    private val bytesPerFrame: Int, private val onClosed: () -> Unit = {}) : Closeable {
    private var frame = 0L
    private var closed = false
    init {
        require(frameCount >= 0 && bytesPerFrame in 1..32 && frameCount <= Long.MAX_VALUE / bytesPerFrame)
        require(stream.length() == frameCount * bytesPerFrame) { "Prepared PCM length differs from declared complete frames" }
    }
    fun seekToFrame(value: Long) {
        check(!closed); require(value in 0..frameCount)
        stream.seek(value * bytesPerFrame); frame = value
    }
    fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int = 0): Int {
        check(!closed); require(offset in 0..target.size && maximumFrames >= 0 && maximumFrames <= (target.size - offset) / bytesPerFrame)
        val count = minOf(maximumFrames.toLong(), frameCount - frame).toInt()
        if (count == 0) return 0
        stream.readFully(target, offset, count * bytesPerFrame)
        frame += count
        return count
    }
    override fun close() {
        if (!closed) { closed = true; try { stream.close() } finally { onClosed() } }
    }
}
