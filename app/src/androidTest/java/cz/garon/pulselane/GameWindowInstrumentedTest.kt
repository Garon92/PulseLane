package cz.garon.pulselane

import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 3.1: the game screen hides the bars, keeps its lanes in place, guards both edges at the receptor, holds the
 * orientation for an attempt and survives a window change.
 */
@RunWith(AndroidJUnit4::class)
class GameWindowInstrumentedTest {
    @Test fun barsStayHiddenAndOrientationHoldsUntilResults() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            var lanes = ""
            game.waitFor("the countdown runs full screen and holds the orientation") { a ->
                lanes = lanes(a)
                gameMode(a) in setOf("COUNTDOWN", "PLAYING") && !barsVisible(a) && locked(a) && keepsScreenOn(a)
            }
            game.read { a -> assertEdgesGuarded(a) }
            game.read { a -> a.findViewById<View>(R.id.game_pause).performClick() }
            game.waitFor("a pause keeps the bars hidden, the lanes in place and the orientation") { a ->
                gameMode(a) == "PAUSED" && !barsVisible(a) && locked(a) && !keepsScreenOn(a) && lanes(a) == lanes
            }
            game.read { a -> a.findViewById<View>(R.id.game_resume).performClick() }
            game.waitFor("resuming keeps the screen on again") { a ->
                gameMode(a) in setOf("COUNTDOWN", "REWINDING", "PLAYING") && !barsVisible(a) && locked(a) && keepsScreenOn(a)
            }
            game.waitFor("results free the orientation and the screen", 40_000) { a ->
                gameMode(a) == "RESULTS" && !barsVisible(a) && !keepsScreenOn(a) && lanes(a) == lanes &&
                    a.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    /** Like folding a phone: a new window size and density reach the same running attempt. */
    @Test fun windowChangeKeepsTheAttempt() = withGameSong { context, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("the countdown starts") { a -> gameMode(a) == "COUNTDOWN" }
            val before = game.read { lanes(it) }
            val dpi = game.read { it.resources.displayMetrics.densityDpi }
            val size = context.resources.displayMetrics.let { "${it.widthPixels * 9 / 10}x${it.heightPixels * 9 / 10}" }
            try {
                shell("wm size $size")
                shell("wm density ${dpi - 40}")
                // A recreated screen would leave this instance destroyed and start a new attempt.
                game.waitFor("the same attempt keeps running in the new window") { a ->
                    !a.isDestroyed && lanes(a) != before && a.resources.displayMetrics.densityDpi == dpi - 40 &&
                        gameMode(a) in setOf("COUNTDOWN", "PLAYING")
                }
                game.read { a -> assertEdgesGuarded(a) }
            } finally {
                shell("wm size reset")
                shell("wm density reset")
            }
        }
    }

    /** Both edges are guarded at the receptor, each within the 200 dp the system honours. */
    private fun assertEdgesGuarded(a: GameActivity) {
        val field = a.findViewById<GameView>(R.id.game_field)
        val guards = field.systemGestureExclusionRects
        val receptor = (field.height * .775f).toInt()
        assertEquals(2, guards.size)
        assertTrue(guards.any { it.left == 0 && it.contains(1, receptor) })
        assertTrue(guards.any { it.right == field.width && it.contains(field.width - 2, receptor) })
        val limit = 200 * a.resources.displayMetrics.density + 1
        assertTrue(guards.all { it.height() <= limit && Rect(0, 0, field.width, field.height).contains(it) })
    }

    private fun shell(command: String) {
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { output ->
            java.io.FileInputStream(output.fileDescriptor).use { it.readBytes() }
        }
    }

    private fun barsVisible(a: GameActivity) = a.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.statusBars()) == true
    private fun locked(a: GameActivity) = a.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED
    private fun lanes(a: GameActivity) = a.findViewById<View>(R.id.game_field).let { field ->
        IntArray(2).also(field::getLocationInWindow).joinToString(",") + ",${field.width}x${field.height}"
    }
    private fun keepsScreenOn(a: GameActivity) = a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
}
