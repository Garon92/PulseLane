package cz.garon.pulselane.lab

import cz.garon.pulselane.core.CanonicalPcm
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WavReaderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `stereo wav with extra chunks becomes the canonical mono stream`() {
        val samples = ShortArray(2 * 44100) { i -> ((i * 7919) % 65536 - 32768).toShort() }
        val path = wav(44100, 2, samples, extraChunk = true)
        val expected = CanonicalPcm(44100).apply {
            for (frame in 0 until samples.size / 2) add(samples[2 * frame] / 32768.0 / 2 + samples[2 * frame + 1] / 32768.0 / 2)
        }.finish()
        val actual = WavReader.canonical(path)
        assertEquals(CanonicalPcm.RATE, actual.size)
        assertEquals(expected.map { it.toRawBits() }, actual.map { it.toRawBits() })
    }

    @Test fun `unsupported or broken files are refused`() {
        val cases = listOf(
            wav(44100, 2, ShortArray(8), bits = 24),
            wav(44100, 2, ShortArray(8), format = 3),
            wav(7000, 1, ShortArray(8)),
            wav(44100, 2, ShortArray(0)),
            folder.newFile("plain.wav").toPath().also { Files.write(it, "RIFF\u0000\u0000\u0000\u0000AVI ".toByteArray()) },
        )
        for (path in cases) {
            try { WavReader.canonical(path); fail("Accepted $path") } catch (expected: IllegalArgumentException) {}
        }
    }

    private fun wav(rate: Int, channels: Int, samples: ShortArray, bits: Int = 16, format: Int = 1,
                    extraChunk: Boolean = false): Path {
        val body = ByteArrayOutputStream()
        fun chunk(id: String, data: ByteArray) {
            body.write(id.toByteArray(Charsets.US_ASCII))
            body.write(le32(data.size))
            body.write(data)
            if (data.size % 2 == 1) body.write(0)
        }
        if (extraChunk) chunk("LIST", "odd".toByteArray())
        chunk("fmt ", ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(format.toShort())
            .putShort(channels.toShort()).putInt(rate).putInt(rate * channels * bits / 8)
            .putShort((channels * bits / 8).toShort()).putShort(bits.toShort()).array())
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { data.putShort(it) }
        chunk("data", data.array())
        val file = folder.newFile().toPath()
        Files.write(file, "RIFF".toByteArray() + le32(4 + body.size()) + "WAVE".toByteArray() + body.toByteArray())
        return file
    }

    private fun le32(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
