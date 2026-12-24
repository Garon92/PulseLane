package cz.garon.pulselane.core

import java.io.DataInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mapper v27: a small network that hears singing in the canonical PCM, frame by frame of the analyzer's hop: how sure it is
 * that a voice sounds, and that a syllable starts. It learned on the Mac from songs whose vocals a large separation model
 * had taken apart (docs/VOCALS.md); only its weights (about 260 thousand numbers) are in the app.
 *
 * Two log spectra per frame (a long window hears the pitch, a short one the moment) go through three convolutions over
 * bands and time, one that squeezes the bands, and a stack of dilated convolutions over time that sees about 1.5 s to
 * both sides. Everything is plain IEEE float arithmetic in a fixed order, with [StrictMath] for logarithms, so the JVM and
 * every phone get the same numbers.
 */
internal class VocalNet private constructor(
    private val channels: IntArray, private val width: Int, private val dilations: IntArray,
    private val front: Array<Layer>, private val squeeze: Layer, private val body: Array<Layer>, private val head: Layer,
) {
    /** One convolution with its batch normalization folded in: weights by output, input and kernel place, one bias per output. */
    private class Layer(val weights: FloatArray, val bias: FloatArray)

    /** Per frame: how sure the network is that a voice sounds ([voice]) and that a syllable starts there ([start]), 0-1. */
    class Curves(val voice: FloatArray, val start: FloatArray)

    /** The curves of [pcm] (canonical, 11 025 Hz) whose level is [level] ([AudioAnalyzer.trackLevel]). */
    fun listen(pcm: FloatArray, level: Double, check: () -> Unit = {}): Curves {
        val frames = (pcm.size + HOP - 1) / HOP
        val gain = (AudioAnalyzer.REFERENCE_LEVEL / max(AudioAnalyzer.REFERENCE_LEVEL * QUIETEST, level)).toFloat()
        val rows = Array(width) { FloatArray(frames) }
        val ears = Front(Spectra(pcm, gain), frames)
        for (from in 0 until frames step BLOCK) {
            check()
            ears.hear(from, min(frames, from + BLOCK), rows)
        }
        for ((layer, dilation) in body.zip(dilations.toList())) {
            check()
            dilated(layer, dilation, rows, frames)
        }
        val out = Array(2) { o ->
            FloatArray(frames).also { row ->
                row.fill(head.bias[o])
                mix(row, rows, width, head.weights, o * width, null, 0, frames)
                for (t in 0 until frames) row[t] = (1 / (1 + StrictMath.exp(-row[t].toDouble()))).toFloat()
            }
        }
        return Curves(out[0], out[1])
    }

    /**
     * The three convolutions over bands and time and the squeeze, block by block in the same buffers. The rows of a block
     * carry [MARGIN] frames of its neighbours on both sides; outside the song they stay zero, as in training.
     */
    private inner class Front(private val spectra: Spectra, private val frames: Int) {
        private val length = BLOCK + 2 * MARGIN
        private val inputs = IntArray(3) { if (it == 0) 2 else channels[it - 1] }
        /** The rows of the spectra and of every layer's output, channel by channel and band by band. */
        private val rows = Array(4) { layer -> Array((if (layer == 0) 2 else channels[layer - 1]) * (BANDS shr layer)) { FloatArray(length) } }
        /** Every input row of a layer once per tap in time, moved by the tap, so that all rows of a sum share one index. */
        private val moved = Array(3) { layer -> Array(rows[layer].size * WIDE[layer]) { FloatArray(length) } }
        private val squeezed = FloatArray(length)

        /** The frames [from] until [to] of the song, into [out]. */
        fun hear(from: Int, to: Int, out: Array<FloatArray>) {
            val origin = from - MARGIN
            for (row in rows[0]) row.fill(0f)
            spectra.write(max(0, origin), min(frames, to + MARGIN), rows[0], origin)
            var margin = MARGIN
            for (layer in 0 until 3) {
                margin -= WIDE[layer] / 2
                convolve(layer, max(0, from - margin) - origin, min(frames, to + margin) - origin)
            }
            val last = rows[3]
            for (o in 0 until width) {
                squeezed.fill(squeeze.bias[o])
                mix(squeezed, last, last.size, squeeze.weights, o * last.size, null, MARGIN, MARGIN + to - from)
                rectify(squeezed, MARGIN, MARGIN + to - from)
                squeezed.copyInto(out[o], from, MARGIN, MARGIN + to - from)
            }
        }

        /** One convolution that halves the bands, for the block's columns [first] until [last]; the margin holds what its taps read. */
        private fun convolve(layer: Int, first: Int, last: Int) {
            val tall = TALL[layer]
            val wide = WIDE[layer]
            val bands = BANDS shr layer
            val taps = moved[layer]
            for ((r, row) in rows[layer].withIndex()) for (b in 0 until wide)
                row.copyInto(taps[r * wide + b], first, first + b - wide / 2, last + b - wide / 2)
            val sources = arrayOfNulls<FloatArray>(inputs[layer] * tall * wide)
            val places = IntArray(sources.size)
            for (band in 0 until bands / 2) {
                var count = 0
                for (i in 0 until inputs[layer]) for (a in 0 until tall) {
                    val source = band * 2 + a - tall / 2
                    if (source in 0 until bands) for (b in 0 until wide) {
                        sources[count] = taps[(i * bands + source) * wide + b]
                        places[count++] = (i * tall + a) * wide + b
                    }
                }
                for (o in 0 until channels[layer]) {
                    val row = rows[layer + 1][o * (bands / 2) + band]
                    row.fill(0f)
                    java.util.Arrays.fill(row, first, last, front[layer].bias[o])
                    mix(row, sources, count, front[layer].weights, o * sources.size, places, first, last)
                    rectify(row, first, last)
                }
            }
        }
    }

    /**
     * One residual layer over the whole song, in place: x + relu(conv(x)), kernel 3 with [dilation], zeros outside the song.
     * A block also reads the columns before it, which are replaced by then; [past] keeps what they were.
     */
    private fun dilated(layer: Layer, dilation: Int, rows: Array<FloatArray>, frames: Int) {
        val past = Array(width) { FloatArray(dilation) }
        val line = FloatArray(dilation + BLOCK + dilation)
        val taps = Array(width * 3) { FloatArray(BLOCK) }
        val sum = FloatArray(BLOCK)
        for (from in 0 until frames step BLOCK) {
            val count = min(BLOCK, frames - from)
            val ahead = min(frames, from + count + dilation)
            for (i in 0 until width) {
                past[i].copyInto(line)
                rows[i].copyInto(line, dilation, from, ahead)
                line.fill(0f, dilation + ahead - from, line.size)
                for (k in 0 until 3) line.copyInto(taps[i * 3 + k], 0, k * dilation, k * dilation + count)
                line.copyInto(past[i], 0, count, count + dilation)
            }
            for (o in 0 until width) {
                java.util.Arrays.fill(sum, 0, count, layer.bias[o])
                mix(sum, taps, taps.size, layer.weights, o * taps.size, null, 0, count)
                rectify(sum, 0, count)
                add(sum, taps[o * 3 + 1], 1f, 0, count)
                sum.copyInto(rows[o], from, 0, count)
            }
        }
    }

    /** The two log spectra of a frame, both centred on it, in mel bands from 70 Hz to 5.4 kHz. */
    private class Spectra(private val pcm: FloatArray, private val gain: Float) {
        private val scales = intArrayOf(1024, 256).map { Scale(it) }

        /**
         * The spectra of the frames [first] until [last], into the columns of [rows] from [first] - [origin] on. One transform
         * takes two frames, always an even one and the next, so a frame's numbers do not depend on where a block starts.
         */
        fun write(first: Int, last: Int, rows: Array<FloatArray>, origin: Int) {
            for ((s, scale) in scales.withIndex()) for (even in first - first % 2 until last step 2) {
                scale.transform(even)
                for (frame in max(first, even)..min(last - 1, even + 1)) scale.write(frame - even, rows, s * BANDS, frame - origin)
            }
        }

        /** One window length: two real windows go through one complex transform, as its real and its imaginary part. */
        private inner class Scale(private val n: Int) {
            private val window = DoubleArray(n) { 0.5 - 0.5 * StrictMath.cos(2 * PI * it / (n - 1)) }
            private val bank = bank(n)
            private val fourier = Fourier(n)
            private val real = DoubleArray(n)
            private val imaginary = DoubleArray(n)
            private val magnitudes = Array(2) { DoubleArray(n / 2 + 1) }

            fun transform(frame: Int) {
                read(frame, real)
                read(frame + 1, imaginary)
                fourier.transform(real, imaginary)
                val (here, next) = magnitudes
                for (k in 0..n / 2) {
                    val mirror = (n - k) and (n - 1)
                    val a = real[k] + real[mirror]
                    val b = imaginary[k] - imaginary[mirror]
                    val c = imaginary[k] + imaginary[mirror]
                    val d = real[mirror] - real[k]
                    here[k] = sqrt(a * a + b * b) / 2
                    next[k] = sqrt(c * c + d * d) / 2
                }
            }

            private fun read(frame: Int, into: DoubleArray) {
                val start = frame * HOP - n / 2
                for (j in 0 until n) {
                    val k = start + j
                    into[j] = if (k in pcm.indices) (pcm[k] * gain).toDouble() * window[j] else 0.0
                }
            }

            fun write(which: Int, rows: Array<FloatArray>, from: Int, at: Int) {
                val spectrum = magnitudes[which]
                for ((b, band) in bank.withIndex()) {
                    var sum = 0.0
                    for (k in band.weights.indices) sum += band.weights[k] * spectrum[band.first + k]
                    rows[from + b][at] = ((StrictMath.log(sum / n + 1e-5) + 7.5) / 2.5).toFloat()
                }
            }
        }

        private class Band(val first: Int, val weights: DoubleArray)

        /** Triangles evenly spaced on the mel scale; one narrower than a bin takes the two bins around its centre. */
        private fun bank(n: Int): List<Band> {
            fun mel(hz: Double) = 1127 * StrictMath.log(1 + hz / 700)
            val low = mel(LOW)
            val high = mel(HIGH)
            val points = DoubleArray(BANDS + 2) { 700 * (StrictMath.exp((low + (high - low) * it / (BANDS + 1)) / 1127) - 1) }
            val bin = CanonicalPcm.RATE.toDouble() / n
            return List(BANDS) { b ->
                val half = max(bin, (points[b + 2] - points[b]) / 2)
                val weights = DoubleArray(n / 2 + 1) { max(0.0, 1 - abs(it * bin - points[b + 1]) / half) }
                val first = weights.indexOfFirst { it > 0 }
                val last = weights.indexOfLast { it > 0 }
                val total = weights.sum()
                Band(first, DoubleArray(last - first + 1) { weights[first + it] / total })
            }
        }
    }

    /** A radix-2 Fourier transform of [n] points whose turns are worked out once ([AudioAnalyzer.fft] works them out as it goes). */
    private class Fourier(private val n: Int) {
        private val order = IntArray(n) { Integer.reverse(it) ushr (Integer.numberOfLeadingZeros(n) + 1) }
        private val cosine = DoubleArray(n / 2) { StrictMath.cos(2 * PI * it / n) }
        private val sine = DoubleArray(n / 2) { -StrictMath.sin(2 * PI * it / n) }

        fun transform(real: DoubleArray, imaginary: DoubleArray) {
            for (i in 0 until n) {
                val j = order[i]
                if (i < j) {
                    val a = real[i]; real[i] = real[j]; real[j] = a
                    val b = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = b
                }
            }
            var half = 1
            while (half < n) {
                val turn = n / 2 / half
                var start = 0
                while (start < n) {
                    for (k in 0 until half) {
                        val even = start + k
                        val odd = even + half
                        val c = cosine[k * turn]
                        val s = sine[k * turn]
                        val a = real[odd] * c - imaginary[odd] * s
                        val b = real[odd] * s + imaginary[odd] * c
                        real[odd] = real[even] - a
                        imaginary[odd] = imaginary[even] - b
                        real[even] += a
                        imaginary[even] += b
                    }
                    start += 2 * half
                }
                half *= 2
            }
        }
    }

    internal companion object {
        const val HOP = 128
        private const val BANDS = 64
        private const val LOW = 70.0
        private const val HIGH = 5400.0
        private const val QUIETEST = .1
        /** Frames per block, so a block's rows stay in the processor's cache, and the frames the front reads beyond it. */
        private const val BLOCK = 256
        private const val MARGIN = 4
        private val TALL = intArrayOf(5, 5, 3)
        private val WIDE = intArrayOf(5, 3, 3)
        /** The whole path, so the file is found also when a build renames the class. */
        private const val RESOURCE = "/cz/garon/pulselane/core/vocal-net.bin"
        private const val MAGIC = 0x504C564E // "PLVN"

        /** The network in the app; its weights are read once. */
        val released: VocalNet by lazy {
            requireNotNull(VocalNet::class.java.getResourceAsStream(RESOURCE)) { "The vocal network is missing" }.use { read(DataInputStream(it.buffered())) }
        }

        /** Big-endian: magic, the three channel counts, the width, the dilations with their count, then every layer's weights and biases. */
        fun read(input: DataInputStream): VocalNet {
            require(input.readInt() == MAGIC) { "Not a vocal network" }
            val channels = IntArray(3) { input.readInt() }
            val width = input.readInt()
            val dilations = IntArray(input.readInt()) { input.readInt() }
            fun layer(weights: Int, outputs: Int) = Layer(FloatArray(weights) { input.readFloat() }, FloatArray(outputs) { input.readFloat() })
            var inputs = 2
            val front = Array(3) { i -> layer(channels[i] * inputs * TALL[i] * WIDE[i], channels[i]).also { inputs = channels[i] } }
            val squeeze = layer(width * inputs * (BANDS / 8), width)
            val body = Array(dilations.size) { layer(width * width * 3, width) }
            val head = layer(2 * width, 2)
            require(input.read() == -1) { "The vocal network is longer than its layers" }
            return VocalNet(channels, width, dilations, front, squeeze, body, head)
        }

        /**
         * [target] plus the first [count] of [sources], each times its weight: weights[at + k], or weights[at + places[k]] for
         * source k. The rows are added one after another, four in a pass; every row has the same index, the form that both
         * compilers turn into vectors.
         */
        private fun mix(target: FloatArray, sources: Array<out FloatArray?>, count: Int, weights: FloatArray, at: Int, places: IntArray?,
                        from: Int, to: Int) {
            var k = 0
            while (k + 4 <= count) {
                if (places == null) add(target, sources[k]!!, sources[k + 1]!!, sources[k + 2]!!, sources[k + 3]!!,
                    weights[at + k], weights[at + k + 1], weights[at + k + 2], weights[at + k + 3], from, to)
                else add(target, sources[k]!!, sources[k + 1]!!, sources[k + 2]!!, sources[k + 3]!!,
                    weights[at + places[k]], weights[at + places[k + 1]], weights[at + places[k + 2]], weights[at + places[k + 3]], from, to)
                k += 4
            }
            while (k < count) { add(target, sources[k]!!, weights[at + (places?.get(k) ?: k)], from, to); k++ }
        }

        private fun add(target: FloatArray, p: FloatArray, q: FloatArray, r: FloatArray, s: FloatArray, a: Float, b: Float, c: Float, d: Float,
                        from: Int, to: Int) {
            for (t in from until to) target[t] = target[t] + a * p[t] + b * q[t] + c * r[t] + d * s[t]
        }

        private fun add(target: FloatArray, source: FloatArray, weight: Float, from: Int, to: Int) {
            for (t in from until to) target[t] += weight * source[t]
        }

        private fun rectify(row: FloatArray, from: Int, to: Int) {
            for (t in from until to) if (row[t] < 0f) row[t] = 0f
        }
    }
}
