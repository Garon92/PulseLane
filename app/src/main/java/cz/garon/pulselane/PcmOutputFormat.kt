package cz.garon.pulselane

import android.media.AudioFormat

/** Source-only IO conversion experiment. No decoder, transport, clock, resampling or channel mixing. */
internal enum class RawPcmEncoding(val bytesPerSample: Int, val androidEncoding: Int) {
    U8(1, AudioFormat.ENCODING_PCM_8BIT),
    S16_LE(2, AudioFormat.ENCODING_PCM_16BIT),
    S24_LE(3, AudioFormat.ENCODING_PCM_24BIT_PACKED),
    S32_LE(4, AudioFormat.ENCODING_PCM_32BIT),
    F32_LE(4, AudioFormat.ENCODING_PCM_FLOAT);

    companion object {
        fun fromAndroidEncoding(value: Int): RawPcmEncoding =
            values().singleOrNull { it.androidEncoding == value }
                ?: throw IllegalArgumentException("Unsupported raw PCM encoding: $value")
    }
}

internal enum class ChannelMaskDomain { NATIVE_POSITION, JAVA_POSITION, INDEX }
internal data class SourceChannelMask(val domain: ChannelMaskDomain, val value: Int)

/** Explicit interleaved order; a numeric mask never silently changes namespaces. */
internal enum class OutputChannelOrder(val channels: Int, val javaMask: Int, val nativeMask: Int) {
    MONO(1, AudioFormat.CHANNEL_OUT_MONO, 0x1),
    LEFT_RIGHT(2, AudioFormat.CHANNEL_OUT_STEREO, 0x3),
    FL_FR_FC_LFE_BL_BR(6, AudioFormat.CHANNEL_OUT_5POINT1, 0x3f),
}

internal class OutputLayout private constructor(
    val sampleRate: Int,
    val channelCount: Int,
    val sourceEncoding: RawPcmEncoding,
    val channelOrder: OutputChannelOrder,
    val sourceMask: SourceChannelMask?,
) {
    val sourceBytesPerFrame: Int = channelCount * sourceEncoding.bytesPerSample
    val outputEncoding: Int = if (sourceEncoding == RawPcmEncoding.S16_LE)
        AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_FLOAT
    val outputBytesPerFrame: Int = channelCount * if (sourceEncoding == RawPcmEncoding.S16_LE) 2 else 4
    val javaPositionMask: Int = channelOrder.javaMask
    val isByteExact: Boolean = sourceEncoding == RawPcmEncoding.S16_LE || sourceEncoding == RawPcmEncoding.F32_LE

    companion object {
        fun create(sampleRate: Int, channels: Int, encoding: RawPcmEncoding,
            mask: SourceChannelMask? = null): OutputLayout {
            require(sampleRate in 8_000..192_000) { "Sample rate is outside the cache contract" }
            val order = OutputChannelOrder.values().singleOrNull { it.channels == channels }
                ?: throw IllegalArgumentException("Channel layout needs an explicit supported position order")
            if (mask == null) {
                require(channels <= 2) { "Unspecified multichannel order cannot be inferred" }
            } else {
                val expected = when (mask.domain) {
                    ChannelMaskDomain.NATIVE_POSITION -> order.nativeMask
                    ChannelMaskDomain.JAVA_POSITION -> order.javaMask
                    ChannelMaskDomain.INDEX -> throw IllegalArgumentException("Index masks are not position masks")
                }
                require(mask.value == expected) { "Mask does not describe the declared channel order/domain" }
            }
            return OutputLayout(sampleRate, channels, encoding, order, mask)
        }
    }
}

/**
 * Thread-confined IO helper with caller-owned bounded buffers. One source frame -> one output frame.
 * S16 and finite F32 are byte-exact. U8/S24/S32 become little-endian F32 with no normalization/clipping.
 * S32 / 2^31 is computed exactly in Double, then rounded once to Float (nearest, ties to even).
 * Consequently the low bits may be lost and Int.MAX_VALUE rounds to +1.0f; raw cache is unchanged.
 */
internal class PcmOutputConverter(val layout: OutputLayout) {
    /** Returns output bytes. [frames] is an explicit frame count, including a short final IO read. */
    fun convert(source: ByteArray, sourceOffset: Int, frames: Int,
        output: ByteArray, outputOffset: Int = 0): Int {
        checkRange(source, sourceOffset, frames, layout.sourceBytesPerFrame)
        checkRange(output, outputOffset, frames, layout.outputBytesPerFrame)
        require(source !== output || layout.isByteExact) { "Expanded PCM conversion requires distinct buffers" }
        val sourceBytes = frames * layout.sourceBytesPerFrame
        val outputBytes = frames * layout.outputBytesPerFrame
        when (layout.sourceEncoding) {
            RawPcmEncoding.S16_LE -> System.arraycopy(source, sourceOffset, output, outputOffset, sourceBytes)
            RawPcmEncoding.F32_LE -> {
                // Validate the entire requested block before publishing any bytes, including direct/overlapping copy.
                var offset = sourceOffset
                val end = sourceOffset + sourceBytes
                while (offset < end) {
                    require(Float.fromBits(readIntLe(source, offset)).isFinite()) { "Non-finite float PCM" }
                    offset += 4
                }
                System.arraycopy(source, sourceOffset, output, outputOffset, sourceBytes)
            }
            else -> {
                var from = sourceOffset
                var to = outputOffset
                val end = sourceOffset + sourceBytes
                while (from < end) {
                    val value = when (layout.sourceEncoding) {
                        RawPcmEncoding.U8 -> ((source[from].toInt() and 0xff) - 128) / 128.0
                        RawPcmEncoding.S24_LE -> {
                            // Signed high byte extends the complete24-bit sample, not the channel/frame.
                            val signed = (source[from].toInt() and 0xff) or
                                ((source[from + 1].toInt() and 0xff) shl 8) or (source[from + 2].toInt() shl 16)
                            signed / 8_388_608.0
                        }
                        RawPcmEncoding.S32_LE -> readIntLe(source, from) / 2_147_483_648.0
                        else -> error("Byte-exact formats were already handled")
                    }
                    writeIntLe(output, to, value.toFloat().toRawBits())
                    from += layout.sourceEncoding.bytesPerSample
                    to += 4
                }
            }
        }
        return outputBytes
    }

    /** Output is always S16 or F32: zero bytes mean real silence, including when the raw source is U8. */
    fun fillOutputSilence(output: ByteArray, outputOffset: Int, frames: Int): Int {
        checkRange(output, outputOffset, frames, layout.outputBytesPerFrame)
        val bytes = frames * layout.outputBytesPerFrame
        output.fill(0, outputOffset, outputOffset + bytes)
        return bytes
    }

    private fun checkRange(bytes: ByteArray, offset: Int, frames: Int, bytesPerFrame: Int) {
        require(offset in 0..bytes.size && frames >= 0)
        require(frames <= (bytes.size - offset) / bytesPerFrame) { "Buffer does not contain the requested complete frames" }
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or (bytes[offset + 3].toInt() shl 24)

    private fun writeIntLe(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte(); bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte(); bytes[offset + 3] = (value ushr 24).toByte()
    }
}
