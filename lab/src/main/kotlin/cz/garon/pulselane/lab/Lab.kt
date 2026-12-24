package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.system.exitProcess

private const val USAGE = """Usage (run through scripts/lab.sh, from the project root):
  lab corpus <run-name> [--wav <dir>] [--runs <dir>] [--replace]
      Decoded corpus WAVs (<song>-<12 hex>.wav, default .local/corpus-host-wav) -> analysis.json
      and four charts per song in <runs>/<run-name>/ (default runs dir .local/lab/runs).
  lab chart <file.wav|file.mp3|file.f32> [--song <id>] [--name <run>] [--rate <hz>] [--pcm-out <file.f32>]
            [--runs <dir>] [--replace]
      One song as a run (default name chart-<song>): 16-bit WAV, MP3 decoded by lame, or raw
      little-endian float32 mono PCM at --rate (default 11025). --pcm-out saves the canonical PCM.
  lab curves [--pcm <dir>] [--out <dir>]
      What the vocal network in core hears in every <song>.f32 of --pcm: <out>/<song>.f32 with the voice of every frame,
      then its syllable starts, and the time it took. For comparing with the training program (docs/VOCALS.md).
  lab recharts <run-name> --from <run> [--curves <dir>] [--runs <dir>]
      The current mapper's charts from the analyses another run saved (with other vocal curves when given); no summary.
  lab android <run-name> [--pcm <dir>] [--curves <dir>] [--runs <dir>] [--replace]
      With --curves the singing comes from <song>.f32 curves instead of the network in core.
      Charts from the canonical PCM an Android device decoded (<song>.f32 with corpus-report.json, default
      .local/lab/corpus-pcm, from scripts/verify-corpus.sh --pcm); exit code 1 unless the JVM gives every
      PCM fingerprint and chart that ART gave (art.tsv).
  lab report <run> [--compare <run-b>] [--runs <dir>] [--out <dir>] [--wav <dir>] [--manifest <file>]
      One local HTML page per song (default .local/lab/reports/<run> or <run>-vs-<run-b>): loudness, detector
      layers, beats, stages and the four charts with lanes, holds and swipes, a player with a cursor linking the
      local audio (decoded corpus WAV, else the manifest's source file); --compare marks notes that differ.
  lab trace <run> [--runs <dir>]
      The generator's decision trace for a run of the current mapper: <song>/trace-<level>.tsv (layer, strength
      and the rule that kept or dropped each attack) and trace.tsv; exit code 1 unless every chart generated with
      the trace equals the chart the run saved.
  lab beats <run> [--runs <dir>] [--pcm <dir>]
      Beats tracked through every song of a run at the analysis tempo (task 4.6): <song>/beats.tsv and
      beats-summary.txt with the share of beats on an onset, confident beats and the local tempo; also the bar
      starts (task 5.1) of the analysis, or for an older run tracked from the Android PCM in --pcm, and with
      --pcm the song's parts (task 5.2).
  lab holes <run> [--runs <dir>]
      The audible holes of a run's charts (rests >= 2 s with audible music, task 5.5) and what the analysis hears in
      them: holes.tsv and holes-summary.txt with primary, percussion, bass and melody events and two-layer places.
  lab identical <run> [--runs <dir>]
      Stretches of at least 8 s where Hard and Extreme have the same note times, and what the generator saw in them
      (needs lab trace): Extreme notes, the attacks its trace kept or dropped by rule, and analysis events of each layer
      no trace row lies within 25 ms of. Writes identical.tsv and identical-summary.txt into the run.
  lab hf <run> [--runs <dir>] [--wav <dir>] [--pcm <dir> [--detectors] [--bright] [--gates] [--picking]]
      Clear hits above 6 kHz (high-band SuperFlux peaks of each decoded corpus WAV at its own rate, as the takeover
      probe measured them) covered by a primary onset, a primary or percussion event, or any layer of the run within
      35 ms: hf.tsv and hf-summary.txt. With --pcm (the run's Android PCM) the WAV times move onto that PCM by their
      cross-correlation lag; --detectors adds which detectors on that PCM would find those hits (hf-detectors.tsv),
      --bright onset functions for the analyzer's bright attacks through its own detector (hf-bright.tsv), --gates
      which gate of that detector leaves the hits uncovered, --picking the probe's peak picking on the SuperFlux with
      the detector's silence floor and energy confirmation, also on synthetic noise, silence and a steady tone.
  lab meta <run-name> [--songs a,b] [--wav <dir>] [--runs <dir>] [--replace]
      Metamorphic tests: shifts of 32/37/64/96 samples, gain x0.5 and x0.25, +-1 LSB noise; layer and chart
      agreement with the untouched songs and the share of unstable primary onsets (meta.tsv, meta-summary.txt).
  lab synth <run-name> [--runs <dir>] [--replace]
      Synthetic songs with known events (drums, pad, lead with 20/60 ms attack, held note with vibrato or
      tremolo): recall and timing per layer within 20 ms, false onsets, chart notes, notes inside held notes.
  lab onsets [--annotated <dir>] [--name <run>] [--runs <dir>] [--replace]
      Primary onsets against the local hand-labelled set (default .local/onset-next/annotated; skipped when
      absent): precision, recall and F1 at ±25/35/50 ms, per clip, halves, bootstrap interval and chance.
  lab hpss <run> [--runs <dir>] [--pcm <dir>]
      The harmonic share of every event's rise by the median-filter separation (task 7.3): synthetic drums and tones
      against their truth, and each analysis layer of a corpus run with its PCM from --pcm (default
      .local/lab/corpus-pcm-d). Writes hpss.tsv and hpss-summary.txt into the run.
  lab autoplay <run> [--runs <dir>]
      The watch mode's two-thumb touches (core AutoPlay) through the game's rules for every chart of a run: each must
      be played whole, every endpoint PERFECT+. Writes autoplay.tsv; exit code 1 when a chart falls short.
  lab checks <run> [--runs <dir>] [--songs <file>]
      The owner's and players' reports as checks on a corpus run (a crowded start, calm edges, notes under the
      playable floor); exit code 1 when one fails. The first two concern one song each, named in .local/lab/checks.properties.
  lab metrics <run> [--runs <dir>]
      Recomputes metrics.tsv of an existing run from its files and prints the corpus summary.
  lab diff <run-a> <run-b> [--runs <dir>] [--all]
      Compares the charts of two runs (a name under the runs dir, or a path with '/', such as the
      v19 baseline .local/logs/170-corpus-candidate-d). Exit code 0 when every chart is identical.
      Either side may be a saved metrics table (.local/lab/baselines/v19-metrics.tsv): then only metrics are compared."""

