package cz.garon.pulselane

import android.content.ClipData
import android.content.Intent
import android.app.Dialog
import android.os.Bundle
import android.os.SystemClock
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SourceLink
import cz.garon.pulselane.core.SpotifyLink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Reference and public metadata only. Never downloads audio or instantiates a song repository. */
@RunWith(AndroidJUnit4::class)
class SpotifyImportInstrumentedTest {
    private val trackId = "11dFghVXANMlKmJXsNCbNl"
    private val canonical = "https://open.spotify.com/track/$trackId"

    @Test fun androidIcuSharedSpotifyTextAndClipStayReferences() {
        for (space in listOf("\u00a0", "\u2003", "\u202f", "\u2028", "\u2029")) {
            for (url in listOf("$canonical?si=ignored", "https://open.spotify.com/intl-cs/track/$trackId", "spotify:track:$trackId")) {
                val shared = "Poslechni si skladbu${space}$url${space}Spotify"
                val intents = listOf(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shared),
                    Intent(Intent.ACTION_SEND).setType("text/plain").apply { clipData = ClipData.newPlainText("Spotify", shared) }
                )
                for (intent in intents) {
                    val value = SharedImport.read(intent)
                    assertTrue("A Spotify identity is a reference, not playable audio", value is SharedImport.Spotify)
                    value as SharedImport.Spotify
                    assertEquals(trackId, value.reference.trackId)
                    assertEquals(canonical, value.reference.url)
                }
            }
            rejected { SharedImport.read(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "$canonical${space}https://youtu.be/YE7VzlLtp-4")) }
        }
        val short = SharedImport.read(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://spotify.link/AbCd123?si=tracking")) as SharedImport.Spotify
        assertNull(short.reference.trackId)
        assertEquals("https://spotify.link/AbCd123", short.reference.url)
        for (invalid in listOf("https://open.spotify.com/album/$trackId", "https://open.spotify.com/playlist/$trackId",
            "https://open.spotify.com.evil.test/track/$trackId", "https://user@open.spotify.com/track/$trackId")) {
            rejected { SharedImport.read(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, invalid)) }
        }
    }

    @Test fun quotedMetadataPreservesLiteralSignsAndDecodesEntitiesOnce() {
        val html = """
            <html><head>
            <META data-extra='unrelated' CONTENT='Night > Day &amp; &lt;Tomorrow&gt; &#x1F3B5;' PROPERTY="og:title">
            <meta content="Zo&#235; &amp; Band" property='music:musician_description'>
            <meta property='music:musician_description' content="Zo&#235; &amp; Band">
            <meta name="music:musician_description" content='Alice &#39;Example&#39;'>
            <meta property="og:description" content="Wrong fallback · Album · Song · 2026">
            </head></html>
        """.trimIndent()
        val track = SpotifyMetadata.parse(html)
        assertEquals("Night > Day & <Tomorrow> 🎵", track.title)
        assertEquals("Zoë & Band, Alice 'Example'", track.artist)
        assertEquals("Zoë & Band, Alice 'Example' Night > Day & <Tomorrow> 🎵", track.query)

        val literal = SpotifyMetadata.parse("""<meta property='og:title' content='A < B > C'><meta property='music:musician_description' content='Band <Live>'>""")
        assertEquals("A < B > C", literal.title)
        assertEquals("Band <Live>", literal.artist)
        val once = SpotifyMetadata.parse("""<meta property='og:title' content='A &amp;lt; B'><meta property='music:musician_description' content='C'>""")
        assertEquals("A &lt; B", once.title)
    }

    @Test fun descriptionFallbackKeepsArtistAndNormalizesUnicodeWhitespace() {
        val track = SpotifyMetadata.parse("""
            <meta name='og:title' content='  Čas&nbsp;&amp;&nbsp;prostor  '>
            <meta content='  Český&#x2003;interpret&nbsp; · Název alba · Song · 2026' property='og:description'>
        """.trimIndent())
        assertEquals("Čas & prostor", track.title)
        assertEquals("Český interpret", track.artist)
        assertEquals("Český interpret Čas & prostor", track.query)
    }

    @Test fun missingMalformedAndNonTrackMetadataNeverInventsASong() {
        for (html in listOf(
            "", "<html><title>Spotify</title></html>",
            """<meta property='og:title' content='Only title'>""",
            """<meta property='music:musician_description' content='Only artist'>""",
            """<meta property='og:title' content='Spotify'><meta property='music:musician_description' content='Artist'>""",
            """<meta property='og:title' content='Track'><meta property='og:description' content='A description with no album/song fields'>""",
            """<meta property='og:title' content='&nbsp;'><meta property='music:musician_description' content='Artist'>""",
            """<meta property='og:title' content='Track'><meta property='music:musician_description' content='&#x2003;'>""",
            """<meta property='og:title' content='Track><meta property='music:musician_description' content='Artist'>"""
        )) rejected { SpotifyMetadata.parse(html) }
        rejected { SpotifyMetadata.parse("x".repeat(2 * 1024 * 1024 + 1)) }
    }

    @Test fun alreadyCancelledMetadataKeepsTypedCancellationWithoutNetwork() {
        try {
            SpotifyMetadata.fetch(requireNotNull(SpotifyLink.parseOrNull(canonical))) { true }
            fail("Expected cancellation before opening the connection")
        } catch (_: CancellationException) { /* Expected; no reference becomes a song. */ }
    }

    @Test fun optedInPublicMetadataAndYouTubeSearchReturnFiniteChoicesWithoutImport() {
        // Run explicitly with: -e spotifyNetwork true. Absence is a visible JUnit skip,
        // not a claim that the changing public services have been verified.
        assumeTrue("Network metadata test requires spotifyNetwork=true",
            InstrumentationRegistry.getArguments().getString("spotifyNetwork") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("scope", "Public Spotify title/artist and YouTube search metadata only; no audio download or library access")
        try {
            val track = SpotifyMetadata.fetch(requireNotNull(SpotifyLink.parseOrNull(canonical)))
            assertEquals("Cut To The Feeling", track.title)
            assertEquals("Carly Rae Jepsen", track.artist)
            val results = EmbeddedAudioDownloader.searchYouTube(context, track.query)
            assertTrue("Search returns actual choices", results.isNotEmpty())
            assertTrue("At most five choices", results.size <= 5)
            assertEquals(results.size, results.map { it.videoId }.distinct().size)
            assertTrue(results.all { it.durationSeconds.isFinite() && it.durationSeconds > 0 && it.durationSeconds <= 600 })
            assertTrue(results.all { it.title.isNotBlank() && SourceLink.parse(it.canonicalUrl).videoId == it.videoId })
            assertTrue("Known title occurs among the choices", results.any { it.title.contains(track.title, ignoreCase = true) })
            report.put("passed", true).put("title", track.title).put("artist", track.artist)
                .put("results", JSONArray().apply { results.forEach {
                    put(JSONObject().put("videoId", it.videoId).put("title", it.title).put("durationSeconds", it.durationSeconds))
                } })
        } catch (error: Throwable) {
            report.put("passed", false).put("errorType", error.javaClass.simpleName)
            throw error
        } finally {
            File(context.filesDir, "spotify-metadata-search-report.json").writeText(report.toString(2))
        }
    }

    @Test fun optedInSpotifyShareShowsChoicesRestoresQueryAndCancelsWithoutImport() {
        assumeTrue("Network UI test requires spotifyUiNetwork=true",
            InstrumentationRegistry.getArguments().getString("spotifyUiNetwork") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val monitor = (context.applicationContext as PulseApplication).imports
        val beforeFiles = libraryFiles()
        var initialRevision = -1L
        val imported = AtomicBoolean(false)
        val observer: (ImportMonitor.State) -> Unit = { state ->
            if (state.running || state.revision != initialRevision) imported.set(true)
        }
        instrumentation.runOnMainSync {
            assertFalse("Test requires an idle import service", monitor.state.running)
            initialRevision = monitor.state.revision
            monitor.observe(observer)
        }
        val deadline = SystemClock.elapsedRealtime() + 180_000
        val report = JSONObject().put("scope", "Real ACTION_SEND Spotify reference to dialog search choices; no result selection, audio download or library import")
        try {
            val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Cut To The Feeling\n$canonical?si=ignored")
            ActivityScenario.launch<MainActivity>(intent).use { screen ->
                awaitUi(screen, deadline, "Spotify metadata and search choices") { activity ->
                    val dialog = menuDialog(activity) ?: return@awaitUi false
                    dialog.findViewById<LinearLayout>(R.id.spotify_results)?.childCount?.let { it > 0 } == true
                }
                var correctedQuery = ""
                screen.onActivity { activity ->
                    val dialog = requireNotNull(menuDialog(activity))
                    val field = dialog.findViewById<EditText>(R.id.spotify_query)
                    assertTrue(field.text.toString().contains("Cut To The Feeling", true))
                    assertTrue(field.text.toString().contains("Carly Rae Jepsen", true))
                    val count = dialog.findViewById<LinearLayout>(R.id.spotify_results).childCount
                    assertTrue(count in 1..5)
                    report.put("initialChoices", count)
                    correctedQuery = field.text.toString() + " official audio"
                    field.setText(correctedQuery)
                    val saved = Bundle().also { menu(activity).save(it) }
                    assertEquals(canonical, saved.getString("import.spotify"))
                    assertEquals("Editing invalidates the old choices", 0, dialog.findViewById<LinearLayout>(R.id.spotify_results).childCount)
                    assertFalse("An edited query has not been submitted", saved.getBoolean("import.searched"))
                }
                assertFalse("A reference/search must never schedule import", imported.get())
                assertEquals("Library unchanged before choosing a result", beforeFiles, libraryFiles())
                screen.recreate()
                screen.onActivity { activity ->
                    val dialog = requireNotNull(menuDialog(activity))
                    assertEquals(correctedQuery, dialog.findViewById<EditText>(R.id.spotify_query).text.toString())
                    val saved = Bundle().also { menu(activity).save(it) }
                    assertEquals(canonical, saved.getString("import.spotify"))
                    assertEquals("spotify", saved.getString("import.menu"))
                    assertFalse("Recreation preserves the unsubmitted state", saved.getBoolean("import.searched"))
                    assertEquals("Unsubmitted restored query must not search automatically", 0,
                        dialog.findViewById<LinearLayout>(R.id.spotify_results).childCount)
                    dialog.findViewById<android.view.View>(R.id.spotify_search).performClick()
                }
                awaitUi(screen, deadline, "Restored query returns choices") { activity ->
                    menuDialog(activity)?.findViewById<LinearLayout>(R.id.spotify_results)?.childCount?.let { it > 0 } == true
                }
                var oldResults: LinearLayout? = null
                var oldStatus: TextView? = null
                var pendingText = ""
                var worker: ExecutorService? = null
                val previousJobs = searchJobs()
                screen.onActivity { activity ->
                    val dialog = requireNotNull(menuDialog(activity))
                    oldResults = dialog.findViewById(R.id.spotify_results)
                    oldStatus = dialog.findViewById(R.id.spotify_status)
                    report.put("restoredChoices", oldResults!!.childCount)
                    dialog.findViewById<android.view.View>(R.id.spotify_search).performClick()
                    pendingText = oldStatus!!.text.toString()
                    worker = ImportMenu::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(menu(activity)) as ExecutorService
                }
                // Wait for the real downloader search to own a temporary directory, then close
                // its dialog while it is working. No result card is ever clicked.
                await(minOf(deadline, SystemClock.elapsedRealtime() + 10_000), "Search entered the real metadata worker") {
                    (searchJobs() - previousJobs).isNotEmpty()
                }
                val revisedQuery = correctedQuery + " live"
                screen.onActivity { activity ->
                    val dialog = requireNotNull(menuDialog(activity))
                    dialog.findViewById<EditText>(R.id.spotify_query).setText(revisedQuery)
                    assertEquals(0, oldResults!!.childCount)
                    assertFalse(Bundle().also { menu(activity).save(it) }.getBoolean("import.searched"))
                }
                requireNotNull(worker).submit { }.get(30, TimeUnit.SECONDS)
                instrumentation.waitForIdleSync()
                screen.onActivity { activity ->
                    val dialog = requireNotNull(menuDialog(activity))
                    assertEquals(revisedQuery, dialog.findViewById<EditText>(R.id.spotify_query).text.toString())
                    assertEquals("Late query A cannot populate edited query B", 0, oldResults!!.childCount)
                    assertFalse(Bundle().also { menu(activity).save(it) }.getBoolean("import.searched"))
                    dialog.findViewById<android.view.View>(R.id.spotify_search).performClick()
                    pendingText = oldStatus!!.text.toString()
                }
                await(minOf(deadline, SystemClock.elapsedRealtime() + 10_000), "Replacement search entered the real metadata worker") {
                    (searchJobs() - previousJobs).isNotEmpty()
                }
                screen.onActivity { activity ->
                    assertEquals(0, oldResults!!.childCount)
                    requireNotNull(menuDialog(activity)).dismiss()
                }
                requireNotNull(worker).submit { }.get(30, TimeUnit.SECONDS)
                instrumentation.waitForIdleSync()
                screen.onActivity { activity ->
                    assertNull("Late search completion cannot reopen the closed dialog", menuDialog(activity))
                    assertEquals("Detached result view is not populated", 0, oldResults!!.childCount)
                    assertEquals("Detached status is not replaced", pendingText, oldStatus!!.text.toString())
                    assertFalse(monitor.state.running)
                    assertEquals(initialRevision, monitor.state.revision)
                }
                assertEquals("Cancelled search releases its private temporary directory", previousJobs, searchJobs())
                assertFalse("No transient import was scheduled", imported.get())
                assertEquals("Spotify choices never alter the library", beforeFiles, libraryFiles())
                report.put("queryPreserved", true).put("referencePreserved", true).put("closedSearchSuppressed", true)
                    .put("editedQueryClearsChoices", true).put("lateOldQuerySuppressed", true).put("unsubmittedQueryNotAutoSearched", true)
                    .put("importRevisionDelta", 0).put("libraryFilesUnchanged", beforeFiles.size).put("passed", true)
            }
        } catch (error: Throwable) {
            report.put("passed", false).put("errorType", error.javaClass.simpleName)
            throw error
        } finally {
            instrumentation.runOnMainSync { monitor.remove(observer) }
            File(context.filesDir, "spotify-share-ui-report.json").writeText(report.toString(2))
        }
    }

    private fun menu(activity: MainActivity): ImportMenu = MainActivity::class.java.getDeclaredField("importMenu")
        .apply { isAccessible = true }.get(activity) as ImportMenu

    private fun menuDialog(activity: MainActivity): Dialog? = ImportMenu::class.java.getDeclaredField("dialog")
        .apply { isAccessible = true }.get(menu(activity)) as? Dialog

    private fun awaitUi(screen: ActivityScenario<MainActivity>, deadline: Long, reason: String, condition: (MainActivity) -> Boolean) = await(deadline, reason) {
        var ready = false
        screen.onActivity { ready = condition(it) }
        ready
    }

    private fun await(deadline: Long, reason: String, condition: () -> Boolean) {
        do {
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out: $reason")
    }

    private fun searchJobs(): Set<String> = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "youtube-imports")
        .listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.toSet()

    private fun libraryFiles(): Map<String, String> {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "songs")
        if (!root.exists()) return emptyMap()
        return root.walkTopDown().filter { it.isFile }.associate { file ->
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    hash.update(buffer, 0, size)
                }
            }
            file.relativeTo(root).invariantSeparatorsPath to hash.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private fun rejected(block: () -> Any?) {
        try { block(); fail("Expected invalid reference or metadata to be rejected") }
        catch (_: IllegalArgumentException) { }
    }
}
