package cz.garon.pulselane.core

import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Task 7.3 (first step): the harmonic and the percussive part of a song, separated by median filters (Fitzgerald 2010).
 * In a magnitude spectrogram a held tone is smooth along time and a hit is smooth along frequency, so a median along time
 * ([TIME] frames, about 0.2 s) keeps the tones and a median along frequency ([FREQUENCY] bins, about 0.2 kHz) keeps the
 * hits; soft masks split every bin between them. Every frame keeps the amplitude of both parts in three bands (low below
 * 300 Hz, middle, high from 2.4 kHz) and each part's spectral flux, so a later step can tell which voice leads a phrase.
 * The analysis does not use it yet: on the synthetic songs it hears every lone drum hit as percussive and every lone tone
 * as harmonic, but in a full mix single events of all layers come out alike (lab hpss).
 */
class HarmonicPercussive private constructor(
    /** Seconds between frames, as in the analysis. */
    val frameSeconds: Double,
    private val harmonic: Array<DoubleArray>,
    private val percussive: Array<DoubleArray>,
    /** Per frame, what each part adds over the frame before, bin by bin (its spectral flux): a new pitch counts too. */
    private val harmonicFlux: DoubleArray,
    private val percussiveFlux: DoubleArray,
) {
    val frames: Int get() = harmonic.size

    /** The amplitude of the harmonic part in [band] (0 low, 1 middle, 2 high) of [frame]. */
    fun harmonic(frame: Int, band: Int): Double = harmonic[frame][band]

    /** The amplitude of the percussive part in [band] of [frame]. */
    fun percussive(frame: Int, band: Int): Double = percussive[frame][band]

    /**
     * The harmonic share of what is new at [time], 0 percussive to 1 harmonic: each part's spectral flux over the frames
     * around it ([REACH] each way, the window's own spread); null where neither part adds anything.
     */
    fun harmonicShare(time: Double): Double? {
        val i = (time / frameSeconds).roundToInt()
        if (i < 0 || i >= frames) return null
        val around = max(0, i - REACH)..min(frames - 1, i + REACH)
        val h = around.sumOf { harmonicFlux[it] }
        val p = around.sumOf { percussiveFlux[it] }
        return if (h + p <= 0.0) null else h / (h + p)
    }

    companion object {
        /** The analysis's own frames (AudioAnalyzer) at the canonical rate: 93 ms windows every 11.6 ms. */
        const val FRAME = 1024
        const val HOP = 128
        /** The median along time: a sound that lasts less than half of these frames in a bin is no tone. */
        const val TIME = 17
        /** The median along frequency: a sound narrower than half of these bins is no hit. */
        const val FREQUENCY = 17
        /** Frames each way an event's flux is counted: about the half window that smears an onset. */
        const val REACH = 3
        private const val LOW_HZ = 300.0
        private const val HIGH_HZ = 2400.0

        /** The two parts of mono [pcm] at [rate]; [cancelled] is asked every 256 frames. */
        fun of(pcm: FloatArray, rate: Int, cancelled: () -> Boolean = { false }): HarmonicPercussive {
            val frames = (pcm.size + HOP - 1) / HOP
            val bins = FRAME / 2 + 1
            val window = DoubleArray(FRAME) { .5 - .5 * StrictMath.cos(2 * PI * it / (FRAME - 1)) }
            val band = IntArray(bins) { bin ->
                val hz = bin.toDouble() * rate / FRAME
                if (hz < LOW_HZ) 0 else if (hz < HIGH_HZ) 1 else 2
            }
            // The last TIME frames' magnitudes; frame f lives in ring[f % TIME].
            val ring = Array(TIME) { DoubleArray(bins) }
            val harmonic = Array(frames) { DoubleArray(3) }
            val percussive = Array(frames) { DoubleArray(3) }
            val harmonicFlux = DoubleArray(frames)
            val percussiveFlux = DoubleArray(frames)
            // The masked magnitudes of the frame before, bin by bin.
            val lastTone = DoubleArray(bins)
            val lastHit = DoubleArray(bins)
            val real = DoubleArray(FRAME)
            val imaginary = DoubleArray(FRAME)
            val column = DoubleArray(TIME)
            val row = DoubleArray(FREQUENCY)
            val half = TIME / 2
            for (f in 0 until frames + half) {
                if (f % 256 == 0 && cancelled()) throw CancellationException("Analysis cancelled")
                val slot = ring[f % TIME]
                if (f < frames) {
                    val start = f * HOP - FRAME / 2
                    for (j in 0 until FRAME) {
                        real[j] = pcm.getOrElse(start + j) { 0f }.toDouble() * window[j]
                        imaginary[j] = 0.0
                    }
                    AudioAnalyzer.fft(real, imaginary)
                    for (bin in 0 until bins) slot[bin] = sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin]) / FRAME
                } else slot.fill(0.0)
                // The frame in the middle of the ring has all its neighbours in time now.
                val centre = f - half
                if (centre < 0) continue
                val current = ring[centre % TIME]
                for (bin in 0 until bins) {
                    val magnitude = current[bin]
                    if (magnitude <= 0.0) { lastTone[bin] = 0.0; lastHit[bin] = 0.0; continue }
                    for (k in 0 until TIME) {
                        val frame = centre - half + k
                        column[k] = if (frame < 0) 0.0 else ring[frame % TIME][bin]
                    }
                    column.sort()
                    for (k in 0 until FREQUENCY) {
                        val b = bin - FREQUENCY / 2 + k
                        row[k] = if (b < 0 || b >= bins) 0.0 else current[b]
                    }
                    row.sort()
                    val tone = column[half] * column[half]
                    val hit = row[FREQUENCY / 2] * row[FREQUENCY / 2]
                    val both = tone + hit
                    val share = if (both <= 0.0) .5 else tone / both
                    val toneMagnitude = share * magnitude
                    val hitMagnitude = (1 - share) * magnitude
                    harmonic[centre][band[bin]] += toneMagnitude * toneMagnitude
                    percussive[centre][band[bin]] += hitMagnitude * hitMagnitude
                    harmonicFlux[centre] += max(0.0, toneMagnitude - lastTone[bin])
                    percussiveFlux[centre] += max(0.0, hitMagnitude - lastHit[bin])
                    lastTone[bin] = toneMagnitude
                    lastHit[bin] = hitMagnitude
                }
                for (b in 0..2) {
                    harmonic[centre][b] = sqrt(harmonic[centre][b])
                    percussive[centre][b] = sqrt(percussive[centre][b])
                }
            }
            return HarmonicPercussive(HOP.toDouble() / rate, harmonic, percussive, harmonicFlux, percussiveFlux)
        }
    }
}
