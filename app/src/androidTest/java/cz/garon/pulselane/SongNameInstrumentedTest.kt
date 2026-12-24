package cz.garon.pulselane

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Task 8.8: the title and artist a shared Spotify link named reach the library and the song's sleeve; no network. */
@RunWith(AndroidJUnit4::class)
class SongNameInstrumentedTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val video = "Ada Novak - Distant Hour (Official Video) [4K]"

    @Test fun aSharedNameIsSavedReloadedAndShownInsteadOfTheVideoTitle() = isolated { context, own ->
        val repository = SongRepository(context)
        val downloads = File(own, "downloads").apply { check(mkdir()) }
        val song = DownloadedAudio(asset(File(downloads, "audio.m4a")), video, "https://www.youtube.com/watch?v=aB3_dE5-fG7")
            .named(SongName("Distant Hour", "Ada Novak")).use { repository.importDownloaded(it) }
        assertEquals("Distant Hour", song.title)
        assertEquals("Ada Novak", song.artist)
        val document = JSONObject(File(repository.audioFile(song.id).parentFile, "song.json").readText())
        assertEquals("Distant Hour", document.getString("title"))
        assertEquals("Ada Novak", document.getString("artist"))
        // A new repository reads the name back; the sleeve shows it, not the split video title or the audio's own tags.
        val reloaded = SongRepository(context).list().single()
        assertEquals("Ada Novak", reloaded.artist)
        assertEquals("Distant Hour", reloaded.title)
        val sleeve = SleeveStore(context).read(reloaded, repository.audioFile(reloaded.id))
        assertEquals("Distant Hour", sleeve.title)
        assertEquals("Ada Novak", sleeve.artist)
        // The cached sleeve keeps it too.
        assertEquals(sleeve, SleeveStore(context).read(reloaded, repository.audioFile(reloaded.id)))
    }

    @Test fun withoutANameTheVideoTitleStaysAsBefore() = isolated { context, own ->
        val repository = SongRepository(context)
        val downloads = File(own, "downloads").apply { check(mkdir()) }
        val song = DownloadedAudio(asset(File(downloads, "audio.m4a")), video, "https://www.youtube.com/watch?v=aB3_dE5-fG7")
            .named(null).use { repository.importDownloaded(it) }
        assertEquals(video, song.title)
        assertNull(song.artist)
        assertFalse(JSONObject(File(repository.audioFile(song.id).parentFile, "song.json").readText()).has("artist"))
        assertNull(SongRepository(context).list().single().artist)
    }

    @Test fun aLinkIntentCarriesTheNameOnlyWhole() {
        val link = "https://youtu.be/aB3_dE5-fG7"
        val named = ImportService.linkIntent(target, link, SongName("Distant Hour", "Ada Novak"))
        assertEquals(SongName("Distant Hour", "Ada Novak"), ImportService.nameOf(named))
        assertNull(ImportService.nameOf(ImportService.linkIntent(target, link)))
        assertNull(SongName.of("Distant Hour", "  "))
        assertNull(SongName.of(null, "Ada Novak"))
        assertEquals(SongName("Distant Hour", "Ada Novak"), SongName.of("  Distant Hour ", " Ada Novak"))
        assertEquals(180, SongName.of("x".repeat(400), "y")!!.title.length)
    }

    @Test fun theVersionPickerNamesOnlySpotifysOwnSearch() {
        val track = SpotifyTrack("Distant Hour", "Ada Novak")
        assertEquals(SongName("Distant Hour", "Ada Novak"), ImportMenu.nameFor(track.query, track))
        assertEquals(SongName("Distant Hour", "Ada Novak"), ImportMenu.nameFor("  ${track.query} ", track))
        assertNull("An edited search may be another song", ImportMenu.nameFor("Ada Novak Distant Hour live", track))
        assertNull(ImportMenu.nameFor(track.query, null))
    }

    private fun asset(destination: File): File = destination.apply {
        InstrumentationRegistry.getInstrumentation().context.assets.open("encoded-formats/aac-m4a.fixture").use { input ->
            outputStream().use(input::copyTo)
        }
    }

    private fun isolated(block: (Context, File) -> Unit) {
        val own = File(target.cacheDir, "name-test-${UUID.randomUUID()}").apply { check(mkdir()) }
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
