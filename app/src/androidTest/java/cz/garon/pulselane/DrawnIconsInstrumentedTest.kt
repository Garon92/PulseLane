package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Spanned
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Task 8.7: icons are drawn by the app, not by the phone's font. The screens' own tests check with [typedIcons] that no
 * icon or other symbol on them is left to the font.
 */
@RunWith(AndroidJUnit4::class)
class DrawnIconsInstrumentedTest {
    @Test fun everyIconLooksTheSameInEveryFont() {
        for ((glyph, kind) in Icons.GLYPHS) {
            val text = Icons.spanned("$glyph") as Spanned
            val span = text.getSpans(0, 1, IconSpan::class.java).single()
            assertEquals(kind, span.kind)
            val pictures = listOf(Typeface.DEFAULT, Typeface.SERIF, Typeface.MONOSPACE).map { face ->
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 96f; color = Color.WHITE; typeface = face }
                assertEquals("$kind is as wide in every font", (96 * kind.width).roundToInt(), span.getSize(paint, text, 0, 1, null))
                Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).also { span.draw(Canvas(it), text, 0, 1, 16f, 0, 100, 128, paint) }
            }
            val drawn = (0 until 128).sumOf { y -> (0 until 128).count { x -> Color.alpha(pictures[0].getPixel(x, y)) > 128 } }
            assertTrue("$kind draws a shape ($drawn pixels)", drawn > 300)
            assertTrue("$kind looks the same in every font", pictures.all { it.sameAs(pictures[0]) })
            pictures.forEach(Bitmap::recycle)
        }
    }

    @Test fun theSettingsIconIsACogNotASun() {
        // A sun (the brightness icon) is a full disc with loose rays around it; a cog is a ring with a hole in the middle
        // and teeth that grow out of the ring.
        val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        Icons.draw(Canvas(bitmap), Icons.Kind.GEAR, 120f, 120f, 240f, Paint().apply { color = Color.WHITE })
        fun solid(units: Float, degrees: Int): Boolean {
            val a = Math.toRadians(degrees.toDouble())
            return Color.alpha(bitmap.getPixel((120 + units * 10 * cos(a)).toInt(), (120 + units * 10 * sin(a)).toInt())) > 128
        }
        assertFalse("A hole in the middle", solid(0f, 0))
        assertTrue("A closed ring around the hole", (0 until 360).all { solid(5.5f, it) })
        val teeth = (0 until 360).count { solid(9.5f, it) && !solid(9.5f, (it + 359) % 360) }
        assertEquals("Eight teeth on the ring", 8, teeth)
        bitmap.recycle()
    }
}

/**
 * Task 8.7: every icon character and every other symbol (Unicode "So") in the texts shown under [root] that the font would
 * draw, because no [IconSpan] draws it instead; empty when the app draws them all.
 */
internal fun typedIcons(root: View): List<String> {
    val found = mutableListOf<String>()
    fun walk(view: View) {
        if (view is TextView && view.isShown) {
            val text = view.text
            text.forEachIndexed { i, c ->
                val symbol = c in Icons.GLYPHS || Character.getType(c) == Character.OTHER_SYMBOL.toInt() || c.isSurrogate()
                if (symbol && !(text is Spanned && text.getSpans(i, i + 1, IconSpan::class.java).isNotEmpty())) found += "'$c' in \"$text\""
            }
        }
        if (view is ViewGroup) for (k in 0 until view.childCount) walk(view.getChildAt(k))
    }
    walk(root)
    return found
}
