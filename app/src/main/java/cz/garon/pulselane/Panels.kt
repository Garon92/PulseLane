package cz.garon.pulselane

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * Task 8.7: the import's look, shared by every panel of the library (adding music, deleting a song, settings): a rounded card over
 * the dimmed library with a small heading, a title, a line of explanation and the panel's own content below.
 */
internal object Panels {
    val WHITE = AppLook.Palette.TEXT
    val MUTED = AppLook.Palette.TEXT_MUTED
    val MINT = AppLook.Palette.MINT

    /** A button's look: the primary action, a plain outlined one, or a muted red one for what cannot be undone. */
    enum class Look { PRIMARY, PLAIN, DANGER }

    /** Shows a panel; returns it and the body for its own content. [dismissed] runs with the panel when it closes. */
    fun open(activity: Activity, kicker: String, title: String, description: String, dismissed: (Dialog) -> Unit = {}): Pair<Dialog, LinearLayout> {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, AppLook.Space.PANEL_PADDING), dp(activity, AppLook.Space.PANEL_PADDING), dp(activity, AppLook.Space.PANEL_PADDING), dp(activity, AppLook.Space.PANEL_BOTTOM))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, AppLook.Palette.PANEL_GRADIENT.copyOf()).apply {
                cornerRadius = dp(activity, AppLook.Space.PANEL_RADIUS).toFloat(); setStroke(dp(activity, AppLook.Space.EDGE), AppLook.Palette.PANEL_EDGE)
            }
        }
        root.addView(text(activity, kicker, AppLook.Type.KICKER, AppLook.Palette.LIME, true).apply { letterSpacing = .13f })
        root.addView(text(activity, title, AppLook.Type.TITLE, WHITE, true), spacing(activity, AppLook.Space.TEXT_GAP))
        root.addView(text(activity, description, AppLook.Type.BODY, MUTED).apply { setLineSpacing(dp(activity, AppLook.Space.LINE_GAP).toFloat(), 1f) },
            spacing(activity, AppLook.Space.TEXT_GAP))
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body, spacing(activity, AppLook.Space.BODY_GAP))
        val scroll = ScrollView(activity).apply { isFillViewport = false; addView(root) }
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(scroll)
            setOnDismissListener { dismissed(this) }
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            show()
            window?.setLayout(minOf(dp(activity, AppLook.Space.PANEL_MAX_WIDTH), activity.resources.displayMetrics.widthPixels - dp(activity, AppLook.Space.PANEL_SIDES)), -2)
            window?.setDimAmount(AppLook.PANEL_DIM)
        }
        return dialog to body
    }

    fun button(body: LinearLayout, title: String, look: Look, id: Int = View.NO_ID, action: () -> Unit): Button {
        val context = body.context
        val button = Button(context).apply {
            this.id = id
            text = title
            isAllCaps = false
            minWidth = 0
            fitGameLabel(AppLook.Type.BODY, lines = 2)
            when (look) {
                Look.PRIMARY -> StageStyle.button(this, AppLook.Palette.BUTTON, AppLook.Palette.BUTTON_TEXT_DARK, primary = true)
                Look.PLAIN -> StageStyle.button(this, AppLook.Palette.BUTTON, WHITE, outline = true)
                Look.DANGER -> StageStyle.button(this, AppLook.Palette.DANGER, AppLook.Palette.DANGER_TEXT, outline = true)
            }
            setOnClickListener { action() }
        }
        body.addView(button, LinearLayout.LayoutParams(-1, dp(context, AppLook.Space.BUTTON_HEIGHT)).apply { topMargin = dp(context, AppLook.Space.BUTTON_GAP) })
        return button
    }

    /** The face of a card inside a panel, as the import's sources have it. */
    fun cardFace(context: Context) = GradientDrawable().apply {
        setColor(AppLook.Palette.CARD); cornerRadius = dp(context, AppLook.Space.CARD_RADIUS).toFloat(); setStroke(dp(context, AppLook.Space.EDGE), AppLook.Palette.CARD_EDGE)
    }

    /** A card for a group of settings, added to [body]; returns it for its content. */
    fun card(body: LinearLayout): LinearLayout {
        val context = body.context
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, AppLook.Space.CARD_LEFT), dp(context, AppLook.Space.CARD_VERTICAL), dp(context, AppLook.Space.CARD_RIGHT), dp(context, AppLook.Space.CARD_VERTICAL))
            background = cardFace(context)
        }
        body.addView(card, spacing(context, AppLook.Space.SECTION_GAP))
        return card
    }

    /** A switch in the panel's colours: mint when on. */
    fun tint(switch: Switch) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        switch.thumbTintList = ColorStateList(states, intArrayOf(MINT, MUTED))
        switch.trackTintList = ColorStateList(states, intArrayOf(AppLook.Palette.TRACK_ON, AppLook.Palette.TRACK_OFF))
    }

    /** A slider in the panel's colours. */
    fun tint(slider: SeekBar) {
        slider.progressTintList = ColorStateList.valueOf(MINT)
        slider.thumbTintList = ColorStateList.valueOf(MINT)
        slider.progressBackgroundTintList = ColorStateList.valueOf(AppLook.Palette.TRACK_OFF)
    }

    fun text(context: Context, value: String, size: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value; textSize = size.toFloat(); setTextColor(color); includeFontPadding = false
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }
    fun spacing(context: Context, top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, top) }
    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
}
