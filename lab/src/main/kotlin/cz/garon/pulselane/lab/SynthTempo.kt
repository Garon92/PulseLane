package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import java.util.Locale
import java.util.Random
import kotlin.math.*

/**
 * Tempo and metrical level on synthetic drum patterns (task 1.6 and the 60-174 BPM target).
 * A faithful port of the takeover probe: nine one-bar patterns (with and without eighth or sixteenth
 * hats, kicks, snares, clicks) at eighteen tempi, 48 s each, rendered at 44.1 kHz with the same seeded
 * java.util.Random sequence and reduced 4:1 to canonical PCM, so v19 results can be compared exactly.
 */
internal object SynthTempo {
    private const val SOURCE = 44100

    data class Hit(val position: Double, val instrument: Char, val amplitude: Double)
    data class Pattern(val name: String, val eighths: Boolean, val bar: List<Hit>)

    val TEMPI = listOf(60, 70, 80, 86, 90, 100, 107, 110, 115, 119, 120, 121, 125, 128, 140, 150, 160, 174).map { it.toDouble() }

    fun patterns(hat: Double = .45): List<Pattern> {
        fun hits(vararg a: Any) = a.toList().chunked(3).map { Hit((it[0] as Number).toDouble(), it[1] as Char, (it[2] as Number).toDouble()) }
        fun hats(step: Double) = generateSequence(0.0) { it + step }.takeWhile { it < 4 - 1e-9 }.map { Hit(it, 'h', hat) }.toList()
        return listOf(
            Pattern("A1 kick4 + hat8", true, hits(0, 'k', .8, 1, 'k', .8, 2, 'k', .8, 3, 'k', .8) + hats(.5)),
            Pattern("A2 backbeat + hat8", true, hits(0, 'k', .8, 1, 's', .7, 2, 'k', .8, 3, 's', .7) + hats(.5)),
            Pattern("A3 rock + hat8", true, hits(0, 'k', .8, 1, 's', .7, 2, 'k', .8, 2.5, 'k', .7, 3, 's', .7) + hats(.5)),
            Pattern("A4 house offbeat hat", true, hits(0, 'k', .8, .5, 'h', hat, 1, 'k', .8, 1.5, 'h', hat, 2, 'k', .8, 2.5, 'h', hat, 3, 'k', .8, 3.5, 'h', hat)),
            Pattern("A5 clicks 4 + soft 8", true, hits(0, 'c', .8, .5, 'c', .35, 1, 'c', .8, 1.5, 'c', .35, 2, 'c', .8, 2.5, 'c', .35, 3, 'c', .8, 3.5, 'c', .35)),
            Pattern("Q1 kick4", false, hits(0, 'k', .8, 1, 'k', .8, 2, 'k', .8, 3, 'k', .8)),
            Pattern("Q2 backbeat", false, hits(0, 'k', .8, 1, 's', .7, 2, 'k', .8, 3, 's', .7)),
            Pattern("Q3 clicks 4", false, hits(0, 'c', .8, 1, 'c', .8, 2, 'c', .8, 3, 'c', .8)),
            Pattern("S1 backbeat + hat16", true, hits(0, 'k', .8, 1, 's', .7, 2, 'k', .8, 3, 's', .7) + hats(.25)),
        )
    }

    /** One row set per pattern and tempo: true, estimated and published BPM and whether the level is right (±3 %). */
    fun score(): List<Synth.Row> = patterns().flatMap { pattern ->
        TEMPI.flatMap { bpm ->
            val analysis = AudioAnalyzer.analyze(render(pattern, bpm, 48.0, 7919L + (bpm * 10).toLong()), CanonicalPcm.RATE)
            val case = "tempo:${pattern.name}"
            val part = "%.0f".format(Locale.ROOT, bpm)
            // Task 4.6: the tempo is the tracked beats' (median interval); published = the trusted typical beat.
            val estimated = BeatScore.trackedBpm(analysis.beats.map { it.timeSeconds })
            val published = analysis.estimatedBpm
            val beat = 60.0 / bpm
            var bars = 0
            while (.537 + (bars + 1) * 4 * beat <= 48.0 - .6) bars++
            val known = (0 until 4 * bars).map { .537 + it * beat }
            val tracked = analysis.beats.map { it.timeSeconds }
            listOfNotNull(
                Synth.Row(case, part, "beat_f", BeatScore.f(tracked, known)),
                Synth.Row(case, part, "beat_f_any", BeatScore.fAnyLevel(tracked, known)),
                Synth.Row(case, part, "eighths", if (pattern.eighths) 1.0 else 0.0),
                estimated?.let { Synth.Row(case, part, "estimated_bpm", it) },
                published?.let { Synth.Row(case, part, "published_bpm", it) },
                Synth.Row(case, part, "correct", if (estimated != null && abs(estimated / bpm - 1) <= .03) 1.0 else 0.0),
                Synth.Row(case, part, "published_correct", if (published != null && abs(published / bpm - 1) <= .03) 1.0 else 0.0),
            )
        }
    }

