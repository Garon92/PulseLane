package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class CalibrationHintTest {
    private fun errors(ms: Double, count: Int = 30) = List(count) { ms / 1000 }

    @Test fun `too few touches or a centred player get no suggestion`() {
        assertNull(CalibrationHint.suggest(errors(40.0, CalibrationHint.MIN_SAMPLES - 1), 0))
        assertNull(CalibrationHint.suggest(errors(10.0), 0))
        assertNull(CalibrationHint.suggest(errors(-9.6), 0))
    }

    @Test fun `late and early habits move the calibration by the median`() {
        val late = requireNotNull(CalibrationHint.suggest(errors(25.0), 0))
        assertEquals(CalibrationHint.Suggestion(25, 25), late)
        assertEquals("Hraješ průměrně o 25 ms později. Posunout hodnocení dotyků?", late.text)
        val early = requireNotNull(CalibrationHint.suggest(errors(-18.0), 30))
        assertEquals(CalibrationHint.Suggestion(-18, 12), early)
        assertEquals("Hraješ průměrně o 18 ms dříve. Posunout hodnocení dotyků?", early.text)
    }

    @Test fun `the median ignores a few wild touches`() {
        val mostly = errors(20.0, 27) + listOf(.090, .095, -.100, Double.NaN)
        assertEquals(20, requireNotNull(CalibrationHint.suggest(mostly, 0)).medianMs)
        val even = List(12) { .014 } + List(12) { .018 }
        assertEquals(16, requireNotNull(CalibrationHint.suggest(even, 0)).medianMs)
    }

    @Test fun `the suggestion stays on the slider`() {
        assertEquals(250, requireNotNull(CalibrationHint.suggest(errors(30.0), 240)).calibrationMs)
        assertNull(CalibrationHint.suggest(errors(30.0), 250))
        assertEquals(-250, requireNotNull(CalibrationHint.suggest(errors(-40.0), -220)).calibrationMs)
    }
}
