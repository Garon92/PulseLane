package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.*

/** Real Android View layout and bitmap rendering. No audio output or mapper changes. */
@RunWith(AndroidJUnit4::class)
class EqualHeadSizeInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val density get() = instrumentation.targetContext.resources.displayMetrics.density

    @Test fun asymmetricChordsKeepEqualFacesAcrossKindsPhasesAndScreenHeights() = onMain {
        for (kind in 0..2) for (time in listOf(2.0, 7.92, 18.0)) for (height in listOf(480, 720)) {
            val chart = fixture(time, kind)
            val view = view(chart, HoldGame(chart), 360, height)
            for (lead in listOf(.4, .12, 0.0)) {
                view.showTime(time - lead)
                val a = face(view, 0)
                val b = face(view, 1)
                val following = face(view, 2)
                assertEquals("kind=$kind time=$time height=$height lead=$lead", a.half, b.half, .0001f)
                assertEquals(a.center, b.center, 0f)
                assertTrue("A following same-lane head remains separated", following.center + following.half < a.center - a.half)
                assertTrue("Visible heads and arrow remain legible", a.half * 2 / density >= 16)
            }
        }
    }

    @Test fun judgingOnePartnerDoesNotResizeTheOtherAndResizeRetainsEquality() = onMain {
        val chart = fixture(18.0, 0)
        val before = chart.toCanonicalJson()
        val session = HoldGame(chart)
        val view = view(chart, session, 360, 480)
        view.showTime(17.9)
        val oldPartner = face(view, 1)
        session.down(10, 0, 18.0, session.inputSegment, 0)
        assertNotNull(session.headJudgementAt(0))
        assertNull(session.headJudgementAt(1))
        view.showTime(17.9)
        assertEquals(oldPartner, face(view, 1))
        resize(view, 480, 720)
        assertEquals(face(view, 0).half, face(view, 1).half, .0001f)
        assertEquals(before, chart.toCanonicalJson())
    }

    @Test fun bitmapContainsMatchingOuterFacesAndVisibleShrunkArrow() = onMain {
        val chart = fixture(18.0, 2)
        val view = view(chart, HoldGame(chart), 360, 480)
        view.showTime(17.86)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            File(instrumentation.targetContext.filesDir, "equal-heads-fixture.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            val report = JSONObject().put("scope", "Actual Android GameView bitmap; fixed chart and clock; no audio playback")
            val dimensions = JSONArray()
            val measured = (0..1).map { i ->
                val face = face(view, i)
                val lane = chart.notes[i].lane
                val centerX = xAt(view, lane + .5f, face.center)
                val laneWidth = xAt(view, lane + 1f, face.center) - xAt(view, lane.toFloat(), face.center)
                val xs = (centerX - laneWidth * .12f).roundToInt()..(centerX + laneWidth * .12f).roundToInt()
                val ys = ceil(face.center - face.half).toInt()..floor(face.center + face.half).toInt()
                val border = ys.filter { y -> xs.any { x -> bitmap.getPixel(x, y) == 0xff64758b.toInt() } }
                assertTrue("Rendered outer border exists for lane=$lane", border.size >= 2)
                val measuredHeight = border.last() - border.first() + 1
                dimensions.put(JSONObject().put("lane", lane).put("halfHeightPixels", face.half)
                    .put("outerBorderHeightPixels", measuredHeight))
                if (i == 1) {
                    val white = ys.sumOf { y -> xs.count { x -> bitmap.getPixel(x, y) == Color.WHITE } }
                    assertTrue("Shrunk arrow has a visible white glyph", white >= 5 * density * density)
                }
                measuredHeight
            }
            report.put("faces", dimensions)
            File(instrumentation.targetContext.filesDir, "equal-heads-report.json").writeText(report.toString(2))
            assertEquals(face(view, 0).half, face(view, 1).half, .0001f)
            assertTrue("Actual rasterized face heights match within two edge pixels", abs(measured[0] - measured[1]) <= 2)
        } finally { bitmap.recycle() }
    }

    private data class Face(val center: Float, val half: Float)

    // Existing rendering methods are used so the same test APK can reproduce the 0.18 failure.
    // The bitmap test independently checks that these dimensions are actually drawn.
    private fun face(view: GameView, index: Int): Face {
        val centers = GameView::class.java.getDeclaredField("centers").apply { isAccessible = true }.get(view) as DoubleArray
        val origin = GameView::class.java.getDeclaredField("origin").apply { isAccessible = true }.getDouble(view)
        val center = GameView::class.java.getDeclaredMethod("centerY", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(view, index) as Float
        val half = GameView::class.java.getDeclaredMethod("halfHeight", Int::class.javaPrimitiveType, Double::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(view, index, centers[index] - origin) as Float
        return Face(center, half)
    }

    private fun xAt(view: GameView, lane: Float, y: Float): Float = GameView::class.java
        .getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(view, lane, y) as Float

    private fun fixture(time: Double, kind: Int): Chart {
        fun stage(t: Double) = (t / 4).toInt()
        val partner = when (kind) {
            1 -> Note(time, 2, stage(time), endTimeSeconds = time + .6)
            2 -> Note(time, 2, stage(time), swipe = Swipe.UP)
            else -> Note(time, 2, stage(time))
        }
        return Chart(20.0, Difficulty.EXTREME, "8".repeat(64),
            ChartGenerator::class.java.getField("ALGORITHM_VERSION").get(null) as String, 0, 120.0,
            (0..4).map { Stage(it, it * 4.0, (it + 1) * 4.0) },
            listOf(Note(time, 0, stage(time)), partner, Note(time + .18, 0, stage(time + .18))))
    }

    private fun view(chart: Chart, session: HoldGame, width: Int, height: Int) = GameView(instrumentation.targetContext).apply {
        resize(this, width, height)
        bind(chart, session)
    }

    private fun resize(view: GameView, width: Int, height: Int) {
        val w = (width * density).roundToInt()
        val h = (height * density).roundToInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
    }

    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
}
