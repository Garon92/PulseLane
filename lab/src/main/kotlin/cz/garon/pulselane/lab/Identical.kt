package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs

/**
 * Chapter 4 / phase 7 target "stretches of at least 8 s where Hard and Extreme have the same note times ≤ 5 %": what the
 * generator sees in those stretches. From a run with its generator trace (`lab trace`): per stretch the notes, the attacks
 * the Extreme trace lists (kept, or dropped by which rule) and the analysis events of each layer that no trace row lies
 * within 25 ms of, so the generator never weighed them. Writes identical.tsv and identical-summary.txt into the run.
 */
internal object Identical {
    const val STRETCH_SECONDS = 8.0
    const val NEAR = .025

    data class Stretch(val start: Double, val end: Double)

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("identical needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val rows = mutableListOf("song\tstart\tend\tnotes\ttrace_kept\ttrace_dropped\tunseen_onsets\tunseen_percussion\tunseen_bass\tunseen_melody\tintensity")
        // Every unseen bass and melody event: its strength, gate, the music's intensity, the beat grid and the nearest note.
        val events = mutableListOf("song\ttime\tlayer\tstrength\tgate\tintensity\tgrid\tgrid_ms\tnearest_note_ms")
        val rules = sortedMapOf<String, Int>()
        val unseen = linkedMapOf("onsets" to 0, "percussion" to 0, "bass" to 0, "melody" to 0)
        // Why the unseen bass and melody events stayed out: the support step's gate for each (or inaudible: not offered).
        val gates = sortedMapOf<String, Int>()
        var seconds = 0.0
        var notes = 0
        var kept = 0
        var dropped = 0
        var playSeconds = 0.0
        var extremeNotes = 0
        for (song in Report.songs(run).sorted()) {
            val dir = run.resolve(song)
            val trace = dir.resolve("trace-extreme.tsv")
            require(Files.isRegularFile(trace)) { "$dir has no trace-extreme.tsv; run lab trace first" }
            val hard = ChartJson.read(Files.readString(dir.resolve("hard.json")))
            val extreme = ChartJson.read(Files.readString(dir.resolve("extreme.json")))
            val analysis = AnalysisJson.read(Files.readString(dir.resolve("analysis.json")))
            playSeconds += (extreme.window?.end ?: extreme.durationSeconds) - (extreme.window?.start ?: 0.0)
            extremeNotes += extreme.notes.map { it.timeSeconds }.distinct().size
            val decisions = Files.readAllLines(trace).drop(1).mapNotNull { line ->
                val cells = line.split('\t')
                cells.getOrNull(0)?.toDoubleOrNull()?.let { it to cells.getOrElse(4) { "" } }
            }.sortedBy { it.first }
            val traced = decisions.map { it.first }
            val gateAt = ChartGenerator.supportGatesForLab(analysis, Difficulty.EXTREME).toMap()
            val weighed = ChartGenerator.supportEventsForLab(analysis, Difficulty.EXTREME).associateBy { it.timeSeconds }
            val noteTimes = extreme.notes.map { it.timeSeconds }.distinct().sorted()
            val beats = analysis.beats.map { it.timeSeconds }
            val stretches = stretches(hard.notes.map { it.timeSeconds }.distinct().sorted(), extreme.notes.map { it.timeSeconds }.distinct().sorted())
            for (stretch in stretches) {
                val inside = { t: Double -> t >= stretch.start - 1e-9 && t <= stretch.end + 1e-9 }
                val count = extreme.notes.map { it.timeSeconds }.distinct().count(inside)
                val here = decisions.filter { inside(it.first) }
                val keptHere = here.count { it.second == "kept" }
                for ((_, rule) in here) if (rule != "kept") rules[rule] = (rules[rule] ?: 0) + 1
                val layers = mapOf("onsets" to analysis.onsets, "percussion" to analysis.percussion, "bass" to analysis.bass, "melody" to analysis.melody)
                val missing = layers.mapValues { (_, events) ->
                    events.map { it.timeSeconds }.filter(inside).count { t -> traced.none { abs(it - t) <= NEAR } }
                }
                for ((layer, n) in missing) unseen[layer] = unseen.getValue(layer) + n
                for ((layer, list) in listOf("bass" to analysis.bass, "melody" to analysis.melody)) for (event in list) {
                    val t = event.timeSeconds
                    if (!inside(t) || traced.any { abs(it - t) <= NEAR }) continue
                    val gate = gateAt[t] ?: "inaudible"
                    gates[gate] = (gates[gate] ?: 0) + 1
                    val (grid, gridMs) = grid(beats, t)
                    val nearest = noteTimes.minOfOrNull { abs(it - t) }?.let { it * 1000 } ?: Double.NaN
                    events += listOf(song, "%.3f".format(Locale.ROOT, t), layer, "%.3f".format(Locale.ROOT, event.strength), gate,
                        weighed[t]?.intensity?.let { "%.3f".format(Locale.ROOT, it) } ?: "", grid, "%.0f".format(Locale.ROOT, gridMs),
                        "%.0f".format(Locale.ROOT, nearest)).joinToString("\t")
                }
                seconds += stretch.end - stretch.start
                notes += count
                kept += keptHere
                dropped += here.size - keptHere
                // The music's intensity in the stretch: the median of the generator's intensity at the events it weighed there.
                val levels = weighed.values.filter { inside(it.timeSeconds) }.mapNotNull { it.intensity }.sorted()
                val level = if (levels.isEmpty()) "" else "%.3f".format(Locale.ROOT, levels[levels.size / 2])
                rows += listOf(song, "%.3f".format(Locale.ROOT, stretch.start), "%.3f".format(Locale.ROOT, stretch.end), count, keptHere,
                    here.size - keptHere, missing.getValue("onsets"), missing.getValue("percussion"), missing.getValue("bass"), missing.getValue("melody"), level)
                    .joinToString("\t")
            }
        }
        val lines = mutableListOf<String>()
        lines += "Hard = Extreme stretches of at least ${STRETCH_SECONDS.toInt()} s: %.1f s of %.1f s play time (%.1f %%)".format(Locale.ROOT, seconds, playSeconds, 100 * seconds / playSeconds)
        if (seconds > 0) {
            lines += "inside them: %.2f Extreme notes/s (whole songs %.2f); the Extreme trace lists %.2f attacks/s, kept %d, dropped %d%s".format(Locale.ROOT,
                notes / seconds, extremeNotes / playSeconds, (kept + dropped) / seconds, kept, dropped,
                if (rules.isEmpty()) "" else " (" + rules.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${it.value}" } + ")")
            lines += "analysis events no trace row lies within ${(NEAR * 1000).toInt()} ms of, per second: " +
                unseen.entries.joinToString(", ") { (layer, n) -> "%s %.2f".format(Locale.ROOT, layer, n / seconds) }
            val total = gates.values.sum()
            if (total > 0) lines += "why those bass and melody events are not support (PhraseBalance): " +
                gates.entries.sortedByDescending { it.value }.joinToString(", ") { (gate, n) -> "%s %.1f %%".format(Locale.ROOT, gate, 100.0 * n / total) }
        }
        Files.write(run.resolve("identical.tsv"), rows)
        Files.write(run.resolve("identical-events.tsv"), events)
        Files.write(run.resolve("identical-summary.txt"), lines)
        lines.forEach(::println)
        return 0
    }

