package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.JsonText
import cz.garon.pulselane.core.JsonValues
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.Random

/**
 * `lab onsets` (task 1.7): the primary onset layer against hand-labelled onsets of the local
 * annotated set (.local/onset-next/annotated, 17 Leveau and 3 IEMP clips; never in git, unknown licence).
 * Without the data the command reports that it skipped. Scoring follows the takeover benchmark: one-to-one
 * greedy matching within ±tolerance (inclusive), pooled (micro) and per-clip (macro) precision, recall and F1,
 * primary reference = Leveau goodlabels consensus + IEMP. Clips in benchmark order (Leveau, then IEMP, by
 * name); odd positions are the control half. pop1, rock1 and techno2 are the mixed-music clips.
 */
internal object Annotated {
    data class Clip(val id: String, val audio: Path, val reference: List<Double>, val secondary: List<Double>?)
    data class Counts(val tp: Int, val fp: Int, val fn: Int) {
        operator fun plus(other: Counts) = Counts(tp + other.tp, fp + other.fp, fn + other.fn)
        val precision get() = if (tp + fp == 0) 0.0 else tp.toDouble() / (tp + fp)
        val recall get() = if (tp + fn == 0) 0.0 else tp.toDouble() / (tp + fn)
        val f1 get() = if (precision + recall == 0.0) 0.0 else 2 * precision * recall / (precision + recall)
    }

    val TOLERANCES = listOf(.025, .035, .050)
    val MIXED = setOf("leveau/pop1", "leveau/rock1", "leveau/techno2")
    private const val EPS = 1e-9

    fun run(options: Options): Int {
        val root = Path.of(options.value("--annotated", ".local/onset-next/annotated"))
        if (!Files.isRegularFile(root.resolve("manifest.json"))) {
            println("Annotated set not found at $root; skipped.")
            return 0
        }
        val clips = clips(root)
        val detections = mutableMapOf<String, List<Double>>()
        val durations = mutableMapOf<String, Double>()
        val stages = mutableMapOf<String, Map<String, List<Double>>>()
        val layers = mutableMapOf<String, Map<String, List<Double>>>()
        for (clip in clips) {
            val pcm = WavReader.canonical(clip.audio)
            durations[clip.id] = pcm.size.toDouble() / CanonicalPcm.RATE
            val byStage = mutableMapOf<String, List<Double>>()
            val analysis = AudioAnalyzer.analyzeTraced(pcm, CanonicalPcm.RATE) { stage, events ->
                byStage[stage] = events.map { it.timeSeconds }.sorted()
            }
            detections[clip.id] = analysis.onsets.map { it.timeSeconds }.sorted()
            stages[clip.id] = byStage
            layers[clip.id] = mapOf("melody" to analysis.melody, "bass" to analysis.bass, "percussion" to analysis.percussion)
                .mapValues { (_, events) -> events.map { it.timeSeconds }.sorted() }
        }
        val lines = (report(clips, detections, durations) + stageReport(clips, stages) + layerReport(clips, detections, layers)).map { it.trimEnd() }
        options.value("--name", "").takeIf { it.isNotEmpty() }?.let { name ->
            val out = RunWriter.prepare(options, name)
            Files.write(out.resolve("onsets-summary.txt"), lines)
            Files.writeString(out.resolve(RunWriter.MARKER), "status=done\nkind=onsets\nanalysis=${AudioAnalyzer.ANALYSIS_VERSION}\n")
        }
        lines.forEach(::println)
        return 0
    }

    /** Clips with their primary (Leveau goodlabels or IEMP) and secondary (Leveau labelsPL) references. */
    fun clips(root: Path): List<Clip> {
        val manifest = JsonValues.obj(JsonText.parse(Files.readString(root.resolve("manifest.json"))), "manifest")
        val clips = JsonValues.array(manifest["tracks"], "tracks").map { item ->
            val track = JsonValues.obj(item, "track")
            val references = JsonValues.array(track["references"], "references").map { JsonValues.obj(it, "reference") }
            fun times(cohort: String) = references.firstOrNull { JsonValues.string(it["cohort"], "cohort") == cohort }
                ?.let { readTimes(root.resolve(JsonValues.string(it["normalized_path"], "normalized_path"))) }
            val primary = times("leveau-goodlabels") ?: times("iemp-groundtruth")
                ?: throw IllegalArgumentException("No primary reference for ${track["id"]}")
            Clip(JsonValues.string(track["id"], "id"), root.resolve(JsonValues.string(track["audio_path"], "audio_path")), primary,
                times("leveau-labelsPL"))
        }
        // Benchmark order: Leveau clips, then IEMP clips, each by name.
        return clips.sortedWith(compareBy({ !it.id.startsWith("leveau/") }, { it.id }))
    }

    fun readTimes(path: Path): List<Double> = Files.readAllLines(path).map { it.trim() }.filter { it.isNotEmpty() }
        .map { it.split(Regex("[\\s,]+")).first().toDouble() }.sorted()

