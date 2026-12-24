package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TileFaceInstrumentedTest {
    @Test fun swipedTileMovesOutsideItsLaneAndLeavesAVisibleTrailUntilConfirmation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val map = Chart(4.0,Difficulty.NORMAL,"1".repeat(64),ChartGenerator.ALGORITHM_VERSION,0,
                null,listOf(Stage(0,0.0,4.0)),listOf(Note(1.0,1,0,swipe=Swipe.RIGHT)))
            val game = HoldGame(map)
            val field = GameView(instrumentation.targetContext)
            field.bind(map,game)
            field.layout(0,0,480,900)
            field.showTime(1.0)
            field.acceptsInput = true
            val y = field.height*.775f
            val now = SystemClock.uptimeMillis()
            fun touch(action: Int, x: Float, dy: Float = 0f) {
                val e = MotionEvent.obtain(now,now,action,x,y+dy,0)
                try { field.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            fun sample(x: Int, offset: Int = -28): Int {
                val bitmap = Bitmap.createBitmap(480,900,Bitmap.Config.ARGB_8888)
                field.draw(Canvas(bitmap))
                return bitmap.getPixel(x,y.toInt()+offset).also { bitmap.recycle() }
            }
            val outside = sample(356)
            val original = sample(183)
            val below = sample(355,114)
            touch(MotionEvent.ACTION_DOWN,240f)
            game.down(0,1,1.0,0,0)
            touch(MotionEvent.ACTION_MOVE,350f,90f)
            // Right of the original head is now the translated face. Its left edge
            // has vacated x=183, leaving only the translucent trail there.
            assertNotEquals(outside,sample(356))
            assertNotEquals(original,sample(183))
            assertEquals("A diagonal finger must not move a right arrow downward",below,sample(355,114))
            val hit = game.swipe(0,Swipe.RIGHT,1.04,0)
            field.showHit(hit)
            touch(MotionEvent.ACTION_UP,350f,90f)
            val shadow = sample(195)
            assertTrue(android.graphics.Color.green(shadow) > android.graphics.Color.red(shadow)+16)
            assertEquals(Judgement.PERFECT_PLUS,hit?.judgement)
            assertNotEquals(outside,sample(356))
        }
    }

    /**
     * A held tile keeps its pressed face, and the feedback covers exactly the face the thumb took, at every tile size. The
     * sizes come from the field's own head layout (NoteHeadLayout), which sizes a face by the room to its neighbours in
     * continuous steps; the test once expected fixed sizes .51 / .37 / .25 of a lane, which that layout no longer uses
     * (task 9.1), and it sizes an arrow by its room like a tap (the full-size arrows of an earlier version came before it). What stays: a
     * hold and a note before another lane's note get the full face, a closer next note in the same lane leaves less room
     * (gap .27 s smaller than full, gap .18 s smaller still), and an arrow with its next note .21 s later lies between them.
     */
    @Test fun holdKeepsItsPressedFaceAndFeedbackMatchesAllThreeTileSizes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val halves = mutableMapOf<String, Float>()
        instrumentation.runOnMainSync {
            for ((gap,lane,name) in listOf(Triple(1.2,1,"hold"),Triple(.10,2,"other lane"),
                Triple(.27,1,"gap .27"),Triple(.18,1,"gap .18"),Triple(.21,1,"arrow"))) {
                val hold = gap > 1
                val arrow = gap == .21
                val map = Chart(5.0,Difficulty.NORMAL,"0".repeat(64),ChartGenerator.ALGORITHM_VERSION,
                    0,null,listOf(Stage(0,0.0,5.0)),listOf(Note(1.0,1,0,if(hold) 2.0 else null,if(arrow) Swipe.UP else null),Note(1.0+gap,lane,0)))
                val game = HoldGame(map)
                val view = GameView(instrumentation.targetContext)
                view.bind(map,game)
                view.layout(0,0,480,900)
                val line = view.height*.775f
                val x = view.width/2
                fun render() = Bitmap.createBitmap(480,900,Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
                view.showTime(1.0)
                val before = render()
                val now = SystemClock.uptimeMillis()
                view.acceptsInput = true
                val touch = MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,x.toFloat(),line,0)
                try { view.dispatchTouchEvent(touch) } finally { touch.recycle() }
                // The face the thumb took: where and how tall the field laid it out when it was touched.
                val faceY = (privateField(view, "touchedY") as FloatArray)[0]
                val half = (privateField(view, "touchedHalf") as FloatArray)[0]
                assertTrue("$name: the touch took the tile", faceY.isFinite() && half > 0f)
                assertEquals("$name: the tile is at the judgement line", line, faceY, 2f)
                halves[name] = half
                val down = game.down(0,1,1.0,0,0)
                val hit = if (arrow) game.swipe(0,Swipe.UP,1.02,0) else down
                if (hold) {
                    view.showTime(1.20)
                    val held = render()
                    for (dy in listOf(-.86f,-.62f,.62f,.86f)) {
                        val y = (faceY+half*dy).roundToInt()
                        assertEquals("Pressed hold face at y=$y",before.getPixel(x,y),held.getPixel(x,y))
                    }
                    held.recycle()
                }
                val back = render()
                view.showHit(hit)
                val feedback = render()
                val ys = (line.toInt()-110..line.toInt()+110).filter { y ->
                    if (hold || arrow) {
                        val c = feedback.getPixel(x,y)
                        android.graphics.Color.green(c) > android.graphics.Color.red(c)+18 &&
                            android.graphics.Color.green(c) > android.graphics.Color.blue(c)+14
                    } else feedback.getPixel(x,y) != back.getPixel(x,y)
                }
                assertTrue("Missing feedback",ys.isNotEmpty())
                assertEquals("$name: feedback top at the face's top",faceY-half,ys.first().toFloat(),2f)
                assertEquals("$name: feedback bottom at the face's bottom",faceY+half,ys.last().toFloat(),2f)
                before.recycle(); feedback.recycle(); back.recycle()
            }
        }
        val full = halves.getValue("hold")
        assertEquals("Another lane's next note leaves the full face", full, halves.getValue("other lane"), .5f)
        assertTrue("A next note .27 s later in the lane leaves less room: $halves", halves.getValue("gap .27") < full - 2f)
        assertTrue("A next note .18 s later leaves less still: $halves", halves.getValue("gap .18") < halves.getValue("gap .27") - 2f)
        assertTrue("An arrow is sized by its room like a tap: $halves",
            halves.getValue("arrow") > halves.getValue("gap .18") && halves.getValue("arrow") < halves.getValue("gap .27"))
    }

    private fun privateField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
