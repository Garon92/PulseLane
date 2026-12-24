package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.JsonText
import cz.garon.pulselane.core.JsonValues
import cz.garon.pulselane.core.Note
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReportTest {
    @get:Rule val folder = TemporaryFolder()

    private fun plucks(period: Double) = FloatArray(8 * CanonicalPcm.RATE) { i ->
        val t = i.toDouble() / CanonicalPcm.RATE
        (.6 * exp(-(t % period) * 18) * sin(2 * Math.PI * 220 * t)).toFloat()
    }

    private val runs get() = folder.root.toPath().resolve("runs")

    private fun run(name: String, pcm: FloatArray): Path {
        val writer = RunWriter.open(Options(listOf(name, "--runs", runs.toString())), name)
        writer.song("plucks", pcm)
        writer.finish(emptyList())
        return writer.directory
    }

    private fun report(vararg args: String): Int = Report.run(Options(listOf(*args, "--runs", runs.toString(),
        "--manifest", folder.root.resolve("no-manifest.json").toString())))

    /** The page's inline data, as the page's script reads it. */
    private fun pageData(page: Path): Map<String, Any?> {
        val html = Files.readString(page)
        val marker = "<script id=\"data\" type=\"application/json\">"
        val start = html.indexOf(marker) + marker.length
        return JsonValues.obj(JsonText.parse(html.substring(start, html.indexOf("</script>", start))), "page data")
    }

    private fun notes(data: Map<String, Any?>, level: String, side: String) =
        JsonValues.array(JsonValues.obj(JsonValues.obj(JsonValues.obj(data["levels"], "levels")[level], level)[side], side)["notes"], "notes")

    @Test fun `a page holds the run's analysis and charts and links the local audio`() {
        val dir = run("one", plucks(.5))
        val wavDir = folder.newFolder("wav").toPath()
        val wav = Files.createFile(wavDir.resolve("plucks-0123456789ab.wav"))
        val out = folder.root.toPath().resolve("reports/one")
        assertEquals(0, report("one", "--out", out.toString(), "--wav", wavDir.toString()))

        val page = out.resolve("plucks.html")
        val html = Files.readString(page)
        assertFalse("A page loads nothing from the network", Regex("(?i)https?:|//[a-z]").containsMatchIn(html.replace("<\\/", "")))
        val data = pageData(page)
        val analysis = AnalysisJson.read(Files.readString(dir.resolve("plucks/analysis.json")))
        assertEquals(analysis.onsets.size, JsonValues.array(JsonValues.obj(data["layers"], "layers")["onsets"], "onsets").size)
        assertEquals(analysis.energyDb.size, JsonValues.array(data["energyDb"], "energyDb").size)
        for (level in listOf("easy", "normal", "hard", "extreme")) {
            val chart = ChartJson.read(Files.readString(dir.resolve("plucks/$level.json")))
            assertEquals(chart.notes.size, notes(data, level, "a").size)
            assertNull(JsonValues.obj(JsonValues.obj(data["levels"], "levels")[level], level)["b"])
        }
        val audio = JsonValues.string(data["audio"], "audio")
        assertEquals(wav.toAbsolutePath().normalize(), out.resolve(audio).toAbsolutePath().normalize())
        assertTrue(Files.readString(out.resolve("index.html")).contains("href=\"plucks.html\""))
    }

    @Test fun `comparing a run with itself marks every note the same`() {
        run("one", plucks(.5))
        val out = folder.root.toPath().resolve("reports/same")
        assertEquals(0, report("one", "--compare", "one", "--out", out.toString(), "--wav", folder.root.resolve("none").toString()))
        val data = pageData(out.resolve("plucks.html"))
        assertNull(data["audio"])
        for (level in listOf("easy", "normal", "hard", "extreme")) for (side in listOf("a", "b")) {
            val statuses = notes(data, level, side).map { JsonValues.int(JsonValues.array(it, "note")[4], "status") }
            assertTrue(statuses.isNotEmpty() && statuses.all { it == Report.Status.SAME.ordinal })
        }
    }

    @Test fun `two runs mark notes that moved lane or exist only on one side`() {
        val a = listOf(Note(1.0, 0, 0), Note(2.0, 1, 0), Note(3.0, 2, 0), Note(5.0, 0, 0), Note(5.0, 2, 0))
        val b = listOf(Note(1.005, 0, 0), Note(2.009, 2, 0), Note(4.0, 0, 0), Note(5.0, 2, 0), Note(3.02, 2, 0))
        val comparison = Report.compare(a, b)
        val (same, moved, only) = Report.Status.entries
        assertEquals(listOf(same, moved, only, moved, same), comparison.a)
        assertEquals(listOf(same, moved, only, same, only), comparison.b)
    }

    @Test fun `only an earlier report is replaced`() {
        run("one", plucks(.5))
        val out = folder.root.toPath().resolve("reports/one")
        assertEquals(0, report("one", "--out", out.toString()))
        Files.writeString(out.resolve("stale.html"), "old")
        assertEquals(0, report("one", "--out", out.toString()))
        assertFalse(Files.exists(out.resolve("stale.html")))
        val foreign = folder.newFolder("mine").toPath().also { Files.writeString(it.resolve("notes.txt"), "keep") }
        try { report("one", "--out", foreign.toString()); fail("Replaced a folder the report did not write") }
        catch (expected: IllegalArgumentException) {}
        assertEquals("keep", Files.readString(foreign.resolve("notes.txt")))
    }

    @Test fun `links and inline data are safe`() {
        assertEquals("../../c/M%C3%A1j%201%20%28live%29.wav",
            Report.relativeUrl(Path.of("/a/b/report"), Path.of("/a/c/Máj 1 (live).wav")))
        val json = Json().apply { obj { field("t") { string("</script><b>\"x\"&") }; field("n") { array(listOf(1.0, .1234, -.0004, 2.5)) { number(it) } } } }.text()
        assertEquals("{\"t\":\"\\u003c/script\\u003e\\u003cb\\u003e\\\"x\\\"\\u0026\",\"n\":[1,0.123,0,2.5]}", json)
        assertEquals("a &lt;b&gt; &amp; &quot;c&quot;", Report.html("a <b> & \"c\""))
    }
}
