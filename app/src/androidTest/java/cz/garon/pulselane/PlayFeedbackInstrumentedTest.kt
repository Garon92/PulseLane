package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.4: feedback during play. A touched lane lights up at once and asks for a haptic tick; grades show over their
 * lanes as translucent text, so a double hit shows both; a missed note marks the hit line of its lane. Saves
 * files/feedback-press.png, files/feedback-chord.png and files/feedback-miss.png.
 */
@RunWith(AndroidJUnit4::class)
class PlayFeedbackInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    // A double hit at 1 s in the outer lanes, then a note in the middle lane at 3 s.
    private val map = Chart(4.0, Difficulty.NORMAL, "2".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, null,
        listOf(Stage(0, 0.0, 4.0)), listOf(Note(1.0, 0, 0), Note(1.0, 2, 0), Note(3.0, 1, 0)))
    private val w = 1080
    private val h = 2000
    // The view's own geometry: the field starts at 6.5 % of the height, the hit line is at 77.5 %.
    private val top = h * .065f
    private val hitY = h * .775f
    private val labelY = top + (hitY - top) * .24f
    private fun laneWidth(y: Float) = w * (.685f + .295f * ((y - top) / (hitY - top))) / 3f
    private fun laneX(lane: Int, y: Float) = w * .5f + (lane - 1) * laneWidth(y)

    private fun field(): Pair<GameView, HoldGame> {
        val game = HoldGame(map)
        val view = GameView(instrumentation.targetContext)
        view.bind(map, game)
        view.layout(0, 0, w, h)
        view.acceptsInput = true
        return view to game
    }

    private fun render(view: GameView): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }

    private fun save(bitmap: Bitmap, name: String) =
        File(instrumentation.targetContext.filesDir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }

    private fun touch(view: GameView, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun difference(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
        abs(Color.blue(a) - Color.blue(b))

    @Test fun aTouchedLaneLightsUpAtOnceAndAsksForAHapticTick() {
        instrumentation.runOnMainSync {
            val (view, _) = field()
            view.showTime(0.0)
            // Just above the hit band, and the hit line itself.
            val probe = hitY - (hitY - top) * .048f - 10
            val before = render(view)
            val ticks = view.hapticTicks
            touch(view, MotionEvent.ACTION_DOWN, laneX(1, hitY), hitY)
            val pressed = render(view)
            assertEquals("One haptic tick per finger", ticks + 1, view.hapticTicks)
            for (y in listOf(probe, hitY)) assertTrue("The touched lane lights up at y=$y",
                difference(pressed.getPixel(laneX(1, y).toInt(), y.toInt()), before.getPixel(laneX(1, y).toInt(), y.toInt())) > 45)
            assertEquals("Other lanes stay as they were", before.getPixel(laneX(0, probe).toInt(), probe.toInt()),
                pressed.getPixel(laneX(0, probe).toInt(), probe.toInt()))
            save(pressed, "feedback-press")
            touch(view, MotionEvent.ACTION_UP, laneX(1, hitY), hitY)
            SystemClock.sleep(220)
            val after = render(view)
            assertEquals("The glow fades out after the finger lifts", before.getPixel(laneX(1, probe).toInt(), probe.toInt()),
                after.getPixel(laneX(1, probe).toInt(), probe.toInt()))
            before.recycle(); pressed.recycle(); after.recycle()
        }
    }

    @Test fun bothNotesOfADoubleHitShowTheirGradesAsTranslucentText() {
        instrumentation.runOnMainSync {
            val (view, game) = field()
            view.showTime(1.0)
            val back = render(view)
            val first = requireNotNull(game.down(0, 0, 1.0, 0, 0))
            val second = requireNotNull(game.down(1, 2, 1.06, 0, 1))
            view.showHit(first)
            view.showHit(second)
            val feedback = render(view)
            save(feedback, "feedback-chord")
            val band = (labelY - laneWidth(labelY) * .3f).toInt()..(labelY + 2).toInt()
            fun changed(lane: Int): List<Pair<Int, Int>> {
                val half = (laneWidth(labelY) * .5f).toInt()
                val center = laneX(lane, labelY).toInt()
                return band.flatMap { y -> (center - half + 1 until center + half).map { x -> x to y } }
                    .filter { (x, y) -> feedback.getPixel(x, y) != back.getPixel(x, y) }
            }
            val left = changed(0)
            val right = changed(2)
            assertTrue("Grade over the left lane", left.size > 40)
            assertTrue("Grade over the right lane", right.size > 40)
            assertTrue("Nothing over the middle lane", changed(1).isEmpty())
            for ((event, pixels) in listOf(first to left, second to right)) {
                val color = when (event.judgement) {
                    Judgement.PERFECT_PLUS -> 0xff73ffab.toInt()
                    Judgement.PERFECT -> 0xffaeeeff.toInt()
                    Judgement.GREAT -> 0xffffcb69.toInt()
                    Judgement.MISS -> 0xffff8194.toInt()
                }
                val shown = pixels.map { (x, y) -> feedback.getPixel(x, y) }
                fun distance(c: Int) = abs(Color.red(c) - Color.red(color)) + abs(Color.green(c) - Color.green(color)) +
                    abs(Color.blue(c) - Color.blue(color))
                assertTrue("${event.judgement} in its colour", shown.any { distance(it) < 60 })
                // Translucent: no pixel carries the opaque grade colour, and the old plate's margin stays untouched.
                assertTrue("${event.judgement} is translucent", shown.none { it == color })
                val reach = pixels.maxOf { it.first }
                val margin = (reach + 5..reach + 12).filter { it < w }
                assertTrue("No plate beside ${event.judgement}", margin.all { x ->
                    feedback.getPixel(x, labelY.toInt() - 4) == back.getPixel(x, labelY.toInt() - 4) })
            }
            back.recycle(); feedback.recycle()
        }
    }

    @Test fun aMissedNoteMarksTheHitLineOfItsLane() {
        instrumentation.runOnMainSync {
            val (view, _) = field()
            view.showTime(1.3)
            val back = render(view)
            view.showMiss(0)
            val missed = render(view)
            save(missed, "feedback-miss")
            fun red(lane: Int): Int {
                val half = (laneWidth(hitY) * .45f).toInt()
                val center = laneX(lane, hitY).toInt()
                return (hitY.toInt() - 2..hitY.toInt() + 2).sumOf { y -> (center - half until center + half).count { x ->
                    val c = missed.getPixel(x, y)
                    c != back.getPixel(x, y) && Color.red(c) > Color.green(c) + 70 && Color.red(c) > Color.blue(c) + 40 } }
            }
            assertTrue("Red mark on the hit line of the missed lane", red(0) > 100)
            assertEquals("The other lanes keep their hit line", 0, red(1) + red(2))
            back.recycle(); missed.recycle()
        }
    }
}
