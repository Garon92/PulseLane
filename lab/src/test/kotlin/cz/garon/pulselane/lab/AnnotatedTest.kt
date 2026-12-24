package cz.garon.pulselane.lab

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnnotatedTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `matching is one to one and inclusive at the tolerance`() {
        // 1.00 matches 1.02; 2.00 has two candidates but takes one; 3.00 is 36 ms away.
        val counts = Annotated.count(listOf(1.0, 2.0, 3.0), listOf(1.02, 1.99, 2.01, 3.036), .035)
        assertEquals(Annotated.Counts(tp = 2, fp = 2, fn = 1), counts)
        assertEquals(.5, counts.precision, 1e-12)
        assertEquals(2 / 3.0, counts.recall, 1e-12)
        assertEquals(1, Annotated.count(listOf(1.0), listOf(1.035), .035).tp)
        assertEquals(listOf(.02, -.01), Annotated.errors(listOf(1.0, 2.0), listOf(1.02, 1.99), .035).map { Math.round(it * 1000) / 1000.0 })
    }

    @Test fun `empty lists score zero without dividing by zero`() {
        val none = Annotated.count(emptyList(), emptyList(), .035)
        assertEquals(0.0, none.f1, 0.0)
        assertEquals(Annotated.Counts(0, 0, 2), Annotated.count(listOf(1.0, 2.0), emptyList(), .035))
    }

    @Test fun `reference files accept one time per line with optional extra columns`() {
        val file = folder.newFile("x.onsets.txt").toPath()
        Files.writeString(file, "1.5\n\n0.25 extra\n2.0,label\n")
        assertEquals(listOf(.25, 1.5, 2.0), Annotated.readTimes(file))
    }

    @Test fun `a missing annotated set is skipped`() {
        assertEquals(0, Annotated.run(Options(listOf("--annotated", folder.root.resolve("absent").toString()))))
    }
}
