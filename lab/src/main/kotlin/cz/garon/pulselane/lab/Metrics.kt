package cz.garon.pulselane.lab

import cz.garon.pulselane.core.BeatGrid
import cz.garon.pulselane.core.BeatTrust
import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.audibleAccents
import cz.garon.pulselane.core.DensityTargets
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.TempoEstimate
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Chart metrics that need no reference annotations (task 1.4). Definitions follow the
 * takeover forensics so v19 numbers stay comparable: times are in the original recording, the play
 * window is the chart window, an event is one distinct note time (a chord is one event).
 */
internal object Metrics {
    data class Row(val song: String, val level: String, val metric: String, val value: Double)

    /** Corpus aggregate of one metric for one level or level pair. */
    data class Summary(val level: String, val metric: String, val value: Double)

    val PAIRS = listOf(Difficulty.EASY to Difficulty.NORMAL, Difficulty.NORMAL to Difficulty.HARD,
        Difficulty.HARD to Difficulty.EXTREME)
    private const val STRETCH_SECONDS = 8.0
    private const val WINDOW_SECONDS = 8.0
    private const val REPEAT_SECONDS = .030
    private const val NEST_SECONDS = .020
    private const val GAP_SECONDS = 2.0
    private const val AUDIBLE_DB = 15
    /** A bar phase that leads the next best by this share in its stretch is clear (as in lab beats). */
    const val CLEAR_BAR = .15

    fun level(difficulty: Difficulty) = difficulty.name.lowercase()
    fun pair(lower: Difficulty, higher: Difficulty) = "${level(lower)}-${level(higher)}"

    /** Metrics of every song in a run directory; gap metrics need a complete analysis.json. */
    fun forRun(run: Path): List<Row> = Files.list(run).use { paths -> paths.toList() }
        .filter { Files.isDirectory(it) }.sortedBy { it.fileName.toString() }
        .flatMap { directory ->
            val charts = Difficulty.values().mapNotNull { difficulty ->
                directory.resolve("${level(difficulty)}.json").takeIf { Files.isRegularFile(it) }
                    ?.let { difficulty to ChartJson.read(Files.readString(it)) }
            }.toMap()
            val analysis = directory.resolve("analysis.json").takeIf { Files.isRegularFile(it) }
                ?.let { runCatching { AnalysisJson.read(Files.readString(it)) }.getOrNull() }
            if (charts.isEmpty()) emptyList() else song(directory.fileName.toString(), charts, analysis)
        }

