package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidPcmTest {
    @get:Rule val folder = TemporaryFolder()

    /** Eight seconds of decaying 220 Hz plucks every half second, the same on every run. */
    private val pcm = FloatArray(8 * CanonicalPcm.RATE) { i ->
        val t = i.toDouble() / CanonicalPcm.RATE
        val since = t % .5
        (.6 * exp(-since * 18) * sin(2 * Math.PI * 220 * t)).toFloat()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** A device report as LocalCorpusInstrumentedTest writes it, with [charts] standing in for ART's hashes. */
    private fun report(pcmSha256: String, fingerprint: String, charts: Map<String, String>,
        algorithm: String = ChartGenerator.ALGORITHM_VERSION) = """
        {"schema_version":2,"status":"passed","algorithm_version":"$algorithm",
         "analysis_version":"${AudioAnalyzer.ANALYSIS_VERSION}","tracks":[
          {"id":"plucks","status":"passed","pcm":{"file":"plucks.f32","rate":11025,"sha256":"$pcmSha256"},
           "current":{"analysis":{"pcm_fingerprint":"$fingerprint"},"charts":{${
               charts.entries.joinToString(",") { (level, hash) -> "\"$level\":{\"chart_sha256\":\"$hash\"}" }}}}},
          {"id":"broken","status":"failed","error":"not exported"}]}
    """.trimIndent()

    private fun exported(): Triple<Path, Path, Map<String, String>> {
        val dir = folder.newFolder("pcm").toPath()
        val file = dir.resolve("plucks.f32")
        PcmFiles.writeF32(file, pcm)
        val analysis = AudioAnalyzer.analyze(PcmFiles.readF32(file, CanonicalPcm.RATE), CanonicalPcm.RATE)
        val charts = Difficulty.entries.associate {
            it.name.lowercase() to sha256(ChartGenerator.generate(analysis, it).toCanonicalJson().toByteArray())
        }
        Files.writeString(dir.resolve("corpus-report.json"), report(sha256(Files.readAllBytes(file)), analysis.fingerprint, charts))
        return Triple(dir, file, charts)
    }

    private fun run(name: String, dir: Path) =
        AndroidPcm.run(Options(listOf(name, "--pcm", dir.toString(), "--runs", folder.root.resolve("runs").toString())))

    @Test fun `the same pcm gives the device's charts on the jvm`() {
        val (dir, _, _) = exported()
        assertEquals(0, run("same", dir))
        val rows = Files.readAllLines(folder.root.toPath().resolve("runs/same/art.tsv"))
        assertEquals(1 + Difficulty.entries.size, rows.size)
        assertTrue(rows.drop(1).all { it.endsWith("\tyes") })
        assertTrue(Files.readString(folder.root.toPath().resolve("runs/same/run.txt")).contains("jvm_equals_art_charts=4/4"))
    }

    @Test fun `one different chart fails the check`() {
        val (dir, file, charts) = exported()
        val analysis = AudioAnalyzer.analyze(pcm, CanonicalPcm.RATE)
        Files.writeString(dir.resolve("corpus-report.json"),
            report(sha256(Files.readAllBytes(file)), analysis.fingerprint, charts + ("hard" to "0".repeat(64))))
        assertEquals(1, run("different", dir))
        val rows = Files.readAllLines(folder.root.toPath().resolve("runs/different/art.tsv"))
        assertEquals(listOf("hard"), rows.drop(1).filter { it.endsWith("\tno") }.map { it.split('\t')[1] })
    }

    @Test fun `a report from another mapper gives charts without comparing them`() {
        val (dir, file, charts) = exported()
        val analysis = AudioAnalyzer.analyze(pcm, CanonicalPcm.RATE)
        Files.writeString(dir.resolve("corpus-report.json"), report(sha256(Files.readAllBytes(file)), analysis.fingerprint,
            charts.mapValues { "0".repeat(64) }, algorithm = "expressive-tiers-v1"))
        assertEquals(0, run("older", dir))
        val runDir = folder.root.toPath().resolve("runs/older")
        assertTrue(Files.exists(runDir.resolve("plucks/extreme.json")))
        assertFalse(Files.exists(runDir.resolve("art.tsv")))
        assertTrue(Files.readString(runDir.resolve("run.txt")).contains("from expressive-tiers-v1"))
    }

    @Test fun `pcm changed after the device wrote it is refused`() {
        val (dir, file, _) = exported()
        PcmFiles.writeF32(file, pcm.copyOf().also { it[100] = .5f })
        try { run("changed", dir); fail("Accepted PCM that differs from the device's") } catch (expected: IllegalArgumentException) {}
    }

    @Test fun `a report without exported pcm is refused`() {
        val (dir, _, _) = exported()
        Files.writeString(dir.resolve("corpus-report.json"), Files.readString(dir.resolve("corpus-report.json"))
            .replace(Regex("\"pcm\":\\{[^}]*\\},"), ""))
        try { run("no-pcm", dir); fail("Accepted a report without PCM") } catch (expected: IllegalArgumentException) {}
    }
}
