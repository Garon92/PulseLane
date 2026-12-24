package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Onset
import cz.garon.pulselane.core.SongStructure
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `lab meta` (task 1.5): metamorphic tests on canonical corpus PCM. Each transform is
 * analysed and charted again and compared with the untouched song: primary onsets and the support
 * layers by Jaccard index within ±12 ms, charts by head-time Jaccard and same lanes on matched heads.
 * Definitions and the noise generator follow the takeover stability harness, so v19 stays comparable.
 */
internal object Meta {
    data class Transform(val name: String, val shiftSamples: Int = 0, val gain: Float = 1f, val noise: Boolean = false)
    data class Row(val song: String, val transform: String, val metric: String, val value: Double)

    val TRANSFORMS = listOf(
        Transform("shift32", shiftSamples = 32), Transform("shift37", shiftSamples = 37),
        Transform("shift64", shiftSamples = 64), Transform("shift96", shiftSamples = 96),
        Transform("gain0.5", gain = .5f), Transform("gain0.25", gain = .25f), Transform("lsb", noise = true),
    )

    /** A primary onset is stable when every one of these shifts finds it again within 20 ms. */
    val STABILITY_SHIFTS = listOf("shift32", "shift37", "shift64", "shift96")
    private const val MATCH_SECONDS = .012
    private const val STABLE_SECONDS = .020
    private const val RATE = CanonicalPcm.RATE
    private const val HOP = 128
    private const val REPEAT_BEATS = 32
    private const val REPEATS = 4

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("meta needs one run name")
        val wavDir = Path.of(options.value("--wav", ".local/corpus-host-wav"))
        val only = options.value("--songs", "").split(',').filter { it.isNotBlank() }.toSet()
        val songs = Corpus.songs(wavDir).filter { only.isEmpty() || it.first in only }
        require(songs.isNotEmpty()) { "No matching songs in $wavDir" }
        val out = RunWriter.prepare(options, name)
        val started = System.nanoTime()
        val rows = mutableListOf<Row>()
        for ((song, wav) in songs) {
            val songStarted = System.nanoTime()
            rows += song(song, WavReader.canonical(wav))
            println("%-24s %6d ms".format(Locale.ROOT, song, (System.nanoTime() - songStarted) / 1_000_000))
        }
        Files.write(out.resolve("meta.tsv"), listOf("song\ttransform\tmetric\tvalue") +
            rows.map { "${it.song}\t${it.transform}\t${it.metric}\t${it.value}" })
        val table = table(rows).map { it.trimEnd() }
        Files.write(out.resolve("meta-summary.txt"), table)
        Files.writeString(out.resolve(RunWriter.MARKER), listOf("status=done", "kind=meta",
            "algorithm=${ChartGenerator.ALGORITHM_VERSION}", "analysis=${AudioAnalyzer.ANALYSIS_VERSION}",
            "songs=${songs.size}", "wav_dir=$wavDir", "millis=${(System.nanoTime() - started) / 1_000_000}")
            .joinToString("\n", postfix = "\n"))
        println()
        table.forEach(::println)
        return 0
    }

    /** The primary onsets after each step of the analyzer's pipeline, in its order (AudioAnalyzer.analyze stages). */
    val STAGES = listOf("detector", "confirmed", "aligned", "audible", "deduped", "primary")

    fun song(song: String, pcm: FloatArray): List<Row> {
        val baseStages = mutableMapOf<String, List<Double>>()
        val base = AudioAnalyzer.analyzeTraced(pcm, RATE) { stage, events -> baseStages[stage] = events.map { it.timeSeconds }.sorted() }
        val shiftedStages = mutableMapOf<String, Map<String, List<Double>>>()
        val baseCharts = Difficulty.values().associateWith { ChartGenerator.generate(base, it, 0) }
        val rows = mutableListOf<Row>()
        val found = mutableMapOf<String, List<Double>>()
        val baseTrace = SongStructure.traceForLab(pcm, RATE, base)
        val shiftedBeats = mutableMapOf<String, List<Double>>()
        val shiftedBars = mutableMapOf<String, List<Double>>()
        for (transform in TRANSFORMS) {
            val shift = transform.shiftSamples / RATE.toDouble()
            val stages = mutableMapOf<String, List<Double>>()
            val transformed = apply(pcm, transform)
            val analysis = AudioAnalyzer.analyzeTraced(transformed, RATE) { stage, events -> stages[stage] = events.map { it.timeSeconds - shift }.sorted() }
            if (transform.name in STABILITY_SHIFTS && baseTrace != null) {
                SongStructure.traceForLab(transformed, RATE, analysis)?.let { rows += margins(song, baseTrace, it, shift) }
            }
            if (transform.name in STABILITY_SHIFTS) shiftedStages[transform.name] = stages
            fun times(onsets: List<Onset>) = onsets.map { it.timeSeconds - shift }.sorted()
            fun add(metric: String, value: Double) { rows += Row(song, transform.name, metric, value) }
            add("onsets_j12", jaccard(base.onsets.map { it.timeSeconds }.sorted(), times(analysis.onsets)))
            // Wider windows tell timing jitter (matches within 25 or 50 ms) from onsets that appear or vanish.
            add("onsets_j25", jaccard(base.onsets.map { it.timeSeconds }.sorted(), times(analysis.onsets), .025))
            add("onsets_j50", jaccard(base.onsets.map { it.timeSeconds }.sorted(), times(analysis.onsets), .050))
            add("bass_j12", jaccard(base.bass.map { it.timeSeconds }.sorted(), times(analysis.bass)))
            add("melody_j12", jaccard(base.melody.map { it.timeSeconds }.sorted(), times(analysis.melody)))
            add("percussion_j12", jaccard(base.percussion.map { it.timeSeconds }.sorted(), times(analysis.percussion)))
            // The song's structure: tracked beats and bars within 12 ms, part starts within 100 ms of the untouched song's.
            fun moved(values: List<Double>) = values.map { it - shift }.sorted()
            if (transform.name in STABILITY_SHIFTS) {
                shiftedBeats[transform.name] = moved(analysis.beats.map { it.timeSeconds })
                shiftedBars[transform.name] = moved(analysis.bars.map { it.timeSeconds })
            }
            if (base.beats.isNotEmpty()) add("beats_kept", kept(base.beats.map { it.timeSeconds }, moved(analysis.beats.map { it.timeSeconds }), .012))
            if (base.bars.isNotEmpty()) add("bars_kept", kept(base.bars.map { it.timeSeconds }, moved(analysis.bars.map { it.timeSeconds }), .012))
            if (base.parts.isNotEmpty()) {
                val starts = kept(base.parts.map { it.startSeconds }, moved(analysis.parts.map { it.startSeconds }), .100)
                add("parts_kept", starts)
                add("parts_all_kept", if (starts == 1.0 && base.parts.size == analysis.parts.size) 1.0 else 0.0)
            }
            found[transform.name] = times(analysis.onsets)
            for (difficulty in Difficulty.values()) {
                val level = difficulty.name.lowercase()
                val (timeJaccard, sameLanes) = charts(baseCharts.getValue(difficulty), ChartGenerator.generate(analysis, difficulty, 0), shift)
                add("${level}_time_j12", timeJaccard)
                sameLanes?.let { add("${level}_lanes_same", it) }
            }
        }
        val onsets = base.onsets.map { it.timeSeconds }.sorted()
        val unstable = onsets.filterNot { t -> STABILITY_SHIFTS.all { hasNear(found.getValue(it), t, STABLE_SECONDS) } }
        rows += Row(song, "shifts", "onsets", onsets.size.toDouble())
        rows += Row(song, "shifts", "stable", (onsets.size - unstable.size).toDouble())
        // Why an onset is unstable: in every shift that misses it, how far the nearest counterpart is (timing, a 90 ms
        // merge that kept another candidate, or nothing); and how unstable the onsets of each strength quartile are.
        val misses = linkedMapOf("jitter" to 0, "merge" to 0, "vanished" to 0)
        for (t in unstable) for (shift in STABILITY_SHIFTS) {
            val times = found.getValue(shift)
            if (!hasNear(times, t, STABLE_SECONDS)) misses.merge(missKind(nearestDistance(times, t)), 1, Int::plus)
        }
        for ((kind, count) in misses) rows += Row(song, "shifts", "miss_$kind", count.toDouble())
        // Where in the pipeline the instability starts: the same measure after each step.
        for (stage in STAGES) {
            val times = baseStages[stage].orEmpty()
            val stable = times.count { t -> STABILITY_SHIFTS.all { hasNear(shiftedStages.getValue(it)[stage].orEmpty(), t, STABLE_SECONDS) } }
            rows += Row(song, "stages", "${stage}_onsets", times.size.toDouble())
            rows += Row(song, "stages", "${stage}_stable", stable.toDouble())
        }
        // Why beats move with a shift: a beat that loses its counterpart within 12 ms in any of the shifts sits on an unstable
        // primary onset, on a stable one (within 1 ms), or between onsets; a moving bar either lost its beat or moved off a
        // beat that stayed (the bar's phase changed).
        val unstableSorted = unstable.sorted()
        for (beat in base.beats.map { it.timeSeconds }) {
            val moves = STABILITY_SHIFTS.any { !hasNear(shiftedBeats.getValue(it), beat, .012) }
            val kind = when {
                hasNear(unstableSorted, beat, .001) -> "unstable_onset"
                hasNear(onsets, beat, .001) -> "stable_onset"
                else -> "between"
            }
            rows += Row(song, "beats", "beats_$kind", 1.0)
            if (moves) rows += Row(song, "beats", "moved_$kind", 1.0)
        }
        for (bar in base.bars.map { it.timeSeconds }) {
            val shifts = STABILITY_SHIFTS.filter { !hasNear(shiftedBars.getValue(it), bar, .012) }
            rows += Row(song, "bars", "bars", 1.0)
            if (shifts.isEmpty()) continue
            rows += Row(song, "bars", "moved", 1.0)
            if (shifts.any { !hasNear(shiftedBeats.getValue(it), bar, .012) }) rows += Row(song, "bars", "moved_with_beat", 1.0)
        }
        val unstableTimes = unstable.toHashSet()
        val byStrength = base.onsets.sortedBy { it.strength }
        for (q in 1..4) {
            val quartile = byStrength.filterIndexed { index, _ -> index * 4 / byStrength.size + 1 == q }
            rows += Row(song, "shifts", "onsets_q$q", quartile.size.toDouble())
            rows += Row(song, "shifts", "unstable_q$q", quartile.count { it.timeSeconds in unstableTimes }.toDouble())
        }
        // Chart heads that sit exactly on an unstable primary onset, per level.
        val unstableMs = unstable.map { Math.round(it * 1000) }.toSet()
        for ((difficulty, chart) in baseCharts) {
            val heads = chart.notes.map { Math.round(it.timeSeconds * 1000) }.distinct()
            rows += Row(song, "shifts", "${difficulty.name.lowercase()}_heads", heads.size.toDouble())
            rows += Row(song, "shifts", "${difficulty.name.lowercase()}_heads_unstable", heads.count { it in unstableMs }.toDouble())
        }
        rows += repeatedExcerpt(song, pcm, base)
        return rows
    }

    /**
     * Eight bars of a song with a trusted tempo, from a beat at 40 % of the play window, played four times
     * in a row, with one more copy before and after so that every measured repetition has the same audio on
     * both sides. The excerpt length is rounded to whole analysis hops (128 samples, at most 5.8 ms off), so
     * every repetition is framed alike and most differences come from the mapper; the analyzer itself still
     * moves onsets by a few ms between hop-aligned copies (a 128-sample shift alone keeps only ~0.95 of them).
     * Repetitions 2-4 are compared with the first: primary onsets, head times and lanes on matched heads.
     */
    fun repeatedExcerpt(song: String, pcm: FloatArray, base: cz.garon.pulselane.core.AudioAnalysis): List<Row> {
        val tempo = base.tempo ?: return emptyList()
        // The songs the analyzer published a tempo for in v19 (confidence 0.55), so the loop stays comparable.
        if (tempo.confidence < .55) return emptyList()
        val beat = 60.0 / tempo.bpm
        val from = (base.window?.start ?: 0.0) + .4 * ((base.window?.end ?: base.durationSeconds) - (base.window?.start ?: 0.0))
        // Seams fall an eighth of a beat before a beat, between the usual onset positions, so the
        // ~1-3 ms timing jitter of the analysis cannot move an onset across a repetition boundary.
        val start = tempo.phaseSeconds + kotlin.math.ceil((from - tempo.phaseSeconds) / beat) * beat - beat / 8
        val length = (Math.round(REPEAT_BEATS * beat * RATE / HOP) * HOP).toInt()
        val first = Math.round(start * RATE).toInt()
        if (length <= 0 || first < 0 || first + length > pcm.size) return emptyList()
        val looped = FloatArray((REPEATS + 2) * length) { pcm[first + it % length] }
        val analysis = AudioAnalyzer.analyze(looped, RATE)
        val period = length / RATE.toDouble()
        fun part(times: List<Double>, k: Int) = times.filter { it >= k * period && it < (k + 1) * period }.map { it - k * period }
        val rows = mutableListOf<Row>()
        val onsets = analysis.onsets.map { it.timeSeconds }.sorted()
        val later = 2..REPEATS
        rows += Row(song, "repeat4x", "onsets_j12", later.map { jaccard(part(onsets, 1), part(onsets, it)) }.average())
        for (difficulty in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, difficulty, 0)
            fun slice(k: Int) = chart.copy(notes = chart.notes.filter { it.timeSeconds >= k * period && it.timeSeconds < (k + 1) * period })
            val pairs = later.map { charts(slice(1), slice(it), (it - 1) * period) }
            val level = difficulty.name.lowercase()
            rows += Row(song, "repeat4x", "${level}_time_j12", pairs.map { it.first }.average())
            pairs.mapNotNull { it.second }.takeIf { it.isNotEmpty() }?.let { rows += Row(song, "repeat4x", "${level}_lanes_same", it.average()) }
        }
        return rows
    }

    fun apply(pcm: FloatArray, transform: Transform): FloatArray = when {
        transform.shiftSamples > 0 -> FloatArray(pcm.size + transform.shiftSamples).also {
            System.arraycopy(pcm, 0, it, transform.shiftSamples, pcm.size)
        }
        transform.gain != 1f -> FloatArray(pcm.size) { pcm[it] * transform.gain }
        transform.noise -> lsbNoise(pcm)
        else -> pcm
    }

    /** Uniform noise of at most one 16-bit step, from a fixed 64-bit LCG (the takeover harness generator). */
    fun lsbNoise(pcm: FloatArray): FloatArray {
        var state = 0x9E3779B97F4A7C15uL.toLong()
        return FloatArray(pcm.size) { i ->
            state = state * 6364136223846793005L + 1442695040888963407L
            val uniform = ((state ushr 11) / (1L shl 53).toDouble()) * 2 - 1
            (pcm[i] + uniform / 32768.0).coerceIn(-1.0, 1.0).toFloat()
        }
    }

    /** Jaccard index of two sorted time lists with greedy one-to-one matching within [tolerance]. */
    fun jaccard(a: List<Double>, b: List<Double>, tolerance: Double = MATCH_SECONDS): Double {
        val matched = matched(a, b, tolerance)
        val union = a.size + b.size - matched
        return if (union == 0) 1.0 else matched.toDouble() / union
    }

    private fun matched(a: List<Double>, b: List<Double>, tolerance: Double): Int {
        var i = 0
        var j = 0
        var count = 0
        while (i < a.size && j < b.size) {
            val delta = a[i] - b[j]
            when {
                kotlin.math.abs(delta) <= tolerance + 1e-12 -> { count++; i++; j++ }
                delta < 0 -> i++
                else -> j++
            }
        }
        return count
    }

    /** The distance to the nearest of [sorted], in seconds; infinite when there is none. */
    fun nearestDistance(sorted: List<Double>, t: Double): Double {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] < t) low = mid + 1 else high = mid
        }
        var best = Double.POSITIVE_INFINITY
        if (low < sorted.size) best = kotlin.math.abs(sorted[low] - t)
        if (low > 0) best = minOf(best, kotlin.math.abs(sorted[low - 1] - t))
        return best
    }

    /** A missed onset's nearest counterpart: 20-50 ms away is timing, 50-90 ms a merge that kept another candidate. */
    fun missKind(distance: Double) = when {
        distance <= .050 -> "jitter"
        distance <= .090 -> "merge"
        else -> "vanished"
    }

    /**
     * How close the part split's decisions are at the boundaries a shift keeps or changes: each base boundary's change above
     * the threshold and its lead over the strongest change within 2 bars, whether a boundary of the shifted song lies within
     * 100 ms (kept) or not (changed); new boundaries of the shifted song; and how much the change at the same bar (bar starts
     * within 12 ms) moves.
     */
    fun margins(song: String, base: SongStructure.LabTrace, shifted: SongStructure.LabTrace, shift: Double): List<Row> {
        val rows = mutableListOf<Row>()
        fun lead(trace: SongStructure.LabTrace, b: Int): Double {
            val value = trace.novelty[b]
            val rival = (b - 2..b + 2).filter { it != b && it in trace.novelty.indices && !trace.novelty[it].isNaN() }.maxOfOrNull { trace.novelty[it] }
            return if (rival == null) value else value - rival
        }
        val shiftedStarts = shifted.starts.map { it - shift }
        val shiftedCuts = shifted.cuts.map { shiftedStarts[it] }.sorted()
        val baseCuts = base.cuts.map { base.starts[it] }.sorted()
        for (b in base.cuts) {
            val kind = if (hasNear(shiftedCuts, base.starts[b], .100)) "kept" else "changed"
            rows += Row(song, "parts", "cut_${kind}_margin", base.novelty[b] - base.threshold)
            rows += Row(song, "parts", "cut_${kind}_lead", lead(base, b))
        }
        for (c in shifted.cuts) if (!hasNear(baseCuts, shiftedStarts[c], .100)) rows += Row(song, "parts", "cut_new_margin", shifted.novelty[c] - shifted.threshold)
        val sortedShifted = shiftedStarts.withIndex().sortedBy { it.value }
        for (b in base.starts.indices) {
            if (b >= base.novelty.size || base.novelty[b].isNaN()) continue
            val match = sortedShifted.minByOrNull { candidate -> kotlin.math.abs(candidate.value - base.starts[b]) } ?: continue
            if (kotlin.math.abs(match.value - base.starts[b]) > .012 || match.index >= shifted.novelty.size || shifted.novelty[match.index].isNaN()) continue
            rows += Row(song, "parts", "novelty_change", kotlin.math.abs(base.novelty[b] - shifted.novelty[match.index]))
        }
        return rows
    }

    /** The share of [base] times with a counterpart in [sorted] within [tolerance]. */
    fun kept(base: List<Double>, sorted: List<Double>, tolerance: Double): Double =
        base.count { hasNear(sorted, it, tolerance) }.toDouble() / base.size

    fun hasNear(sorted: List<Double>, t: Double, tolerance: Double): Boolean {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] < t - tolerance - 1e-12) low = mid + 1 else high = mid
        }
        return low < sorted.size && kotlin.math.abs(sorted[low] - t) <= tolerance + 1e-12
    }

    /** Head-time Jaccard within ±12 ms after removing [shift] from [b], and the share of matched heads with the same lane set. */
    fun charts(a: Chart, b: Chart, shift: Double): Pair<Double, Double?> {
        fun heads(chart: Chart, by: Double) = chart.notes.groupBy { it.timeSeconds }.toSortedMap()
            .map { (time, notes) -> time - by to notes.map { it.lane }.toSet() }
        val left = heads(a, 0.0)
        val right = heads(b, shift)
        var i = 0
        var j = 0
        var matched = 0
        var same = 0
        while (i < left.size && j < right.size) {
            val delta = left[i].first - right[j].first
            when {
                kotlin.math.abs(delta) <= MATCH_SECONDS + 1e-12 -> {
                    matched++
                    if (left[i].second == right[j].second) same++
                    i++; j++
                }
                delta < 0 -> i++
                else -> j++
            }
        }
        val union = left.size + right.size - matched
        return (if (union == 0) 1.0 else matched.toDouble() / union) to (if (matched == 0) null else same.toDouble() / matched)
    }

    /** Medians over songs per transform, and the pooled and median share of unstable primary onsets. */
    fun table(rows: List<Row>): List<String> {
        val lines = mutableListOf<String>()
        fun median(values: List<Double>) = values.sorted().let { s ->
            if (s.isEmpty()) Double.NaN else if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
        }
        fun cell(transform: String, metric: String) =
            rows.filter { it.transform == transform && it.metric == metric }.map { it.value }
                .let { if (it.isEmpty()) "-" else "%.3f".format(Locale.ROOT, median(it)) }
        val layers = listOf("onsets", "bass", "melody", "percussion")
        lines += "median Jaccard ±12 ms against the untouched song"
        lines += "%-10s".format("transform") + layers.joinToString("") { "%12s".format(it) }
        for (t in TRANSFORMS) lines += "%-10s".format(t.name) + layers.joinToString("") { "%12s".format(cell(t.name, "${it}_j12")) }
        lines += ""
        lines += "primary onsets: median Jaccard within ±12 / ±25 / ±50 ms (timing jitter against onsets that appear or vanish)"
        for (t in TRANSFORMS) lines += "%-10s".format(t.name) + "%24s".format(
            listOf("j12", "j25", "j50").joinToString(" / ") { cell(t.name, "onsets_$it") })
        lines += ""
        val levels = Difficulty.values().map { it.name.lowercase() }
        lines += "charts: median head-time Jaccard / median same lanes on matched heads"
        lines += "%-10s".format("transform") + levels.joinToString("") { "%16s".format(it) }
        for (t in TRANSFORMS) lines += "%-10s".format(t.name) + levels.joinToString("") {
            "%16s".format("${cell(t.name, "${it}_time_j12")} / ${cell(t.name, "${it}_lanes_same")}")
        }
        lines += ""
        fun count(transform: String, metric: String) = rows.filter { it.transform == transform && it.metric == metric }
        lines += "song structure: median share of tracked beats and bars within ±12 ms and of part starts within ±100 ms of the " +
            "untouched song; songs whose parts all stay (same count, every start within 100 ms)"
        lines += "%-10s%10s%10s%10s%16s".format("transform", "beats", "bars", "parts", "parts all kept")
        for (t in TRANSFORMS) lines += "%-10s%10s%10s%10s%16s".format(t.name, cell(t.name, "beats_kept"), cell(t.name, "bars_kept"),
            cell(t.name, "parts_kept"), count(t.name, "parts_all_kept").let { "%.0f of %d".format(Locale.ROOT, it.sumOf { r -> r.value }, it.size) })
        lines += ""
        fun total(transform: String, metric: String) = rows.filter { it.transform == transform && it.metric == metric }.sumOf { it.value }
        fun values(metric: String) = rows.filter { it.transform == "parts" && it.metric == metric }.map { it.value }.sorted()
        val kept = values("cut_kept_margin")
        val changed = values("cut_changed_margin")
        val moves = values("novelty_change")
        if (kept.isNotEmpty() || changed.isNotEmpty()) {
            fun q(list: List<Double>, p: Double) = if (list.isEmpty()) Double.NaN else list[kotlin.math.min(list.lastIndex, (list.size * p).toInt())]
            lines += ("part boundaries across the four shifts: kept %d, changed %d, new %d; change above the threshold, median: kept %.2f, changed %.2f, " +
                "new %.2f; changed within 0.1 of the threshold %.0f %%; lead over the strongest change within 2 bars, median: kept %.2f, changed %.2f; " +
                "the change at the same bar moves by median %.3f, 90th percentile %.3f").format(Locale.ROOT, kept.size, changed.size,
                values("cut_new_margin").size, q(kept, .5), q(changed, .5), q(values("cut_new_margin"), .5),
                if (changed.isEmpty()) 0.0 else 100.0 * changed.count { kotlin.math.abs(it) < .1 } / changed.size,
                q(values("cut_kept_lead"), .5), q(values("cut_changed_lead"), .5), q(moves, .5), q(moves, .9))
        }
        val kinds = listOf("unstable_onset" to "on an unstable primary onset", "stable_onset" to "on a stable one", "between" to "between onsets")
        val beats = kinds.sumOf { total("beats", "beats_${it.first}") }
        val moved = kinds.sumOf { total("beats", "moved_${it.first}") }
        if (beats > 0) lines += "beats that move in a shift (no counterpart within 12 ms in at least one of ${STABILITY_SHIFTS.joinToString(", ")}): " +
            "%.1f %% of %.0f; ".format(Locale.ROOT, 100 * moved / beats, beats) + kinds.joinToString(", ") { (kind, text) ->
                val all = total("beats", "beats_$kind"); val gone = total("beats", "moved_$kind")
                "$text %.1f %% of the beats, of which %.1f %% move".format(Locale.ROOT, 100 * all / beats, if (all > 0) 100 * gone / all else 0.0) }
        val bars = total("bars", "bars")
        val movedBars = total("bars", "moved")
        if (bars > 0) lines += "bars that move in a shift: %.1f %% of %.0f; with their beat %.1f %% of those, off a beat that stayed %.1f %%".format(Locale.ROOT,
            100 * movedBars / bars, bars, if (movedBars > 0) 100 * total("bars", "moved_with_beat") / movedBars else 0.0,
            if (movedBars > 0) 100 * (movedBars - total("bars", "moved_with_beat")) / movedBars else 0.0)
        lines += ""
        val onsets = rows.filter { it.metric == "onsets" }.sumOf { it.value }
        val stable = rows.filter { it.metric == "stable" }.sumOf { it.value }
        val perSong = rows.filter { it.metric == "onsets" }.map { row ->
            1 - rows.single { it.song == row.song && it.metric == "stable" }.value / row.value
        }
        lines += "unstable primary onsets (no counterpart within 20 ms in all of ${STABILITY_SHIFTS.joinToString(", ")}): " +
            "pooled %.1f %%, median per song %.1f %%".format(Locale.ROOT, 100 * (1 - stable / onsets), 100 * median(perSong))
        val missed = listOf("jitter", "merge", "vanished").associateWith { kind -> rows.filter { it.metric == "miss_$kind" }.sumOf { it.value } }
        val allMissed = missed.values.sum()
        if (allMissed > 0) lines += "unstable onsets, nearest counterpart in a shift that misses them (%.0f misses): 20-50 ms %.1f %%, 50-90 ms %.1f %%, none within 90 ms %.1f %%"
            .format(Locale.ROOT, allMissed, 100 * missed.getValue("jitter") / allMissed, 100 * missed.getValue("merge") / allMissed, 100 * missed.getValue("vanished") / allMissed)
        val quartiles = (1..4).map { q -> rows.filter { it.metric == "unstable_q$q" }.sumOf { it.value } to rows.filter { it.metric == "onsets_q$q" }.sumOf { it.value } }
        if (quartiles.all { it.second > 0 }) lines += "unstable share by strength quartile within each song, weakest first: " +
            quartiles.joinToString(", ") { (u, n) -> "%.1f %%".format(Locale.ROOT, 100 * u / n) }
        val staged = STAGES.mapNotNull { stage ->
            val all = rows.filter { it.metric == "${stage}_onsets" }.sumOf { it.value }
            val stable = rows.filter { it.metric == "${stage}_stable" }.sumOf { it.value }
            if (all > 0) "$stage %.1f %% of %.0f".format(Locale.ROOT, 100 * (1 - stable / all), all) else null
        }
        if (staged.isNotEmpty()) lines += "unstable share after each analyzer step: " + staged.joinToString(", ")
        lines += "chart heads on unstable primary onsets: " + levels.joinToString(", ") { level ->
            val heads = rows.filter { it.metric == "${level}_heads" }.sumOf { it.value }
            val onUnstable = rows.filter { it.metric == "${level}_heads_unstable" }.sumOf { it.value }
            "$level %.1f %%".format(Locale.ROOT, if (heads > 0) 100 * onUnstable / heads else 0.0)
        }
        val repeated = rows.filter { it.transform == "repeat4x" }.map { it.song }.distinct()
        if (repeated.isNotEmpty()) {
            lines += ""
            lines += "8 bars looped 4x (${repeated.size} songs with a trusted tempo), repetitions 2-4 against the first, median over songs:"
            lines += "  primary onsets Jaccard ${cell("repeat4x", "onsets_j12")}; head-time Jaccard / same lanes: " +
                levels.joinToString(", ") { "$it ${cell("repeat4x", "${it}_time_j12")} / ${cell("repeat4x", "${it}_lanes_same")}" }
        }
        return lines
    }
}
