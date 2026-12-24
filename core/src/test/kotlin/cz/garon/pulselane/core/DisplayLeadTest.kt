package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 8.5: the frame's lead from now to its expected presentation. */
class DisplayLeadTest {
    @Test fun `the lead is the time to presentation, never negative and at most fifty milliseconds`() {
        assertEquals(.020, DisplayLead.seconds(1_020_000_000, 1_000_000_000), 1e-12)
        assertEquals(0.0, DisplayLead.seconds(990_000_000, 1_000_000_000), 0.0)
        assertEquals(DisplayLead.MAX_SECONDS, DisplayLead.seconds(1_200_000_000, 1_000_000_000), 0.0)
    }

    @Test fun `without an estimate a frame is shown two refresh periods after its time`() {
        assertEquals(1_000_000_000L + 33_333_333L, DisplayLead.shownNanos(1_000_000_000, 60f))
        assertEquals(1_000_000_000L + 16_666_666L, DisplayLead.shownNanos(1_000_000_000, 120f))
        // An unknown or implausible rate counts as 60 Hz.
        assertEquals(1_000_000_000L + 33_333_333L, DisplayLead.shownNanos(1_000_000_000, 0f))
        assertEquals(1_000_000_000L + 33_333_333L, DisplayLead.shownNanos(1_000_000_000, Float.NaN))
    }
}
