package cz.garon.pulselane.lab

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SingleChartTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `file names become corpus compatible song ids`() {
        assertEquals("zluty-kun", SingleChart.songId("zluty-kun-0123456789ab.wav"))
        assertEquals("maj", SingleChart.songId("Máj.mp3"))
        assertEquals("papir-live-2024", SingleChart.songId("Papír (Live) 2024.f32"))
        assertEquals("song", SingleChart.songId("!!!.wav"))
        assertEquals("no-extension", SingleChart.songId("No extension"))
    }

    @Test fun `raw float32 pcm keeps every sample bit`() {
        val samples = floatArrayOf(0f, -0f, 1f, -1f, 1e-30f, Float.MIN_VALUE, .123456789f, -.75f)
        val file = folder.root.toPath().resolve("nested/pcm.f32")
        PcmFiles.writeF32(file, samples)
        assertEquals(samples.size * 4L, Files.size(file))
        assertEquals(samples.map { it.toRawBits() }, PcmFiles.readF32(file, 11025).map { it.toRawBits() })
    }

    @Test fun `broken raw pcm is refused`() {
        val odd = folder.newFile("odd.f32").toPath().also { Files.write(it, ByteArray(6)) }
        val empty = folder.newFile("empty.f32").toPath()
        for (path in listOf(odd, empty)) {
            try { PcmFiles.readF32(path, 11025); fail("Accepted $path") } catch (expected: IllegalArgumentException) {}
        }
        val long = folder.newFile("long.f32").toPath().also { Files.write(it, ByteArray(4 * (600 * 1000 + 1))) }
        try { PcmFiles.readF32(long, 1000); fail("Accepted audio over ten minutes at 1000 Hz") }
        catch (expected: IllegalArgumentException) {}
    }
}
