package cz.garon.pulselane.lab

import cz.garon.pulselane.core.CanonicalPcm
import java.nio.file.Files
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TraceTest {
    @get:Rule val folder = TemporaryFolder()

    private val pcm = FloatArray(10 * CanonicalPcm.RATE) { i ->
        val t = i.toDouble() / CanonicalPcm.RATE
        val since = t % .25
        ((if ((t / .25).toInt() % 4 == 0) .7 else .3) * exp(-since * 25) * sin(2 * Math.PI * 180 * t)).toFloat()
    }

    private fun run(): java.nio.file.Path {
        val runs = folder.root.toPath().resolve("runs")
        val writer = RunWriter.open(Options(listOf("one", "--runs", runs.toString())), "one")
        writer.song("beats", pcm)
        writer.finish(emptyList())
        return writer.directory
    }

    private fun trace(dir: java.nio.file.Path) = Trace.run(Options(listOf(dir.toString())))

    @Test fun `every chart of a run gets its trace and stays the same`() {
        val dir = run()
        assertEquals(0, trace(dir))
        for (level in listOf("easy", "normal", "hard", "extreme")) {
            val rows = Files.readAllLines(dir.resolve("beats/trace-$level.tsv"))
            assertEquals("time\tlayer\tstrength\tsalience\trule\tvalue\tthreshold\tnote", rows.first())
            val notes = Regex("\"timeSeconds\":").findAll(Files.readString(dir.resolve("beats/$level.json"))).count()
            val kept = rows.drop(1).filter { it.split('\t')[4] == "kept" }
            assertTrue(kept.isNotEmpty())
            assertEquals(notes, kept.sumOf { if (it.split('\t')[7] == "chord") 2 else 1 })
        }
        val summary = Files.readAllLines(dir.resolve("trace.tsv"))
        assertEquals("level\trule\tlayer\tattacks", summary.first())
        assertTrue(summary.any { it.startsWith("easy\tkept\t") })
    }

    @Test fun `a chart that differs from the run fails the check`() {
        val dir = run()
        val hard = dir.resolve("beats/hard.json")
        Files.writeString(hard, Files.readString(hard).replaceFirst("\"lane\":0", "\"lane\":1").replaceFirst("\"lane\":2", "\"lane\":0"))
        assertEquals(1, trace(dir))
    }

    @Test fun `a run of another mapper is refused`() {
        val dir = run()
        val marker = dir.resolve(RunWriter.MARKER)
        Files.writeString(marker, Files.readString(marker).replace(Regex("algorithm=.*"), "algorithm=expressive-tiers-v1"))
        try { trace(dir); fail("Explained a run of another mapper") } catch (expected: IllegalArgumentException) {}
    }
}
