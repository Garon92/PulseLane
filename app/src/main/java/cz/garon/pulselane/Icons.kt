package cz.garon.pulselane

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Task 8.7: the app's icons are drawn here, not taken from a font. A character in a text only stands for an icon
 * ([GLYPHS]); [IconSpan] draws it in its place, so the phone's font, an emoji presentation or a font the owner picked on
 * the phone cannot change its shape, weight or colour. Paths are on a 24 × 24 grid.
 */
internal object Icons {
    /** [line] is the stroke width of a line icon; 0 is a filled shape with softly rounded corners. [width] is in ems. */
    enum class Kind(val line: Float, val width: Float) {
        PLUS(2.6f, 1f), GEAR(0f, 1f), LEFT(2.8f, 1f), RIGHT(2.8f, 1f), PLAY(0f, 1f), PAUSE(0f, 1f), CLOCK(2f, 1f),
        CHECK(2.6f, 1f), STAR(0f, .92f), STAR_EMPTY(1.9f, .92f), DIAMOND(0f, .8f), EYE(2.2f, 1f), SEARCH(2.4f, 1f),
        SOUND(2f, 1f), MUTED(2f, 1f), MORE(0f, 1f), NOTE(2f, 1f)
    }

    /** The characters that stand for an icon. Their meaning reads in the code and in tests; the font never draws them. */
    val GLYPHS = mapOf('＋' to Kind.PLUS, '⚙' to Kind.GEAR, '‹' to Kind.LEFT, '›' to Kind.RIGHT, '▶' to Kind.PLAY,
        'Ⅱ' to Kind.PAUSE, '◷' to Kind.CLOCK, '✓' to Kind.CHECK, '★' to Kind.STAR, '☆' to Kind.STAR_EMPTY, '◆' to Kind.DIAMOND,
        '◉' to Kind.EYE, '⌕' to Kind.SEARCH, '⋯' to Kind.MORE, '♪' to Kind.NOTE,
        '\uE001' to Kind.SOUND, '\uE002' to Kind.MUTED)

    /** The middle of an icon in a line of text, in ems above the baseline: about the middle of a capital letter. */
    const val MIDDLE = .35f
    private const val SOFT = 1f
    private val paths = Kind.entries.map(::path)

