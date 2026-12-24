package cz.garon.pulselane

import android.app.Dialog
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Library backup from the settings: the panel offers both actions, the library saves into the file
 * the system picker returns and restores from it, then shows the restored song. The picker itself is the system's.
 */
@RunWith(AndroidJUnit4::class)
class BackupSettingsInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun settingsSaveTheLibraryToAFileAndBringItBack() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "backup-settings-$nonce.wav")
        val zip = File(context.cacheDir, "backup-settings-$nonce.zip")
        var songId: String? = null
        try {
            writePulseWave(source, nonce)
            songId = repository.importFile(source, "Backup settings fixture $nonce").id.also { check(it !in existing) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the fixture in the library") { field<List<LibrarySong>>(it, "songs").any { song -> song.id == songId } }
                onMain(scenario) { activity -> requireNotNull(named(activity.window.decorView, activity.getString(R.string.settings_title))).performClick() }
                await(scenario, "the settings panel") { field<Dialog?>(it, "settingsPanel")?.isShowing == true }
                onMain(scenario) { activity ->
                    val panel = requireNotNull(field<Dialog?>(activity, "settingsPanel"))
                    val density = activity.resources.displayMetrics.density
                    for (id in listOf(R.id.settings_backup, R.id.settings_restore)) {
                        val button = panel.findViewById<Button>(id)
                        assertTrue("${activity.resources.getResourceEntryName(id)} is on", button.isEnabled && button.isShown)
                        assertTrue("Task 8.7: at least 48 dp", button.height >= 48 * density - .5f)
                    }
                    panel.dismiss()
                }
                // What the picker hands back: a document to write, then the same one to read.
                call(scenario, "backupTo", Uri.fromFile(zip))
                await(scenario, "the saved backup") { !field<Boolean>(it, "libraryBusy") && zip.length() > 0 }
                val names = ZipInputStream(zip.inputStream()).use { input -> generateSequence { input.nextEntry?.name }.toList() }
                assertEquals(LibraryBackup.MANIFEST, names.first())
                assertTrue("The fixture's audio is in it", "songs/$songId/audio.source" in names)

                File(context.filesDir, "songs/$songId").deleteRecursively()
                call(scenario, "restoreFrom", Uri.fromFile(zip))
                await(scenario, "the restored song") { activity ->
                    !field<Boolean>(activity, "libraryBusy") && field<List<LibrarySong>>(activity, "songs").any { it.id == songId }
                }
                // One song back, no record (none was saved), and every song the library still had passed over. The restored
                // song first measures its playback on this phone (review of 30. 11. 2026); the summary shows once it has.
                await(scenario, "the restore's summary") { activity ->
                    field<TextView>(activity, "status").text.toString() == activity.getString(R.string.restore_done, "1", "0", existing.size.toString())
                }
            }
        } finally {
            songId?.let { File(context.filesDir, "songs/$it").deleteRecursively() }
            source.delete(); zip.delete()
        }
    }

    /**
     * A review of 30. 11. 2026: a backup that failed half-way left its file behind, a broken zip to restore later, and the
     * player read the system's English. A song file the backup cannot read stands in for a full storage here.
     */
    @Test fun aFailedBackupLeavesNoFileAndSaysSoInCzech() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "backup-failure-$nonce.wav")
        val zip = File(context.cacheDir, "backup-failure-$nonce.zip")
        var songId: String? = null
        try {
            writePulseWave(source, nonce)
            songId = repository.importFile(source, "Backup failure fixture $nonce").id.also { check(it !in existing) }
            val audio = File(context.filesDir, "songs/$songId/audio.source")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the fixture in the library") { field<List<LibrarySong>>(it, "songs").any { song -> song.id == songId } }
                // Only now: the library has read the fixture as it reads any song.
                check(audio.setReadable(false, false) && !audio.canRead()) { "The fixture's audio stays readable" }
                call(scenario, "backupTo", Uri.fromFile(zip))
                await(scenario, "the failed backup") { !field<Boolean>(it, "libraryBusy") }
                onMain(scenario) { activity ->
                    assertEquals(activity.getString(R.string.backup_failed) + " " + activity.getString(R.string.backup_removed),
                        field<TextView>(activity, "status").text.toString())
                }
                assertFalse("No half-written backup is left", zip.exists())
            }
        } finally {
            songId?.let { File(context.filesDir, "songs/$it/audio.source").setReadable(true, true); File(context.filesDir, "songs/$it").deleteRecursively() }
            source.delete(); zip.delete()
        }
    }

    private fun named(view: View, name: String): View? {
        if (view.isShown && view.contentDescription?.toString() == name) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) named(view.getChildAt(i), name)?.let { return it }
        return null
    }

    private fun call(scenario: ActivityScenario<MainActivity>, method: String, uri: Uri) = onMain(scenario) { activity ->
        MainActivity::class.java.getDeclaredMethod(method, Uri::class.java).apply { isAccessible = true }.invoke(activity, uri)
        Unit
    }

    private fun <T> onMain(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> T): T {
        var value: Result<T>? = null
        scenario.onActivity { value = runCatching { action(it) } }
        return requireNotNull(value).getOrThrow()
    }

    private fun await(scenario: ActivityScenario<MainActivity>, description: String, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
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
