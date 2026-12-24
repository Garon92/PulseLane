package cz.garon.pulselane.core

import java.util.Random

/** Random but plausible analyses for property tests (tasks 1.12 and 1.14). */
internal object RandomAnalyses {
    /**
     * Sections of different density and loudness, sometimes silent gaps, sometimes no trusted tempo, layers
     * that partly coincide with primary onsets, a play window and a playable floor, like the analyzer reports.
     */
    fun make(random: Random, seed: Int): AudioAnalysis {
        val duration = 20.0 + random.nextDouble() * 220
        val bins = (duration * 20).toInt() + 1
        val energy = IntArray(bins) { -96 }
        val onsets = mutableListOf<Onset>()
        var t = .3 + random.nextDouble() * 4
        while (t < duration - .5) {
            val sectionEnd = minOf(duration - .3, t + 6 + random.nextDouble() * 40)
            val silent = random.nextInt(8) == 0
            val loudness = -8 - random.nextInt(30)
            val spacing = listOf(.12, .18, .25, .35, .5, .8)[random.nextInt(6)]
            while (t < sectionEnd) {
                if (!silent) {
                    onsets += Onset(t, .05 + .95 * random.nextDouble(), if (random.nextInt(3) == 0) null else random.nextDouble(),
                        recurringStrike = random.nextInt(12) == 0)
                    for (bin in (t * 20).toInt()..minOf(bins - 1, ((t + spacing) * 20).toInt())) energy[bin] = loudness - random.nextInt(6)
                }
                t += spacing * (.6 + .8 * random.nextDouble())
            }
            t = sectionEnd + random.nextDouble() * 3
        }
        fun layer(share: Double, offset: Double) = onsets.filter { random.nextDouble() < share }
            .map { Onset(it.timeSeconds + offset * (random.nextDouble() - .5), .1 + .9 * random.nextDouble(), random.nextDouble()) }
            .filter { it.timeSeconds > 0 && it.timeSeconds < duration }.sortedBy { it.timeSeconds }
        val bpm = 70 + random.nextDouble() * 110
        val confidence = .3 + random.nextDouble() * .65
        val tempo = if (random.nextInt(5) == 0) null else TempoEstimate(bpm, random.nextDouble() * 60 / bpm / 2, listOf(1, 2, 3, 4)[random.nextInt(4)],
            confidence, random.nextBoolean(), listOf(TempoCandidate(bpm / 2, 2, confidence / 2)))
        val first = onsets.firstOrNull()?.timeSeconds ?: 0.0
        val last = onsets.lastOrNull()?.timeSeconds ?: duration
        val window = if (random.nextBoolean() && last > first + 1) SongWindow(maxOf(0.0, first - .2), minOf(duration, last + 1.0)) else null
        val boundaries = List(random.nextInt(10)) { BoundaryCandidate(2 + random.nextDouble() * (duration - 4), random.nextDouble()) }.sortedBy { it.timeSeconds }
        return AudioAnalysis(duration, "%064x".format(seed.toLong() * 0x9E3779B97F4A7C1L), 11025,
            tempo?.takeIf { it.confidence >= TempoEstimator.MIN_USABLE_CONFIDENCE }?.bpm, onsets, boundaries,
            AudioAnalyzer.ANALYSIS_VERSION, tempo, energy.toList(),
            percussion = layer(.15, .2), bass = layer(.3, .05), melody = layer(.3, .08),
            window = window, playableFloorDb = -50)
    }

    /**
     * The same song with verses sung over it (mapper v27): syllables on attacks, beside them and where nothing else sounds,
     * from sure to doubtful, some verses in silent gaps. Its own [random], so [make] keeps drawing the same songs.
     */
    fun sing(analysis: AudioAnalysis, random: Random): AudioAnalysis {
        val attacks = (analysis.onsets + analysis.bass + analysis.melody).map { it.timeSeconds }.sorted()
        val singing = mutableListOf<SungStretch>()
        val syllables = mutableListOf<Onset>()
        var t = random.nextDouble() * 12
        while (t < analysis.durationSeconds - 2) {
            val end = minOf(analysis.durationSeconds - .5, t + 1 + random.nextDouble() * 25)
            singing += SungStretch(t, end)
            var time = t + random.nextDouble() * .2
            while (time < end) {
                val attack = attacks.firstOrNull { it >= time }
                val place = if (attack != null && attack < end && random.nextInt(3) > 0) attack + .08 * (random.nextDouble() - .4) else time
                if (place > (syllables.lastOrNull()?.timeSeconds ?: -1.0) + .085 && place < analysis.durationSeconds)
                    syllables += Onset(Math.round(place * 1000) / 1000.0, .15 + .85 * random.nextDouble())
                time = maxOf(time, place) + .1 + random.nextDouble() * random.nextDouble() * 1.6
            }
            t = end + .5 + random.nextDouble() * 15
        }
        return analysis.copy(singing = singing, syllables = syllables)
    }
}
