package cz.garon.pulselane

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SourceLink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedImportInstrumentedTest {
    private val uri = Uri.parse("content://${SharedAudioFixtureProvider.AUTHORITY}/intent/31")
    private val other = Uri.parse("content://${SharedAudioFixtureProvider.AUTHORITY}/intent/47")

    @Test fun androidIcuInitializesParserAndKeepsUnicodeSpaceBoundaries() {
        val canonical = "https://www.youtube.com/watch?v=aB3_dE5-fG7"
        for (space in listOf("\u00a0", "\u2003", "\u202f", "\u2028", "\u2029")) {
            for (url in listOf("https://youtu.be/aB3_dE5-fG7", "youtu.be/aB3_dE5-fG7")) {
                assertEquals(canonical, SourceLink.parse("Skladba${space}$url${space}sdílená z YouTube").canonicalUrl)
            }
            rejected { SourceLink.parse("$canonical${space}https://youtu.be/ZyX987_-abc") }
            rejected { SourceLink.parse("$canonical${space}www.example.org.") }
        }
    }

    @Test fun implicitTextAudioAndMediaSharesResolveToTheLibrary() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for ((action, mime) in listOf(Intent.ACTION_SEND to "text/plain", Intent.ACTION_SEND to "audio/wav",
            Intent.ACTION_SEND to "media/mp4", Intent.ACTION_SEND_MULTIPLE to "audio/*", Intent.ACTION_SEND_MULTIPLE to "media/*")) {
            val intent = Intent(action).setType(mime).setPackage(context.packageName)
            val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            assertEquals("$action $mime", MainActivity::class.java.name, resolved?.activityInfo?.name)
        }
    }

    @Test fun sendTextAndTextClipProduceOnlyCanonicalSingleVideo() {
        val url = "https://www.youtube.com/watch?v=aB3_dE5-fG7"
        assertEquals(SharedImport.Link(url), SharedImport.read(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Název skladby\nhttps://youtu.be/aB3_dE5-fG7?si=tracking")))
        assertEquals(SharedImport.Link(url), SharedImport.read(Intent(Intent.ACTION_SEND).setType("text/plain")
            .apply { clipData = ClipData.newPlainText("YouTube", url) }))
        assertNull(SharedImport.read(Intent(Intent.ACTION_MAIN)))
        assertNull(SharedImport.read(Intent(Intent.ACTION_VIEW, Uri.parse(url))))
    }

    @Test fun audioAndMediaMimeUseTheActualContentUriEvenWhenTextIsPresent() {
        for (mime in listOf("audio/wav", "audio/mpeg", "media/mp4", "application/ogg")) {
            val source = SharedImport.read(Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, "Název souboru"))
            assertEquals(SharedImport.Files(listOf(uri)), source)
        }
        assertEquals(SharedImport.Files(listOf(uri)), SharedImport.read(Intent(Intent.ACTION_SEND).setType("media/*")
            .apply { clipData = ClipData.newRawUri("audio", uri) }))
    }

    @Test fun streamAndClipDataDeduplicateInFirstSeenOrder() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("audio/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri, other, uri)).apply {
                clipData = ClipData.newRawUri("audio", other).apply { addItem(ClipData.Item(uri)) }
            }
        assertEquals(SharedImport.Files(listOf(uri, other)), SharedImport.read(intent))
        assertEquals(SharedImport.Files(listOf(uri)), SharedImport.read(Intent(Intent.ACTION_SEND)
            .putExtra(Intent.EXTRA_STREAM, uri).apply { clipData = ClipData.newRawUri("audio", uri) }))
    }

    @Test fun malformedUnknownSpotifyAndNonContentSharesNeverBecomeJobs() {
        for (intent in listOf(
            Intent(Intent.ACTION_SEND),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://youtube.com.evil.test/watch?v=aB3_dE5-fG7"),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://open.spotify.com/track/reference"),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://youtu.be/aB3_dE5-fG7 https://youtu.be/ZyX987_-abc"),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///sdcard/song.mp3")),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse("https://example.org/song.mp3"))
        )) rejected { SharedImport.read(intent) }
    }

    @Test fun sharedIntentAndPublicQueueEnforceTheMaximumBeforeStartingAService() {
        val uris = (1..ImportService.MAX_QUEUE).map { Uri.parse("content://${SharedAudioFixtureProvider.AUTHORITY}/limit/$it") }
        assertEquals(SharedImport.Files(uris), SharedImport.read(Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))))
        val tooMany = uris + Uri.parse("content://${SharedAudioFixtureProvider.AUTHORITY}/limit/99")
        rejected { SharedImport.read(Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(tooMany))) }
        rejected { SharedImport.read(Intent(Intent.ACTION_SEND).apply {
            clipData = ClipData.newRawUri("audio", uris.first()).apply {
                tooMany.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        }) }
        val context = RecordingContext(InstrumentationRegistry.getInstrumentation().targetContext)
        rejected { ImportService.enqueueFiles(context, tooMany) }
        rejected { ImportService.enqueueFiles(context, emptyList()) }
        rejected { ImportService.enqueueLink(context, "https://example.org/music.mp3") }
        assertTrue(context.started.isEmpty())
        ImportService.enqueueFiles(context, uris)
        assertEquals(1, context.started.size)
        assertEquals(ImportService.MAX_QUEUE, context.started.single().clipData!!.itemCount)
    }

    @Test fun publicQueueTransfersUniqueUrisAndReadPermissionToTheServiceIntent() {
        val context = RecordingContext(InstrumentationRegistry.getInstrumentation().targetContext)
        ImportService.enqueueFiles(context, listOf(uri, other, uri))
        val started = context.started.single()
        assertEquals(ImportService::class.java.name, started.component!!.className)
        assertTrue(started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(listOf(uri, other), (0 until started.clipData!!.itemCount).map { started.clipData!!.getItemAt(it).uri })
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val started = mutableListOf<Intent>()
        override fun startForegroundService(service: Intent): ComponentName {
            started += service
            return requireNotNull(service.component)
        }
    }

    private fun rejected(block: () -> Unit) {
        try { block(); fail("Malformed or excessive shared input must be rejected") }
        catch (error: IllegalArgumentException) { assertFalse(error.message.isNullOrBlank()) }
    }
}
