package cz.garon.pulselane.lab

import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs

/** How far chart B moved from chart A: identical bytes, shared note times and lanes on shared times. */
internal data class ChartComparison(
    val identical: Boolean,
    val notesA: Int,
    val notesB: Int,
    val holdsA: Int,
    val holdsB: Int,
    val swipesA: Int,
    val swipesB: Int,
    val sharedTimes: Int,
    val sameLanes: Int,
) {
    /** Jaccard index of the two note-time multisets; 1.0 when both charts are empty. */
    val timeJaccard: Double get() = (notesA + notesB - sharedTimes).let { if (it == 0) 1.0 else sharedTimes.toDouble() / it }
    val laneAgreement: Double get() = if (sharedTimes == 0) 1.0 else sameLanes.toDouble() / sharedTimes

    companion object {
        private const val SAME_TIME = 1e-6

        fun of(a: Chart, b: Chart, identical: Boolean = a.toCanonicalJson() == b.toCanonicalJson()): ChartComparison {
            val left = a.notes.sortedWith(compareBy({ it.timeSeconds }, { it.lane }))
            val right = b.notes.sortedWith(compareBy({ it.timeSeconds }, { it.lane }))
            var i = 0
            var j = 0
            var shared = 0
            var lanes = 0
            while (i < left.size && j < right.size) {
                val delta = left[i].timeSeconds - right[j].timeSeconds
                when {
                    abs(delta) <= SAME_TIME -> { shared++; if (left[i].lane == right[j].lane) lanes++; i++; j++ }
                    delta < 0 -> i++
                    else -> j++
                }
            }
            return ChartComparison(identical, a.notes.size, b.notes.size, a.notes.count { it.endTimeSeconds != null },
                b.notes.count { it.endTimeSeconds != null }, a.notes.count { it.swipe != null },
                b.notes.count { it.swipe != null }, shared, lanes)
        }
    }
}

internal object Diff {
    fun run(options: Options): Int {
        require(options.positional.size == 2) { "diff needs two runs: a name under the runs dir or a path containing '/'" }
        val runs = Path.of(options.value("--runs", ".local/lab/runs"))
        val (a, b) = options.positional.map { argument ->
            val path = if ('/' in argument) Path.of(argument) else runs.resolve(argument)
            require(Files.isDirectory(path) || Files.isRegularFile(path)) { "No run directory or metrics file $path" }
            path
        }
        if (Files.isRegularFile(a) || Files.isRegularFile(b)) return metricsOnly(a, b)
        val songsA = songs(a)
        val songsB = songs(b)
        println("A: $a")
        println("B: $b")
        (songsA - songsB).takeIf { it.isNotEmpty() }?.let { println("Only in A: ${it.joinToString(", ")}") }
        (songsB - songsA).takeIf { it.isNotEmpty() }?.let { println("Only in B: ${it.joinToString(", ")}") }
        val rows = mutableListOf<Pair<String, Pair<Difficulty, ChartComparison>>>()
        for (song in songsA.intersect(songsB).sorted()) for (difficulty in Difficulty.values()) {
            val level = difficulty.name.lowercase()
            val fileA = a.resolve(song).resolve("$level.json")
            val fileB = b.resolve(song).resolve("$level.json")
            if (!Files.isRegularFile(fileA) || !Files.isRegularFile(fileB)) {
                println("Missing $song $level in ${if (Files.isRegularFile(fileA)) "B" else "A"}")
                continue
            }
            val textA = Files.readString(fileA)
            val textB = Files.readString(fileB)
            rows += song to (difficulty to ChartComparison.of(ChartJson.read(textA), ChartJson.read(textB), textA == textB))
        }
        val changed = rows.filter { !it.second.second.identical }
        val shown = if (options.flag("--all")) rows else changed
        if (shown.isNotEmpty()) {
            println()
            println("%-24s %-8s %20s %11s %11s %7s %6s".format("song", "level", "notes A > B", "holds", "swipes", "times J", "lanes"))
            for ((song, entry) in shown) {
                val (difficulty, c) = entry
                println("%-24s %-8s %20s %11s %11s %7.3f %6.3f %s".format(Locale.ROOT, song, difficulty.name.lowercase(),
                    "${c.notesA} > ${c.notesB} (${signed(c.notesB - c.notesA)})", "${c.holdsA} > ${c.holdsB}",
                    "${c.swipesA} > ${c.swipesB}", c.timeJaccard, c.laneAgreement, if (c.identical) "same" else ""))
            }
        }
        println()
        println("%-8s %24s %9s %15s %13s".format("level", "notes A > B", "changed", "times J median", "lanes median"))
        for (difficulty in Difficulty.values()) {
            val level = rows.filter { it.second.first == difficulty }.map { it.second.second }
            if (level.isEmpty()) continue
            val notesA = level.sumOf { it.notesA }
            val notesB = level.sumOf { it.notesB }
            val percent = if (notesA == 0) 0.0 else 100.0 * (notesB - notesA) / notesA
            println("%-8s %24s %9s %15.3f %13.3f".format(Locale.ROOT, difficulty.name.lowercase(),
                "$notesA > $notesB (%+.1f %%)".format(Locale.ROOT, percent), "${level.count { !it.identical }}/${level.size}",
                median(level.map { it.timeJaccard }), median(level.map { it.laneAgreement })))
        }
        println()
        println("Metrics over songs present in both runs (A > B where they differ):")
        val shared = songsA.intersect(songsB)
        Metrics.table(Metrics.summarize(Metrics.forRun(a).filter { it.song in shared }),
            Metrics.summarize(Metrics.forRun(b).filter { it.song in shared })).forEach(::println)
        println(if (changed.isEmpty() && songsA == songsB) "All ${rows.size} charts identical." else "${changed.size} of ${rows.size} charts differ.")
        return if (changed.isEmpty() && songsA == songsB) 0 else 1
    }

