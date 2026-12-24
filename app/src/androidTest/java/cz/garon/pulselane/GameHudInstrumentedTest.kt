package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.6: the game's top bar is one cluster in the middle (the stage as a ring, the score, the multiplier and how far it
 * has come), the pause button in the corner, no time line and Czech labels; a streak lights the lanes up and a new stage
 * shows its number. Saves files/game-hud.png and files/game-streak.png.
 */
@RunWith(AndroidJUnit4::class)
class GameHudInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun theTopBarIsOneClusterWithAStageRingAndNoTimeLine() {
        assumeTrue("Plays the game's audio on the silent AVD only", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        withGameSong { _, launch ->
            GameScreen(launch).use { screen ->
                screen.waitFor("play") { gameMode(it) == "PLAYING" }
                screen.read { a ->
                    assertEquals("0", a.findViewById<TextView>(R.id.game_score).text.toString())
                    assertEquals("×1  ·  kombo 0", a.findViewById<TextView>(R.id.game_combo).text.toString())
                    assertTrue(a.findViewById<View>(R.id.game_stage) is StageRing)
                    assertEquals("Task 8.7: the pause icon is drawn by the app", emptyList<String>(), typedIcons(a.window.decorView))
                    assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(a.window.decorView))
                    // No time line: no text on the game screen looks like "0:03  /  0:08".
                    assertFalse(Regex("\\d:\\d\\d\\s*/\\s*\\d:\\d\\d").containsMatchIn(screenText(a.window.decorView)))
                    val root = a.window.decorView
                    fun left(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[0]
                    val pause = a.findViewById<View>(R.id.game_pause)
                    val score = a.findViewById<View>(R.id.game_score)
                    assertTrue("The pause button sits in the right corner", left(pause) + pause.width > root.width * .85)
                    assertEquals("The score sits in the middle", root.width / 2f, left(score) + score.width / 2f, root.width * .03f)
                    val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(bitmap))
                    File(a.filesDir, "game-hud.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    bitmap.recycle()
                }
            }
        }
    }

    @Test fun aStreakLightsTheLanesUpAndANewStageShowsItsNumber() {
        instrumentation.runOnMainSync {
            val map = Chart(20.0, Difficulty.NORMAL, "3".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, null,
                (0 until 5).map { Stage(it, it * 4.0, it * 4.0 + 4) }, listOf(Note(9.0, 1, 2)))
            val view = GameView(instrumentation.targetContext)
            view.bind(map, HoldGame(map))
            view.layout(0, 0, 1080, 2000)
            view.showTime(1.0)
            fun render() = Bitmap.createBitmap(1080, 2000, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            // Left of the lanes, half way down the field, where only the background was.
            fun changed(a: Bitmap, b: Bitmap, xs: IntRange, ys: IntRange) = ys.sumOf { y -> xs.count { x -> a.getPixel(x, y) != b.getPixel(x, y) } }
            val plain = render()
            view.streak(5)
            val short = render()
            assertEquals("Five in a row do not glow yet", 0, changed(plain, short, 0..60, 900..1100))
            view.streak(30)
            val long = render()
            assertTrue("Thirty in a row glow around the lanes", changed(plain, long, 0..60, 900..1100) > 200)
            File(instrumentation.targetContext.filesDir, "game-streak.png").outputStream().use { check(long.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            view.showStage(2, 5)
            val stage = render()
            val top = 2000 * .065f
            val y = (top + (2000 * .775f - top) * .42f).toInt()
            assertTrue("The new stage shows its number", changed(long, stage, 340..740, y - 60..y + 10) > 400)
            plain.recycle(); short.recycle(); long.recycle(); stage.recycle()
        }
    }

    @Test fun allThreeNoteKindsStandOutFromTheirLanesAtOnce() {
        instrumentation.runOnMainSync {
            val map = Chart(4.0, Difficulty.NORMAL, "5".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, null,
                listOf(Stage(0, 0.0, 4.0)), listOf(Note(1.0, 0, 0), Note(1.42, 1, 0, swipe = Swipe.UP),
                    Note(1.84, 2, 0, endTimeSeconds = 2.45)))
            val view = GameView(instrumentation.targetContext)
            view.bind(map, HoldGame(map))
            view.layout(0, 0, 540, 1120)
            fun render(at: Double): Bitmap {
                view.showTime(at)
                return Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            val empty = render(-3.0)
            val notes = render(.9)
            try {
                File(instrumentation.targetContext.filesDir, "game-notes.png").outputStream().use {
                    check(notes.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                // Compare the same pixels with the empty field. Sample the inner half of each screen third so the
                // edges, rails and small highlights cannot pass for a contrasting face. No particular gradient required.
                for (lane in 0..2) {
                    var visible = 0
                    for (x in lane * 180 + 45 until lane * 180 + 135 step 3) for (y in 150 until 980 step 3) {
                        val color = notes.getPixel(x, y)
                        val contrast = (Color.luminance(color) + .05f) / (Color.luminance(empty.getPixel(x, y)) + .05f)
                        val r = Color.red(color); val g = Color.green(color); val b = Color.blue(color)
                        val distinct = when (lane) {
                            0 -> b > r + 50 && g > r + 50 // cyan tap
                            1 -> r > g + 50 && b > g + 50 // pink arrow
                            else -> r > b + 50 && g > b + 25 // amber hold
                        }
                        if (contrast >= 3f && distinct) visible++
                    }
                    assertTrue("Lane $lane should have a distinct, bright note, got $visible samples", visible > 200)
                }
            } finally { empty.recycle(); notes.recycle() }
        }
    }

    @Test fun multiplierMeterLightsOneSegmentPerStepAndCanReset() {
        instrumentation.runOnMainSync {
            val meter = MeterBar(instrumentation.targetContext)
            val image = Bitmap.createBitmap(320, 16, Bitmap.Config.ARGB_8888)
            meter.layout(0, 0, image.width, image.height)
            val steps = TapGame.MULTIPLIER_STEP
            try {
                for (hits in listOf(0, 1, steps / 2, steps, 0)) {
                    meter.progress = hits.toFloat() / steps
                    image.eraseColor(Color.TRANSPARENT)
                    meter.draw(Canvas(image))
                    var lit = 0
                    var previous = false
                    for (x in 0 until image.width) {
                        val bright = Color.luminance(image.getPixel(x, image.height / 2)) > .4f
                        if (bright && !previous) lit++
                        previous = bright
                    }
                    assertEquals("Visible segments after $hits steps", hits, lit)
                }
            } finally { image.recycle() }
        }
    }
}
