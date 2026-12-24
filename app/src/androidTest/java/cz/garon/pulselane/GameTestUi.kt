package cz.garon.pulselane

import android.os.Handler
import android.os.Looper
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as LifecycleStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Bounded observations of the owned game, without waiting for an animated UI to become idle. */
internal class GameTestUi(private val songId: String) {
    private val mainHandler = Handler(Looper.getMainLooper())

    init { require(songId.isNotBlank()) { "A game fixture ID is required" } }

    fun <T : Any> onActivity(action: (GameActivity) -> T): T {
        // ActivityScenario retains launch/close ownership. Its onActivity/getState
        // idle waits must not define the observation time of a moving game.
        check(Looper.myLooper() != Looper.getMainLooper())
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<T>?>()
        val command = Runnable {
            try {
                result.set(runCatching {
                    val activity = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(LifecycleStage.RESUMED).filterIsInstance<GameActivity>()
                        .single { it.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == songId }
                    check(!activity.isDestroyed && !activity.isFinishing)
                    action(activity)
                })
            } finally { done.countDown() }
        }
        check(mainHandler.post(command)) { "UI queue is unavailable" }
        if (!done.await(5, TimeUnit.SECONDS)) {
            mainHandler.removeCallbacks(command)
            error("Game UI observation timed out for fixture $songId")
        }
        return requireNotNull(result.get()).getOrThrow()
    }
}