    /** One-to-one matching by a two-pointer sweep, optimal for equal windows on a line (takeover vscore.py). */
    fun count(reference: List<Double>, detections: List<Double>, tolerance: Double): Counts {
        var i = 0
        var j = 0
        var tp = 0
        while (i < reference.size && j < detections.size) {
            when {
                detections[j] < reference[i] - tolerance - EPS -> j++
                detections[j] > reference[i] + tolerance + EPS -> i++
                else -> { tp++; i++; j++ }
            }
        }
        return Counts(tp, detections.size - tp, reference.size - tp)
    }

    /** Signed errors (detection - reference) of the matched pairs, in seconds. */
    fun errors(reference: List<Double>, detections: List<Double>, tolerance: Double): List<Double> {
        var i = 0
        var j = 0
        val out = mutableListOf<Double>()
        while (i < reference.size && j < detections.size) {
            when {
                detections[j] < reference[i] - tolerance - EPS -> j++
                detections[j] > reference[i] + tolerance + EPS -> i++
                else -> { out += detections[j] - reference[i]; i++; j++ }
            }
        }
        return out
    }

    fun report(clips: List<Clip>, detections: Map<String, List<Double>>, durations: Map<String, Double>): List<String> {
        val lines = mutableListOf<String>()
        fun pct(x: Double) = "%.1f".format(Locale.ROOT, 100 * x)
        val control = clips.filterIndexed { index, _ -> index % 2 == 1 }.map { it.id }.toSet()
        lines += "annotated onsets: ${clips.size} clips, ${clips.sumOf { it.reference.size }} reference onsets " +
            "(control half: ${control.size} clips), analysis ${AudioAnalyzer.ANALYSIS_VERSION}"
        lines += ""
        lines += "%-22s %5s %5s %7s %7s %7s %8s".format("clip (±35 ms)", "ref", "det", "P %", "R %", "F1 %", "lag ms")
        for (clip in clips) {
            val c = count(clip.reference, detections.getValue(clip.id), .035)
            // Median detection - reference of the pairs matched within ±50 ms, as for the pooled timing line.
            val lag = errors(clip.reference, detections.getValue(clip.id), .050).sorted().let { if (it.isEmpty()) Double.NaN else it[it.size / 2] }
            lines += "%-22s %5d %5d %7s %7s %7s %8s%s".format(clip.id, clip.reference.size, detections.getValue(clip.id).size,
                pct(c.precision), pct(c.recall), pct(c.f1), if (lag.isNaN()) "-" else "%+.1f".format(Locale.ROOT, 1000 * lag),
                if (clip.id in control) "  control" else "")
        }
        lines += ""
        val groups = listOf("all" to clips, "development" to clips.filter { it.id !in control },
            "control" to clips.filter { it.id in control }, "pop/rock/techno" to clips.filter { it.id in MIXED })
        lines += "%-16s %6s %7s %7s %7s %16s %9s %9s".format("pooled", "±ms", "P %", "R %", "F1 %", "F1 95% CI", "macro F1", "chance F1")
        for ((name, group) in groups) for (tolerance in TOLERANCES) {
            val total = group.map { count(it.reference, detections.getValue(it.id), tolerance) }.reduce(Counts::plus)
            val (low, high) = bootstrap(group, detections, tolerance)
            val macro = group.map { count(it.reference, detections.getValue(it.id), tolerance).f1 }.average()
            lines += "%-16s %6.0f %7s %7s %7s %16s %9s %9s".format(name, tolerance * 1000, pct(total.precision), pct(total.recall),
                pct(total.f1), "${pct(low)}-${pct(high)}", pct(macro), pct(chance(group, detections, durations, tolerance)))
        }
        val secondary = clips.filter { it.secondary != null }
        if (secondary.isNotEmpty()) {
            val total = secondary.map { count(it.secondary!!, detections.getValue(it.id), .035) }.reduce(Counts::plus)
            lines += "secondary reference (Leveau labelsPL, ${secondary.size} clips, ±35 ms): P ${pct(total.precision)} R ${pct(total.recall)} F1 ${pct(total.f1)}"
        }
        val bias = clips.flatMap { errors(it.reference, detections.getValue(it.id), .050) }.sorted()
        if (bias.isNotEmpty()) lines += "timing: median detection - reference within ±50 ms %+.1f ms over %d matches".format(Locale.ROOT, 1000 * bias[bias.size / 2], bias.size)
        return lines
    }

