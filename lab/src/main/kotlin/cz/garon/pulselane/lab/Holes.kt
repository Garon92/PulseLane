package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs

/**
 * Task 5.5: the audible holes of a run's charts (rests of at least 2 s with audible music, as Metrics.gaps) and what the
 * analysis hears inside them: primary onsets, percussion, bass and melody events, and the places where at least two of
 * those independent layers sound within [TOGETHER] of each other (the only places task 5.5 may fill). Writes holes.tsv
 * and holes-summary.txt into the run.
 */
internal object Holes {
    const val TOGETHER = .050

    data class Hole(val song: String, val level: String, val start: Double, val end: Double, val audible: Double,
                    val primary: Int, val percussion: Int, val bass: Int, val melody: Int, val twoLayers: Int)

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("holes needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val holes = mutableListOf<Hole>()
        for (song in Report.songs(run).sorted()) {
            val dir = run.resolve(song)
            val analysis = AnalysisJson.read(Files.readString(dir.resolve("analysis.json")))
            for (difficulty in Difficulty.entries) {
                val level = difficulty.name.lowercase()
                val file = dir.resolve("$level.json").takeIf { Files.isRegularFile(it) } ?: continue
                val chart = ChartJson.read(Files.readString(file))
                val start = chart.window?.start ?: 0.0
                val end = chart.window?.end ?: chart.durationSeconds
                for (gap in Metrics.gaps(Metrics.spans(chart), start, end, analysis.energyDb)) {
                    if (gap.audibleSeconds <= 0) continue
                    fun inside(events: List<cz.garon.pulselane.core.Onset>) = events.map { it.timeSeconds }.filter { it > gap.start + .05 && it < gap.end - .05 }.sorted()
                    val layers = listOf(inside(analysis.onsets), inside(analysis.percussion), inside(analysis.bass), inside(analysis.melody))
                    holes += Hole(song, level, gap.start, gap.end, gap.audibleSeconds, layers[0].size, layers[1].size, layers[2].size,
                        layers[3].size, together(layers))
                }
            }
        }
        Files.write(run.resolve("holes.tsv"), listOf("song\tlevel\tstart\tend\taudible_s\tprimary\tpercussion\tbass\tmelody\ttwo_layers") +
            holes.map { h -> listOf(h.song, h.level, "%.3f".format(Locale.ROOT, h.start), "%.3f".format(Locale.ROOT, h.end),
                "%.2f".format(Locale.ROOT, h.audible), h.primary, h.percussion, h.bass, h.melody, h.twoLayers).joinToString("\t") })
        val lines = mutableListOf("audible holes (rests >= 2 s with audible music) and what the analysis hears in them; " +
            "two layers = places where at least two of primary, percussion, bass and melody sound within ${(TOGETHER * 1000).toInt()} ms")
        lines += "%-8s %6s %10s %16s %16s %18s".format("level", "holes", "audible s", "no primary, s", "two layers, s", "silent layers, s")
        for (difficulty in Difficulty.entries) {
            val level = difficulty.name.lowercase()
            val own = holes.filter { it.level == level }
            lines += "%-8s %6d %10.1f %16.1f %16.1f %18.1f".format(Locale.ROOT, level, own.size, own.sumOf { it.audible },
                own.filter { it.primary == 0 }.sumOf { it.audible }, own.filter { it.twoLayers > 0 }.sumOf { it.audible },
                own.filter { it.primary + it.percussion + it.bass + it.melody == 0 }.sumOf { it.audible })
        }
        lines += ""
        lines += "the largest holes (audible s): song, level, start-end, primary/percussion/bass/melody events, two-layer places"
        for (h in holes.sortedByDescending { it.audible }.take(15)) lines += "%-22s %-8s %7.1f-%-7.1f %5.1f   %d/%d/%d/%d   %d".format(Locale.ROOT,
            h.song, h.level, h.start, h.end, h.audible, h.primary, h.percussion, h.bass, h.melody, h.twoLayers)
        Files.write(run.resolve("holes-summary.txt"), lines)
        lines.forEach(::println)
        return 0
    }

    /** Places where at least two of the layers sound within [TOGETHER] of each other, each place counted once. */
    internal fun together(layers: List<List<Double>>): Int {
        val all = layers.flatMapIndexed { layer, times -> times.map { it to layer } }.sortedBy { it.first }
        var count = 0
        var i = 0
        while (i < all.size) {
            var j = i
            val seen = hashSetOf(all[i].second)
            while (j + 1 < all.size && abs(all[j + 1].first - all[i].first) <= TOGETHER) { j++; seen += all[j].second }
            if (seen.size >= 2) count++
            i = j + 1
        }
        return count
    }
}