    fun song(song: String, charts: Map<Difficulty, Chart>, analysis: AudioAnalysis?): List<Row> {
        val rows = mutableListOf<Row>()
        for ((difficulty, chart) in charts.toSortedMap()) {
            val level = level(difficulty)
            fun add(metric: String, value: Double) { rows += Row(song, level, metric, value) }
            val (start, end) = window(chart)
            val play = end - start
            val times = chart.notes.map { it.timeSeconds }.sorted()
            add("notes", times.size.toDouble())
            add("play_s", play)
            add("nps_mean", times.size / play)
            add("nps_peak_1s", peakRate(times, 1.0))
            add("nps_peak_4s", peakRate(times, 4.0))
            for (stage in chart.stages) {
                val seconds = minOf(stage.endSeconds, end) - maxOf(stage.startSeconds, start)
                val count = chart.notes.count { it.stage == stage.index }
                val nps = if (seconds > 0) count / seconds else 0.0
                add("nps_stage_${stage.index + 1}", nps)
                // Task 7.2: the stage's target density and how much of it the chart reaches.
                val target = DensityTargets.forSong(difficulty, stage.index, chart.stages.size, chart.durationSeconds)
                add("nps_target_stage_${stage.index + 1}", target)
                add("nps_of_target_stage_${stage.index + 1}", nps / target)
            }
            // Task 5.3: every later occurrence of a repeated part against its first, bar by bar.
            analysis?.let { motifRepeats(chart, it) }?.let { motif ->
                add("motif_events", motif.events.toDouble())
                add("motif_kept", motif.kept.toDouble())
                add("motif_lanes", motif.sameLanes.toDouble())
            }
            // Task 5.4: rests in audible music against the phrases, and the first note after a long rest.
            analysis?.let { pauses(chart, it) }?.let { p ->
                add("rests_audible", p.audible.toDouble())
                add("rests_at_phrase", p.atPhrase.toDouble())
                add("long_rests", p.long.toDouble())
                add("long_first_on_beat", p.longOnBeat.toDouble())
                add("long_first_tap", p.longTap.toDouble())
                add("long_first_strength_n", p.longStrengthCount.toDouble())
                add("long_first_strength_sum", p.longStrengthSum)
            }
            // Task 5.2: stage lengths inside the play window (the target is about 20-70 s where the song allows it).
            val lengths = chart.stages.map { minOf(it.endSeconds, end) - maxOf(it.startSeconds, start) }
            add("stages", lengths.size.toDouble())
            add("stages_20_70", lengths.count { it in 20.0..70.0 }.toDouble())
            lengths.minOrNull()?.let { add("stage_min_s", it) }
            lengths.maxOrNull()?.let { add("stage_max_s", it) }
            if (analysis != null) {
                val gaps = gaps(spans(chart), start, end, analysis.energyDb)
                add("gaps_2s", gaps.size.toDouble())
                add("gap_audible_s", gaps.sumOf { it.audibleSeconds })
                add("longest_inner_gap_s", gaps.filter { it.inner }.maxOfOrNull { it.end - it.start } ?: 0.0)
            }
            for ((name, rho) in densityCorrelations(times, start, end, analysis)) add(name, rho)
            val holds = chart.notes.mapNotNull { note -> note.endTimeSeconds?.let { it - note.timeSeconds } }
            add("holds", holds.size.toDouble())
            // Task 4.7: the song's own fine grid, its trusted tracked beats in sixteenths (sixths in triple time): how far
            // intervals between note times lie from it (the target of 4.7, like grid_p90_ms on the tracked beats) and
            // how many note times inside trusted beats lie 1-25 ms from it, which the alignment of 4.7 would move.
            analysis?.let { a -> BeatGrid.of(a, duple = 4, triple = 6)?.let { a to it } }?.let { (a, fine) ->
                val events = events(chart)
                val trusted = events.filter { BeatTrust.beatAt(a, it) != null }
                val residuals = trusted.zipWithNext().filter { (x, y) -> y - x <= 2 * fine.beatAt(x) + .06 }.map { (x, y) ->
                    val step = fine.stepAt(x)
                    abs((y - x) - round((y - x) / step) * step)
                }
                if (residuals.isNotEmpty()) add("grid_beat_p90_ms", 1000 * percentile(residuals, 90.0))
                val distances = trusted.map { fine.distance(it) }
                val near = distances.filter { it >= .001 && it <= .025 }
                add("align_events", events.size.toDouble())
                add("align_trusted", trusted.size.toDouble())
                add("align_near", near.size.toDouble())
                add("align_shift_ms", 1000 * near.sum())
                // The target of 4.7 since its fourth step: note times on the grid, and the p90 of their distance from it.
                add("align_on_grid", distances.count { it < .001 }.toDouble())
                // Notes farther than the alignment window: off the grid on purpose (an ornament, a triplet in a duple song,
                // a free rhythm) or a wrong grid, not timing jitter (the target of 4.7 since mapper v24).
                add("align_off_grid", distances.count { it > .025 + 1e-9 }.toDouble())
                if (distances.isNotEmpty()) add("grid_distance_p90_ms", 1000 * percentile(distances, 90.0))
            }
            // Task 4.6: holds whose end lies within 10 ms of a subdivision of the song's tracked beats.
            analysis?.let { BeatGrid.of(it) }?.let { grid ->
                add("holds_on_beat_grid", chart.notes.count { note ->
                    note.endTimeSeconds?.let { end -> end - grid.floor(end + .010) <= .020 } == true
                }.toDouble())
            }
            val tempo = analysis?.tempo
            if (analysis != null && tempo != null) {
                add("holds_on_raster", holdsOnRaster(holds, tempo).toDouble())
                // Steady tempo (the songs the analyzer published a tempo for in v19, confidence 0.55); only then are a
                // sixteenth grid of the estimate and bars meaningful.
                if (tempo.confidence >= .55) {
                    gridResidualP90(events(chart), tempo)?.let { add("grid_p90_ms", it) }
                    stageBounds(chart, analysis)?.let { bounds ->
                        add("stage_bounds", bounds.bounds.toDouble())
                        add("stage_bounds_on_bar", bounds.onBar.toDouble())
                        add("stage_bounds_on_beat", bounds.onBeat.toDouble())
                        add("stage_bounds_clear_bar", bounds.clearBar.toDouble())
                    }
                    val audibleOnsets = analysis.audibleAccents().onsets.map { it.timeSeconds }
                    for (bars in listOf(4, 8)) {
                        val lag = bars * 4 * 60.0 / tempo.bpm
                        val lanes = laneRepeats(groups(chart), lag)
                        add("repeat${bars}_pairs", lanes.first.toDouble())
                        add("repeat${bars}_same_lanes", lanes.second.toDouble())
                        val rhythm = rhythmRepeats(audibleOnsets, events(chart), lag)
                        add("rhythm${bars}_pairs", rhythm.pairs.toDouble())
                        add("rhythm${bars}_first", rhythm.first.toDouble())
                        add("rhythm${bars}_both", rhythm.both.toDouble())
                        add("rhythm${bars}_second", rhythm.second.toDouble())
                    }
                }
            }
            for (lane in 0..2) add("lane${lane}_notes", chart.notes.count { it.lane == lane }.toDouble())
            val singles = groups(chart).filter { it.size == 1 }.map { it.single().lane }
            val moves = singles.zipWithNext { a, b -> abs(a - b) }
            add("moves", moves.size.toDouble())
            add("moves_same", moves.count { it == 0 }.toDouble())
            add("moves_outer", moves.count { it == 2 }.toDouble())
            add("same_lane_fast", sameLaneFast(chart.notes.map { it.lane to it.timeSeconds }).toDouble())
            val beatTempo = tempo?.takeIf { it.confidence >= .55 }
            for ((name, value) in gestureContrast(groups(chart), analysis?.audibleAccents()?.onsets, beatTempo)) add(name, value)
        }
        for ((lower, higher) in PAIRS) {
            val low = charts[lower] ?: continue
            val high = charts[higher] ?: continue
            val level = pair(lower, higher)
            val (matched, total) = nesting(events(low), events(high))
            rows += Row(song, level, "nest_events", total.toDouble())
            rows += Row(song, level, "nest_matched", matched.toDouble())
            val (start, end) = window(low)
            rows += Row(song, level, "identical_8s_s", identicalStretchSeconds(events(low), events(high)))
            rows += Row(song, level, "pair_play_s", end - start)
        }
        return rows
    }