    /** Pooled precision, recall and F1 at ±35 ms after each step of the analyzer's primary-onset pipeline (Meta.STAGES). */
    fun stageReport(clips: List<Clip>, stages: Map<String, Map<String, List<Double>>>): List<String> {
        fun pct(x: Double) = "%.1f".format(Locale.ROOT, 100 * x)
        val control = clips.filterIndexed { index, _ -> index % 2 == 1 }.map { it.id }.toSet()
        val lines = mutableListOf("", "after each analyzer step, pooled at ±35 ms: P / R / F1 %")
        lines += "%-16s".format("step") + listOf("all", "control", "pop/rock/techno").joinToString("") { "%22s".format(it) }
        for (stage in Meta.STAGES) {
            val cells = listOf(clips, clips.filter { it.id in control }, clips.filter { it.id in MIXED }).map { group ->
                val total = group.map { count(it.reference, stages.getValue(it.id)[stage].orEmpty(), .035) }.reduce(Counts::plus)
                "${pct(total.precision)} / ${pct(total.recall)} / ${pct(total.f1)}"
            }
            lines += "%-16s".format(stage) + cells.joinToString("") { "%22s".format(it) }
        }
        // Why a reference onset is missed after the last step: a neighbouring reference within the detector's 90 ms merge
        // (only one of them can be found), a detection 35-90 ms away (timing), or none within 90 ms.
        lines += ""
        lines += "missed reference onsets after the last step, ±35 ms: neighbour within 90 ms / detection 35-90 ms away / nothing within 90 ms"
        for ((name, group) in listOf("all" to clips, "control" to clips.filter { it.id in control }, "pop/rock/techno" to clips.filter { it.id in MIXED })) {
            var close = 0; var late = 0; var none = 0
            for (clip in group) {
                val found = stages.getValue(clip.id)[Meta.STAGES.last()].orEmpty()
                for ((k, t) in clip.reference.withIndex()) {
                    val nearest = Meta.nearestDistance(found, t)
                    if (nearest <= .035 + EPS) continue
                    val neighbour = listOfNotNull(clip.reference.getOrNull(k - 1), clip.reference.getOrNull(k + 1)).any { kotlin.math.abs(it - t) < .090 }
                    when {
                        neighbour -> close++
                        nearest <= .090 -> late++
                        else -> none++
                    }
                }
            }
            lines += "%-16s %d / %d / %d".format(name, close, late, none)
        }
        return lines
    }

    /** Missed reference onsets that another layer of the analysis places within ±35 ms: the recall a layer could add. */
    fun layerReport(clips: List<Clip>, detections: Map<String, List<Double>>, layers: Map<String, Map<String, List<Double>>>): List<String> {
        val control = clips.filterIndexed { index, _ -> index % 2 == 1 }.map { it.id }.toSet()
        val lines = mutableListOf("", "missed reference onsets (±35 ms) that another layer places within ±35 ms: missed / melody / bass / percussion / any; " +
            "layer events with no reference within ±35 ms and no primary onset within 90 ms")
        for ((name, group) in listOf("all" to clips, "control" to clips.filter { it.id in control }, "pop/rock/techno" to clips.filter { it.id in MIXED })) {
            var missed = 0
            val hits = linkedMapOf("melody" to 0, "bass" to 0, "percussion" to 0, "any" to 0)
            val extra = linkedMapOf("melody" to 0, "bass" to 0, "percussion" to 0)
            for (clip in group) {
                val found = detections.getValue(clip.id)
                val byLayer = layers.getValue(clip.id)
                for (t in clip.reference) {
                    if (Meta.nearestDistance(found, t) <= .035 + EPS) continue
                    missed++
                    var any = false
                    for ((layer, times) in byLayer) if (Meta.nearestDistance(times, t) <= .035 + EPS) { hits.merge(layer, 1, Int::plus); any = true }
                    if (any) hits.merge("any", 1, Int::plus)
                }
                for ((layer, times) in byLayer) extra.merge(layer, times.count { t ->
                    Meta.nearestDistance(clip.reference, t) > .035 + EPS && Meta.nearestDistance(found, t) > .090 }, Int::plus)
            }
            lines += "%-16s %d / %s; false candidates %s".format(name, missed, hits.values.joinToString(" / "), extra.values.joinToString(" / "))
        }
        return lines
    }

    /** 95 % percentile interval of pooled F1 over 2000 clip resamples (fixed seed). */
    fun bootstrap(group: List<Clip>, detections: Map<String, List<Double>>, tolerance: Double): Pair<Double, Double> {
        val per = group.map { count(it.reference, detections.getValue(it.id), tolerance) }
        val random = Random(20261121L)
        val samples = List(2000) { per.indices.map { per[random.nextInt(per.size)] }.reduce(Counts::plus).f1 }.sorted()
        return samples[(.025 * samples.size).toInt()] to samples[(.975 * samples.size).toInt() - 1]
    }

    /** Pooled F1 of the same number of detections per clip placed uniformly at random, averaged over 50 draws. */
    fun chance(group: List<Clip>, detections: Map<String, List<Double>>, durations: Map<String, Double>, tolerance: Double): Double {
        val random = Random(7L)
        return (0 until 50).map {
            group.map { clip ->
                val random1 = List(detections.getValue(clip.id).size) { random.nextDouble() * durations.getValue(clip.id) }.sorted()
                count(clip.reference, random1, tolerance)
            }.reduce(Counts::plus).f1
        }.average()
    }
}
