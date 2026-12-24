package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class SyncOffsetsTest {
    private val bluetooth = SyncOffsets.bluetooth("a0:b1:c2:d3:e4:f5", "Buds")

    @Test fun `the old single calibration keeps drawing and judging as they were on every output`() {
        val offsets = SyncOffsets.fromEntries(emptyMap(), oldCalibrationMs = 40)
        for (output in listOf(SyncOffsets.SPEAKER, SyncOffsets.WIRED, bluetooth)) {
            assertEquals(.040, offsets.drawSeconds(output), 1e-12)
            assertEquals(.040, offsets.judgeSeconds(output), 1e-12)
        }
        assertEquals("without any calibration both are zero", 0.0, SyncOffsets.fromEntries(emptyMap(), null).judgeSeconds(SyncOffsets.SPEAKER), 0.0)
    }

    @Test fun `each output keeps its own audio offset and the others keep the fallback`() {
        val offsets = SyncOffsets.fromEntries(emptyMap(), 40).withAudio(bluetooth, 180).withAudio(SyncOffsets.SPEAKER, 10)
        assertEquals(.180, offsets.drawSeconds(bluetooth), 1e-12)
        assertEquals(.010, offsets.drawSeconds(SyncOffsets.SPEAKER), 1e-12)
        assertEquals(.040, offsets.drawSeconds(SyncOffsets.WIRED), 1e-12)
        assertEquals(.040, offsets.drawSeconds(SyncOffsets.bluetooth("11:22:33:44:55:66", "Buds")), 1e-12)
    }

    @Test fun `the largest judging offset covers every output, the fallback and the input offset`() {
        assertEquals(0.0, SyncOffsets.fromEntries(emptyMap(), null).maxJudgeSeconds(), 0.0)
        assertEquals(.040, SyncOffsets.fromEntries(emptyMap(), 40).maxJudgeSeconds(), 1e-12)
        val offsets = SyncOffsets.fromEntries(emptyMap(), 40).withAudio(bluetooth, 180).withAudio(SyncOffsets.SPEAKER, 10).withInput(30)
        assertEquals(.210, offsets.maxJudgeSeconds(), 1e-12)
        for (output in listOf(SyncOffsets.SPEAKER, SyncOffsets.WIRED, bluetooth, SyncOffsets.USB))
            assertTrue(offsets.judgeSeconds(output) <= offsets.maxJudgeSeconds() + 1e-12)
        // Outputs calibrated below the fallback leave the fallback as the largest; a negative input offset lowers it.
        assertEquals(.020, SyncOffsets.fromEntries(emptyMap(), 40).withAudio(SyncOffsets.SPEAKER, -100).withInput(-20).maxJudgeSeconds(), 1e-12)
        assertEquals(.500, SyncOffsets.fromEntries(emptyMap(), 0).withAudio(bluetooth, 250).withInput(250).maxJudgeSeconds(), 1e-12)
    }

    @Test fun `the shared input offset moves judging on every output but never drawing`() {
        val offsets = SyncOffsets.fromEntries(emptyMap(), 0).withAudio(bluetooth, 150).withInput(-20)
        assertEquals(.150, offsets.drawSeconds(bluetooth), 1e-12)
        assertEquals(.130, offsets.judgeSeconds(bluetooth), 1e-12)
        assertEquals(.000, offsets.drawSeconds(SyncOffsets.SPEAKER), 1e-12)
        assertEquals(-.020, offsets.judgeSeconds(SyncOffsets.SPEAKER), 1e-12)
    }

    @Test fun `values stay within the slider range`() {
        val offsets = SyncOffsets.fromEntries(mapOf(SyncOffsets.INPUT to 900), -900).withAudio(SyncOffsets.WIRED, 400)
        assertEquals(-SyncOffsets.LIMIT_MS, offsets.fallbackAudioMs)
        assertEquals(SyncOffsets.LIMIT_MS, offsets.inputMs)
        assertEquals(SyncOffsets.LIMIT_MS, offsets.audioMs(SyncOffsets.WIRED))
        assertThrows(IllegalArgumentException::class.java) { SyncOffsets(emptyMap(), 0, 251) }
    }

    @Test fun `stored entries come back the same and win over the old calibration`() {
        val offsets = SyncOffsets.fromEntries(emptyMap(), 30).withAudio(bluetooth, 120).withAudio(SyncOffsets.SPEAKER, -15).withInput(25)
        val stored = offsets.toEntries()
        assertEquals(offsets, SyncOffsets.fromEntries(stored, oldCalibrationMs = 99))
        assertEquals(30, stored[SyncOffsets.FALLBACK])
    }

    @Test fun `a Bluetooth output is known by its address, else its name`() {
        assertEquals("bluetooth:A0:B1:C2:D3:E4:F5", bluetooth)
        assertEquals("bluetooth:Buds", SyncOffsets.bluetooth("02:00:00:00:00:00", " Buds "))
        assertEquals("bluetooth:Buds", SyncOffsets.bluetooth("", "Buds"))
        assertEquals("bluetooth:unknown", SyncOffsets.bluetooth(null, " "))
    }
}
