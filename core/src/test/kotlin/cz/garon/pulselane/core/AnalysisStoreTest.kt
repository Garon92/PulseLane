package cz.garon.pulselane.core

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class AnalysisStoreTest {
    private val analysis = AudioAnalysis(30.0, "e".repeat(64), 11025, 120.0,
        (0 until 50).map { Onset(1.0 + it * .5, .5 + (it % 3) * .2, if (it % 2 == 0) .7 else null, it % 7 == 0) },
        listOf(BoundaryCandidate(10.0, .6)), AudioAnalyzer.ANALYSIS_VERSION, TempoEstimate(120.0, .01, 2, .8, false, emptyList()),
        List(600) { -20 - it % 7 }, bass = listOf(Onset(1.0, .4)), window = SongWindow(.5, 29.0), playableFloorDb = -55)

    @Test fun `stored analysis decodes to the same analysis and charts`() {
        val bytes = AnalysisStore.encode(analysis)
        assertEquals(0x1f, bytes[0].toInt() and 255)
        val restored = AnalysisStore.decode(bytes)
        assertEquals(analysis, restored)
        for (level in Difficulty.values()) {
            assertEquals(ChartGenerator.generate(analysis, level).toCanonicalJson(), ChartGenerator.generate(restored, level).toCanonicalJson())
        }
        assertTrue("compressed ${bytes.size} of ${AnalysisJson.write(analysis).length}", bytes.size < AnalysisJson.write(analysis).length / 2)
    }

    @Test fun `only a complete current analysis of the same audio is reused`() {
        val bytes = AnalysisStore.encode(analysis)
        assertEquals(analysis, AnalysisStore.reusable(bytes, analysis.fingerprint))
        assertNull(AnalysisStore.reusable(null, analysis.fingerprint))
        assertNull(AnalysisStore.reusable(bytes, "f".repeat(64)))
        assertNull(AnalysisStore.reusable(AnalysisStore.encode(analysis.copy(analysisVersion = "onset-analysis-old")), analysis.fingerprint))
        assertNull(AnalysisStore.reusable(bytes.copyOf(bytes.size / 2), analysis.fingerprint))
        assertNull(AnalysisStore.reusable("not gzip".toByteArray(), analysis.fingerprint))
    }

    @Test fun `damaged or oversized files are refused`() {
        val truncated = AnalysisStore.encode(analysis).let { it.copyOf(it.size - 9) }
        try { AnalysisStore.decode(truncated); fail("Accepted a truncated file") } catch (expected: IllegalArgumentException) {}
        val bomb = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gzip -> val zeros = ByteArray(1 shl 20); repeat(17) { gzip.write(zeros) } }
        }.toByteArray()
        try { AnalysisStore.decode(bomb); fail("Accepted an oversized file") } catch (expected: IllegalArgumentException) {}
    }
}
