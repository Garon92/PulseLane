package cz.garon.pulselane

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.8: the import's notification opens the app as its launcher icon does. Tapped during a game it brings the app
 * forward with the game still running (it used to finish it with CLEAR_TOP); with the library on top it shows the
 * library, without a second one. Plays only the silent test song.
 */
@RunWith(AndroidJUnit4::class)
class ImportNotificationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun theNotificationKeepsARunningGame() {
        assumeTrue("Plays the game's audio on the silent AVD only", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        withGameSong { context, launch ->
            val created = mutableListOf<String>()
            val callback = ActivityLifecycleCallback { a, stage -> if (stage == Stage.CREATED) synchronized(created) { created += a.javaClass.simpleName } }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            var library: MainActivity? = null
            var game: GameActivity? = null
            fun tapNotification() = PendingIntent.getActivity(context, 0, ImportService.openIntent(context), PendingIntent.FLAG_IMMUTABLE).send()
            try {
                // The library as the launcher opens it, then the game on top of it in the same task.
                context.startActivity(Intent.makeMainActivity(ComponentName(context, MainActivity::class.java))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                val lib = await("the library") { resumed().filterIsInstance<MainActivity>().firstOrNull() }
                library = lib
                instrumentation.runOnMainSync { lib.startActivity(Intent(lib, GameActivity::class.java).putExtras(launch)) }
                val play = await("the game") { resumed().filterIsInstance<GameActivity>().firstOrNull() }
                game = play
                await("the game running") { gameMode(play).takeIf { it == "COUNTDOWN" || it == "PLAYING" } }
                synchronized(created) { created.clear() }

                tapNotification()
                SystemClock.sleep(1500)
                instrumentation.runOnMainSync {
                    assertFalse("The notification finished the game", play.isFinishing || play.isDestroyed)
                    assertEquals("The game stays in front", listOf<Activity>(play), resumed())
                }
                assertEquals("No new screen opened", emptyList<String>(), synchronized(created) { created.toList() })

                // Without a game the notification shows the library that is already open.
                instrumentation.runOnMainSync { play.finish() }
                await("the library again") { resumed().filterIsInstance<MainActivity>().firstOrNull() }
                tapNotification()
                SystemClock.sleep(1000)
                instrumentation.runOnMainSync { assertEquals(listOf<Activity>(lib), resumed()) }
                assertEquals("No second library", emptyList<String>(), synchronized(created) { created.toList() })
            } finally {
                monitor.removeLifecycleCallback(callback)
                instrumentation.runOnMainSync { game?.finish(); library?.finish() }
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < deadline && listOfNotNull(game, library).any { !it.isDestroyed }) SystemClock.sleep(50)
            }
        }
    }

    private fun resumed(): List<Activity> = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).toList()

    private fun <T : Any> await(what: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            var found: T? = null
            instrumentation.runOnMainSync { found = read() }
            found?.let { return it }
            SystemClock.sleep(50)
        }
        error("Timed out waiting for $what")
    }
}
