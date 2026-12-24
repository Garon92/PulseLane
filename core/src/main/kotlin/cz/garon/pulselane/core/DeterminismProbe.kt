package cz.garon.pulselane.core

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Task 4.9: a fixed synthetic clip whose analysis and four charts must come out bit for bit the same on every JVM
 * and Android device. The core tests and an Android instrumented test compare [fingerprint] with
 * [EXPECTED_FINGERPRINT]; a change of analysis or generator output updates it together with the version.
 */
object DeterminismProbe {
    const val RATE = 11_025
    const val EXPECTED_FINGERPRINT = "d0fc7367eae0eafed62a15bf9320e7c8e8a49bacd00a18a64cd069840a0e4ecf"

    /**
     * Twenty seconds: a kick every half second (a falling sine), a noise snare on the off-beats, short noise hats
     * every eighth of a second, a bass line changing every second (ten notes, then again), a melody with vibrato in
     * 4-8 s and 12-16 s and a held tone with tremolo in 8-12 s and from 16 s, so the analysis has bars and repeated
     * parts (task 5.2). The first ten seconds are the ten-second clip of task 4.9. Built only from integer noise,
     * multiplication and StrictMath.
     */
    fun clip(): FloatArray {
        val samples = FloatArray(20 * RATE)
        var noise = 0x2545F4914F6CDD1DL
        fun nextNoise(): Double {
            noise = noise * 6364136223846793005L + 1442695040888963407L
            return ((noise ushr 11).toDouble() / (1L shl 53)) * 2 - 1
        }
        val bassNotes = intArrayOf(0, 3, 5, 7, 5, 3, 0, -2, 0, 3)
        val melodyNotes = intArrayOf(12, 14, 15, 17, 19, 17, 15, 14)
        var bassPhase = 0.0
        var melodyPhase = 0.0
        var heldPhase = 0.0
        var previousNoise = 0.0
        for (n in samples.indices) {
            val t = n.toDouble() / RATE
            var value = 0.0
            val beat = t % .5
            value += .5 * StrictMath.exp(-beat * 18) * StrictMath.sin(2 * StrictMath.PI * (50 + 70 * StrictMath.exp(-beat * 30)) * beat)
            val white = nextNoise()
            val offBeat = (t + .25) % .5
            if (t >= .25) value += .25 * StrictMath.exp(-offBeat * 25) * white
            val eighth = t % .125
            value += .08 * StrictMath.exp(-eighth * 90) * (white - previousNoise)
            previousNoise = white
            val bass = 55 * StrictMath.pow(2.0, bassNotes[(t / 1.0).toInt() % 10] / 12.0)
            bassPhase += 2 * StrictMath.PI * bass / RATE
            value += .2 * StrictMath.sin(bassPhase) * (1 - StrictMath.exp(-(t % 1.0) * 40))
            val melodyStart = when { t in 4.0..8.0 -> 4.0; t in 12.0..16.0 -> 12.0; else -> null }
            if (melodyStart != null) {
                val note = melodyNotes[((t - melodyStart) / .5).toInt().coerceAtMost(7)]
                val vibrato = StrictMath.pow(2.0, 20.0 / 1200 * StrictMath.sin(2 * StrictMath.PI * 6 * t))
                melodyPhase += 2 * StrictMath.PI * 220 * StrictMath.pow(2.0, note / 12.0) * vibrato / RATE
                value += .15 * (StrictMath.sin(melodyPhase) + .3 * StrictMath.sin(2 * melodyPhase)) * (1 - StrictMath.exp(-((t - melodyStart) % .5) * 50))
            }
            val heldStart = when { t >= 16.0 -> 16.0; t >= 8.0 && t < 12.0 -> 8.0; else -> null }
            if (heldStart != null) {
                heldPhase += 2 * StrictMath.PI * 330 / RATE
                val tremolo = 1 - .3 * .5 * (1 - StrictMath.cos(2 * StrictMath.PI * 6 * t))
                value += .2 * StrictMath.sin(heldPhase) * tremolo * (1 - StrictMath.exp(-(t - heldStart) * 60))
            }
            samples[n] = (value * .7).toFloat()
        }
        return samples
    }

    /**
     * SHA-256 of the clip's analysis JSON, its four canonical charts and (mapper v27) every number of the vocal network: nobody
     * sings in the clip, so the analysis alone would not show a network that counts differently.
     */
    fun fingerprint(): String {
        val clip = clip()
        val analysis = AudioAnalyzer.analyze(clip, RATE)
        val digest = MessageDigest.getInstance("SHA-256")
        VocalNet.released?.listen(clip, AudioAnalyzer.trackLevel(clip))?.let { curves ->
            val numbers = ByteBuffer.allocate(4 * (curves.voice.size + curves.start.size))
            for (value in curves.voice + curves.start) numbers.putInt(value.toRawBits())
            digest.update(numbers.array())
        }
        digest.update(AnalysisJson.write(analysis).toByteArray(Charsets.UTF_8))
        for (difficulty in Difficulty.entries) digest.update(ChartGenerator.generate(analysis, difficulty).toCanonicalJson().toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
