package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.GeneratorTrace
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Task 1.14: the generator's decision trace for every chart of a run of the current mapper. Each song gets
 * trace-<level>.tsv (one row per attack: layer, strength, rule), the run gets trace.tsv with the counts, and
 * every chart generated with the trace must equal the chart the run saved without one (exit code 1 otherwise).
 */
internal object Trace {
    private val HEADER = "time\tlayer\tstrength\tsalience\trule\tvalue\tthreshold\tnote"

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("trace needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        val marker = run.resolve(RunWriter.MARKER)
        require(Files.isRegularFile(marker)) { "$run is not a lab run" }
        val algorithm = Files.readAllLines(marker).firstOrNull { it.startsWith("algorithm=") }?.substringAfter('=')
        require(algorithm == ChartGenerator.ALGORITHM_VERSION) {
            "$run was made by ${algorithm ?: "an unknown mapper"}; the trace explains only ${ChartGenerator.ALGORITHM_VERSION}"
        }
        val songs = Report.songs(run).sorted()
        require(songs.isNotEmpty()) { "No songs in $run" }
        // (level, rule, layer) -> attacks, in that order.
        val counts = java.util.TreeMap<Triple<Int, Int, String>, Int>(compareBy({ it.first }, { it.second }, { it.third }))
        val differing = mutableListOf<String>()
        for (song in songs) {
            val dir = run.resolve(song)
            val analysis = AnalysisJson.read(Files.readString(dir.resolve("analysis.json")))
            for (difficulty in Difficulty.entries) {
                val level = difficulty.name.lowercase()
                val trace = GeneratorTrace()
                val chart = ChartGenerator.generate(analysis, difficulty, 0, trace)
                if (chart.toCanonicalJson() != Files.readString(dir.resolve("$level.json"))) differing += "$song $level"
                Files.write(dir.resolve("trace-$level.tsv"), listOf(HEADER) + trace.decisions.map(::row))
                for (decision in trace.decisions) counts.merge(Triple(difficulty.ordinal, decision.rule.ordinal, decision.layer), 1, Int::plus)
            }
        }
        Files.write(run.resolve("trace.tsv"), listOf("level\trule\tlayer\tattacks") + counts.map { (key, count) ->
            "${Difficulty.entries[key.first].name.lowercase()}\t${GeneratorTrace.Rule.entries[key.second].name.lowercase()}\t${key.third}\t$count"
        })
        table(counts).forEach(::println)
        println()
        return if (differing.isEmpty()) {
            println("${songs.size * Difficulty.entries.size} charts with the trace equal the saved charts (trace-<level>.tsv, trace.tsv)")
            0
        } else {
            println("Charts with the trace differ from the saved ones: ${differing.joinToString(", ")}")
            1
        }
    }

    private fun row(decision: GeneratorTrace.Decision) = listOf(
        "%.3f".format(Locale.ROOT, decision.timeSeconds), decision.layer, number(decision.strength),
        decision.salience?.let(::number) ?: "", decision.rule.name.lowercase(),
        decision.value?.let(::number) ?: "", decision.threshold?.let(::number) ?: "", decision.note ?: "",
    ).joinToString("\t")

    private fun number(value: Double) = "%.4f".format(Locale.ROOT, value)

    /** Attacks per rule and level summed over songs, then the share of each layer's attacks that became notes. */
    fun table(counts: Map<Triple<Int, Int, String>, Int>): List<String> {
        val levels = Difficulty.entries
        fun line(label: String, cells: List<String>) = "%-24s".format(label) + cells.joinToString("") { "%12s".format(it) }
        val lines = mutableListOf(line("rule", levels.map { it.name.lowercase() }))
        for (rule in GeneratorTrace.Rule.entries) {
            val cells = levels.map { level -> counts.filterKeys { it.first == level.ordinal && it.second == rule.ordinal }.values.sum() }
            if (cells.any { it > 0 }) lines += line(rule.name.lowercase(), cells.map { it.toString() })
        }
        lines += ""
        lines += line("kept share by layer", levels.map { it.name.lowercase() })
        for (layer in counts.keys.map { it.third }.distinct().sorted()) {
            lines += line(layer, levels.map { level ->
                val all = counts.filterKeys { it.first == level.ordinal && it.third == layer }.values.sum()
                val kept = counts[Triple(level.ordinal, GeneratorTrace.Rule.KEPT.ordinal, layer)] ?: 0
                if (all == 0) "-" else "%d/%d".format(kept, all)
            })
        }
        return lines
    }
}
