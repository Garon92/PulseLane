package cz.garon.pulselane

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Actual external Activity launches. No chooser, real-provider app, network or audio import. */
@RunWith(AndroidJUnit4::class)
class ShareTaskInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val application = context.applicationContext as PulseApplication
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val created = mutableListOf<Activity>() // Accessed only on the main thread.
    private var resumed: Activity? = null
    private val receipts = ConcurrentHashMap<String, Intent>()

    @Test fun externalDocumentSharesReuseOneTaskWithoutDestroyingGameOrReplayingConsumedShare() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("silentAudioTests") == "true") { "Run only on the owned headless, no-audio emulator" }
        val owner = requireNotNull(args.getString("shareTasksOwnerToken")) { "Explicit shareTasksOwnerToken required" }
        require(owner.matches(Regex("[a-f0-9]{32}")))
        val report = JSONObject().put("scope", "External test-APK UID/process with unique launch identities; rejected Spotify/YouTube text; no network/import. Game ERROR Activity survival, not paused gameplay state.")
        val steps = JSONArray()
        report.put("steps", steps).put("owner", owner)
        val initialTasks = taskIds()
        val initialLibrary = librarySnapshot()
        val monitor = application.imports
        var initialRevision = -1L
        val imported = AtomicBoolean(false)
        val observer: (ImportMonitor.State) -> Unit = {
            if (it.running || it.revision != initialRevision) imported.set(true)
        }
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) { created += activity }
            override fun onActivityResumed(activity: Activity) { resumed = activity }
            override fun onActivityPaused(activity: Activity) { if (resumed === activity) resumed = null }
            override fun onActivityDestroyed(activity: Activity) { if (resumed === activity) resumed = null }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra("owner") == owner) {
                    intent.getStringExtra("delivery")?.let { receipts[it] = Intent(intent) }
                }
            }
        }
        var registered = false
        var observing = false
        try {
            assertTrue("Cold-start fixture requires no existing PulseLane Recents tasks; do not remove user tasks", initialTasks.isEmpty())
            onMain {
                assertFalse("Import service must be idle", monitor.state.running)
                initialRevision = monitor.state.revision
                monitor.observe(observer)
                application.registerActivityLifecycleCallbacks(callback)
                observing = true
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver,
                IntentFilter(ShareTaskSenderActivity.RECEIPT), Context.RECEIVER_EXPORTED)
            else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, IntentFilter(ShareTaskSenderActivity.RECEIPT))
            }
            registered = true

            val flags = listOf(
                Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
                Intent.FLAG_ACTIVITY_NEW_TASK,
                0
            )
            val taskSnapshots = mutableListOf<Set<Int>>()
            val liveSnapshots = mutableListOf<Set<Int>>()
            fun snapshot(label: String, activity: MainActivity, delivery: String? = null) {
                val tasks = taskIds()
                val live = onMain { created.filterIsInstance<MainActivity>().filter { !it.isDestroyed && !it.isFinishing }.map { it.taskId }.toSet() }
                taskSnapshots += tasks
                liveSnapshots += live
                val row = JSONObject().put("label", label).put("appTasks", JSONArray(tasks.sorted()))
                    .put("liveMainTasks", JSONArray(live.sorted())).put("resumedMainTask", onMain { activity.taskId })
                if (delivery != null) {
                    val receipt = requireNotNull(receipts[delivery])
                    row.put("delivery", delivery).put("flags", receipt.getIntExtra("shareFlags", -1))
                        .put("senderTask", receipt.getIntExtra("senderTask", -1))
                        .put("senderUid", receipt.getIntExtra("senderUid", -1))
                        .put("senderPid", receipt.getIntExtra("senderPid", -1))
                        .put("newErrorDialogObserved", true)
                }
                steps.put(row)
            }

            var main = share(owner, "share-0", flags[0], true)
            snapshot("cold-document", main, "share-0")
            for (index in 1 until flags.size) {
                val launchFlags = flags[index]
                val delivery = "share-$index"
                main = share(owner, delivery, launchFlags, index % 2 == 0)
                snapshot("warm-share", main, delivery)
            }

            // Dismiss first: recreation must not replay an already consumed ACTION_SEND.
            val old = main
            onMain { menu(old).hide(); old.recreate() }
            await("Actual recreation of the latest shared Activity") {
                onMain { old.isDestroyed && resumed is MainActivity && resumed !== old }
            }
            main = onMain { resumed as MainActivity }
            instrumentation.waitForIdleSync()
            onMain { assertNull("Dismissed consumed share must not reopen on recreation", dialog(main)) }
            snapshot("recreated-consumed-share", main)

            onMain { created.filterIsInstance<MainActivity>().filter { !it.isDestroyed && !it.isFinishing }.forEach { menu(it).hide() } }
            context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(context, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            await("Launcher returns to a library Activity") { onMain { resumed is MainActivity } }
            instrumentation.waitForIdleSync()
            main = onMain { resumed as MainActivity }
            onMain { assertNull("Launcher return must not replay a previous share", dialog(main)) }
            snapshot("launcher-return", main)

            // A nonexistent owned ID reaches ERROR before creating any decoder/player.
            // This checks Activity/task preservation without starting a song or mutating gameplay.
            onMain { main.startActivity(Intent(main, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, "share-task-missing-$owner")) }
            await("Owned game fixture reaches its silent missing-song error") {
                onMain { (resumed as? GameActivity)?.let { field(it, "mode").toString() == "ERROR" } == true }
            }
            val game = onMain { resumed as GameActivity }
            val gameTask = onMain {
                assertNull("Missing fixture must never create an audio player", field(game, "player"))
                game.taskId
            }
            val afterGame = share(owner, "game-document", flags[1], true)
            snapshot("share-above-game", afterGame, "game-document")
            val gameSurvivedFirst = onMain { !game.isDestroyed && !game.isFinishing && game.taskId == gameTask }
            val afterForeign = share(owner, "game-foreign", 0, false)
            snapshot("foreign-share-with-game-in-stack", afterForeign, "game-foreign")
            val gameSurvivedSecond = onMain { !game.isDestroyed && !game.isFinishing && game.taskId == gameTask }
            report.put("gameTask", gameTask).put("gameSurvivedDocument", gameSurvivedFirst)
                .put("gameSurvivedForeign", gameSurvivedSecond).put("deliveries", receipts.size)
                .put("recreationDidNotReplayShare", true).put("launcherDidNotReplayShare", true)

            assertEquals("All seven external shares must be launched and observed independently", 7, receipts.size)
            assertEquals("Each share must originate in a distinct real external task", 7,
                receipts.values.map { it.getIntExtra("senderTask", -1) }.toSet().size)
            assertFalse("Rejected text must never schedule an import", imported.get())
            onMain { assertEquals(initialRevision, monitor.state.revision) }
            assertEquals("Library files remain byte-identical", initialLibrary, librarySnapshot())
            assertTrue("Sharing must preserve the GameActivity above the library", gameSurvivedFirst && gameSurvivedSecond)
            assertTrue("Every share/recreation/launcher step must expose exactly one app Recents task: $taskSnapshots",
                taskSnapshots.all { it.size == 1 })
            assertTrue("MainActivity must never remain in a separate caller task: $liveSnapshots",
                liveSnapshots.zip(taskSnapshots).all { (live, tasks) -> live.size == 1 && live == tasks })
            assertEquals("The task identity remains stable across all incoming shares", 1, taskSnapshots.flatten().distinct().size)
            assertEquals("All live MainActivity instances belong to that one stable task", taskSnapshots.first(), liveSnapshots.flatten().toSet())
            report.put("passed", true).put("libraryFilesUnchanged", initialLibrary.size)
        } catch (error: Throwable) {
            report.put("passed", false).put("errorType", error.javaClass.simpleName).put("error", error.message)
            throw error
        } finally {
            onMain {
                if (observing) { monitor.remove(observer); application.unregisterActivityLifecycleCallbacks(callback) }
                created.filter { !it.isDestroyed && !it.isFinishing }.asReversed().forEach { it.finish() }
            }
            manager.appTasks.filter { runCatching { it.taskInfo.taskId !in initialTasks }.getOrDefault(false) }
                .forEach { runCatching { it.finishAndRemoveTask() } }
            context.sendBroadcast(Intent(ShareTaskSenderActivity.CLEANUP).setPackage(instrumentation.context.packageName)
                .putExtra("owner", owner))
            if (registered) context.unregisterReceiver(receiver)
            report.put("finalAppTasks", JSONArray(taskIds().sorted()))
            File(context.filesDir, "share-task-report.json").writeText(report.toString(2))
        }
    }

    private fun share(owner: String, delivery: String, flags: Int, spotify: Boolean): MainActivity {
        onMain { created.filterIsInstance<MainActivity>().filter { !it.isDestroyed && !it.isFinishing }.forEach { menu(it).hide() } }
        val text = if (spotify) "Spotify fixture $delivery\nhttps://open.spotify.com/playlist/11dFghVXANMlKmJXsNCbNl"
            else "YouTube fixture $delivery\nhttps://youtu.be/not-a-valid-video-id"
        val expectedError = try {
            SharedImport.read(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))
            error("Fixture must reject before any network operation")
        } catch (expected: IllegalArgumentException) { requireNotNull(expected.message) }
        val sender = Intent().setComponent(ComponentName(instrumentation.context.packageName, ShareTaskSenderActivity::class.java.name))
            .setData(Uri.parse("pulselane-sender-fixture://$owner/$delivery")).setIdentifier("$owner:$delivery")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra("owner", owner).putExtra("delivery", delivery).putExtra("targetPackage", context.packageName)
            .putExtra("shareFlags", flags).putExtra("shareText", text)
        instrumentation.context.startActivity(sender)
        await("External sender receipt $delivery") { receipts.containsKey(delivery) }
        val receipt = requireNotNull(receipts[delivery])
        assertTrue("External startActivity succeeded: ${receipt.getStringExtra("error")}", receipt.getBooleanExtra("launched", false))
        assertNotEquals("Caller must run under a separate APK UID", Process.myUid(), receipt.getIntExtra("senderUid", -1))
        assertNotEquals("Caller must run in a separate process", Process.myPid(), receipt.getIntExtra("senderPid", -1))
        await("A fresh error dialog proves share delivery $delivery") {
            onMain {
                val activity = resumed as? MainActivity ?: return@onMain false
                val panel = dialog(activity) ?: return@onMain false
                val saved = Bundle().also { menu(activity).save(it) }
                panel.isShowing && saved.getString("import.menu") == "error" && saved.getString("import.error") == expectedError
            }
        }
        instrumentation.waitForIdleSync()
        return onMain { resumed as MainActivity }
    }

    private fun taskIds(): Set<Int> = manager.appTasks.map { it.taskInfo.taskId }.toSet()
    private fun menu(activity: MainActivity) = field(activity, "importMenu") as ImportMenu
    private fun dialog(activity: MainActivity) = field(menu(activity), "dialog") as? Dialog
    private fun field(instance: Any, name: String): Any? = instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)
    private fun librarySnapshot(): Map<String, String> {
        val root = File(context.filesDir, "songs")
        return if (!root.exists()) emptyMap() else root.walkTopDown().filter { it.isFile }
            .associate { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                file.relativeTo(root).invariantSeparatorsPath to digest.digest().joinToString("") { "%02x".format(it) }
            }
    }
    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
    private fun await(reason: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        do {
            if (condition()) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out: $reason")
    }
}