    /** The nearest point of the tracked beats' quarter grid to [t]: "beat", "half" or "quarter", and its distance in ms. */
    fun grid(beats: List<Double>, t: Double): Pair<String, Double> {
        var best = "none" to Double.POSITIVE_INFINITY
        for (i in 0 until beats.size - 1) {
            val a = beats[i]; val b = beats[i + 1]
            if (t < a - (b - a) || t > b + (b - a)) continue
            for (k in 0..4) {
                val d = abs(a + k * (b - a) / 4 - t) * 1000
                if (d < best.second) best = (when (k % 4) { 0 -> "beat"; 2 -> "half"; else -> "quarter" }) to d
            }
        }
        return best
    }

    /** Maximal stretches of at least [STRETCH_SECONDS] where both sorted, distinct time lists are exactly equal. */
    fun stretches(a: List<Double>, b: List<Double>): List<Stretch> {
        val out = mutableListOf<Stretch>()
        var i = 0
        var j = 0
        var first = Double.NaN
        var last = Double.NaN
        fun close() {
            if (!first.isNaN() && last - first >= STRETCH_SECONDS) out += Stretch(first, last)
            first = Double.NaN
        }
        while (i < a.size || j < b.size) {
            val ta = a.getOrNull(i)
            val tb = b.getOrNull(j)
            when {
                ta != null && ta == tb -> { if (first.isNaN()) first = ta; last = ta; i++; j++ }
                tb == null || (ta != null && ta < tb) -> { close(); i++ }
                else -> { close(); j++ }
            }
        }
        close()
        return out
    }
}
