package cz.garon.pulselane.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Import-time K-weighted, gated programme loudness. Peak protection uses decoded samples. */
class TrackLoudness(private val rate: Int) {
    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private val z1 = DoubleArray(8)
        private val z2 = DoubleArray(8)
        fun filter(x: Double, channel: Int): Double {
            val y = b0 * x + z1[channel]
            z1[channel] = b1 * x - a1 * y + z2[channel]
            z2[channel] = b2 * x - a2 * y
            return y
        }
    }

    private val shelf: Biquad
    private val highpass: Biquad
    init {
        require(rate in 8000..192000)
        val k = StrictMath.tan(PI * 1681.974450955533 / rate)
        val q = k / .7071752369554196
        val d = 1 + q + k*k
        val high = StrictMath.pow(10.0, 3.999843853973347 / 20)
        val middle = StrictMath.pow(high, .4996667741545416)
        shelf = Biquad((high + middle*q + k*k)/d, 2*(k*k-high)/d, (high-middle*q+k*k)/d,
            2*(k*k-1)/d, (1-q+k*k)/d)
        val r = StrictMath.tan(PI * 38.13547087602444 / rate)
        val s = r / .5003270373238773
        highpass = Biquad(1.0, -2.0, 1.0, 2*(r*r-1)/(1+s+r*r), (1-s+r*r)/(1+s+r*r))
    }

    private val hop = (rate * .1).roundToInt()
    private val recent = DoubleArray(4)
    private val blocks = ArrayList<Double>()
    private var slices = 0
    private var frames = 0
    private var energy = 0.0
    private var peak = 0.0

    /** Leaves the caller's buffer position unchanged. Known 5.1 order is FL FR FC LFE BL BR. */
    fun addPcm(source: ByteBuffer, channels: Int, width: Int, floating: Boolean, mixToMono: Boolean) {
        require(channels in 1..8 && width in 1..4 && (!floating || width == 4))
        val pcm = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        require(pcm.remaining() % (channels * width) == 0)
        while (pcm.hasRemaining()) {
            var mono = 0.0
            for (ch in 0 until channels) {
                val value = when {
                    floating -> pcm.float.toDouble()
                    width == 2 -> pcm.short / 32768.0
                    width == 1 -> ((pcm.get().toInt() and 255) - 128) / 128.0
                    width == 4 -> pcm.int / 2147483648.0
                    else -> ((pcm.get().toInt() and 255) or ((pcm.get().toInt() and 255) shl 8) or
                        (pcm.get().toInt() shl 16)) / 8388608.0
                }
                require(value.isFinite())
                if (mixToMono) mono += value.coerceIn(-1.0, 1.0) / channels
                else {
                    peak = max(peak, abs(value))
                    if (channels != 6 || ch != 3) accumulate(value, ch, if (channels == 6 && ch >= 4) 1.41 else 1.0)
                }
            }
            if (mixToMono) { peak = max(peak, abs(mono)); accumulate(mono, 0, 1.0) }
            if (++frames == hop) {
                recent[slices++ % 4] = energy / frames
                if (slices >= 4) blocks.add(recent.sum() / 4)
                frames = 0
                energy = 0.0
            }
        }
    }

    private fun accumulate(sample: Double, channel: Int, weight: Double) {
        val y = highpass.filter(shelf.filter(sample, channel), channel)
        energy += y*y*weight
    }

    fun integratedLufs(): Double? {
        val power = if (blocks.isNotEmpty()) blocks else {
            val count = slices * hop + frames
            if (count == 0) return null
            listOf((recent.sum() * hop + energy) / count)
        }
        val absolute = power.filter { it >= 1.1724653e-7 } // -70 LUFS
        if (absolute.isEmpty()) return null
        val relative = absolute.average() * .1
        return -.691 + 10 * StrictMath.log10(absolute.filter { it >= relative }.average())
    }

    fun playbackGain(): Double {
        val loudness = integratedLufs() ?: return 1.0
        val target = StrictMath.pow(10.0, (-15.0 - loudness) / 20)
        return minOf(target, .89125 / peak, 2.5)
    }
}