    /**
     * A run against a saved metrics table such as .local/lab/baselines/v19-metrics.tsv (or two tables): only the metric
     * summaries can be compared. Exit code 0 when every summary value is the same.
     */
    private fun metricsOnly(a: Path, b: Path): Int {
        fun rows(path: Path) = if (Files.isRegularFile(path)) Metrics.readTsv(path) else Metrics.forRun(path)
        val rowsA = rows(a)
        val rowsB = rows(b)
        val songsA = rowsA.map { it.song }.toSet()
        val songsB = rowsB.map { it.song }.toSet()
        println("A: $a" + if (Files.isRegularFile(a)) " (metrics table)" else "")
        println("B: $b" + if (Files.isRegularFile(b)) " (metrics table)" else "")
        (songsA - songsB).takeIf { it.isNotEmpty() }?.let { println("Only in A: ${it.sorted().joinToString(", ")}") }
        (songsB - songsA).takeIf { it.isNotEmpty() }?.let { println("Only in B: ${it.sorted().joinToString(", ")}") }
        val shared = songsA.intersect(songsB)
        val summaryA = Metrics.summarize(rowsA.filter { it.song in shared })
        val summaryB = Metrics.summarize(rowsB.filter { it.song in shared })
        println()
        println("Metrics over the ${shared.size} songs in both (A > B where they differ):")
        Metrics.table(summaryA, summaryB).forEach(::println)
        val changed = (summaryA + summaryB).map { it.level to it.metric }.distinct().count { (level, metric) ->
            summaryA.firstOrNull { it.level == level && it.metric == metric }?.value != summaryB.firstOrNull { it.level == level && it.metric == metric }?.value
        }
        println(if (changed == 0 && songsA == songsB) "All metric summaries identical." else "$changed metric summaries differ.")
        return if (changed == 0 && songsA == songsB) 0 else 1
    }

    /** Song directories holding at least one level chart; works for lab runs and the v19 baseline folder. */
    private fun songs(run: Path): Set<String> = Files.list(run).use { paths ->
        paths.filter { Files.isDirectory(it) && Difficulty.values().any { d -> Files.isRegularFile(it.resolve("${d.name.lowercase()}.json")) } }
            .map { it.fileName.toString() }.toList().toSet()
    }

    private fun signed(value: Int) = if (value > 0) "+$value" else value.toString()

    private fun median(values: List<Double>): Double = values.sorted().let { sorted ->
        if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
    }
}
