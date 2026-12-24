package cz.garon.pulselane

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Task 8.8: a song remembers the link it was downloaded from, and the same link is not downloaded again. No network. */
@RunWith(AndroidJUnit4::class)
class KnownSourceInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext

    @Test fun aDownloadedSongKeepsItsLinkAndIsFoundByIt() = isolated { context, own ->
        val repository = SongRepository(context)
        val link = "https://www.youtube.com/watch?v=aB3_dE5-fG7"
        val song = DownloadedAudio(asset(File(own, "a/audio.m4a")), "Known", link).use { repository.importDownloaded(it) }
        assertEquals(link, song.source)
        assertEquals(song.id, repository.findBySource(link)?.id)
        assertNull(repository.findBySource("https://www.youtube.com/watch?v=01234567890"))
        val reloaded = SongRepository(context)
        assertEquals(link, reloaded.list().single().source)
        assertEquals(song.id, reloaded.findBySource(link)?.id)
        reloaded.deleteSong(song.id)
        assertNull("A deleted song is not found", SongRepository(context).findBySource(link))
    }

    @Test fun theSameAudioFromALinkStaysTheSongItAlreadyIsUntouched() = isolated { context, own ->
        val repository = SongRepository(context)
        val link = "https://www.youtube.com/watch?v=aB3_dE5-fG7"
        val fromFile = repository.importFile(asset(File(own, "file.m4a")), "From a file")
        assertNull(fromFile.source)
        val document = File(repository.audioFile(fromFile.id).parentFile, "song.json").readBytes()
        val again = DownloadedAudio(asset(File(own, "b/audio.m4a")), "Again", link).use { repository.importDownloaded(it) }
        assertEquals("The same audio stays one song", fromFile.id, again.id)
        // A song found again by its audio keeps its document as it was (SongCoverInstrumentedTest), so it learns no link.
        assertArrayEquals(document, File(repository.audioFile(fromFile.id).parentFile, "song.json").readBytes())
        assertNull(repository.findBySource(link))
    }

    @Test fun sharingAKnownLinkOpensTheSongWithoutDownloading() {
        val repository = SongRepository(target)
        val id = (1..11).map { "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_".random() }.joinToString("")
        val link = "https://www.youtube.com/watch?v=$id"
        val own = File(target.cacheDir, "known-${UUID.randomUUID()}").apply { check(mkdirs()) }
        var song: LibrarySong? = null
        try {
            song = DownloadedAudio(asset(File(own, "audio.m4a")), "Known link", link).use { repository.importDownloaded(it) }
            val downloads = File(target.cacheDir, "youtube-imports")
            val before = downloads.list().orEmpty().toSet()
            val start = state().revision
            ImportService.enqueueLink(target, "https://youtu.be/$id")
            val deadline = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < deadline && (state().running || state().revision <= start)) SystemClock.sleep(50)
            val finished = state()
            assertFalse("The service finished", finished.running)
            assertEquals("Tahle skladba už v knihovně je.", finished.message)
            assertEquals(song.id, finished.songId)
            assertEquals("Nothing was downloaded", before, downloads.list().orEmpty().toSet())
        } finally {
            song?.let { repository.deleteSong(it.id) }
            own.deleteRecursively()
        }
    }

    /**
     * A song that lost its audio cannot be read any more, so its link finds nothing and is downloaded again instead of
     * being refused (checked in the review of release J; it held already).
     */
    @Test fun aSongThatLostItsAudioIsNotFoundByItsLink() = isolated { context, own ->
        val repository = SongRepository(context)
        val link = "https://www.youtube.com/watch?v=aB3_dE5-fG7"
        val song = DownloadedAudio(asset(File(own, "a/audio.m4a")), "Known", link).use { repository.importDownloaded(it) }
        assertEquals(song.id, repository.findBySource(link)?.id)
        assertTrue(repository.audioFile(song.id).delete())
        assertNull(repository.findBySource(link))
        assertNull("…also by a library opened anew", SongRepository(context).findBySource(link))
    }

    /**
     * Review of release J: the song a link is known by is found before the link's turn comes. When it is deleted in
     * between, the import says so instead of reporting a song that is not there. No network: nothing is downloaded.
     */
    @Test fun aKnownSongDeletedBeforeItsTurnIsNotReportedReady() {
        val repository = SongRepository(target)
        val id = (1..11).map { "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_".random() }.joinToString("")
        val link = "https://www.youtube.com/watch?v=$id"
        val own = File(target.cacheDir, "known-${UUID.randomUUID()}").apply { check(mkdirs()) }
        var song: LibrarySong? = null
        var held = false
        try {
            song = DownloadedAudio(asset(File(own, "audio.m4a")), "Known link", link).use { repository.importDownloaded(it) }
            val start = state().revision
            // A game on screen: the link's turn waits at the gate after the song was found by it.
            PlayGate.hold(); held = true
            ImportService.enqueueLink(target, "https://youtu.be/$id")
            val found = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < found && !state().processing) SystemClock.sleep(50)
            assertTrue("The link's song was found and its turn came", state().processing)
            repository.deleteSong(song.id)
            song = null
            PlayGate.release(); held = false
            val deadline = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < deadline && (state().running || state().revision <= start)) SystemClock.sleep(50)
            val finished = state()
            assertFalse("The service finished", finished.running)
            assertEquals(target.getString(R.string.import_known_gone), finished.message)
            assertNull(finished.songId)
        } finally {
            if (held) PlayGate.release()
            song?.let { repository.deleteSong(it.id) }
            own.deleteRecursively()
        }
    }

    /**
     * A review of 30. 11. 2026: a batch counted a file the library already had as a new song, and said "Připraveno 3
     * skladeb". The summary now counts the new songs apart from those already there, in the right Czech form.
     */
    @Test fun aBatchOfFilesCountsOnlyItsNewSongs() {
        val repository = SongRepository(target)
        val nonce = UUID.randomUUID().toString().take(8)
        val own = File(target.cacheDir, "batch-$nonce").apply { check(mkdirs()) }
        val files = (0..4).map { File(own, "batch-$nonce-$it.wav").also { file -> writePulses(file, UUID.randomUUID()) } }
        try {
            repository.importFile(files[0], files[0].name)
            fun batch(vararg chosen: File): String {
                val start = state().revision
                ImportService.enqueueFiles(target, chosen.map { Uri.fromFile(it) })
                val deadline = SystemClock.elapsedRealtime() + 120_000
                while (SystemClock.elapsedRealtime() < deadline && (state().running || state().revision <= start)) SystemClock.sleep(50)
                return state().also { assertFalse("The service finished", it.running) }.message
            }
            assertEquals("Nové skladby: 2 · už v knihovně: 1.", batch(files[0], files[1], files[2]))
            assertEquals("Všechny tyhle skladby už v knihovně jsou.", batch(files[1], files[2]))
            assertEquals("Připraveny 2 skladby.", batch(files[3], files[4]))
            assertEquals("Each file once in the library", files.map { it.name }.toSet(),
                repository.list().map { it.title }.filter { it.startsWith("batch-$nonce-") }.toSet())
            assertEquals(5, repository.list().count { it.title.startsWith("batch-$nonce-") })
        } finally {
            repository.list().filter { it.title.startsWith("batch-$nonce-") }.forEach { repository.deleteSong(it.id) }
            own.deleteRecursively()
        }
    }

    /** Six seconds of unique quiet pulses from 0.6 s. */
    private fun writePulses(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val noise = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val t = index.toDouble() / rate
            val phase = (t - 0.6) % 0.5
            val pulse = if (t >= 0.6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
            bytes.putShort(((pulse + noise.nextDouble(-0.0005, 0.0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }

    private fun state(): ImportMonitor.State {
        var value: ImportMonitor.State? = null
        instrumentation.runOnMainSync { value = (target.applicationContext as PulseApplication).imports.state }
        return requireNotNull(value)
    }

    private fun asset(destination: File): File = destination.apply {
        parentFile?.mkdirs()
        instrumentation.context.assets.open("encoded-formats/aac-m4a.fixture").use { input -> outputStream().use(input::copyTo) }
    }

    private fun isolated(block: (Context, File) -> Unit) {
        val own = File(target.cacheDir, "source-test-${UUID.randomUUID()}").apply { check(mkdir()) }
        val files = File(own, "files").apply { check(mkdir()) }
        val cache = File(own, "cache").apply { check(mkdir()) }
        val context = object : ContextWrapper(target) {
            override fun getFilesDir() = files
            override fun getCacheDir() = cache
        }
        try { block(context, own) }
        finally { check(own.deleteRecursively()) }
    }
}
