package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartInvariants
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.audibleAccents
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * `lab checks` (task 1.8): the owner's and players' reports as automatic checks on a corpus
 * run. A song missing from the run is skipped. Every new report from the owner becomes another check here.
 *
 * - Crowded start, one song on Extreme: at most 5 / 18 / 46 distinct note times in the first 4 / 15 / 30 s of the play
 *   window, not counting notes that two independent layers support (owner, 0.16: the start was crowded by bass ripple).
 * - Calm edges, one song on every level: no note in the first 10 s that only a filler layer (bass or melody) supports,
 *   and at most 5 notes in the last 20 s (owner, 0.17).
 * - Every song and level: no note below the playable floor (owner: no notes in the quiet edges of a song).
 * - Every song and level: all ChartInvariants rules (structure, stages, spacing, hold phrases, two thumbs, events).
 *
 * The corpus is private, so the ids of the two songs are not in the repository: `crowded-start` and `calm-edges` in
 * .local/lab/checks.properties. Without them both checks are skipped.
 */
internal object Checks {
    data class Result(val name: String, val passed: Boolean, val detail: String, val skipped: Boolean = false)

    private const val SUPPORT_SECONDS = .030
    private const val SAME_SECONDS = .001

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("checks needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isDirectory(run)) { "No run directory $run" }
        val results = check(run, songs(Path.of(options.value("--songs", ".local/lab/checks.properties"))))
        for (result in results) println("${if (result.skipped) "SKIP" else if (result.passed) "PASS" else "FAIL"}  ${result.name}: ${result.detail}")
        val failed = results.count { !it.passed }
        val skipped = results.count { it.skipped }
        println((if (failed == 0) "All ${results.size - skipped} checks passed" else "$failed of ${results.size - skipped} checks failed") +
            if (skipped > 0) ", $skipped skipped." else ".")
        return if (failed == 0) 0 else 1
    }

    /** The two songs of the owner's reports; empty without the file. */
    fun songs(file: Path): Properties = Properties().apply { if (Files.isRegularFile(file)) Files.newBufferedReader(file).use(::load) }

    fun check(run: Path, reported: Properties): List<Result> {
        val results = mutableListOf<Result>()
        val songs = Files.list(run).use { paths -> paths.filter { Files.isDirectory(it) }.map { it.fileName.toString() }.toList() }.sorted()
        fun chart(song: String, difficulty: Difficulty) = run.resolve(song).resolve("${difficulty.name.lowercase()}.json")
            .takeIf { Files.isRegularFile(it) }?.let { ChartJson.read(Files.readString(it)) }
        fun analysis(song: String) = run.resolve(song).resolve("analysis.json").takeIf { Files.isRegularFile(it) }
            ?.let { runCatching { AnalysisJson.read(Files.readString(it)) }.getOrNull() }
        val crowded = reported.getProperty("crowded-start")
        val crowdedChart = crowded?.let { chart(it, Difficulty.EXTREME) }
        val crowdedAnalysis = crowded?.let { analysis(it) }
        results += if (crowdedChart == null || crowdedAnalysis == null) listOf(Result("crowded start", true, "song or analysis not in run", skipped = true))
        else crowdedStart(crowdedChart, crowdedAnalysis)
        val calm = reported.getProperty("calm-edges")
        val calmAnalysis = calm?.let { analysis(it) }
        val calmCharts = Difficulty.values().mapNotNull { level -> calm?.let { chart(it, level) }?.let { level to it } }
        results += if (calmAnalysis == null || calmCharts.isEmpty()) listOf(Result("calm edges", true, "song or analysis not in run", skipped = true))
        else calmCharts.flatMap { (level, c) -> calmEdges(level, c, calmAnalysis) }
        var notes = 0
        var charts = 0
        val below = mutableListOf<String>()
        val broken = mutableListOf<String>()
        for (song in songs) {
            val analysis = analysis(song) ?: continue
            for (level in Difficulty.values()) {
                val c = chart(song, level) ?: continue
                notes += c.notes.size
                charts++
                below += belowFloor(c, analysis).map { "$song ${level.name.lowercase()} %.2f s".format(java.util.Locale.ROOT, it) }
                broken += ChartInvariants.all(c, analysis).map { "$song ${level.name.lowercase()} $it" }
            }
        }
        results += if (charts == 0) Result("chart invariants", true, "no charts with a complete analysis in run", skipped = true)
        else Result("chart invariants", broken.isEmpty(),
            if (broken.isEmpty()) "$charts charts keep structure, stages, spacing, hold phrases, two thumbs and heads on events"
            else "${broken.size} violations: ${broken.take(5).joinToString("; ")}")
        results += if (notes == 0) Result("notes above the playable floor", true, "no charts with a complete analysis in run", skipped = true)
        else Result("notes above the playable floor", below.isEmpty(),
            if (below.isEmpty()) "0 of $notes notes below the floor" else "${below.size} of $notes below: ${below.take(5).joinToString()}")
        return results
    }

    /** Distinct note times in the first 4/15/30 s that lack support in two independent layers, against 5/18/46. */
    fun crowdedStart(chart: Chart, analysis: AudioAnalysis): List<Result> {
        val start = chart.window?.start ?: 0.0
        val times = chart.notes.map { it.timeSeconds }.distinct().sorted()
        val layers = listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody).map { layer -> layer.map { it.timeSeconds }.sorted() }
        return listOf(4.0 to 5, 15.0 to 18, 30.0 to 46).map { (seconds, limit) ->
            val inside = times.filter { it < start + seconds }
            val supported = inside.count { t -> layers.count { layer -> Meta.hasNear(layer, t, SUPPORT_SECONDS) } >= 2 }
            val unsupported = inside.size - supported
            Result("crowded start, first %.0f s".format(java.util.Locale.ROOT, seconds), unsupported <= limit,
                "${inside.size} note times, $unsupported without two-layer support (limit $limit)")
        }
    }

    /** No filler-only note in the first 10 s of the play window and at most 5 notes in its last 20 s. */
    fun calmEdges(level: Difficulty, chart: Chart, analysis: AudioAnalysis): List<Result> {
        val start = chart.window?.start ?: 0.0
        val end = chart.window?.end ?: chart.durationSeconds
        val audible = analysis.audibleAccents()
        val primary = (audible.onsets + audible.percussion).map { it.timeSeconds }.sorted()
        val times = chart.notes.map { it.timeSeconds }.distinct().sorted()
        val fillerOnly = times.filter { it < start + 10 && !Meta.hasNear(primary, it, SAME_SECONDS) }
        val tail = chart.notes.count { it.timeSeconds >= end - 20 }
        val name = level.name.lowercase()
        return listOf(
            Result("calm edges, $name first 10 s", fillerOnly.isEmpty(), "${fillerOnly.size} filler-only note times" +
                if (fillerOnly.isEmpty()) "" else " at ${fillerOnly.joinToString { "%.2f".format(java.util.Locale.ROOT, it) }}"),
            Result("calm edges, $name last 20 s", tail <= 5, "$tail notes (limit 5)"),
        )
    }

    /** Note times whose 50 ms energy bins (the note's and the next two) all stay under the playable floor. */
    fun belowFloor(chart: Chart, analysis: AudioAnalysis): List<Double> {
        val floor = analysis.playableFloorDb ?: return emptyList()
        val energy = analysis.energyDb
        if (energy.isEmpty()) return emptyList()
        return chart.notes.map { it.timeSeconds }.filter { t ->
            val bin = (t * 20).toInt()
            (bin..minOf(bin + 2, energy.lastIndex)).none { energy.getOrElse(it) { -96 } >= floor }
        }
    }
}