    fun table(rows: List<Synth.Row>): List<String> {
        val tempo = rows.filter { it.case.startsWith("tempo:") }
        if (tempo.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        fun share(selected: List<Synth.Row>, metric: String) = selected.filter { it.metric == metric }.let { r ->
            "%.0f/%d".format(Locale.ROOT, r.sumOf { it.value }, r.size)
        }
        lines += "tempo on synthetic drum bars, 60-174 BPM: tracked beats within 3 % of the true tempo (published = trusted typical beat)"
        for (case in tempo.map { it.case }.distinct()) {
            val selected = tempo.filter { it.case == case }
            val wrong = selected.filter { it.metric == "correct" && it.value == 0.0 }.joinToString(" ") { row ->
                val estimated = selected.firstOrNull { it.part == row.part && it.metric == "estimated_bpm" }?.value
                "${row.part}" + (estimated?.let { "→%.0f".format(Locale.ROOT, it) } ?: "→none")
            }
            lines += "%-24s correct %-6s published %-6s %s".format(case.removePrefix("tempo:"), share(selected, "correct"),
                share(selected, "published_correct"), if (wrong.isEmpty()) "" else "wrong: $wrong")
        }
        val eighths = tempo.filter { row -> tempo.any { it.case == row.case && it.part == row.part && it.metric == "eighths" && it.value == 1.0 } }
        val quarters = tempo.filter { it !in eighths }
        lines += "all ${share(tempo, "correct")} correct (with eighths or sixteenths ${share(eighths, "correct")}, quarters only ${share(quarters, "correct")})"
        val f = tempo.filter { it.metric == "beat_f" }
        val any = tempo.filter { it.metric == "beat_f_any" }
        if (f.isNotEmpty()) lines += "beats tracked at the estimated tempo, F at ±35 ms at least 0.95: true level ${f.count { it.value >= .95 }}/${f.size}, " +
            "any level ${any.count { it.value >= .95 }}/${any.size}; median F %.2f, lowest %.2f".format(Locale.ROOT,
                Metrics.percentile(f.map { it.value }, 50.0), f.minOf { it.value })
        return lines
    }

    fun render(pattern: Pattern, bpm: Double, seconds: Double, seed: Long): FloatArray {
        val source = FloatArray((seconds * SOURCE).toInt())
        val random = Random(seed)
        val beat = 60.0 / bpm
        val t0 = .537 // not frame aligned
        var bar = 0
        while (true) {
            val barStart = t0 + bar * 4 * beat
            if (barStart + 4 * beat > seconds - .6) break
            for (hit in pattern.bar) {
                val t = barStart + hit.position * beat
                when (hit.instrument) {
                    'k' -> kick(source, t, hit.amplitude, random)
                    's' -> snare(source, t, hit.amplitude, random)
                    'h' -> hat(source, t, hit.amplitude, random)
                    'c' -> click(source, t, hit.amplitude)
                    else -> throw IllegalArgumentException("Unknown instrument ${hit.instrument}")
                }
            }
            bar++
        }
        val out = FloatArray(source.size / 4)
        var peak = 0f
        for (i in out.indices) {
            out[i] = (source[4 * i] + source[4 * i + 1] + source[4 * i + 2] + source[4 * i + 3]) / 4f
            peak = max(peak, abs(out[i]))
        }
        if (peak > .95f) for (i in out.indices) out[i] *= .95f / peak
        return out
    }

    private fun kick(b: FloatArray, t: Double, amp: Double, r: Random) {
        val s = Math.round(t * SOURCE).toInt()
        val length = (.40 * SOURCE).toInt()
        var phase = 0.0
        var i = 0
        while (i < length && s + i < b.size) {
            val ts = i / SOURCE.toDouble()
            phase += 2 * PI * (48 + 95 * exp(-ts / .030)) / SOURCE
            val envelope = exp(-ts / .10) * min(1.0, ts / .0012)
            val click = if (ts < .003) (r.nextDouble() * 2 - 1) * .20 * (1 - ts / .003) else 0.0
            b[s + i] += (amp * (envelope * sin(phase) + click)).toFloat()
            i++
        }
    }

    private fun snare(b: FloatArray, t: Double, amp: Double, r: Random) {
        val s = Math.round(t * SOURCE).toInt()
        val length = (.30 * SOURCE).toInt()
        var lowPass = 0.0
        var i = 0
        while (i < length && s + i < b.size) {
            val ts = i / SOURCE.toDouble()
            val tone = sin(2 * PI * 190 * ts) * exp(-ts / .050) * .55
            val noise = r.nextDouble() * 2 - 1
            lowPass += .45 * (noise - lowPass)
            b[s + i] += (amp * min(1.0, ts / .0008) * (tone + lowPass * exp(-ts / .075) * .9)).toFloat()
            i++
        }
    }

    private fun hat(b: FloatArray, t: Double, amp: Double, r: Random) {
        val s = Math.round(t * SOURCE).toInt()
        val length = (.09 * SOURCE).toInt()
        var lp1 = 0.0
        var lp2 = 0.0
        var i = 0
        while (i < length && s + i < b.size) {
            val ts = i / SOURCE.toDouble()
            val noise = r.nextDouble() * 2 - 1
            lp1 += .50 * (noise - lp1)
            lp2 += .28 * (lp1 - lp2)
            b[s + i] += (amp * (lp1 - lp2) * exp(-ts / .022) * min(1.0, ts / .0005)).toFloat()
            i++
        }
    }

    private fun click(b: FloatArray, t: Double, amp: Double) {
        val s = Math.round(t * SOURCE).toInt()
        val length = (.030 * SOURCE).toInt()
        var i = 0
        while (i < length && s + i < b.size) {
            val ts = i / SOURCE.toDouble()
            b[s + i] += (amp * sin(2 * PI * 1500 * ts) * exp(-ts / .006)).toFloat()
            i++
        }
    }
}
