package cz.garon.pulselane

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SpotifyLink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.8: each version the Spotify search finds shows its preview, channel and length. Offline: the search and the
 * previews are fakes, nothing is downloaded. Saves files/version-picker.png.
 */
@RunWith(AndroidJUnit4::class)
class VersionPickerInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun searchResultsCarryTheChannelAndAPreviewAddress() {
        val entries = JSONArray()
            .put(JSONObject().put("id", "aB3_dE5-fG7").put("title", "Distant Hour").put("duration", 245.0).put("channel", "Ada Novak\u0007"))
            .put(JSONObject().put("id", "01234567890").put("title", "Distant Hour (cover)").put("duration", 230.0).put("uploader", "x".repeat(200)))
            .put(JSONObject().put("id", "zZ_9-zZ_9-z").put("title", "No channel").put("duration", 200.0).put("channel", "  "))
        val results = EmbeddedAudioDownloader.parseSearchResults(JSONObject().put("entries", entries))
        assertEquals(listOf("Ada Novak", "x".repeat(80), null), results.map { it.channel })
        assertEquals("https://i.ytimg.com/vi/aB3_dE5-fG7/mqdefault.jpg", EmbeddedAudioDownloader.previewUrl("aB3_dE5-fG7"))
        assertNull(EmbeddedAudioDownloader.previewUrl("not an id"))
    }

    @Test fun eachVersionShowsItsPreviewChannelAndLength() {
        val reference = requireNotNull(SpotifyLink.parseOrNull("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl"))
        val found = listOf(
            YouTubeSearchResult("aB3_dE5-fG7", "Ada Novak - Distant Hour (Official Video)", 245.0, null, "Ada Novak"),
            YouTubeSearchResult("01234567890", "Distant Hour (Live at the Roundhouse)", 301.0, null, null),
        )
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { a ->
                val menu = menu(a)
                menu.search = { _, _ -> found }
                menu.previews = { id, _ -> if (id == "aB3_dE5-fG7") Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) } else null }
                menu.showSpotify(reference, "Ada Novak Distant Hour", searchOnOpen = true)
            }
            await(screen) { a -> cards(a)?.let { it.size == 2 && preview(it[0]).drawable != null } == true }
            screen.onActivity { a ->
                val cards = requireNotNull(cards(a))
                val first = texts(cards[0])
                assertEquals("Ada Novak - Distant Hour (Official Video)", first[0])
                assertEquals("Ada Novak · YouTube · 4:05 · Klepnutím připravit", first[1])
                assertEquals("No channel, no gap", "YouTube · 5:01 · Klepnutím připravit", texts(cards[1])[1])
                assertTrue(cards[0].contentDescription.contains("Ada Novak · YouTube · 4:05"))
                assertNull("A missing preview keeps the plain frame", preview(cards[1]).drawable)
                assertTrue("The preview is not read out", preview(cards[0]).importantForAccessibility == android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO)
                val density = a.resources.displayMetrics.density
                for (card in cards) assertTrue("Touch target ${card.height}", card.height >= 48 * density)
            }
            SystemClock.sleep(300)
            val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try { File(instrumentation.targetContext.filesDir, "version-picker.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
            screen.onActivity { a -> menu(a).hide() }
        }
    }

    private fun cards(a: MainActivity): List<LinearLayout>? {
        val results = dialog(a)?.findViewById<LinearLayout>(R.id.spotify_results) ?: return null
        return (0 until results.childCount).map { results.getChildAt(it) as LinearLayout }
    }

    private fun preview(card: LinearLayout): ImageView = card.findViewById(R.id.spotify_preview)

    private fun texts(card: LinearLayout): List<String> {
        val column = card.getChildAt(1) as LinearLayout
        return (0 until column.childCount).map { (column.getChildAt(it) as TextView).text.toString() }
    }

    private fun await(screen: ActivityScenario<MainActivity>, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            screen.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        }
        fail("The picker did not show the versions")
    }

    private fun menu(activity: MainActivity): ImportMenu = MainActivity::class.java.getDeclaredField("importMenu")
        .apply { isAccessible = true }.get(activity) as ImportMenu

    private fun dialog(activity: MainActivity): Dialog? = ImportMenu::class.java.getDeclaredField("dialog")
        .apply { isAccessible = true }.get(menu(activity)) as? Dialog
}
