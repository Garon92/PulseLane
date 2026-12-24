package cz.garon.pulselane

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import cz.garon.pulselane.core.Chart
import java.util.Locale
import kotlin.math.roundToInt

/** Pause sits over the frozen lanes. The ring shows where play will resume. */
internal class PausePanel(context: Context, sleeve: SongSleeve?, store: SleeveStore, chart: Chart?, position: Double,
    message: String?, fresh: Boolean, interrupted: Boolean, resume: () -> Unit, restart: () -> Unit, library: () -> Unit,
    share: (() -> Unit)? = null, spots: SpotActions? = null,
    /** Review of 30. 11. 2026: practice of the stage the pause is in, straight from the pause. */
    practice: RecapView.PracticeOffer? = null,
) : ScrollView(context) {
    init {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        setBackgroundColor(AppLook.Palette.PAUSE_SCRIM)
        val compact = resources.configuration.screenHeightDp < 490
        val wide = compact && resources.configuration.screenWidthDp >= 660
        val stage = chart?.stages?.indexOfLast { it.startSeconds <= position }?.coerceAtLeast(0) ?: 0
        fun accent(index: Int) = AppLook.Field.STAGE_ACCENTS[index.coerceIn(AppLook.Field.STAGE_ACCENTS.indices)]
        val container = FrameLayout(context)
        addView(container, LayoutParams(-1, -2))
        val hue = sleeve?.displayHue?.toFloat() ?: 230f
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(if (compact) 12 else 22), dp(20), dp(if (compact) 8 else 12))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                SleeveCarousel.color(hue, .38f, .23f), AppLook.Palette.PAUSE_CARD_MIDDLE, AppLook.Palette.PAUSE_CARD_END)).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), AppLook.Palette.PAUSE_EDGE)
            }
        }
        val width = minOf(if (wide) 520 else 388, resources.configuration.screenWidthDp - 32)
        container.addView(card, FrameLayout.LayoutParams(dp(width.coerceAtLeast(1)), -2, Gravity.CENTER))
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        card.addView(header)
        val info = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        header.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        val title = context.getString(if (interrupted) R.string.pause_interrupted else R.string.pause_title)
        info.addView(label(title, if (interrupted || sleeve == null) AppLook.Type.PLAY else AppLook.Type.BODY,
            if (interrupted) AppLook.Palette.FAILURE_TEXT else MainActivity.ACCENT, true).apply {
            isAccessibilityHeading = true
            if (!interrupted) {
                text = Icons.spanned("Ⅱ  ${title.uppercase()}")
                contentDescription = title
                letterSpacing = .09f
            }
        })
        sleeve?.let {
            info.addView(label(it.title, if (compact) AppLook.Type.SONG else AppLook.Type.PLAY, MainActivity.WHITE, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                letterSpacing = -.02f
            }, row(if (compact) 3 else 6))
            if (it.artist.isNotBlank()) info.addView(label(it.artist, AppLook.Type.SMALL, MainActivity.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, row(3))
            val disc = SleeveCarousel(context).apply {
                discOnly = true
                interactive = false
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                items = listOf(it)
                cover = store::cached
                chart?.let { map -> scoreRing((position / map.durationSeconds).toFloat().coerceIn(0f, 1f), accent(stage), 0f) }
            }
            val size = dp(if (compact) 68 else 90)
            header.addView(disc, LinearLayout.LayoutParams(size, size).apply { marginStart = dp(8) })
        }
        if (chart != null && chart.stages.isNotEmpty()) {
            val meta = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            card.addView(meta, row(if (compact) 8 else 19))
            val level = chart.difficulty.ordinal
            meta.addView(label(context.getString(MainActivity.LEVEL_NAMES[level]).uppercase(), AppLook.Type.NOTE, MainActivity.LEVEL_COLORS[level], true))
            meta.addView(label(context.getString(R.string.pause_stage, (stage + 1).toString(), chart.stages.size.toString()),
                AppLook.Type.NOTE, MainActivity.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            meta.addView(label("${clock(position)} / ${clock(chart.durationSeconds)}", AppLook.Type.NOTE, MainActivity.MUTED).apply {
                fontFeatureSettings = "tnum"
            })
            val line = LinearLayout(context)
            card.addView(line, row(8))
            for ((index, part) in chart.stages.withIndex()) {
                val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    progressTintList = ColorStateList.valueOf(accent(index))
                    progressBackgroundTintList = ColorStateList.valueOf(AppLook.Palette.STAGE_TRACK)
                    max = 1000
                    progress = ((position - part.startSeconds) / (part.endSeconds - part.startSeconds) * max).roundToInt().coerceIn(0, max)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                line.addView(bar, LinearLayout.LayoutParams(0, dp(6), (part.endSeconds - part.startSeconds).toFloat()).apply {
                    if (index > 0) marginStart = dp(4)
                })
            }
        }
        if (!message.isNullOrBlank()) card.addView(label(message, AppLook.Type.BODY, MainActivity.MUTED), row(10))
        fun action(title: String, primary: Boolean, id: Int, run: () -> Unit) = Button(context).apply {
            text = if (primary && !fresh) Icons.spanned("▶  $title") else title
            contentDescription = title
            isAllCaps = false
            if (id != View.NO_ID) this.id = id
            minWidth = 0
            minimumWidth = 0
            StageStyle.button(this, AppLook.Palette.PAUSE_BUTTON, if (primary) AppLook.Palette.PAUSE_GOLD_TEXT else MainActivity.WHITE, primary, !primary)
            fitGameLabel(if (primary) AppLook.Type.HEADING else AppLook.Type.BODY)
            setOnClickListener { run() }
        }
        val main = action(context.getString(if (fresh) R.string.pause_new_attempt else R.string.pause_resume), true,
            if (interrupted) R.id.game_restart else R.id.game_resume, if (fresh) restart else resume)
        card.addView(main, row(if (compact) 14 else 22, if (compact) 48 else 54))
        val actions = LinearLayout(context)
        card.addView(actions, row(8))
        if (!fresh) actions.addView(action(context.getString(R.string.pause_restart), false, R.id.game_restart, restart),
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        val drill = practice?.let { action(context.getString(R.string.result_practice, it.stage.toString()), false, R.id.pause_practice, it.start) }
        // Keep all three secondary actions in reach without scrolling on a phone turned sideways.
        if (wide && drill != null) actions.addView(drill, LinearLayout.LayoutParams(0, dp(48), 1.2f).apply { marginEnd = dp(8) })
        actions.addView(action(context.getString(R.string.action_library), false, View.NO_ID, library), LinearLayout.LayoutParams(0, dp(48), 1f))
        if (!wide && drill != null) card.addView(drill, row(8, 48))
        // The attempt log goes out through the system share sheet; it holds no song names, paths or audio (task 3.3).
        if (share != null) card.addView(action(context.getString(R.string.pause_share_diagnostics), false, R.id.game_share_diagnostics, share), row(8, 48))
        if (spots != null) card.addView(spots.link(context, dp(10)), row(6))
    }

    private fun label(value: String, sp: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        includeFontPadding = false
        textSize = sp.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun row(top: Int, height: Int = -2) = LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)).apply { topMargin = dp(top) }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    private fun clock(t: Double) = String.format(Locale.ROOT, "%d:%02d", t.toInt()/60, t.toInt()%60)
}