    /** [text] with every icon character drawn as its icon; other spans stay. */
    fun spanned(text: CharSequence): CharSequence {
        if (text.none { it in GLYPHS }) return text
        val out = SpannableStringBuilder(text)
        for (i in text.indices) {
            val kind = GLYPHS[text[i]] ?: continue
            if (out.getSpans(i, i + 1, IconSpan::class.java).isNotEmpty()) continue
            // A replacement is drawn without the text's colour spans, so the icon carries their colour itself.
            val color = out.getSpans(i, i + 1, ForegroundColorSpan::class.java).lastOrNull()?.foregroundColor
            out.setSpan(IconSpan(kind, color), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return out
    }

    /** Draws [kind] in a square of side [size] around ([cx], [cy]) in [ink]'s colour; changes only [ink]'s style. */
    fun draw(canvas: Canvas, kind: Kind, cx: Float, cy: Float, size: Float, ink: Paint) {
        ink.isAntiAlias = true
        ink.style = if (kind.line > 0f) Paint.Style.STROKE else Paint.Style.FILL_AND_STROKE
        ink.strokeWidth = if (kind.line > 0f) kind.line else SOFT
        ink.strokeCap = Paint.Cap.ROUND
        ink.strokeJoin = Paint.Join.ROUND
        val saved = canvas.save()
        canvas.translate(cx - size / 2, cy - size / 2)
        canvas.scale(size / 24f, size / 24f)
        canvas.drawPath(paths[kind.ordinal], ink)
        canvas.restoreToCount(saved)
    }

    private fun path(kind: Kind) = Path().apply {
        fun at(radius: Float, degrees: Float, cx: Float = 12f, cy: Float = 12f, first: Boolean = false) {
            val a = Math.toRadians(degrees.toDouble())
            val x = cx + radius * cos(a).toFloat(); val y = cy + radius * sin(a).toFloat()
            if (first) moveTo(x, y) else lineTo(x, y)
        }
        when (kind) {
            Kind.PLUS -> { moveTo(5f, 12f); lineTo(19f, 12f); moveTo(12f, 5f); lineTo(12f, 19f) }
            // A ring with a hole and eight teeth that grow out of it: a cog, not a sun with loose rays (brightness).
            Kind.GEAR -> {
                fillType = Path.FillType.EVEN_ODD
                for (k in 0 until 8) {
                    val c = k * 45f - 90f
                    at(7.6f, c - 15f, first = k == 0); at(10.4f, c - 9f); at(10.4f, c + 9f); at(7.6f, c + 15f); at(7.6f, c + 22.5f)
                }
                close()
                addCircle(12f, 12f, 3.6f, Path.Direction.CCW)
            }
            Kind.LEFT -> { moveTo(14.5f, 5f); lineTo(8f, 12f); lineTo(14.5f, 19f) }
            Kind.RIGHT -> { moveTo(9.5f, 5f); lineTo(16f, 12f); lineTo(9.5f, 19f) }
            Kind.PLAY -> { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }
            Kind.PAUSE -> { addRect(6.5f, 5.5f, 10f, 18.5f, Path.Direction.CW); addRect(14f, 5.5f, 17.5f, 18.5f, Path.Direction.CW) }
            Kind.CLOCK -> { addCircle(12f, 12f, 8.6f, Path.Direction.CW); moveTo(12f, 7.4f); lineTo(12f, 12f); lineTo(15.3f, 14f) }
            Kind.CHECK -> { moveTo(5f, 12.5f); lineTo(10f, 17.2f); lineTo(19f, 7.2f) }
            // A gap around the star, so a row of five reads as five.
            Kind.STAR, Kind.STAR_EMPTY -> { for (k in 0 until 10) at(if (k % 2 == 0) 8.6f else 3.8f, k * 36f - 90f, cy = 12.9f, first = k == 0); close() }
            Kind.DIAMOND -> { moveTo(12f, 4.5f); lineTo(18f, 12f); lineTo(12f, 19.5f); lineTo(6f, 12f); close() }
            // Watch mode: an open eye, its lids meeting in points and a round iris.
            // The library overview: a lens with its handle down to the right.
            Kind.SEARCH -> { addCircle(10.4f, 10.4f, 5.9f, Path.Direction.CW); moveTo(14.8f, 14.8f); lineTo(19.6f, 19.6f) }
            Kind.MORE -> for (x in listOf(5f, 12f, 19f)) addCircle(x, 12f, 1.65f, Path.Direction.CW)
            Kind.NOTE -> {
                addCircle(8f, 17f, 3f, Path.Direction.CW)
                moveTo(11f, 17f); lineTo(11f, 4f); lineTo(18f, 6f); lineTo(18f, 9f); lineTo(11f, 7f)
            }
            Kind.SOUND, Kind.MUTED -> {
                moveTo(3f, 9f); lineTo(7f, 9f); lineTo(12f, 5f); lineTo(12f, 19f)
                lineTo(7f, 15f); lineTo(3f, 15f); close()
                if (kind == Kind.SOUND) {
                    moveTo(15.5f, 9f); quadTo(18f, 12f, 15.5f, 15f)
                    moveTo(18f, 6f); quadTo(23.5f, 12f, 18f, 18f)
                } else {
                    moveTo(16f, 9.5f); lineTo(21f, 14.5f); moveTo(16f, 14.5f); lineTo(21f, 9.5f)
                }
            }
            Kind.EYE -> { moveTo(2.8f, 12f); quadTo(12f, 2.6f, 21.2f, 12f); quadTo(12f, 21.4f, 2.8f, 12f); close(); addCircle(12f, 12f, 3.3f, Path.Direction.CW) }
        }
    }
}

/**
 * Task 8.7: draws [kind] in place of one character of a text, as wide as [Icons.Kind.width] ems and as tall as the line;
 * its colour is [color] or the text's. Size and position follow the text size only, not the font.
 */
internal class IconSpan(val kind: Icons.Kind, private val color: Int? = null) : ReplacementSpan() {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return (paint.textSize * kind.width).roundToInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        ink.color = color ?: paint.color
        val size = paint.textSize
        Icons.draw(canvas, kind, x + size * kind.width / 2, y - size * Icons.MIDDLE, size, ink)
    }
}