fun main(args: Array<String>) {
    val code = try {
        when (args.firstOrNull()) {
            "corpus" -> Corpus.run(Options(args.drop(1)))
            "diff" -> Diff.run(Options(args.drop(1)))
            "chart" -> SingleChart.run(Options(args.drop(1)))
            "meta" -> Meta.run(Options(args.drop(1)))
            "synth" -> Synth.run(Options(args.drop(1)))
            "onsets" -> Annotated.run(Options(args.drop(1)))
            "checks" -> Checks.run(Options(args.drop(1)))
            "android" -> AndroidPcm.run(Options(args.drop(1)))
            "report" -> Report.run(Options(args.drop(1)))
            "trace" -> Trace.run(Options(args.drop(1)))
            "beats" -> Beats.run(Options(args.drop(1)))
            "holes" -> Holes.run(Options(args.drop(1)))
            "hf" -> HighBand.run(Options(args.drop(1)))
            "identical" -> Identical.run(Options(args.drop(1)))
            "autoplay" -> AutoPlayCheck.run(Options(args.drop(1)))
            "curves" -> VocalCurves.run(Options(args.drop(1)))
            "recharts" -> VocalCurves.recharts(Options(args.drop(1)))
            "hpss" -> Hpss.run(Options(args.drop(1)))
            "metrics" -> {
                val options = Options(args.drop(1))
                val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("metrics needs one run")
                val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
                require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
                val rows = Metrics.forRun(run)
                Metrics.write(run, rows)
                Metrics.table(Metrics.summarize(rows)).forEach(::println)
                println()
                Metrics.targetTable(rows).forEach(::println)
                0
            }
            else -> { System.err.println(USAGE); 2 }
        }
    } catch (error: IllegalArgumentException) {
        System.err.println("lab: ${error.message}")
        2
    }
    exitProcess(code)
}

/** Positional arguments plus `--name value` options and bare `--flag` switches. */
internal class Options(args: List<String>) {
    val positional = mutableListOf<String>()
    private val values = mutableMapOf<String, String>()
    private val flags = mutableSetOf<String>()

    init {
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg in SWITCHES -> flags += arg
                arg.startsWith("--") -> {
                    require(i + 1 < args.size) { "$arg needs a value" }
                    values[arg] = args[++i]
                }
                else -> positional += arg
            }
            i++
        }
    }

    fun value(name: String, default: String) = values[name] ?: default
    fun flag(name: String) = name in flags

    private companion object {
        val SWITCHES = setOf("--replace", "--all", "--detectors", "--bright", "--gates", "--picking")
    }
}