    /** Corpus view: medians of rates, sums of gap time, pooled shares for nesting and identical windows. */
    fun summarize(rows: List<Row>): List<Summary> {
        val out = mutableListOf<Summary>()
        val levels = (Difficulty.values().map { level(it) } + PAIRS.map { pair(it.first, it.second) })
        for (level in levels) {
            val byMetric = rows.filter { it.level == level }.groupBy({ it.metric }, { it.value })
            fun sum(metric: String) = byMetric[metric]?.sum()
            for ((metric, values) in byMetric) {
                when {
                    metric == "nps_mean" -> {
                        out += Summary(level, "$metric median", median(values))
                        out += Summary(level, "$metric min", values.min())
                        out += Summary(level, "$metric max", values.max())
                        val mean = values.average()
                        out += Summary(level, "$metric cv", sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size) / mean)
                    }
                    metric.startsWith("nps_") || metric.startsWith("rho_") -> out += Summary(level, "$metric median", median(values))
                    metric == "grid_p90_ms" || metric == "grid_beat_p90_ms" || metric == "grid_distance_p90_ms" -> {
                        out += Summary(level, "$metric median", median(values))
                        out += Summary(level, "$metric min", values.min())
                        out += Summary(level, "$metric max", values.max())
                    }
                    metric == "holds" -> out += Summary(level, "$metric sum", values.sum())
                    metric == "notes" || metric == "gaps_2s" || metric == "gap_audible_s" -> out += Summary(level, "$metric sum", values.sum())
                    metric == "longest_inner_gap_s" || metric == "stage_max_s" -> out += Summary(level, "$metric max", values.max())
                    metric == "stage_min_s" -> out += Summary(level, "$metric min", values.min())
                }
            }
            val holds = sum("holds")
            if (holds != null && holds > 0) out += Summary(level, "holds on raster share", (sum("holds_on_raster") ?: 0.0) / holds)
            if (holds != null && holds > 0 && sum("holds_on_beat_grid") != null)
                out += Summary(level, "holds on beat grid share", sum("holds_on_beat_grid")!! / holds)
            fun share(name: String, numerator: String, denominator: String) {
                val d = sum(denominator)
                if (d != null && d > 0) out += Summary(level, name, (sum(numerator) ?: 0.0) / d)
            }
            share("audible rests at a phrase share", "rests_at_phrase", "rests_audible")
            share("after a long rest on beat share", "long_first_on_beat", "long_rests")
            share("after a long rest plain tap share", "long_first_tap", "long_rests")
            share("after a long rest strength pct mean", "long_first_strength_sum", "long_first_strength_n")
            share("motif notes kept share", "motif_kept", "motif_events")
            share("motif lanes same share", "motif_lanes", "motif_kept")
            share("stage bounds on a bar start share", "stage_bounds_on_bar", "stage_bounds")
            share("stage bounds on a beat share", "stage_bounds_on_beat", "stage_bounds")
            share("stage bounds in clear bars share", "stage_bounds_clear_bar", "stage_bounds")
            share("stages 20-70 s share", "stages_20_70", "stages")
            share("note times in trusted beats share", "align_trusted", "align_events")
            share("note times 1-25 ms off the beat grid share", "align_near", "align_trusted")
            share("note times on the beat grid share", "align_on_grid", "align_trusted")
            share("note times over 25 ms off the beat grid share", "align_off_grid", "align_trusted")
            share("their mean distance ms", "align_shift_ms", "align_near")
            for (bars in listOf(4, 8)) {
                share("lanes same after $bars bars", "repeat${bars}_same_lanes", "repeat${bars}_pairs")
                share("rhythm kept after $bars bars", "rhythm${bars}_both", "rhythm${bars}_first")
                share("rhythm base rate $bars bars", "rhythm${bars}_second", "rhythm${bars}_pairs")
            }
            for ((lane, name) in listOf("left", "center", "right").withIndex()) share("lane $name share", "lane${lane}_notes", "notes")
            for (kind in GESTURES) {
                share("$kind strength pct mean", "strength_sum_$kind", "strength_n_$kind")
                share("$kind on beat share", "onbeat_$kind", "beat_n_$kind")
                share("$kind next <250 ms share", "next_fast_$kind", "next_n_$kind")
            }
            share("move same lane share", "moves_same", "moves")
            share("move outer jump share", "moves_outer", "moves")
            share("same lane <250 ms share", "same_lane_fast", "notes")
            val events = sum("nest_events")
            val matched = sum("nest_matched")
            if (events != null && matched != null && events > 0) out += Summary(level, "nested share", matched / events)
            val identical = sum("identical_8s_s")
            val play = sum("pair_play_s")
            if (identical != null && play != null && play > 0) out += Summary(level, "identical >=8 s share", identical / play)
        }
        return out
    }

    /** Reads a metrics.tsv (a run's or a saved baseline); lines starting with '#' are comments. */
    fun readTsv(path: Path): List<Row> = Files.readAllLines(path).filter { it.isNotBlank() && !it.startsWith("#") }
        .drop(1).map { line ->
            val columns = line.split('\t')
            require(columns.size == 4) { "$path: expected song, level, metric and value in: $line" }
            Row(columns[0], columns[1], columns[2], columns[3].toDouble())
        }

    fun write(run: Path, rows: List<Row>) {
        Files.write(run.resolve("metrics.tsv"), listOf("song\tlevel\tmetric\tvalue") +
            rows.map { "${it.song}\t${it.level}\t${it.metric}\t${it.value}" })
    }

    fun format(value: Double): String = when {
        value == floor(value) && abs(value) < 1e9 -> "%.0f".format(Locale.ROOT, value)
        abs(value) < 1 -> "%.3f".format(Locale.ROOT, value)
        else -> "%.2f".format(Locale.ROOT, value)
    }

    /** Task 7.2: per song, the share of the target density (the cap, [DensityTargets]) each stage of each level reaches. */
    fun targetTable(rows: List<Row>): List<String> {
        val byKey = rows.filter { it.metric.startsWith("nps_of_target_stage_") }.associateBy { Triple(it.song, it.level, it.metric) }
        val levels = Difficulty.values().map { level(it) }
        val lines = mutableListOf("density against the stage targets (task 7.2), share of the target in stages 1-5")
        lines += "%-24s".format("song") + levels.joinToString("") { "%26s".format(it) }
        for (song in rows.map { it.song }.distinct().sorted()) lines += "%-24s".format(song.take(23)) + levels.joinToString("") { level ->
            "%26s".format((1..5).mapNotNull { byKey[Triple(song, level, "nps_of_target_stage_$it")]?.value }
                .joinToString(" ") { "%.2f".format(Locale.ROOT, it) })
        }
        return lines
    }

    /** Two small tables (levels, then level pairs); with [other], changed cells read "A > B". */
    fun table(summaries: List<Summary>, other: List<Summary>? = null): List<String> {
        val lines = mutableListOf<String>()
        val groups = listOf(Difficulty.values().map { level(it) }, PAIRS.map { pair(it.first, it.second) })
        for (columns in groups) {
            val metrics = (summaries + other.orEmpty()).filter { it.level in columns }.map { it.metric }.distinct()
            if (metrics.isEmpty()) continue
            lines += "%-26s".format("metric") + columns.joinToString("") { "%18s".format(it) }
            for (metric in metrics) {
                lines += "%-26s".format(metric) + columns.joinToString("") { column ->
                    val a = summaries.firstOrNull { it.level == column && it.metric == metric }?.value
                    val b = other?.firstOrNull { it.level == column && it.metric == metric }?.value
                    val cell = when {
                        other == null || a == b -> a?.let(::format) ?: "-"
                        else -> "${a?.let(::format) ?: "-"} > ${b?.let(::format) ?: "-"}"
                    }
                    "%18s".format(cell)
                }
            }
            lines += ""
        }
        return lines.map { it.trimEnd() }
    }

    internal data class Gap(val start: Double, val end: Double, val inner: Boolean, val audibleSeconds: Double)

    private fun window(chart: Chart) = (chart.window?.start ?: 0.0) to (chart.window?.end ?: chart.durationSeconds)

    private fun events(chart: Chart): List<Double> = chart.notes.map { it.timeSeconds }.distinct().sorted()

    /** Most notes in any half-open window [t, t + seconds), as notes per second. */
    internal fun peakRate(sortedTimes: List<Double>, seconds: Double): Double {
        var best = 0
        var left = 0
        for (right in sortedTimes.indices) {
            while (sortedTimes[right] - sortedTimes[left] >= seconds) left++
            best = maxOf(best, right - left + 1)
        }
        return best / seconds
    }

    /** Each note keeps the player busy from its head to its end; a tap ends where it starts. */
    internal fun spans(chart: Chart): List<Pair<Double, Double>> = chart.notes.map { it.timeSeconds to (it.endTimeSeconds ?: it.timeSeconds) }

    /**
     * Rests of at least 2 s with nothing to tap or hold, including the lead-in from the window start and the tail
     * to its end; a rest starts where the last hold ends, not at its head. Audible seconds count 50 ms energy bins
     * inside the rest (150 ms after it starts, 50 ms before it ends) that are within 15 dB of the track level, the
     * 85th percentile of bins above -86 dBFS.
     */
    internal fun gaps(spans: List<Pair<Double, Double>>, start: Double, end: Double, energyDb: List<Int>): List<Gap> {
        val audible = energyDb.filter { it > -86 }.sorted()
        val reference = if (audible.isEmpty()) -72 else audible[(audible.size * .85).toInt()]
        val gaps = mutableListOf<Gap>()
        fun rest(a: Double, b: Double, inner: Boolean) {
            if (b - a < GAP_SECONDS) return
            val from = ((a + .15) * 20).toInt().coerceIn(0, energyDb.size)
            val to = ((b - .05) * 20).toInt().coerceIn(from, energyDb.size)
            val bins = (from until to).count { energyDb[it] >= reference - AUDIBLE_DB }
            gaps += Gap(a, b, inner, audibleSeconds = bins / 20.0)
        }
        var free = start
        var first = true
        for ((head, tail) in spans.sortedBy { it.first }) {
            rest(free, head, inner = !first)
            free = maxOf(free, tail)
            first = false
        }
        rest(free, end, inner = false)
        return gaps
    }

    /** Events of the easier chart with an event of the harder chart within 20 ms, and the easier event count. */
    internal fun nesting(lower: List<Double>, higher: List<Double>): Pair<Int, Int> {
        var matched = 0
        var j = 0
        for (t in lower) {
            while (j < higher.size && higher[j] < t - NEST_SECONDS) j++
            if (j < higher.size && higher[j] <= t + NEST_SECONDS) matched++
        }
        return matched to lower.size
    }

    /**
     * Seconds covered by maximal stretches in which both charts have exactly the same event times, counting
     * only stretches of at least 8 s (first to last shared event). Any event in just one chart ends a stretch.
     */
    internal fun identicalStretchSeconds(a: List<Double>, b: List<Double>): Double {
        var i = 0
        var j = 0
        var first = Double.NaN
        var last = Double.NaN
        var total = 0.0
        fun close() {
            if (!first.isNaN() && last - first >= STRETCH_SECONDS) total += last - first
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
        return total
    }

    /**
     * Spearman correlations of note density in whole 8 s windows of the play window with the music
     * (audible primary onsets, distinct events of all audible layers, mean power of the energy envelope, and their
     * intensity: the mean rank of events and power, task 5.4) and with the window position; also how the intensity
     * itself follows the position. A series shorter than five windows or a constant one gives no value.
     */
    internal fun densityCorrelations(sortedNotes: List<Double>, start: Double, end: Double,
                                     analysis: AudioAnalysis?): List<Pair<String, Double>> {
        val count = floor((end - start) / WINDOW_SECONDS).toInt()
        fun windows(times: List<Double>) = List(count) { i ->
            val from = start + i * WINDOW_SECONDS
            val to = start + (i + 1) * WINDOW_SECONDS
            times.count { it >= from && it < to }.toDouble()
        }
        val density = windows(sortedNotes)
        val out = mutableListOf<Pair<String, Double>>()
        if (analysis != null) {
            val audible = analysis.audibleAccents()
            val events = (audible.onsets + audible.percussion + audible.bass + audible.melody)
                .map { Math.round(it.timeSeconds * 1000) }.distinct().map { it / 1000.0 }
            val power = List(count) { i ->
                val from = ((start + i * WINDOW_SECONDS) * 20).toInt().coerceIn(0, analysis.energyDb.size)
                val to = ((start + (i + 1) * WINDOW_SECONDS) * 20).toInt().coerceIn(from, analysis.energyDb.size)
                val bins = analysis.energyDb.subList(from, to)
                if (bins.isEmpty()) Double.NaN else 10 * log10(bins.sumOf { 10.0.pow(it / 10.0) } / bins.size)
            }
            spearman(density, windows(audible.onsets.map { it.timeSeconds }))?.let { out += "rho_onsets" to it }
            val eventWindows = windows(events)
            spearman(density, eventWindows)?.let { out += "rho_events" to it }
            if (power.none { it.isNaN() }) {
                spearman(density, power)?.let { out += "rho_db" to it }
                // Task 5.4: the music's intensity, the mean rank of its events and its loudness in the window, against the
                // chart's density, and how much the music itself rises through the song.
                if (count >= 5) {
                    val eventRanks = ranks(eventWindows)
                    val powerRanks = ranks(power)
                    val intensity = List(count) { (eventRanks[it] + powerRanks[it]) / 2 }
                    spearman(density, intensity)?.let { out += "rho_intensity" to it }
                    spearman(intensity, List(count) { it.toDouble() })?.let { out += "rho_music_position" to it }
                }
            }
        }
        spearman(density, List(count) { it.toDouble() })?.let { out += "rho_position" to it }
        return out
    }

    /**
     * Holds whose length is within 3 % of a whole number of the song's half beats, taken from the analysis
     * tempo (also when the generator did not trust it and fell back to a default or clamped raster).
     */
    internal fun holdsOnRaster(lengths: List<Double>, tempo: TempoEstimate): Int {
        val half = 30.0 / tempo.bpm
        return lengths.count { abs(it / half - round(it / half)) < .03 }
    }

    /**
     * 90th percentile, in ms, of how far event-to-event intervals up to two beats lie from a whole number of
     * sixteenths (a sixth of the beat in triple time) of the analysis tempo.
     */
    internal fun gridResidualP90(events: List<Double>, tempo: TempoEstimate): Double? {
        val beat = 60.0 / tempo.bpm
        val sixteenth = if (tempo.gridDivision == 3) beat / 6 else beat / 4
        val residuals = events.zipWithNext { a, b -> b - a }.filter { it <= 2 * beat + .06 }
            .map { abs(it - round(it / sixteenth) * sixteenth) }
        return if (residuals.isEmpty()) null else 1000 * percentile(residuals, 90.0)
    }

    internal data class Pauses(val audible: Int, val atPhrase: Int, val long: Int, val longOnBeat: Int, val longTap: Int,
                               val longStrengthCount: Int, val longStrengthSum: Double)

    /**
     * Task 5.4: rests between note times of at least a beat (two on Easy) and at least twice the median spacing of the
     * eight note times around them (so a steady stream is no rest), while the music plays (most of their 50 ms bins
     * within [AUDIBLE_DB] of the song's level), and how many lead into a phrase: a part start or every fourth bar
     * from one lies between the rest's start and a quarter beat after its end. Then the first note after a rest longer
     * than [GAP_SECONDS]: on a tracked beat (35 ms), a plain tap (one note, no hold or swipe), and the percentile of its
     * attack's strength among the primary onsets within 4 s. Null without tracked beats and bar starts.
     */
    internal fun pauses(chart: Chart, analysis: AudioAnalysis): Pauses? {
        // The rule is the generator's own (PhraseRests), so measurement and mapping cannot drift apart.
        val context = cz.garon.pulselane.core.PhraseRests.context(analysis) ?: return null
        val groups = groups(chart)
        val times = groups.map { it.first().timeSeconds }
        val strengths = analysis.onsets.associate { Math.round(it.timeSeconds * 1000) to it.strength }
        val keys = strengths.keys.sorted()
        var audible = 0; var atPhrase = 0; var long = 0; var onBeat = 0; var tap = 0; var strengthCount = 0; var strengthSum = 0.0
        for (rest in cz.garon.pulselane.core.PhraseRests.rests(times, context, chart.difficulty == Difficulty.EASY)) {
            if (rest.audible) { audible++; if (rest.intoPhrase) atPhrase++ }
            val b = rest.end
            if (b - rest.start <= GAP_SECONDS) continue
            long++
            val beats = context.beats
            val k = lowerBound(beats, b)
            if (listOfNotNull(beats.getOrNull(k - 1), beats.getOrNull(k)).any { abs(it - b) <= .035 }) onBeat++
            val group = groups[times.indexOf(b)]
            if (group.size == 1 && group[0].endTimeSeconds == null && group[0].swipe == null) tap++
            val ms = Math.round(b * 1000)
            strengths[ms]?.let { own ->
                val near = keys.subList(lowerBoundLong(keys, ms - 4000), lowerBoundLong(keys, ms + 4001)).map { strengths.getValue(it) }
                strengthSum += near.count { it <= own }.toDouble() / near.size
                strengthCount++
            }
        }
        return Pauses(audible, atPhrase, long, onBeat, tap, strengthCount, strengthSum)
    }

    internal data class MotifRepeat(val events: Int, val kept: Int, val sameLanes: Int)

    /**
     * Task 5.3: how a chart repeats its repeated parts (the analysis's parts with the same label). Every event of the
     * first occurrence is looked for in each later one at the same place of the same bar (its share of the bar, mapped
     * onto the later bar, within [REPEAT_SECONDS]): events compared, those kept, and of those the ones with the same set
     * of lanes (by chance about a third), counting an added lane of a double hit and mirrored lanes as the same motif
     * escalated (task 5.3). Null without repeated parts.
     */
    internal fun motifRepeats(chart: Chart, analysis: AudioAnalysis): MotifRepeat? {
        val bars = analysis.bars.map { it.timeSeconds }.sorted()
        val repeated = analysis.parts.groupBy { it.label }.values.filter { it.size > 1 }
        if (bars.isEmpty() || repeated.isEmpty()) return null
        val groups = groups(chart)
        val times = groups.map { it.first().timeSeconds }
        fun barEnd(index: Int) = bars.getOrNull(index + 1) ?: (bars[index] + (bars[index] - bars[maxOf(0, index - 1)]))
        var events = 0
        var kept = 0
        var same = 0
        for (occurrences in repeated) {
            val first = occurrences.first()
            val firstBar = bars.binarySearch(first.startSeconds).takeIf { it >= 0 } ?: continue
            for (later in occurrences.drop(1)) {
                val laterBar = bars.binarySearch(later.startSeconds).takeIf { it >= 0 } ?: continue
                for (k in 0 until minOf(first.bars, later.bars)) {
                    val a = firstBar + k
                    val b = laterBar + k
                    if (a >= bars.size || b >= bars.size) break
                    val from = lowerBound(times, bars[a])
                    val to = lowerBound(times, barEnd(a))
                    for (i in from until to) {
                        events++
                        val share = (times[i] - bars[a]) / (barEnd(a) - bars[a])
                        val expected = bars[b] + share * (barEnd(b) - bars[b])
                        val j = lowerBound(times, expected - REPEAT_SECONDS)
                        if (j < times.size && times[j] <= expected + REPEAT_SECONDS) {
                            kept++
                            val firstLanes = groups[i].map { it.lane }.toSet()
                            val laterLanes = groups[j].map { it.lane }.toSet()
                            // A lane added for a double hit or mirrored lanes are escalation steps of the same motif.
                            if (laterLanes == firstLanes || laterLanes.containsAll(firstLanes) || laterLanes == firstLanes.map { 2 - it }.toSet()) same++
                        }
                    }
                }
            }
        }
        return MotifRepeat(events, kept, same)
    }

    internal data class StageBounds(val bounds: Int, val onBar: Int, val onBeat: Int, val clearBar: Int)

    /**
     * Task 5.2: the inner stage boundaries of a chart against the bar starts of the analysis: how many lie within a
     * quarter of the song's median beat of a bar start (by chance about one in eight, one in four for a random beat),
     * of any tracked beat, and how many have their nearest bar start in a stretch with a clear bar phase (confidence at
     * least [CLEAR_BAR], as in lab beats). Null without bar starts.
     */
    internal fun stageBounds(chart: Chart, analysis: AudioAnalysis): StageBounds? {
        if (analysis.bars.isEmpty()) return null
        val beats = analysis.beats.map { it.timeSeconds }.sorted()
        val quarter = median(beats.zipWithNext { a, b -> b - a }.ifEmpty { listOf(.5) }) / 4
        val bars = analysis.bars.sortedBy { it.timeSeconds }
        val starts = bars.map { it.timeSeconds }
        fun nearest(sorted: List<Double>, time: Double): Int? {
            val index = lowerBound(sorted, time)
            return listOf(index - 1, index).filter { it in sorted.indices }.minByOrNull { abs(sorted[it] - time) }
        }
        val bounds = chart.stages.drop(1).map { it.startSeconds }
        var onBar = 0
        var onBeat = 0
        var clear = 0
        for (time in bounds) {
            val bar = nearest(starts, time)
            if (bar != null && abs(starts[bar] - time) <= quarter) onBar++
            if (bar != null && bars[bar].confidence >= CLEAR_BAR) clear++
            val beat = nearest(beats, time)
            if (beat != null && abs(beats[beat] - time) <= quarter) onBeat++
        }
        return StageBounds(bounds.size, onBar, onBeat, clear)
    }

    /** Notes sharing one time, in chart order (a chord is one group). */
    private fun groups(chart: Chart): List<List<cz.garon.pulselane.core.Note>> {
        val out = mutableListOf<MutableList<cz.garon.pulselane.core.Note>>()
        for (note in chart.notes) {
            if (out.isNotEmpty() && out.last().first().timeSeconds == note.timeSeconds) out.last() += note else out += mutableListOf(note)
        }
        return out
    }

    /**
     * Pairs of events [lag] apart (the first event at least lag - 30 ms later, if it is within lag + 30 ms),
     * and how many of them use exactly the same set of lanes.
     */
    internal fun laneRepeats(groups: List<List<cz.garon.pulselane.core.Note>>, lag: Double): Pair<Int, Int> {
        val times = groups.map { it.first().timeSeconds }
        var pairs = 0
        var same = 0
        for ((i, group) in groups.withIndex()) {
            val j = lowerBound(times, times[i] + lag - REPEAT_SECONDS)
            if (j < times.size && times[j] <= times[i] + lag + REPEAT_SECONDS) {
                pairs++
                if (group.map { it.lane }.toSet() == groups[j].map { it.lane }.toSet()) same++
            }
        }
        return pairs to same
    }

    internal data class RhythmRepeats(val pairs: Int, val first: Int, val both: Int, val second: Int)

    /**
     * For audible primary onsets that recur [lag] later (±30 ms), whether the chart plays the first, the
     * second, or both; both / first is how often a played onset is played again when the music repeats.
     */
    internal fun rhythmRepeats(onsets: List<Double>, chartEvents: List<Double>, lag: Double): RhythmRepeats {
        val chosen = chartEvents.map { Math.round(it * 1000) }.toSet()
        var pairs = 0
        var first = 0
        var both = 0
        var second = 0
        for (t in onsets) {
            val j = lowerBound(onsets, t + lag - REPEAT_SECONDS)
            if (j < onsets.size && onsets[j] <= t + lag + REPEAT_SECONDS) {
                val a = Math.round(t * 1000) in chosen
                val b = Math.round(onsets[j] * 1000) in chosen
                pairs++
                if (a) first++
                if (a && b) both++
                if (b) second++
            }
        }
        return RhythmRepeats(pairs, first, both, second)
    }

    /** Consecutive heads in the same lane less than 250 ms apart (one thumb drumming). */
    internal fun sameLaneFast(lanesAndTimes: List<Pair<Int, Double>>): Int =
        lanesAndTimes.groupBy({ it.first }, { it.second }).values.sumOf { times ->
            times.sorted().zipWithNext { a, b -> b - a }.count { it < .250 }
        }

    private fun lowerBound(sorted: List<Double>, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] < value) low = mid + 1 else high = mid
        }
        return low
    }

    val GESTURES = listOf("tap", "double", "hold", "swipe")

    private fun kind(group: List<cz.garon.pulselane.core.Note>) = when {
        group.size >= 2 -> "double"
        group.single().endTimeSeconds != null -> "hold"
        group.single().swipe != null -> "swipe"
        else -> "tap"
    }

    /**
     * Whether gestures sit on stronger and on-beat attacks than plain taps, and how soon the next note
     * follows. Per event kind: the local strength percentile of the primary onset under the event (share of
     * primary onsets within ±4 s that are not stronger), being within 35 ms of the beat grid of a trusted
     * tempo, and a next event less than 250 ms later. Rows are sums and counts so songs pool exactly.
     */
    internal fun gestureContrast(groups: List<List<cz.garon.pulselane.core.Note>>, primary: List<cz.garon.pulselane.core.Onset>?,
                                 tempo: TempoEstimate?): List<Pair<String, Double>> {
        val sums = linkedMapOf<String, Double>()
        fun add(name: String, value: Double) { sums[name] = (sums[name] ?: 0.0) + value }
        val strengths = primary?.associate { Math.round(it.timeSeconds * 1000) to it.strength }
        val keys = strengths?.keys?.sorted()
        for ((i, group) in groups.withIndex()) {
            val kind = kind(group)
            val ms = Math.round(group.first().timeSeconds * 1000)
            val own = strengths?.get(ms)
            if (own != null && keys != null) {
                val neighbours = keys.subList(lowerBoundLong(keys, ms - 4000), lowerBoundLong(keys, ms + 4001)).map { strengths.getValue(it) }
                add("strength_sum_$kind", neighbours.count { it <= own }.toDouble() / neighbours.size)
                add("strength_n_$kind", 1.0)
            }
            if (tempo != null) {
                val beat = 60.0 / tempo.bpm
                val phase = (ms / 1000.0 - tempo.phaseSeconds) / beat
                add("beat_n_$kind", 1.0)
                add("onbeat_$kind", if (abs(phase - round(phase)) * beat <= .035) 1.0 else 0.0)
            }
            if (i + 1 < groups.size) {
                add("next_n_$kind", 1.0)
                add("next_fast_$kind", if (groups[i + 1].first().timeSeconds - group.first().timeSeconds < .250) 1.0 else 0.0)
            }
        }
        return sums.toList()
    }

    private fun lowerBoundLong(sorted: List<Long>, value: Long): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] < value) low = mid + 1 else high = mid
        }
        return low
    }

    /** Linear interpolation between closest ranks, as numpy.percentile does by default. */
    internal fun percentile(values: List<Double>, percent: Double): Double {
        val sorted = values.sorted()
        val rank = (sorted.size - 1) * percent / 100
        val low = floor(rank).toInt()
        val high = minOf(low + 1, sorted.size - 1)
        return sorted[low] + (sorted[high] - sorted[low]) * (rank - low)
    }

    /** Rank correlation with average ranks for ties; null for fewer than five points or a constant series. */
    internal fun spearman(a: List<Double>, b: List<Double>): Double? {
        require(a.size == b.size)
        if (a.size < 5 || a.distinct().size == 1 || b.distinct().size == 1) return null
        val ra = ranks(a)
        val rb = ranks(b)
        val ma = ra.average()
        val mb = rb.average()
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in ra.indices) {
            ab += (ra[i] - ma) * (rb[i] - mb)
            aa += (ra[i] - ma) * (ra[i] - ma)
            bb += (rb[i] - mb) * (rb[i] - mb)
        }
        return ab / sqrt(aa * bb)
    }

    private fun ranks(values: List<Double>): DoubleArray {
        val order = values.indices.sortedBy { values[it] }
        val ranks = DoubleArray(values.size)
        var i = 0
        while (i < order.size) {
            var j = i
            while (j + 1 < order.size && values[order[j + 1]] == values[order[i]]) j++
            for (k in i..j) ranks[order[k]] = (i + j) / 2.0
            i = j + 1
        }
        return ranks
    }

    private fun median(values: List<Double>): Double = values.sorted().let { sorted ->
        if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
    }
}
