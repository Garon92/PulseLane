package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Analysis v29: how much of a power rise dates its onset, by the rise's length. */
class RiseShareTest {
    @Test fun `a short rise is dated at a quarter and a long one at less, down to a tenth`() {
        assertEquals(.25, AttackTiming.riseShare(.005), 1e-12)
        assertEquals(.25, AttackTiming.riseShare(.015), 1e-12)
        assertEquals(.125, AttackTiming.riseShare(.030), 1e-12)
        assertEquals(.10, AttackTiming.riseShare(.0375), 1e-12)
        assertEquals(.10, AttackTiming.riseShare(.080), 1e-12)
        // The share never grows with the length.
        val shares = (1..100).map { AttackTiming.riseShare(it / 1000.0) }
        assert(shares.zipWithNext().all { (a, b) -> b <= a + 1e-15 })
    }
}