internal object Corpus {
    private val WAV_NAME = Regex("(.+)-[0-9a-f]{12}\\.wav")

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("corpus needs one run name")
        val wavDir = Path.of(options.value("--wav", ".local/corpus-host-wav"))
        val songs = songs(wavDir)
        val run = RunWriter.open(options, name)
        for ((song, wav) in songs) run.song(song, WavReader.canonical(wav))
        run.finish(listOf("wav_dir=$wavDir"))
        return 0
    }

    /** Decoded corpus songs as (song id, WAV path), sorted by id. */
    fun songs(wavDir: Path): List<Pair<String, Path>> {
        val songs = Files.list(wavDir).use { files -> files.toList() }
            .mapNotNull { path -> WAV_NAME.matchEntire(path.fileName.toString())?.let { it.groupValues[1] to path } }
            .sortedBy { it.first }
        require(songs.isNotEmpty()) { "No <song>-<12 hex>.wav files in $wavDir" }
        require(songs.map { it.first }.distinct().size == songs.size) { "Duplicate song ids in $wavDir" }
        return songs
    }
}

/** One lab run directory: the marker first, then each song's analysis and charts, the summary last. */
internal class RunWriter private constructor(private val out: Path) {
    /** The run directory: <song>/<level>.json, summary.tsv and the marker. */
    val directory: Path get() = out

    private val summary = mutableListOf("song\tlevel\tnotes\tholds\tswipes\tsha256")
    private val started = System.nanoTime()
    private var songs = 0

    fun song(song: String, pcm: FloatArray, rate: Int = CanonicalPcm.RATE, curves: FloatArray? = null): AudioAnalysis {
        val songStarted = System.nanoTime()
        val heard = AudioAnalyzer.analyze(pcm, rate)
        val analysis = if (curves == null) heard else AudioAnalyzer.withCurvesForLab(heard, curves)
        val directory = Files.createDirectories(out.resolve(song))
        Files.writeString(directory.resolve("analysis.json"), AnalysisJson.write(analysis))
        val counts = mutableListOf<Int>()
        for (difficulty in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, difficulty, 0)
            val canonical = chart.toCanonicalJson()
            check(canonical == ChartGenerator.generate(analysis, difficulty, 0).toCanonicalJson()) {
                "Non-deterministic chart for $song $difficulty"
            }
            val level = difficulty.name.lowercase()
            Files.writeString(directory.resolve("$level.json"), canonical)
            summary += listOf(song, level, chart.notes.size, chart.notes.count { it.endTimeSeconds != null },
                chart.notes.count { it.swipe != null }, sha256(canonical)).joinToString("\t")
            counts += chart.notes.size
        }
        songs++
        println("%-24s %5d ms  notes %s".format(song, millis(songStarted), counts.joinToString(" / ")))
        return analysis
    }

    fun finish(details: List<String>) {
        Files.write(out.resolve("summary.tsv"), summary)
        Files.writeString(out.resolve(MARKER), (listOf(
            "status=done",
            "algorithm=${ChartGenerator.ALGORITHM_VERSION}",
            "analysis=${AudioAnalyzer.ANALYSIS_VERSION}",
            "analysis_format=${AnalysisJson.FORMAT}",
            "songs=$songs",
        ) + details + "millis=${millis(started)}").joinToString("\n", postfix = "\n"))
        println("$songs song${if (songs == 1) "" else "s"} in ${millis(started)} ms -> $out")
        val metrics = Metrics.forRun(out)
        Metrics.write(out, metrics)
        println()
        Metrics.table(Metrics.summarize(metrics)).forEach(::println)
    }

    companion object {
        const val MARKER = "run.txt"
        private val RUN_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

        /** Creates <runs>/<name>; an existing run is replaced only with --replace and only if it is a lab run. */
        fun open(options: Options, name: String): RunWriter = RunWriter(prepare(options, name))

        /** The run directory, emptied or created, with a running marker. */
        fun prepare(options: Options, name: String): Path {
            require(RUN_NAME.matches(name)) { "Run names use letters, digits, '.', '_' and '-'" }
            val out = Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
            if (Files.exists(out)) {
                require(options.flag("--replace")) { "$out exists; pass --replace to overwrite it" }
                // Only ever delete what an earlier lab run wrote.
                require(Files.isRegularFile(out.resolve(MARKER))) { "$out is not a lab run; refusing to delete it" }
                Files.walk(out).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
            Files.createDirectories(out)
            // The marker comes first, so an interrupted run can still be replaced later.
            Files.writeString(out.resolve(MARKER), "status=running\n")
            return out
        }

        private fun millis(start: Long) = (System.nanoTime() - start) / 1_000_000

        private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
