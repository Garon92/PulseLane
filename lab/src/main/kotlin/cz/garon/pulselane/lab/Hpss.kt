package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.HarmonicPercussive
import cz.garon.pulselane.core.Onset
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Task 7.3 (first step): how the median-filter separation ([HarmonicPercussive]) hears the events. On the synthetic songs
 * the truth says what each event is (drums percussive, lead and bass tones harmonic), judged where it sounds alone; on a
 * corpus run, with the song PCM from --pcm, it says how each analysis layer splits. Writes hpss.tsv and hpss-summary.txt
 * into the run.
 */
internal object Hpss {
    /** The synthetic layers and the part each belongs to. */
    private val PERCUSSIVE = setOf("kick", "snare", "hat")
    private val HARMONIC = setOf("lead", "lead20", "lead60", "bass")
    /** A synthetic event sounds alone when no other layer's event is this close. */
    private const val ALONE = .060

    data class Row(val source: String, val layer: String, val events: Int, val median: Double, val harmonic: Double, val expected: String)

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("hpss needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val pcm = Path.of(options.value("--pcm", ".local/lab/corpus-pcm-d"))
        val rows = synthetic() + corpus(run, pcm)
        val lines = table(rows)
        Files.write(run.resolve("hpss.tsv"), listOf("source\tlayer\tevents\tmedian_harmonic_share\tharmonic_share\texpected") +
            rows.map { "${it.source}\t${it.layer}\t${it.events}\t${it.median}\t${it.harmonic}\t${it.expected}" })
        Files.write(run.resolve("hpss-summary.txt"), lines)
        lines.forEach(::println)
        return 0
    }

    private fun row(source: String, layer: String, shares: List<Double>, expected: String) =
        Row(source, layer, shares.size, shares.sorted().let { if (it.isEmpty()) Double.NaN else it[it.size / 2] },
            if (shares.isEmpty()) Double.NaN else shares.count { it > .5 }.toDouble() / shares.size, expected)

    private fun synthetic(): List<Row> = Synth.cases().flatMap { song ->
        val layers = song.truth.keys.filter { it in PERCUSSIVE || it in HARMONIC }
        if (layers.isEmpty()) return@flatMap emptyList()
        val parts = HarmonicPercussive.of(song.pcm, Synth.RATE)
        // Only events that sound alone: nothing of another layer within ALONE, so the share is the event's own.
        val others = { layer: String -> song.truth.filterKeys { it != layer }.values.flatten().sorted() }
        layers.mapNotNull { layer ->
            val elsewhere = others(layer)
            val alone = song.truth.getValue(layer).filter { t -> elsewhere.none { kotlin.math.abs(it - t) < ALONE } }
            row("synth:${song.name}", layer, alone.mapNotNull { parts.harmonicShare(it) },
                if (layer in PERCUSSIVE) "percussive" else "harmonic").takeIf { it.events > 0 }
        }
    }

    private fun corpus(run: Path, pcm: Path): List<Row> {
        if (!Files.isDirectory(pcm)) return emptyList()
        val all = mutableMapOf<String, MutableList<Double>>()
        var seconds = 0.0
        var audio = 0.0
        for (song in Report.songs(run).sorted()) {
            val file = pcm.resolve("$song.f32").takeIf { Files.isRegularFile(it) } ?: continue
            val analysis = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json")))
            val samples = PcmFiles.readF32(file, CanonicalPcm.RATE)
            val started = System.nanoTime()
            val parts = HarmonicPercussive.of(samples, CanonicalPcm.RATE)
            seconds += (System.nanoTime() - started) / 1e9
            audio += samples.size.toDouble() / CanonicalPcm.RATE
            fun add(layer: String, events: List<Onset>) { all.getOrPut(layer) { mutableListOf() } += events.mapNotNull { parts.harmonicShare(it.timeSeconds) } }
            add("primary", analysis.onsets)
            add("percussion", analysis.percussion)
            add("bass", analysis.bass)
            add("melody", analysis.melody)
        }
        if (all.isEmpty()) return emptyList()
        val expected = mapOf("primary" to "-", "percussion" to "percussive", "bass" to "harmonic", "melody" to "harmonic")
        return all.map { (layer, shares) -> row("corpus", layer, shares, expected.getValue(layer)) } +
            Row("corpus", "seconds per minute of audio", 0, seconds / (audio / 60), Double.NaN, "-")
    }

    private fun table(rows: List<Row>): List<String> {
        val lines = mutableListOf("harmonic share of what is new at each event (spectral flux of both parts of the median-filter",
            "separation, task 7.3): events, median share, share heard as harmonic (> 0.5), and what the layer should be;",
            "synthetic events only where they sound alone")
        lines += "%-30s %-12s %7s %8s %10s  %s".format(Locale.ROOT, "source", "layer", "events", "median", "harmonic", "expected")
        for (row in rows) lines += if (row.events == 0) "%-30s %s %.2f".format(Locale.ROOT, row.source, row.layer, row.median)
            else "%-30s %-12s %7d %8.2f %10.2f  %s".format(Locale.ROOT, row.source, row.layer, row.events, row.median, row.harmonic, row.expected)
        val judged = rows.filter { it.events > 0 && it.source.startsWith("synth:") }
        val right = judged.sumOf { if (it.expected == "harmonic") it.harmonic * it.events else (1 - it.harmonic) * it.events }
        lines += "synthetic events that sound alone heard as their part: %.1f %% of %d".format(Locale.ROOT, 100 * right / judged.sumOf { it.events }, judged.sumOf { it.events })
        return lines
    }
}
