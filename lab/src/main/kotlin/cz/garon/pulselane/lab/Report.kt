package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.JsonText
import cz.garon.pulselane.core.JsonValues
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Onset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

/**
 * Task 1.13: one local HTML page per song of a lab run for the owner, optionally comparing two runs. The page
 * holds its data and drawing code inline, links the song's local audio by a relative path and loads nothing
 * from the network. Pages go to .local/lab/reports/<run> (or <run-a>-vs-<run-b>), never into a run.
 */
internal object Report {
    const val MARKER = "report.txt"
    /** Two notes of two runs are the same note when they start within this many seconds. */
    const val SAME_TIME = 0.010

    enum class Status { SAME, MOVED, ONLY }

    data class SongRun(val analysis: AudioAnalysis, val charts: Map<Difficulty, Chart>)
    data class Comparison(val a: List<Status>, val b: List<Status>) {
        fun count(side: List<Status>, status: Status) = side.count { it == status }
    }

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("report needs one run")
        val runs = Path.of(options.value("--runs", ".local/lab/runs"))
        val a = runPath(runs, name)
        val b = options.value("--compare", "").takeIf { it.isNotEmpty() }?.let { runPath(runs, it) }
        val songsA = songs(a)
        val songsB = b?.let { songs(it) }
        val names = (if (songsB == null) songsA else songsA.intersect(songsB)).sorted()
        require(names.isNotEmpty()) { "No song is in both runs" }
        val label = if (b == null) a.fileName.toString() else "${a.fileName}-vs-${b.fileName}"
        val out = prepare(Path.of(options.value("--out", ".local/lab/reports/$label")))
        val audio = AudioIndex(Path.of(options.value("--wav", ".local/corpus-host-wav")),
            Path.of(options.value("--manifest", "test-data/audio/manifest.json")))
        val template = requireNotNull(Report::class.java.getResource("report.html")) { "Missing report template" }.readText()
        val index = mutableListOf<String>()
        for (song in names) {
            val songA = load(a, song)
            val songB = b?.let { load(it, song) }
            val file = audio.find(song)
            val title = audio.title(song) ?: song
            val data = pageData(song, title, a.fileName.toString(), songA, b?.fileName?.toString(), songB,
                file?.let { relativeUrl(out, it) }, file?.fileName?.toString())
            Files.writeString(out.resolve("$song.html"), template
                .replace("__TITLE__", html("$title — $label"))
                .replace("/*DATA*/", data))
            index += indexRow(song, title, songA, songB, file != null)
        }
        Files.writeString(out.resolve("index.html"), indexPage(label, b != null, index))
        Files.writeString(out.resolve(MARKER), "generator=lab report\nrun=$a\ncompare=${b ?: ""}\nsongs=${names.size}\n")
        println("${names.size} page${if (names.size == 1) "" else "s"} -> ${out.resolve("index.html")}")
        if (names.size < songsA.size) println("Not in ${b?.fileName}: ${(songsA - names.toSet()).sorted().joinToString(", ")}")
        return 0
    }

    private fun runPath(runs: Path, name: String): Path {
        val run = if ('/' in name) Path.of(name) else runs.resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        return run
    }

    /** Songs with an analysis and all four charts. */
    fun songs(run: Path): Set<String> = Files.list(run).use { paths -> paths.toList() }
        .filter { dir -> Files.isRegularFile(dir.resolve("analysis.json")) &&
            Difficulty.entries.all { Files.isRegularFile(dir.resolve("${it.name.lowercase()}.json")) } }
        .map { it.fileName.toString() }.toSet()

    fun load(run: Path, song: String): SongRun {
        val dir = run.resolve(song)
        return SongRun(AnalysisJson.read(Files.readString(dir.resolve("analysis.json"))),
            Difficulty.entries.associateWith { ChartJson.read(Files.readString(dir.resolve("${it.name.lowercase()}.json"))) })
    }

    /** An emptied output folder; an existing one is replaced only when an earlier report wrote it. */
    private fun prepare(out: Path): Path {
        if (Files.exists(out)) {
            require(Files.isRegularFile(out.resolve(MARKER))) { "$out is not a lab report; refusing to replace it" }
            Files.walk(out).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
        return Files.createDirectories(out)
    }

    /**
     * Each note's status against the other run: SAME when a note there starts within [SAME_TIME] in the same lane,
     * MOVED when one starts that close only in another lane, ONLY when none does.
     */
    fun compare(a: List<Note>, b: List<Note>): Comparison = Comparison(statuses(a, b), statuses(b, a))

    private fun statuses(notes: List<Note>, other: List<Note>): List<Status> {
        val sorted = other.sortedBy { it.timeSeconds }
        val times = DoubleArray(sorted.size) { sorted[it].timeSeconds }
        return notes.map { note ->
            var i = lowerBound(times, note.timeSeconds - SAME_TIME)
            var status = Status.ONLY
            while (i < sorted.size && times[i] <= note.timeSeconds + SAME_TIME) {
                if (abs(times[i] - note.timeSeconds) <= SAME_TIME) {
                    if (sorted[i].lane == note.lane) { status = Status.SAME; break }
                    status = Status.MOVED
                }
                i++
            }
            status
        }
    }

    private fun lowerBound(values: DoubleArray, target: Double): Int {
        var lo = 0
        var hi = values.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (values[mid] < target) lo = mid + 1 else hi = mid }
        return lo
    }

    fun pageData(song: String, title: String, runA: String, a: SongRun, runB: String?, b: SongRun?,
                 audioUrl: String?, audioFile: String?): String = Json().apply {
        obj {
            field("song") { string(song) }
            field("title") { string(title) }
            field("run") { string(runA) }
            field("compareRun") { if (runB == null) raw("null") else string(runB) }
            field("audio") { if (audioUrl == null) raw("null") else string(audioUrl) }
            field("audioFile") { if (audioFile == null) raw("null") else string(audioFile) }
            val analysis = a.analysis
            field("duration") { number(analysis.durationSeconds) }
            field("algorithm") { string(a.charts.getValue(Difficulty.EASY).algorithmVersion) }
            field("analysis") { string(analysis.analysisVersion) }
            field("tempo") {
                val tempo = analysis.tempo
                if (tempo == null) raw("null") else obj {
                    field("bpm") { number(tempo.bpm) }
                    field("phase") { number(tempo.phaseSeconds) }
                    field("division") { raw(tempo.gridDivision.toString()) }
                    field("confidence") { number(tempo.confidence) }
                    field("ambiguous") { raw(tempo.octaveAmbiguous.toString()) }
                }
            }
            // Task 4.6: the tracked beats with their confidence; empty for an analysis without them.
            field("beats") { array(analysis.beats) { beat -> array(listOf(beat.timeSeconds, beat.confidence)) { number(it) } } }
            field("floorDb") { raw(analysis.playableFloorDb?.toString() ?: "null") }
            field("energyStep") { number(.05) }
            field("energyDb") { array(analysis.energyDb) { raw(it.toString()) } }
            field("layers") {
                obj {
                    for ((key, onsets) in listOf("onsets" to analysis.onsets, "percussion" to analysis.percussion,
                        "bass" to analysis.bass, "melody" to analysis.melody)) field(key) { events(onsets) }
                    field("boundaries") {
                        array(analysis.boundaryCandidates.sortedBy { it.timeSeconds }) {
                            array(listOf(it.timeSeconds, it.strength)) { value -> number(value) }
                        }
                    }
                }
            }
            field("levels") {
                obj {
                    for (difficulty in Difficulty.entries) field(difficulty.name.lowercase()) {
                        val chartA = a.charts.getValue(difficulty)
                        val chartB = b?.charts?.getValue(difficulty)
                        val comparison = chartB?.let { compare(chartA.notes, it.notes) }
                        obj {
                            field("a") { chart(chartA, comparison?.a) }
                            field("b") { if (chartB == null) raw("null") else chart(chartB, comparison?.b) }
                        }
                    }
                }
            }
        }
    }.text().replace("</", "<\\/")

    private fun Json.events(onsets: List<Onset>) = array(onsets.sortedBy { it.timeSeconds }) {
        array(listOf(it.timeSeconds, it.strength)) { value -> number(value) }
    }

    private fun Json.chart(chart: Chart, statuses: List<Status>?) = obj {
        field("window") {
            val window = chart.window
            if (window == null) raw("null") else array(listOf(window.start, window.end)) { number(it) }
        }
        field("stages") { array(chart.stages) { stage -> array(listOf(stage.startSeconds, stage.endSeconds)) { number(it) } } }
        field("notes") {
            array(chart.notes.indices.toList()) { i ->
                val note = chart.notes[i]
                array(listOf<Json.() -> Unit>(
                    { number(note.timeSeconds) },
                    { raw(note.lane.toString()) },
                    { note.endTimeSeconds?.let { number(it) } ?: raw("null") },
                    { note.swipe?.let { string(it.name.take(1)) } ?: raw("null") },
                    { statuses?.let { raw(it[i].ordinal.toString()) } ?: raw("null") },
                )) { it() }
            }
        }
    }

    private fun indexRow(song: String, title: String, a: SongRun, b: SongRun?, audio: Boolean): String {
        val levels = Difficulty.entries.joinToString("") { difficulty ->
            val notes = a.charts.getValue(difficulty).notes
            val cell = if (b == null) "${notes.size}" else {
                val other = b.charts.getValue(difficulty).notes
                val comparison = compare(notes, other)
                "${notes.size} / ${other.size}<br><small>${comparison.count(comparison.a, Status.SAME)} stejně · " +
                    "${comparison.count(comparison.a, Status.MOVED)} jinde · ${comparison.count(comparison.a, Status.ONLY)} jen A · " +
                    "${comparison.count(comparison.b, Status.ONLY)} jen B</small>"
            }
            "<td>$cell</td>"
        }
        val tempo = a.analysis.tempo?.let { "%.0f".format(java.util.Locale.ROOT, it.bpm) } ?: "–"
        val minutes = a.analysis.durationSeconds.toInt()
        return "<tr><td><a href=\"${html(song)}.html\">${html(title)}</a>${if (audio) "" else " <small>(bez zvuku)</small>"}</td>" +
            "<td>${minutes / 60}:${"%02d".format(minutes % 60)}</td><td>$tempo</td>$levels</tr>"
    }

    private fun indexPage(label: String, compared: Boolean, rows: List<String>): String = """<!doctype html>
<html lang="cs"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>${html(label)}</title>
<style>
body { margin: 0; padding: 16px; background: #101418; color: #e8edf2; font: 14px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; }
h1 { font-size: 20px; margin: 0 0 4px; } p { color: #8a96a3; margin: 0 0 16px; }
table { border-collapse: collapse; width: 100%; max-width: 1100px; }
th, td { text-align: left; padding: 6px 10px; border-bottom: 1px solid #2a333c; vertical-align: top; }
th { color: #8a96a3; font-weight: 600; } td:nth-child(n+2), th:nth-child(n+2) { text-align: right; }
a { color: #8ecae6; } small { color: #8a96a3; }
</style></head><body>
<h1>${html(label)}</h1>
<p>${if (compared) "Noty běhu A / B; stejně = stejný čas do 10 ms i dráha, jinde = stejný čas v jiné dráze." else "Počet not po obtížnostech."} Stránky jsou jen v tomhle počítači a zvuk se načte z místního souboru.</p>
<table><tr><th>Písnička</th><th>Délka</th><th>BPM</th><th>Easy</th><th>Normal</th><th>Hard</th><th>Extreme</th></tr>
${rows.joinToString("\n")}
</table></body></html>
"""

    /** A relative URL from [from] to [file], each path segment percent-encoded as UTF-8. */
    fun relativeUrl(from: Path, file: Path): String =
        from.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize())
            .joinToString("/") { segment -> encode(segment.toString()) }

    private fun encode(segment: String): String = buildString {
        for (byte in segment.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 255
            if (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c.toChar() in "-._~")
                append(c.toChar()) else append('%').append("%02X".format(c))
        }
    }

    fun html(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** Local audio of a song: the decoded corpus WAV (same timing as the Android PCM), else the source file. */
    internal class AudioIndex(private val wavDir: Path, private val manifest: Path) {
        private val tracks: Map<String, Pair<String, String>> by lazy {
            if (!Files.isRegularFile(manifest)) return@lazy emptyMap()
            val root = JsonValues.obj(JsonText.parse(Files.readString(manifest)), "manifest")
            JsonValues.array(root["tracks"], "tracks").associate { item ->
                val track = JsonValues.obj(item, "track")
                val artists = JsonValues.array(track["artists"], "artists").joinToString(", ") { JsonValues.string(it, "artist") }
                JsonValues.string(track["id"], "id") to
                    (JsonValues.string(track["filename"], "filename") to "$artists – ${JsonValues.string(track["title"], "title")}")
            }
        }

        fun find(song: String): Path? {
            val wav = if (Files.isDirectory(wavDir)) Files.list(wavDir).use { files ->
                files.filter { Regex(Regex.escape(song) + "-[0-9a-f]{12}\\.wav").matches(it.fileName.toString()) }.findFirst().orElse(null)
            } else null
            return wav ?: tracks[song]?.first?.let { manifest.resolveSibling(it) }?.takeIf { Files.isRegularFile(it) }
        }

        fun title(song: String): String? = tracks[song]?.second
    }
}

