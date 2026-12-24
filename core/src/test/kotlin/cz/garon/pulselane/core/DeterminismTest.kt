package cz.garon.pulselane.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Task 4.9: the same maps on every device. */
class DeterminismTest {
    @Test fun `the probe clip gives the pinned analysis and charts`() {
        val actual = DeterminismProbe.fingerprint()
        assertEquals("Analysis or generator output changed; if intended, set DeterminismProbe.EXPECTED_FINGERPRINT " +
            "to \"$actual\" together with the version change", DeterminismProbe.EXPECTED_FINGERPRINT, actual)
        assertEquals(actual, DeterminismProbe.fingerprint())
    }

    @Test fun `the probe clip covers the bar starts and the parts`() {
        val clip = DeterminismProbe.clip()
        val analysis = AudioAnalyzer.analyze(clip, DeterminismProbe.RATE)
        assertTrue("bars ${analysis.bars.size}", analysis.bars.size >= SongStructure.MIN_BARS)
        assertTrue("parts ${analysis.parts}", analysis.parts.size >= 2)
        // The first ten seconds are the clip of task 4.9.
        assertEquals(20 * DeterminismProbe.RATE, clip.size)
    }

    @Test fun `the core computes transcendental functions only with StrictMath`() {
        // Math may differ by an ulp between platforms (intrinsics); StrictMath is fdlibm everywhere.
        val forbidden = Regex("""(?<![\w.])(sin|cos|tan|asin|acos|atan|atan2|exp|expm1|ln|ln1p|log|log10|log2|hypot|cbrt|sinh|cosh|tanh)\(|(?<!StrictMath)\.pow\(|(?<!Strict)Math\.(sin|cos|tan|exp|log|log10|pow|atan2|hypot|cbrt)\(""")
        val sources = File("src/main/kotlin/cz/garon/pulselane/core").listFiles { file -> file.extension == "kt" }.orEmpty()
        assertTrue("core sources not found from ${File(".").absolutePath}", sources.isNotEmpty())
        val offenders = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//")
                if (forbidden.containsMatchIn(code)) "${file.name}:${i + 1}: ${line.trim()}" else null
            }
        }
        assertTrue("Use StrictMath for these:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }
}
