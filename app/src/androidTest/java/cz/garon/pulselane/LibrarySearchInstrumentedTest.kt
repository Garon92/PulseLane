package cz.garon.pulselane

import android.app.Dialog
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/** The library overview: a magnifier beside the arrows lists the songs and finds one by typing. */
@RunWith(AndroidJUnit4::class)
class LibrarySearchInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun theOverviewFindsASongWithoutDiacriticsAndSelectsIt() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID().toString().take(8)
        val titles = listOf("Alfa $nonce", "Beta $nonce", "Čtvrtá zkouška $nonce")
        val owned = mutableListOf<String>()
        val sources = titles.indices.map { File(context.cacheDir, "search-$nonce-$it.wav") }
        try {
            titles.forEachIndexed { index, title ->
                writePulseWave(sources[index], UUID.randomUUID())
                val song = repository.importFile(sources[index], title)
                check(song.id !in existing) { "The fixture must not alias an existing song" }
                owned += song.id
            }
            val wanted = owned[2]
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the magnifier") { it.findViewById<View>(R.id.search_button)?.isShown == true && field<List<LibrarySong>>(it, "songs").size >= 3 }
                onMain(scenario) { activity ->
                    val search = activity.findViewById<Button>(R.id.search_button)
                    assertEquals(activity.getString(R.string.library_search), search.contentDescription)
                    val density = activity.resources.displayMetrics.density
                    assertTrue("Task 8.7: at least 48 dp", search.width >= 48 * density - .5f && search.height >= 48 * density - .5f)
                    search.performClick()
                }
                await(scenario, "the overview") { field<Dialog?>(it, "searchPanel")?.isShowing == true }
                onMain(scenario) { activity ->
                    val dialog = requireNotNull(field<Dialog?>(activity, "searchPanel"))
                    val rows = dialog.findViewById<LinearLayout>(R.id.search_results)
                    assertTrue("An empty search lists every song", rows.childCount >= 3)
                    dialog.findViewById<EditText>(R.id.search_field).setText("ctvrta $nonce")
                    assertEquals("Typed without diacritics, one song is left", 1, rows.childCount)
                    assertTrue(rows.getChildAt(0).contentDescription.toString().startsWith("Čtvrtá zkouška"))
                    rows.getChildAt(0).performClick()
                }
                await(scenario, "the found song selected") { field<LibrarySong?>(it, "selected")?.id == wanted }
                onMain(scenario) { activity -> assertNull("The overview closed", field<Dialog?>(activity, "searchPanel")) }
            }
        } finally {
            owned.forEach { id -> File(context.filesDir, "songs/$id").deleteRecursively() }
            sources.forEach { it.delete() }
        }
    }

    /**
     * A review of 30. 11. 2026: the carousel names a song by its file's tags, the search looked only at the file name. A
     * sleeve named otherwise than the stored title stands in for such tags.
     */
    @Test fun theOverviewFindsASongByTheNameTheCarouselShows() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID().toString().take(8)
        val source = File(context.cacheDir, "search-tags-$nonce.wav")
        var owned: String? = null
        try {
            writePulseWave(source, UUID.randomUUID())
            owned = repository.importFile(source, "track01-$nonce.mp3").id.also { check(it !in existing) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the fixture") { a -> field<List<LibrarySong>>(a, "songs").any { it.id == owned } && field<List<SongSleeve>>(a, "sleeves").size == field<List<LibrarySong>>(a, "songs").size }
                onMain(scenario) { activity ->
                    val songs = field<List<LibrarySong>>(activity, "songs")
                    val sleeves = field<List<SongSleeve>>(activity, "sleeves").toMutableList()
                    val index = songs.indexOfFirst { it.id == owned }
                    sleeves[index] = sleeves[index].copy(title = "Zpívaná $nonce", artist = "Tagovaný interpret")
                    MainActivity::class.java.getDeclaredField("sleeves").apply { isAccessible = true }.set(activity, sleeves)
                    activity.findViewById<Button>(R.id.search_button).performClick()
                }
                await(scenario, "the overview") { field<Dialog?>(it, "searchPanel")?.isShowing == true }
                onMain(scenario) { activity ->
                    val dialog = requireNotNull(field<Dialog?>(activity, "searchPanel"))
                    val rows = dialog.findViewById<LinearLayout>(R.id.search_results)
                    dialog.findViewById<EditText>(R.id.search_field).setText("zpivana $nonce tagovany")
                    assertEquals("Found by the shown title and artist", 1, rows.childCount)
                    assertEquals("Named as the carousel names it", "Zpívaná $nonce, Tagovaný interpret", rows.getChildAt(0).contentDescription.toString())
                    dialog.findViewById<EditText>(R.id.search_field).setText("track01 $nonce")
                    assertEquals("…and still by the stored one", 1, rows.childCount)
                    val input = dialog.findViewById<EditText>(R.id.search_field)
                    input.setText("missing-$nonce")
                    input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
                    assertTrue("An empty result must not close search", dialog.isShowing)
                    input.setText("track01 $nonce")
                    input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
                    assertEquals("Keyboard selects the first match", owned, field<LibrarySong?>(activity, "selected")?.id)
                    assertTrue("Search closed", !dialog.isShowing)
                }
            }
        } finally {
            owned?.let { File(context.filesDir, "songs/$it").deleteRecursively() }
            source.delete()
        }
    }

    private fun <T> onMain(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> T): T {
        var value: Result<T>? = null
        scenario.onActivity { value = runCatching { action(it) } }
        return requireNotNull(value).getOrThrow()
    }

    private fun await(scenario: ActivityScenario<MainActivity>, description: String, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(scenario) { field<Boolean>(it, "loadedOnce") && predicate(it) }) return
            SystemClock.sleep(50)
        }
        error("The library did not show $description")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    /** Unique quiet pulses from 0.6 s every half second. */
    private fun writePulseWave(file: File, nonce: UUID) {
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
}