/** A small JSON writer: numbers rounded to the millisecond, strings escaped for an inline script. */
internal class Json {
    private val out = StringBuilder()
    private var first = true

    fun text() = out.toString()
    fun raw(value: String) { out.append(value) }

    fun number(value: Double) {
        require(value.isFinite()) { "JSON numbers must be finite" }
        val rounded = Math.round(value * 1000) / 1000.0
        out.append(if (rounded == Math.rint(rounded) && abs(rounded) < 1e15) rounded.toLong().toString() else rounded.toString())
    }

    fun string(value: String) {
        out.append('"')
        for (c in value) when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c < ' ' || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ' -> out.append("\\u%04x".format(c.code))
            else -> out.append(c)
        }
        out.append('"')
    }

    fun obj(body: Json.() -> Unit) {
        out.append('{')
        val outer = first
        first = true
        body()
        first = outer
        out.append('}')
    }

    fun field(name: String, value: Json.() -> Unit) {
        if (!first) out.append(',')
        first = false
        string(name)
        out.append(':')
        val outer = first
        first = true
        value()
        first = outer
    }

    fun <T> array(items: List<T>, item: Json.(T) -> Unit) {
        out.append('[')
        items.forEachIndexed { i, value ->
            if (i > 0) out.append(',')
            val outer = first
            first = true
            item(value)
            first = outer
        }
        out.append(']')
    }
}
