package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.7: the library's neighbouring sleeves peek in at the edges, and a hard fling skips several songs while a normal
 * swipe moves one. Saves files/carousel-peek.png; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class CarouselInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun sleeves(count: Int) = (0 until count).map { SongSleeve("Song number $it", "Artist", 40 + it * 37, null) }

    @Test fun theNeighbouringSleevesPeekInAtBothEdges() {
        instrumentation.runOnMainSync {
            val carousel = SleeveCarousel(instrumentation.targetContext)
            fun render(count: Int, position: Int) = Bitmap.createBitmap(1080, 900, Bitmap.Config.ARGB_8888).also {
                carousel.items = sleeves(count); carousel.position = position
                carousel.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
                carousel.layout(0, 0, 1080, 900)
                carousel.draw(Canvas(it))
            }
            // Pixels drawn in the outer 5 % of the width, along the middle of the shelf.
            fun edge(bitmap: Bitmap, xs: IntRange) = xs.count { x -> Color.alpha(bitmap.getPixel(x, 450)) > 0 }
            val middle = render(3, 1)
            assertTrue("The previous sleeve peeks in on the left", edge(middle, 0 until 54) > 40)
            assertTrue("The next sleeve peeks in on the right", edge(middle, 1026 until 1080) > 40)
            File(instrumentation.targetContext.filesDir, "carousel-peek.png").outputStream().use { check(middle.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val first = render(3, 0)
            assertEquals("Nothing before the first song", 0, edge(first, 0 until 54))
            assertTrue(edge(first, 1026 until 1080) > 40)
            val single = render(1, 0)
            assertEquals(0, edge(single, 0 until 54) + edge(single, 1026 until 1080))
            // The selected cover is opaque; the neighbours are drawn see-through, so the background dims them.
            assertEquals(255, Color.alpha(middle.getPixel(540, 450)))
            val edgeAlpha = (1040 until 1080).maxOf { Color.alpha(middle.getPixel(it, 450)) }
            assertTrue("The neighbours are dimmed ($edgeAlpha)", edgeAlpha in 1..200)
            listOf(middle, first, single).forEach(Bitmap::recycle)
        }
    }

    @Test fun aHardFlingSkipsSeveralSongsAndASwipeMovesOne() {
        val stride = 700f
        assertEquals("A short slow drag stays", 0, SleeveCarousel.stepsFor(-50f, -100f, stride))
        assertEquals("A slow drag far enough moves on", 1, SleeveCarousel.stepsFor(-200f, -100f, stride))
        assertEquals("…or back", -1, SleeveCarousel.stepsFor(200f, 100f, stride))
        assertEquals("A light flick moves on", 1, SleeveCarousel.stepsFor(-40f, -800f, stride))
        assertEquals("A normal swipe moves one song", 1, SleeveCarousel.stepsFor(-300f, -2500f, stride))
        assertEquals("A hard fling skips several", 3, SleeveCarousel.stepsFor(-300f, -5000f, stride))
        assertEquals("At most five", 5, SleeveCarousel.stepsFor(-300f, -20_000f, stride))
        assertEquals("A flick back against the drag stays", 0, SleeveCarousel.stepsFor(-200f, 1500f, stride))
        assertEquals("Backwards too", -3, SleeveCarousel.stepsFor(300f, 5000f, stride))
    }

    @Test fun aFlingAcrossTheLibrarySkipsSongsAndASlowDragMovesOne() {
        val density = instrumentation.targetContext.resources.displayMetrics.density
        assertEquals("A slow drag", 1, swipe(.4f, 600, density))
        // Half the width at about 6 000 dp a second.
        assertTrue("A hard fling", swipe(.5f, (540 / (6 * density)).toLong(), density) >= 3)
    }

    /** Swipes a library of ten songs from the first one left by [fraction] of its width in [millis]; returns the song it shows. */
    private fun swipe(fraction: Float, millis: Long, density: Float): Int {
        var selected = -1
        lateinit var surface: LibrarySwipeSurface
        instrumentation.runOnMainSync {
            surface = LibrarySwipeSurface(instrumentation.targetContext)
            surface.deck.items = sleeves(10); surface.deck.position = 0; surface.deck.interactive = true
            surface.deck.select = { selected = it }
            surface.addView(surface.deck, FrameLayout.LayoutParams(-1, -1))
            surface.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            surface.layout(0, 0, 1080, 900)
        }
        val start = SystemClock.uptimeMillis()
        val steps = 6
        fun send(action: Int, at: Long, x: Float) = instrumentation.runOnMainSync {
            val event = MotionEvent.obtain(start, start + at, action, x, 450f, 0)
            try { surface.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0, 900f)
        for (k in 1..steps) send(MotionEvent.ACTION_MOVE, millis * k / steps, 900f - 1080 * fraction * k / steps)
        send(MotionEvent.ACTION_UP, millis, 900f - 1080 * fraction)
        val deadline = SystemClock.uptimeMillis() + 3_000
        while (selected < 0 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(30)
        assertTrue("density $density", selected >= 0)
        return selected
    }
}
