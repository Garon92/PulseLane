package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.JsonText
import cz.garon.pulselane.core.JsonValues
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Task 1.9: the maps a player gets come from the canonical PCM the Android decoder produced, not from the
 * computer's decoder. `scripts/verify-corpus.sh --pcm <dir>` exports that PCM (`<song>.f32`) with the report
 * of the charts ART generated from it; this run generates the charts on the JVM from the same PCM and checks
 * that every PCM fingerprint and every canonical chart is identical. A report from another mapper or analysis
 * version is not compared: the run then only gives the current mapper's charts for the player's PCM.
 */
internal object AndroidPcm {
    private data class ArtSong(val fingerprint: String, val pcmSha256: String, val charts: Map<String, String>)
    private class ArtReport(val algorithm: String, val analysis: String, val songs: Map<String, ArtSong>)

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("android needs one run name")
        val dir = Path.of(options.value("--pcm", ".local/lab/corpus-pcm"))
        val report = artReport(dir.resolve("corpus-report.json"))
        val art = report.songs
        val compared = report.algorithm == ChartGenerator.ALGORITHM_VERSION && report.analysis == AudioAnalyzer.ANALYSIS_VERSION
        val songs = Files.list(dir).use { files -> files.toList() }
            .filter { it.fileName.toString().endsWith(".f32") }
            .associateBy { it.fileName.toString().removeSuffix(".f32") }.toSortedMap()
        require(songs.isNotEmpty()) { "No <song>.f32 files in $dir" }
        require(songs.keys == art.keys) { "PCM files ${songs.keys} and passed report tracks ${art.keys} differ" }

        // Mapper v27: the singing as networks that did not learn from the song hear it (student.py cv), an honest judgement.
        val curves = options.value("--curves", "").takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val run = RunWriter.open(options, name)
        val rows = mutableListOf("song\tlevel\tjvm_sha256\tart_sha256\tsame")
        var sameCharts = 0
        var sameFingerprints = 0
        for ((song, path) in songs) {
            val expected = art.getValue(song)
            require(sha256(Files.readAllBytes(path)) == expected.pcmSha256) { "$path differs from the PCM the device wrote" }
            val analysis = run.song(song, PcmFiles.readF32(path, CanonicalPcm.RATE), curves = curves?.let { PcmFiles.readF32(it.resolve("$song.f32"), CanonicalPcm.RATE) })
            if (!compared) continue
            if (analysis.fingerprint == expected.fingerprint) sameFingerprints++
            for (difficulty in Difficulty.entries) {
                val level = difficulty.name.lowercase()
                val jvm = sha256(Files.readAllBytes(run.directory.resolve(song).resolve("$level.json")))
                val device = expected.charts.getValue(level)
                if (jvm == device) sameCharts++
                rows += listOf(song, level, jvm, device, if (jvm == device) "yes" else "no").joinToString("\t")
            }
        }
        val charts = songs.size * Difficulty.entries.size
        if (!compared) {
            val note = "the device report is from ${report.algorithm} / ${report.analysis}, not compared"
            run.finish(listOf("pcm_dir=$dir", "jvm_equals_art=$note"))
            println()
            println("JVM = ART: $note")
            return 0
        }
        Files.write(run.directory.resolve("art.tsv"), rows)
        run.finish(listOf("pcm_dir=$dir", "jvm_equals_art_charts=$sameCharts/$charts",
            "jvm_equals_art_fingerprints=$sameFingerprints/${songs.size}"))
        println()
        println("JVM = ART: $sameCharts of $charts charts, $sameFingerprints of ${songs.size} PCM fingerprints (art.tsv)")
        return if (sameCharts == charts && sameFingerprints == songs.size) 0 else 1
    }

    /** The device's versions and passed tracks: PCM fingerprint, PCM file hash and the canonical chart hashes. */
    private fun artReport(report: Path): ArtReport {
        val root = JsonValues.obj(JsonText.parse(Files.readString(report)), "corpus report")
        return ArtReport(JsonValues.string(root["algorithm_version"], "algorithm_version"),
            JsonValues.string(root["analysis_version"], "analysis_version"), artSongs(root))
    }

    private fun artSongs(root: Map<String, Any?>): Map<String, ArtSong> {
        return JsonValues.array(root["tracks"], "tracks").map { JsonValues.obj(it, "track") }
            .filter { JsonValues.string(it["status"], "status") == "passed" }
            .associate { track ->
                val current = JsonValues.obj(track["current"], "current")
                val charts = JsonValues.obj(current["charts"], "charts")
                JsonValues.string(track["id"], "id") to ArtSong(
                    JsonValues.string(JsonValues.obj(current["analysis"], "analysis")["pcm_fingerprint"], "pcm_fingerprint"),
                    JsonValues.string(JsonValues.obj(track["pcm"], "pcm (run verify-corpus.sh with --pcm)")["sha256"], "sha256"),
                    Difficulty.entries.associate { difficulty ->
                        val level = difficulty.name.lowercase()
                        level to JsonValues.string(JsonValues.obj(charts[level], level)["chart_sha256"], "chart_sha256")
                    })
            }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
