package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartGenerator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** Mapper v27: the vocal network's raw curves for songs of canonical PCM, for comparing with the training program. */
internal object VocalCurves {
    fun run(options: Options): Int {
        val source = Path.of(options.value("--pcm", ".local/lab/corpus-pcm-k"))
        val out = Files.createDirectories(Path.of(options.value("--out", ".local/lab/vocals/core-curves")))
        val songs = Files.list(source).use { files -> files.toList() }.filter { it.fileName.toString().endsWith(".f32") }.sorted()
        require(songs.isNotEmpty()) { "No <song>.f32 files in $source" }
        for (path in songs) {
            val pcm = PcmFiles.readF32(path, CanonicalPcm.RATE)
            val threads = java.lang.management.ManagementFactory.getThreadMXBean()
            val started = threads.currentThreadCpuTime
            val curves = AudioAnalyzer.curvesForLab(pcm)
            val seconds = (threads.currentThreadCpuTime - started) / 1e9
            val bytes = ByteBuffer.allocate(curves.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (value in curves) bytes.putFloat(value)
            Files.write(out.resolve(path.fileName.toString()), bytes.array())
            println("%-24s %6.1f s of music in %.2f s of processor time".format(path.fileName, pcm.size.toDouble() / CanonicalPcm.RATE, seconds))
        }
        return 0
    }

    /** The current mapper's charts from the analyses that run --from saved, song by song on two threads. */
    fun recharts(options: Options): Int {
        val runs = Path.of(options.value("--runs", ".local/lab/runs"))
        val source = runs.resolve(options.value("--from", "").ifEmpty { throw IllegalArgumentException("recharts needs --from <run>") })
        val out = runs.resolve(options.positional.singleOrNull() ?: throw IllegalArgumentException("recharts needs one run name"))
        val curves = options.value("--curves", "").takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val songs = Files.list(source).use { files -> files.toList() }.filter { Files.exists(it.resolve("analysis.json")) }.sorted()
        require(songs.isNotEmpty()) { "$source has no analyses" }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            songs.map { song ->
                pool.submit {
                    val saved = AnalysisJson.read(Files.readString(song.resolve("analysis.json")))
                    val analysis = if (curves == null) saved
                        else AudioAnalyzer.withCurvesForLab(saved, PcmFiles.readF32(curves.resolve("${song.fileName}.f32"), CanonicalPcm.RATE))
                    val directory = Files.createDirectories(out.resolve(song.fileName.toString()))
                    Files.writeString(directory.resolve("analysis.json"), AnalysisJson.write(analysis))
                    for ((level, chart) in ChartGenerator.generateAll(analysis))
                        Files.writeString(directory.resolve("${level.name.lowercase()}.json"), chart.toCanonicalJson())
                }
            }.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        return 0
    }
}
