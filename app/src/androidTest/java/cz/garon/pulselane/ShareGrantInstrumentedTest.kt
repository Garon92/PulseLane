package cz.garon.pulselane

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ShareGrantInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val manager get() = context.getSystemService(ActivityManager::class.java)

    @Test fun privateUriGrantSurvivesForeignTaskForwardAndCommitsExactAudio() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit grant QA only", args.getString("shareGrantQa") == "true")
        check(args.getString("silentAudioTests") == "true")
        val owner = requireNotNull(args.getString("shareGrantOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        assertTrue("Cold fixture must not remove existing app tasks", manager.appTasks.isEmpty())
        assertEquals(context.applicationInfo.uid, Process.myUid())
        assertNotEquals(context.applicationInfo.uid, instrumentation.context.applicationInfo.uid)
        val monitor = (context.applicationContext as PulseApplication).imports
        val initialState = state()
        assertFalse(initialState.running)
        val repository = SongRepository(context)
        val originals = repository.list().associateBy { it.id }
        assertTrue(originals.values.all { it.charts.values.all { chart -> chart.algorithmVersion == ChartGenerator.ALGORITHM_VERSION } })
        val originalFiles = snapshot("songs")
        val originalRecords = snapshot("records")
        val source = SharedAudioFixtureProvider.wav(83)
        val sourceSha = sha(source)
        assertTrue("Fixture must be new", originals.keys.none { sha(repository.audioFile(it).readBytes()) == sourceSha })
        val uri = Uri.parse("content://${GrantAudioFixtureProvider.AUTHORITY}/$owner/83")
        try { context.contentResolver.openInputStream(uri)?.close(); fail("Non-exported provider must deny a target UID with no grant") }
        catch (_: SecurityException) { }
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val previousSong = preferences.getString("song", null)
        val previousLevel = preferences.getString("level", null)
        val receipt = AtomicReference<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("owner") == owner) receipt.set(Intent(intent))
            }
        }
        val report = JSONObject().put("owner", owner).put("sourceSha256", sourceSha)
            .put("scope", "Non-exported provider in separate test APK UID; actual read grant forwarded from a foreign Activity task; real decoder/import, no playback")
        var registered = false
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(GrantShareSenderActivity.RECEIPT), Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, IntentFilter(GrantShareSenderActivity.RECEIPT))
            registered = true
            context.startActivity(Intent().setComponent(ComponentName(instrumentation.context.packageName, GrantShareSenderActivity::class.java.name))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("owner", owner).putExtra("targetPackage", context.packageName))
            await("External sender launches the granted share", 20_000) { receipt.get() != null }
            val sent = receipt.get()
            assertTrue(sent.getStringExtra("error"), sent.getBooleanExtra("launched", false))
            assertEquals(instrumentation.context.applicationInfo.uid, sent.getIntExtra("senderUid", -1))
            await("Granted stream completes actual import", 90_000) { !state().running && state().revision > initialState.revision }
            val id = requireNotNull(state().songId) { state().message }
            assertFalse(id in originals)
            val song = repository.get(id)
            assertArrayEquals(source, repository.audioFile(id).readBytes())
            assertEquals(Difficulty.entries.toSet(), song.charts.keys)
            assertTrue(song.charts.values.all { it.notes.isNotEmpty() && it.durationSeconds in 11.99..12.01 })
            val ownTask = manager.appTasks.single().taskInfo
            assertNotEquals("Recipient leaves the foreign sender task", sent.getIntExtra("senderTask", -1), ownTask.taskId)
            report.put("passed", true).put("senderUid", sent.getIntExtra("senderUid", -1)).put("targetUid", Process.myUid())
                .put("senderTask", sent.getIntExtra("senderTask", -1)).put("targetTask", ownTask.taskId).put("maps", song.charts.size)
        } catch (error: Throwable) {
            report.put("passed", false).put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            try {
                if (state().running) instrumentation.runOnMainSync { ImportService.cancel(context) }
                await("Own fixture import stopped", 20_000) { !state().running }
                // Cold precondition and component guard limit task cleanup to this test's UI.
                for (task in manager.appTasks) if (task.taskInfo.baseIntent.component == ComponentName(context, MainActivity::class.java)) task.finishAndRemoveTask()
                context.sendBroadcast(Intent(GrantShareSenderActivity.CLEANUP).setPackage(instrumentation.context.packageName).putExtra("owner", owner))
                instrumentation.waitForIdleSync()
                for (song in repository.list().filter { it.id !in originals }) {
                    if (sha(repository.audioFile(song.id).readBytes()) == sourceSha) repository.deleteSong(song.id)
                }
                assertEquals("Original library bytes preserved", originalFiles, snapshot("songs"))
                assertEquals("Original score bytes preserved", originalRecords, snapshot("records"))
                instrumentation.runOnMainSync { monitor.publish(initialState) }
                preferences.edit().putString("song", previousSong).putString("level", previousLevel).commit()
                report.put("originalLibraryPreserved", true).put("originalRecordsPreserved", true)
            } catch (error: Throwable) {
                report.put("passed", false).put("cleanupError", "${error.javaClass.simpleName}: ${error.message}")
                throw error
            } finally {
                if (registered) context.unregisterReceiver(receiver)
                File(context.filesDir, "share-grant-report.json").writeText(report.toString(2))
            }
        }
    }

    private fun state(): ImportMonitor.State {
        var value: ImportMonitor.State? = null
        instrumentation.runOnMainSync { value = (context.applicationContext as PulseApplication).imports.state }
        return requireNotNull(value)
    }
    private fun await(reason: String, timeout: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        do { if (condition()) return; SystemClock.sleep(50) } while (SystemClock.elapsedRealtime() < end)
        fail("Timed out: $reason; ${state()}")
    }
    private fun snapshot(name: String): Map<String, String> {
        val root = File(context.filesDir, name)
        return if (!root.exists()) emptyMap() else root.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(root).invariantSeparatorsPath to sha(it.readBytes()) }
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
