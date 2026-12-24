package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.BeatTracker
import cz.garon.pulselane.core.BeatTrust
import cz.garon.pulselane.core.PhraseRests
import cz.garon.pulselane.core.PhraseRoles
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Task 4.6: beats tracked through every song of a run (BeatTracker.trackLevel from the analysis tempo, trusted or
 * not; the tracked tempo column is the median beat interval):
 * <song>/beats.tsv and beats-summary.txt with the share of beats on a primary onset, the share with confidence
 * at least [CONFIDENT] and the local tempo between confident beats.
 */
internal object Beats {
    const val CONFIDENT = cz.garon.pulselane.core.BeatTrust.CONFIDENT

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("beats needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val songs = Report.songs(run).sorted()
        require(songs.isNotEmpty()) { "No songs in $run" }
        val lines = mutableListOf("beats tracked at the analysis tempo; on onset = a primary onset within 35 ms, on any = an event of any layer;" +
            " confident = confidence >= $CONFIDENT; typical = the trusted typical beat (BeatTrust)",
            "%-22s %7s %5s %8s %6s %9s %7s %9s %8s %22s".format("song", "tempo", "conf", "tracked", "beats", "on onset", "on any", "confident",
                "typical", "local BPM p10/50/90"))
        var typicalSongs = 0
        // Task 5.1: the bar starts of the analysis; for a run from before them, with --pcm <dir> (the Android PCM of the
        // run, <song>.f32) they are tracked here. With both, a difference between the two is reported.
        val pcmDir = options.value("--pcm", "").takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val barLines = mutableListOf<String>()
        val barBoundaries = IntArray(2)
        val barsDiffer = mutableListOf<String>()
        val partLines = mutableListOf<String>()
        val partsDiffer = mutableListOf<String>()
        val partTimbre = IntArray(2)
        var partChance = 0.0
        // Task 6.1: per layer the events with a sound, their roles low / mid / high, the events with their phrase's most
        // common role and the events of phrases with two or more, the same with the phrase roles (PhraseRoles), and the
        // pairs of very similar events in a phrase (band shares within 0.1) with those of them that differ in their role
        // and in their phrase role; the decays; the melody's pitch moves up / down / same.
        val sounds = Array(4) { IntArray(10) }
        val decays = Array(4) { mutableListOf<Double>() }
        val moves = IntArray(3)
        for (song in songs) {
            val dir = run.resolve(song)
            val analysis = AnalysisJson.read(Files.readString(dir.resolve("analysis.json")))
            val tempo = analysis.tempo
            // The analysis's own beats; an analysis from before them gets them tracked here.
            val beats = analysis.beats.ifEmpty { tempo?.let { BeatTracker.trackLevel(analysis.onsets, analysis.durationSeconds, it.bpm) }.orEmpty() }
            val pcm = pcmDir?.resolve("$song.f32")?.takeIf { Files.isRegularFile(it) }?.let { PcmFiles.readF32(it, cz.garon.pulselane.core.CanonicalPcm.RATE) }
            val tracked = pcm?.let { cz.garon.pulselane.core.DownbeatTracker.track(it, cz.garon.pulselane.core.CanonicalPcm.RATE, analysis) }
            if (tracked != null && analysis.bars.isNotEmpty() && tracked != analysis.bars) barsDiffer += song
            // Task 5.2: the song's parts (lengths in bars and labels, A for the first part), the analysis's or, for a run
            // from before them, found here from the PCM.
            val found = pcm?.let { cz.garon.pulselane.core.SongStructure.split(it, cz.garon.pulselane.core.CanonicalPcm.RATE,
                analysis.copy(bars = analysis.bars.ifEmpty { tracked.orEmpty() })) }
            if (found != null && analysis.parts.isNotEmpty() && found != analysis.parts) partsDiffer += song
            (analysis.parts.takeIf { it.isNotEmpty() } ?: found)?.let { parts ->
                val counts = parts.groupingBy { it.label }.eachCount()
                val repeated = parts.filter { counts.getValue(it.label) > 1 }.sumOf { it.bars }
                // Indirect check: of the 10 strongest inner timbre changes, those within a beat of a part boundary, and
                // what a boundary at a random time would give (two beats per part boundary over the song's beats).
                val beatLength = Metrics.percentile(analysis.beats.zipWithNext { a, b -> b.timeSeconds - a.timeSeconds }.ifEmpty { listOf(.5) }, 50.0)
                val window = analysis.window
                val strongest = analysis.boundaryCandidates.filter { it.timeSeconds in ((window?.start ?: 0.0) + 5)..((window?.end ?: analysis.durationSeconds) - 5) }
                    .sortedByDescending { it.strength }.take(10)
                val inner = parts.drop(1).map { it.startSeconds }
                val near = strongest.count { c -> inner.any { abs(it - c.timeSeconds) <= beatLength } }
                val span = parts.lastOrNull()?.let { it.endSeconds - parts.first().startSeconds } ?: 0.0
                val chance = if (span > 0) min(1.0, inner.size * 2 * beatLength / span) else 0.0
                partTimbre[0] += near; partTimbre[1] += strongest.size; partChance += chance * strongest.size
                partLines += "%-22s %3d  %-40s %-16s %5s %6s %5s".format(Locale.ROOT, song, parts.size, parts.joinToString(" ") { it.bars.toString() },
                    parts.joinToString("") { ('A' + it.label).toString() }, share(repeated, parts.sumOf { it.bars }), "$near/${strongest.size}",
                    "%.2f".format(Locale.ROOT, chance))
            }
            (analysis.bars.takeIf { it.isNotEmpty() } ?: tracked)?.let { bars ->
                val confidences = bars.map { it.confidence }
                val starts = bars.map { it.timeSeconds }
                val beatIndex = analysis.beats.map { it.timeSeconds }
                val phases = starts.map { t -> beatIndex.binarySearch(t).let { if (it < 0) -it - 1 else it } % 4 }
                // Indirect check without annotations: the strongest timbre changes inside the song (part boundaries)
                // tend to start bars, so of those on a beat about a quarter would fall on bar starts by chance.
                val window = analysis.window
                val from = (window?.start ?: 0.0) + 5
                val to = (window?.end ?: analysis.durationSeconds) - 5
                val boundaries = analysis.boundaryCandidates.filter { it.timeSeconds in from..to }.sortedByDescending { it.strength }.take(10)
                fun near(list: List<Double>, t: Double, within: Double) = list.any { abs(it - t) <= within }
                val quarter = (analysis.beats.zipWithNext { a, b -> b.timeSeconds - a.timeSeconds }.sorted().let { if (it.isEmpty()) .5 else it[it.size / 2] }) / 4
                val onBeat = boundaries.filter { near(beatIndex, it.timeSeconds, quarter) }
                val onBar = onBeat.count { near(starts, it.timeSeconds, quarter) }
                barBoundaries[0] += onBar; barBoundaries[1] += onBeat.size
                barLines += "%-22s %5d %6s %6s %3d %8s".format(Locale.ROOT, song, bars.size,
                    if (confidences.isEmpty()) "-" else "%.2f".format(Locale.ROOT, Metrics.percentile(confidences, 50.0)),
                    share(confidences.count { it >= .15 }, confidences.size), phases.zipWithNext().count { (a, b) -> a != b },
                    "$onBar/${onBeat.size}")
            }
            val phrases = PhraseRests.context(analysis)?.phrases.orEmpty()
            for ((k, layer) in listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody).withIndex()) {
                val phraseRoles = PhraseRoles.of(analysis, layer)
                val described = layer.indices.filter { layer[it].sound != null }
                sounds[k][0] += described.size
                for (i in described) sounds[k][1 + layer[i].sound!!.role.ordinal]++
                decays[k] += described.map { layer[it].sound!!.decaySeconds }
                for ((from, to) in phrases.zipWithNext()) {
                    val inside = described.filter { layer[it].timeSeconds >= from && layer[it].timeSeconds < to }
                    if (inside.size < 2) continue
                    sounds[k][4] += inside.groupingBy { layer[it].sound!!.role }.eachCount().values.max()
                    sounds[k][5] += inside.size
                    sounds[k][6] += inside.groupingBy { phraseRoles[it] }.eachCount().values.max()
                    for (a in inside.indices) for (b in a + 1 until inside.size) {
                        val (i, j) = inside[a] to inside[b]
                        if (PhraseRoles.distance(layer[i].sound!!, layer[j].sound!!) > .1 + 1e-9) continue
                        sounds[k][7]++
                        if (layer[i].sound!!.role != layer[j].sound!!.role) sounds[k][8]++
                        if (phraseRoles[i] != phraseRoles[j]) sounds[k][9]++
                    }
                }
            }
            for ((a, b) in analysis.melody.filter { it.sound?.pitch != null }.zipWithNext()) b.sound!!.move(a.sound)?.let { moves[it.ordinal]++ }
            Files.write(dir.resolve("beats.tsv"), listOf("time\tconfidence") +
                beats.map { "%.4f\t%.3f".format(Locale.ROOT, it.timeSeconds, it.confidence) })
            val onsets = analysis.onsets.map { it.timeSeconds }.sorted()
            val onOnset = beats.count { nearest(onsets, it.timeSeconds) <= BeatTracker.SUPPORT }
            val layers = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody).map { it.timeSeconds }.sorted()
            val onAny = beats.count { nearest(layers, it.timeSeconds) <= BeatTracker.SUPPORT }
            val local = beats.zipWithNext().filter { (a, b) -> a.confidence >= CONFIDENT && b.confidence >= CONFIDENT }
                .map { (a, b) -> 60 / (b.timeSeconds - a.timeSeconds) }
            val intervals = beats.zipWithNext().map { (a, b) -> b.timeSeconds - a.timeSeconds }
            val typical = if (analysis.beats.isEmpty()) null else BeatTrust.typicalBeat(analysis)
            if (typical != null) typicalSongs++
            lines += "%-22s %7s %5s %8s %6d %9s %7s %9s %8s %22s".format(song, tempo?.let { "%.1f".format(Locale.ROOT, it.bpm) } ?: "-",
                tempo?.let { "%.2f".format(Locale.ROOT, it.confidence) } ?: "-",
                if (intervals.isEmpty()) "-" else "%.1f".format(Locale.ROOT, 60 / Metrics.percentile(intervals, 50.0)), beats.size, share(onOnset, beats.size),
                share(onAny, beats.size),
                share(beats.count { it.confidence >= CONFIDENT }, beats.size),
                typical?.let { "%.1f".format(Locale.ROOT, 60 / it) } ?: "-",
                if (local.size < 3) "-" else listOf(10.0, 50.0, 90.0).joinToString("/") { "%.1f".format(Locale.ROOT, Metrics.percentile(local, it)) })
        }
        lines += "songs with a trusted typical beat: $typicalSongs/${songs.size}"
        if (barLines.isNotEmpty()) {
            lines += ""
            lines += "bar starts (task 5.1, four beats to a bar): bars, median confidence, share with a clear lead (>= 0.15), phase changes between 16-beat stretches," +
                " of the 10 strongest inner timbre changes on a beat those on a bar start (chance about a quarter)"
            lines += barLines
            lines += "timbre changes on a beat that start a bar: ${barBoundaries[0]}/${barBoundaries[1]}"
        }
        if (barsDiffer.isNotEmpty()) lines += "bar starts of the analysis differ from those tracked from --pcm: ${barsDiffer.joinToString()}"
        if (partLines.isNotEmpty()) {
            lines += ""
            lines += "song parts (task 5.2): parts, their lengths in bars, labels (a repeated letter is a repeated part), share of bars in repeated parts," +
                " of the 10 strongest inner timbre changes those within a beat of a part boundary, and the chance of that"
            lines += partLines
            lines += "timbre changes within a beat of a part boundary: ${partTimbre[0]}/${partTimbre[1]} (chance about ${"%.0f".format(Locale.ROOT, partChance)})"
        }
        if (partsDiffer.isNotEmpty()) lines += "parts of the analysis differ from those found from --pcm: ${partsDiffer.joinToString()}"
        if (sounds.any { it[0] > 0 }) {
            lines += ""
            lines += "onset sounds (task 6.1), pooled: layer, events with a sound, role low / mid / high, events with their phrase's most" +
                " common role (the layer's most common role for comparison) and with the phrase roles, pairs of very similar events in" +
                " a phrase (band shares within 0.1) and the share of them with different roles, per event and with the phrase roles," +
                " median decay in s"
            for ((k, layer) in listOf("onsets", "percussion", "bass", "melody").withIndex()) {
                val counts = sounds[k]
                if (counts[0] == 0) continue
                lines += "  %-10s %6d   %.2f / %.2f / %.2f   %s (%.2f) %s   %7d %s %s   %.2f".format(Locale.ROOT, layer, counts[0],
                    counts[1].toDouble() / counts[0], counts[2].toDouble() / counts[0], counts[3].toDouble() / counts[0],
                    share(counts[4], counts[5]), (1..3).maxOf { counts[it] }.toDouble() / counts[0], share(counts[6], counts[5]),
                    counts[7], share(counts[8], counts[7]), share(counts[9], counts[7]), Metrics.percentile(decays[k], 50.0))
            }
            lines += "melody pitch moves between consecutive events, up / down / same: ${moves.joinToString(" / ")}"
        }
        Files.write(run.resolve("beats-summary.txt"), lines)
        lines.forEach(::println)
        return 0
    }

    private fun share(count: Int, total: Int) = if (total == 0) "-" else "%.2f".format(Locale.ROOT, count.toDouble() / total)

    private fun nearest(sorted: List<Double>, time: Double): Double {
        val index = sorted.binarySearch(time).let { if (it < 0) -it - 1 else it }
        return listOfNotNull(sorted.getOrNull(index - 1), sorted.getOrNull(index)).minOfOrNull { abs(it - time) } ?: Double.POSITIVE_INFINITY
    }
}
