package cz.garon.pulselane

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.TapGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Real Android decode/import/artwork/persistence in isolated files and cache roots; no playback/network. */
@RunWith(AndroidJUnit4::class)
class SongCoverInstrumentedTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun downloadedCoverIsPublishedWithAudioAndRemovedWithDiskMemoryAndRecords() = isolated { context, own ->
        val downloads = File(own, "downloads").apply { check(mkdir()) }
        val audio = asset(File(downloads, "audio.m4a"))
        val cover = File(downloads, "thumbnail.png").apply { writeBytes(image(Color.RED)) }
        val sibling = File(own, "unrelated").apply { writeText("keep") }
        val repository = SongRepository(context)
        lateinit var song: LibrarySong
        DownloadedAudio(audio, "Cover publication", "https://www.youtube.com/watch?v=aB3_dE5-fG7", cover).use {
            song = repository.importDownloaded(it)
            assertEquals(Difficulty.entries.toSet(), song.charts.keys)
            assertTrue(song.charts.values.all { it.notes.isNotEmpty() })
            val directory = repository.audioFile(song.id).parentFile!!
            assertEquals(setOf("audio.source", AnalysisStore.FILE_NAME, "song.json", SongCover.FILE_NAME), directory.list()!!.toSet())
            assertArrayEquals(audio.readBytes(), repository.audioFile(song.id).readBytes())
            verifyRed(File(directory, SongCover.FILE_NAME))
            assertTrue("Caller still owns the download during import", downloads.isDirectory)
        }
        assertFalse("Owner closes original audio and thumbnail together", downloads.exists())
        val source = repository.audioFile(song.id)
        val store = SleeveStore(context)
        val sleeve = store.read(song, source)
        assertNotNull("Downloaded image preferred to generated fallback", sleeve.cover)
        verifyRed(requireNotNull(sleeve.cover))
        assertNotNull(store.warm(sleeve))
        assertNotNull(store.cached(sleeve))
        val chart = song.charts.getValue(Difficulty.NORMAL)
        assertTrue(ScoreStore(context).save(chart, TapGame(chart).finish()))
        assertNotNull(ScoreStore(context).best(chart))
        // AtomicFile debris from an interrupted prior cache/record write is also owned by this song.
        for (path in listOf(requireNotNull(sleeve.cover), File(context.cacheDir, "sleeves-v1/${song.id}.json"),
            File(context.filesDir, "records/${ScoreStore.identity(chart)}.json"))) {
            File(path.path + ".new").writeText("partial")
            File(path.path + ".bak").writeBytes(path.readBytes())
        }
        repository.deleteSong(song.id)
        assertTrue(repository.list().isEmpty())
        assertTrue(File(context.filesDir, "songs").list()!!.isEmpty())
        assertTrue(File(context.filesDir, "records").list()!!.isEmpty())
        assertTrue(File(context.cacheDir, "sleeves-v1").list()!!.isEmpty())
        assertNull("Delete invalidates the in-memory bitmap as well", store.cached(sleeve))
        assertNull(store.warm(sleeve))
        assertNull("Stale reader cannot resurrect deleted cache", store.read(song, source).cover)
        assertTrue(File(context.cacheDir, "sleeves-v1").list()!!.isEmpty())
        assertEquals("keep", sibling.readText())
    }

    @Test fun duplicateAddsOnlyMissingCoverAndPreservesIdentityAudioChartsAndRecords() = isolated { context, own ->
        val audio = asset(File(own, "audio.m4a"))
        val repository = SongRepository(context)
        val song = repository.importFile(audio, "Original title")
        val directory = repository.audioFile(song.id).parentFile!!
        val originalAudio = repository.audioFile(song.id).readBytes()
        val originalDocument = File(directory, "song.json").readBytes()
        val chart = song.charts.getValue(Difficulty.HARD)
        ScoreStore(context).save(chart, TapGame(chart).finish())
        val record = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")
        val originalRecord = record.readBytes()
        val sleeves = SleeveStore(context)
        assertNull(sleeves.read(song, repository.audioFile(song.id)).cover)
        val red = File(own, "red.png").apply { writeBytes(image(Color.RED)) }
        val blue = File(own, "blue.png").apply { writeBytes(image(Color.BLUE)) }
        val first = repository.importDownloaded(DownloadedAudio(audio, "Different incoming title", "test", red))
        assertEquals(song.id, first.id)
        val added = File(directory, SongCover.FILE_NAME)
        verifyRed(added)
        val bytes = added.readBytes()
        assertNotNull(sleeves.warm(sleeves.read(first, repository.audioFile(song.id))))
        assertEquals(song.id, repository.importDownloaded(DownloadedAudio(audio, "Again", "test", blue)).id)
        assertEquals(1, repository.list().size)
        assertArrayEquals(bytes, added.readBytes())
        assertArrayEquals(originalAudio, repository.audioFile(song.id).readBytes())
        assertArrayEquals(originalDocument, File(directory, "song.json").readBytes())
        assertArrayEquals(originalRecord, record.readBytes())
        assertEquals(setOf(song.id), File(context.filesDir, "songs").list()!!.toSet())
        repository.deleteSong(song.id)
    }

    @Test fun corruptCoverDoesNotRejectAudioAndCancellationNeverPublishesCoverOrSong() = isolated { context, own ->
        val audio = asset(File(own, "audio.m4a"))
        val repository = SongRepository(context)
        val bad = File(own, "bad.jpg").apply { writeText("not an image") }
        val song = repository.importDownloaded(DownloadedAudio(audio, "Bad optional cover", "test", bad))
        assertTrue(song.charts.values.all { it.notes.isNotEmpty() })
        assertFalse(File(repository.audioFile(song.id).parentFile, SongCover.FILE_NAME).exists())
        repository.deleteSong(song.id)
        val good = File(own, "good.png").apply { writeBytes(image(Color.RED)) }
        val cancelled = AtomicBoolean(false)
        var observedStagedCover = false
        try {
            repository.importDownloaded(DownloadedAudio(audio, "Cancelled", "test", good), cancelled::get) { message ->
                if (message.startsWith("Vytvářím")) {
                    val staging = File(context.filesDir, "songs").listFiles()!!.single()
                    assertTrue(staging.name.startsWith(".import-"))
                    assertTrue(File(staging, SongCover.FILE_NAME).isFile)
                    repository.cleanupDeleted()
                    assertTrue("Cleanup does not remove an active import owner", staging.exists())
                    observedStagedCover = true
                    cancelled.set(true)
                }
            }
            fail("Expected cancellation before publication")
        } catch (_: CancellationException) { /* Caller-owned input stays until caller closes it. */ }
        assertTrue(observedStagedCover)
        assertTrue(repository.list().isEmpty())
        assertTrue(File(context.filesDir, "songs").list()!!.isEmpty())
        assertTrue(audio.exists() && good.exists())
        val abandoned = File(context.filesDir, "songs/.import-${UUID.randomUUID()}").apply { check(mkdir()) }
        File(abandoned, SongCover.FILE_NAME).writeBytes(good.readBytes())
        File(abandoned, "audio.source").writeText("abandoned")
        repository.cleanupDeleted()
        assertFalse(abandoned.exists())
    }

    @Test fun artworkAndSearchMetadataRejectUnboundedOrUntrustedInputs() {
        assertNull(SongCover.normalize(ByteArray(SongCover.MAX_INPUT_BYTES + 1)))
        assertNull(SongCover.normalize("not an image".toByteArray()))
        assertNull(SongCover.normalize(image(Color.RED, 4097, 1)))
        val oddSize = requireNotNull(SongCover.normalize(image(Color.RED, 1921, 17)))
        val oddBitmap = requireNotNull(BitmapFactory.decodeByteArray(oddSize, 0, oddSize.size))
        try { assertTrue("Odd decoded edges stay inside the exact cap", maxOf(oddBitmap.width, oddBitmap.height) <= SongCover.MAX_EDGE) }
        finally { oddBitmap.recycle() }
        assertThrows(CancellationException::class.java) { SongCover.normalize(image(Color.RED)) { true } }
        val id = "aB3_dE5-fG7"
        val good = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        assertEquals(good, EmbeddedAudioDownloader.trustedThumbnailUrl(good, id))
        for (bad in listOf("http://i.ytimg.com/vi/$id/hqdefault.jpg", "https://i.ytimg.com.evil.test/vi/$id/hqdefault.jpg",
            "https://user@i.ytimg.com/vi/$id/hqdefault.jpg", "https://i.ytimg.com:443/vi/$id/hqdefault.jpg",
            "https://i.ytimg.com/vi/___________/hqdefault.jpg", "https://example.org/a.jpg", "file:///image.jpg"))
            assertNull(bad, EmbeddedAudioDownloader.trustedThumbnailUrl(bad, id))
        fun entry(video: String, duration: Double) = JSONObject().put("id", video).put("title", "Title\u0000clean")
            .put("duration", duration).put("thumbnail", good)
        val entries = JSONArray().put(entry(id, 180.0)).put(entry("___________", 601.0))
            .put(entry("-----------", 30.0).put("is_live", true)).put(entry("invalid", 10.0))
            .put(entry("01234567890", 200.0).put("thumbnail", "https://evil.test/image.jpg"))
            .put(entry("zzzzzzzzzzz", 40.0))
        val results = EmbeddedAudioDownloader.parseSearchResults(JSONObject().put("entries", entries))
        assertEquals(listOf(id, "01234567890"), results.map { it.videoId })
        assertEquals("Titleclean", results.first().title)
        assertEquals(good, results.first().thumbnailUrl)
        assertNull(results.last().thumbnailUrl)
    }

    /** Task 8.8: a cover from the song's own tags has the same bounds as a downloaded one, on Android's real tag reader. */
    @Test fun tagArtworkIsBoundedLikeADownloadedCover() = isolated { context, own ->
        assertNull(SongCover.decode(ByteArray(SongCover.MAX_TAG_BYTES + 1), SleeveStore.SLEEVE_EDGE, SongCover.MAX_TAG_BYTES))
        assertNull(SongCover.decode("not an image".toByteArray(), SleeveStore.SLEEVE_EDGE, SongCover.MAX_TAG_BYTES))
        val store = SleeveStore(context)
        fun sleeve(name: String, picture: ByteArray?): SongSleeve {
            val directory = File(own, name).apply { check(mkdir()) }
            val audio = File(directory, "original.flac").apply { writeBytes(flac(picture)) }
            return store.read(LibrarySong(UUID.randomUUID().toString(), "$name.flac", 0L, emptyMap(), false, name), audio)
        }
        fun fallbackHue(name: String) = Math.floorMod(name.hashCode(), 360)
        assertNull(sleeve("plain", null).cover)
        val normal = sleeve("normal", image(Color.RED, 1600, 900))
        val cover = requireNotNull(normal.cover) { "A normal tag picture becomes the cover" }
        val bitmap = requireNotNull(BitmapFactory.decodeFile(cover.path))
        try {
            assertTrue(maxOf(bitmap.width, bitmap.height) <= SleeveStore.SLEEVE_EDGE)
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            assertTrue(Color.red(pixel) > 240 && Color.green(pixel) < 15 && Color.blue(pixel) < 15)
        } finally { bitmap.recycle() }
        assertEquals(0, normal.hue)
        // Too wide for the bound, and a header that claims 25 megapixels: no cover, the song keeps its own colour.
        for ((name, picture) in listOf("wide" to image(Color.RED, SongCover.MAX_SOURCE_EDGE + 1, 8),
            "huge" to claimed(image(Color.RED, 64, 64), 5000, 5000))) {
            val skipped = sleeve(name, picture)
            assertNull(name, skipped.cover)
            assertEquals(name, fallbackHue(name), skipped.hue)
        }
    }

    /** The FLAC fixture, with an optional front-cover PICTURE block right after STREAMINFO. */
    private fun flac(picture: ByteArray?): ByteArray {
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets.open("encoded-formats/flac.fixture").use { it.readBytes() }
        check(String(fixture, 0, 4, Charsets.US_ASCII) == "fLaC" && fixture[4].toInt() == 0) // STREAMINFO, not the last block
        if (picture == null) return fixture
        val end = 8 + java.nio.ByteBuffer.wrap(fixture, 4, 4).int
        val mime = "image/png".toByteArray(Charsets.US_ASCII)
        val body = java.nio.ByteBuffer.allocate(32 + mime.size + picture.size)
            .putInt(3).putInt(mime.size).put(mime).putInt(0) // front cover, MIME, empty description
            .putInt(0).putInt(0).putInt(0).putInt(0) // width, height, depth and colours left unknown
            .putInt(picture.size).put(picture).array()
        check(body.size < 1 shl 24)
        val header = java.nio.ByteBuffer.allocate(4).putInt(6 shl 24 or body.size).array()
        return fixture.copyOfRange(0, end) + header + body + fixture.copyOfRange(end, fixture.size)
    }

    /** A real PNG whose header claims other dimensions, as a broken or hostile tag picture can. */
    private fun claimed(png: ByteArray, width: Int, height: Int): ByteArray = png.copyOf().also {
        check(String(it, 12, 4, Charsets.US_ASCII) == "IHDR")
        java.nio.ByteBuffer.wrap(it, 16, 8).putInt(width).putInt(height)
        val crc = java.util.zip.CRC32().apply { update(it, 12, 17) }.value
        java.nio.ByteBuffer.wrap(it, 29, 4).putInt(crc.toInt())
    }

    private fun asset(destination: File): File = destination.apply {
        InstrumentationRegistry.getInstrumentation().context.assets.open("encoded-formats/aac-m4a.fixture").use { input ->
            outputStream().use(input::copyTo)
        }
    }

    private fun image(color: Int, width: Int = 320, height: Int = 180): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun verifyRed(file: File) {
        assertTrue(file.length() in 1..SongCover.MAX_STORED_BYTES.toLong())
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path))
        try {
            assertTrue(bitmap.width <= SongCover.MAX_EDGE && bitmap.height <= SongCover.MAX_EDGE)
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            assertTrue(Color.red(pixel) > 240 && Color.green(pixel) < 15 && Color.blue(pixel) < 15)
        } finally { bitmap.recycle() }
    }

    private fun isolated(block: (Context, File) -> Unit) {
        val own = File(target.cacheDir, "cover-test-${UUID.randomUUID()}").apply { check(mkdir()) }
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
