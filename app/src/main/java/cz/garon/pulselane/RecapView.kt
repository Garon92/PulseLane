package cz.garon.pulselane

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.*
import cz.garon.pulselane.core.*
import kotlin.math.roundToInt

internal class RecapView(context: Context, sleeve: SongSleeve, store: SleeveStore, chart: Chart, result: GameResult,
                         failure: String?, retry: () -> Unit, library: () -> Unit,
                         hint: cz.garon.pulselane.core.CalibrationHint.Suggestion? = null,
                         acceptHint: (cz.garon.pulselane.core.CalibrationHint.Suggestion) -> Unit = {},
                         spots: SpotActions? = null, progress: AttemptProgress? = null,
                         nextSong: (() -> Unit)? = null,
                         /** False when the same results are built again for a turned or resized screen: no count-up. */
                         countUp: Boolean = true, hintAccepted: Boolean = false,
                         /** Practice of one stage: where a failed attempt ended, or the most misses. */
                         practice: PracticeOffer? = null) : LinearLayout(context) {
    /** The practice the results offer: the stage's number among the map's stages (1 is the first) and how to start it. */
    class PracticeOffer(val stage: Int, val start: () -> Unit)

    private val compact = resources.configuration.screenHeightDp < 620
    private var tally: ValueAnimator? = null
    val record: TextView
    /** Task 8.2: after a failed attempt, how far any attempt on this map got; filled in once the store has answered. */
    val best: TextView
    init {
        val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        orientation = if (wide) HORIZONTAL else VERTICAL
        // Share one viewport so even a long calibration hint and the old record fit at large font scales.
        // The disc takes the available space first. Scrolling only starts when the content really needs it.
        val content = LinearLayout(context).apply {
            orientation = this@RecapView.orientation
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(if (compact) 3 else 12), dp(18), dp(if (compact) 3 else 10))
        }
        val viewport = ScrollView(context).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(-1, -2))
        }
        addView(viewport, LayoutParams(-1, -1))
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r-l != or-ol || b-t != ob-ot) background = StageStyle.backdrop(sleeve.displayHue.toFloat(), r-l, b-t)
        }
        val difficulty = chart.difficulty
        // Keeping the song and its score together leaves the other column free for rewards and controls.
        val album = if (!wide) content else LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            content.addView(this, LayoutParams(0, -1, 1f).apply { marginEnd = dp(12) })
        }
        album.addView(text(sleeve.title, if (compact) AppLook.Type.SONG else 22, MainActivity.WHITE, true).apply {
            isAccessibilityHeading = true
            maxLines = if (compact) 1 else 2
            ellipsize = TextUtils.TruncateAt.END
            letterSpacing = -.025f
        }, space(if (compact) 2 else 6))
        val meta = LinearLayout(context).apply { gravity = Gravity.CENTER }
        album.addView(meta, space(if (compact) 2 else 5))
        if (sleeve.artist.isNotBlank()) {
            meta.addView(text(sleeve.artist, AppLook.Type.SMALL, MainActivity.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp((resources.configuration.screenWidthDp * (if (wide) .22f else .50f)).toInt())
            }, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        }
        meta.addView(text(context.getString(MainActivity.LEVEL_NAMES[difficulty.ordinal]).uppercase(), AppLook.Type.NOTE,
            MainActivity.LEVEL_COLORS[difficulty.ordinal], true).apply { letterSpacing = .08f })
        val art=SleeveCarousel(context).apply {
            discOnly=true; interactive=false; isClickable=false; isFocusable=false; items=listOf(sleeve); cover=store::cached
            contentDescription=context.getString(R.string.result_sleeve, sleeve.title)
        }
        val dial = FrameLayout(context).apply { minimumHeight = dp(if (compact) 44 else 128) }
        dial.addView(art,FrameLayout.LayoutParams(-1,-1))
        album.addView(dial, LayoutParams(-1, 0, 1f))
        val info=LinearLayout(context).apply { orientation=VERTICAL; gravity=Gravity.CENTER }
        content.addView(info, if (wide) LayoutParams(0, -1, 1.35f) else LayoutParams(-1, -2))
        val thresholds = difficulty.starThresholds()
        val stars = if (failure == null) thresholds.map {
            text("★", if (compact) 18 else 28, MainActivity.MUTED)
        } else emptyList()
        val reward = LinearLayout(context).apply {
            orientation = if (compact && resources.configuration.fontScale <= 1.1f) HORIZONTAL else VERTICAL
            gravity = Gravity.CENTER
        }
        info.addView(reward, space(2))
        if (stars.isNotEmpty()) {
            val line = LinearLayout(context).apply { gravity = Gravity.CENTER; clipChildren = false }
            stars.forEach { line.addView(it, LayoutParams(-2, -2).apply { setMargins(dp(1), 0, dp(1), 0) }) }
            reward.addView(line, LayoutParams(-2, -2).apply {
                if (reward.orientation == HORIZONTAL) marginEnd = dp(10) else bottomMargin = dp(2)
            })
            art.ringStops = thresholds.map { it.toFloat() / difficulty.scoreLimit }
        }
        val badge = text("", if (compact) AppLook.Type.SMALL else AppLook.Type.HEADING, MainActivity.GOLD, true).apply {
            id = R.id.result_medal
            letterSpacing = .1f
            isAccessibilityHeading = true
        }
        reward.addView(badge, LayoutParams(-2, -2))
        val score = text("",if(compact) 22 else 47,MainActivity.WHITE,true).apply {
            id=R.id.result_score
            fontFeatureSettings = "tnum"
            letterSpacing = -.025f
        }
        val counter = LinearLayout(context).apply { orientation=VERTICAL; gravity=Gravity.CENTER }
        score.typeface = Typeface.create("sans-serif-condensed",Typeface.BOLD)
        score.setShadowLayer(dp(5).toFloat(),0f,dp(1).toFloat(),AppLook.Palette.SCORE_SHADOW)
        val maximum = text(context.getString(R.string.result_maximum, MainActivity.points(difficulty.scoreLimit)),AppLook.Type.SMALL,MainActivity.WHITE,true)
        maximum.setShadowLayer(dp(3).toFloat(),0f,1f,AppLook.Palette.MAXIMUM_SHADOW)
        counter.addView(score)
        counter.addView(maximum)
        dial.addView(counter,FrameLayout.LayoutParams(-1,-2,Gravity.CENTER))
        dial.addOnLayoutChangeListener { _,l,t,r,b,_,_,_,_ ->
            val diameter = art.discDiameter(r-l,b-t)
            // In a very short split-screen window keep the numbers readable without drawing the ring across them.
            val textOnly = diameter < dp(80)
            art.visibility = if (textOnly) INVISIBLE else VISIBLE
            score.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (textOnly) dp(22).toFloat() else diameter * .225f)
            maximum.setTextSize(TypedValue.COMPLEX_UNIT_PX, (diameter * .066f).coerceIn(dp(10).toFloat(), dp(18).toFloat()))
        }
        val total = difficulty.points(result.score)
        fun display(points: Int, pulse: Float) {
            val medal = if (failure == null) difficulty.medalAt(points) else Medal.NONE
            val color = when {
                failure != null -> AppLook.Palette.FAILURE_TEXT
                medal == Medal.NONE -> AppLook.Palette.NO_MEDAL
                else -> GameActivity.medalColor(medal)
            }
            art.scoreRing(points.toFloat()/difficulty.scoreLimit, color, pulse)
            score.text = MainActivity.points(points)
            val earned = thresholds.count { points >= it }
            stars.forEachIndexed { i, star ->
                star.setTextColor(if(i < earned) MainActivity.GOLD else AppLook.Palette.STAR_EMPTY)
                val size = if (i == earned - 1 && medal == Medal.NONE) 1f + .40f*pulse else 1f
                star.scaleX = size
                star.scaleY = size
            }
            badge.text = if (failure != null) context.getString(R.string.result_failed) else GameActivity.medalName(context, medal)
            badge.setTextColor(color)
            badge.scaleX = if (medal != Medal.NONE) 1f + .13f*pulse else 1f
            badge.scaleY = badge.scaleX
        }
        if (countUp && failure == null && total > 0 && ValueAnimator.areAnimatorsEnabled()) {
            // Give the closely spaced 97–100% rewards time to register separately.
            val milestones = thresholds + difficulty.medalThresholds.map { it.first }
            val stops = (milestones + total)
                .filter { it <= total }.distinct().sorted()
            display(0,0f)
            tally = ValueAnimator.ofFloat(0f, stops.lastIndex.toFloat() + 1f).apply {
                duration = (stops.size * 345L)
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val position = it.animatedValue as Float
                    val index = position.toInt().coerceAtMost(stops.lastIndex)
                    val fraction = (position-index).coerceIn(0f,1f)
                    val from = stops[index]
                    val to = stops.getOrElse(index+1) { total }
                    val pulse = if (index > 0 && from in milestones) 1f - fraction else 0f
                    display(from + ((to-from)*fraction).roundToInt(), pulse)
                }
            }
        } else display(total, 0f)
        record = text(failure ?: context.getString(R.string.result_saving), AppLook.Type.SMALL,
            if (failure == null) MainActivity.GOLD else MainActivity.WHITE, true).apply { id = R.id.result_record }
        if (failure != null && reward.orientation == HORIZONTAL) {
            reward.addView(record, LayoutParams(-2, -2).apply { marginStart = dp(10) })
        } else info.addView(record, space(if (compact) 3 else 7))
        // Task 8.2: after a failed attempt, the stage and time it reached and the furthest any attempt got.
        if (failure != null && progress != null) {
            info.addView(text(context.getString(R.string.result_progress, progress.stage.toString(), progress.stages.toString(), MainActivity.clock(progress.playedSeconds), MainActivity.clock(progress.playSeconds)),
                15,MainActivity.WHITE,true).apply { id=R.id.result_progress },space(if(compact) 3 else 6))
        }
        best=text("",AppLook.Type.NOTE,MainActivity.MUTED).apply { id=R.id.result_best; visibility=if(failure != null && progress != null) VISIBLE else GONE }
        info.addView(best,space(3))
        // Task 8.2: after a completed attempt, how far the nearest star or medal is.
        if (failure == null) NextGoal.of(difficulty, total)?.let { goal ->
            info.addView(text(goalLine(context, goal),AppLook.Type.NOTE,MainActivity.MUTED).apply { id=R.id.result_goal },space(3))
        }
        info.addView(breakdown(result), space(if (compact) 4 else 14))
        // Chapter 11: the practice sits beside the buttons below; after a completed run upright, where four would not fit,
        // in a row of its own above them that says why this stage, or on a small screen beside the calibration's button.
        val ownRow = practice.takeIf { failure == null && !wide }
        val besideHint = ownRow.takeIf { hint != null && compact }
        // One tap accepts a calibration that centres the player's typical touch (task 3.5).
        if (hint != null) {
            info.addView(text(hint.text,AppLook.Type.NOTE,MainActivity.WHITE).apply { id=R.id.result_calibration_hint },space(if(compact) 5 else 10))
            val adjust = action(context.getString(R.string.result_calibration_set, hint.calibrationMs.toString()), false, lines = 2).apply {
                id = R.id.result_calibration_accept
            }
            fun accepted() { adjust.text=context.getString(R.string.result_calibration_done, hint.calibrationMs.toString()); adjust.isEnabled=false }
            adjust.setOnClickListener { acceptHint(hint); accepted() }
            if (hintAccepted) accepted()
            // Task 8.7: every button at least 48 dp tall, on small screens too.
            val row=LinearLayout(context).apply { gravity=Gravity.CENTER }
            row.addView(adjust,LayoutParams(0,-1,1f))
            if (besideHint != null) row.addView(action(context.getString(R.string.result_practice, besideHint.stage.toString()),false,besideHint.start)
                .apply { id=R.id.result_practice },LayoutParams(0,-1,1f).apply { marginStart=dp(8) })
            info.addView(row,LayoutParams(-1,dp(48)).apply { topMargin=dp(if(compact) 2 else 4) })
        }
        val actions=LinearLayout(context).apply { gravity=Gravity.CENTER }
        // After a failed attempt the primary action is another try, after a completed one the next song.
        val forward = nextSong.takeIf { failure == null }
        val drill = practice.takeIf { ownRow == null }
        if (ownRow != null && besideHint == null) info.addView(action(context.getString(R.string.result_practice_misses, ownRow.stage.toString()),false,ownRow.start)
            .apply { id=R.id.result_practice },LayoutParams(-1,dp(48)).apply { topMargin=dp(if(compact) 4 else 10) })
        actions.addView(action(context.getString(R.string.result_retry),failure != null,retry).apply { id=R.id.result_retry },LayoutParams(0,-1,1f).apply { marginEnd=dp(8) })
        actions.addView(action(context.getString(R.string.action_library),failure == null && forward == null,library).apply { id=R.id.result_library },
            LayoutParams(0,-1,1f).apply { if (forward != null || drill != null) marginEnd=dp(8) })
        if (drill != null) actions.addView(action(context.getString(R.string.result_practice, drill.stage.toString()),false,drill.start)
            .apply { id=R.id.result_practice },LayoutParams(0,-1,1.25f).apply { if (forward != null) marginEnd=dp(8) })
        if (forward != null) actions.addView(action(context.getString(R.string.result_next),true,forward).apply { id=R.id.result_next },LayoutParams(0,-1,1.4f))
        info.addView(actions,LayoutParams(-1,dp(if(compact) 48 else 52)).apply { topMargin=dp(if(compact) 4 else 12) })
        if (spots != null) info.addView(spots.link(context, dp(if(compact) 4 else 8)),space(if(compact) 2 else 6))
    }

    /** Each grade uses the colour seen over its lane. The strip shows the share of all judged notes. */
    private fun breakdown(result: GameResult): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            val padding = dp(if (compact) 3 else 11)
            setPadding(dp(4), padding, dp(4), padding)
            background = GradientDrawable().apply {
                setColor(AppLook.Palette.RECAP_BOX)
                cornerRadius = dp(AppLook.Space.CARD_RADIUS).toFloat()
                setStroke(dp(1), AppLook.Palette.RECAP_BOX_EDGE)
            }
        }
        val judgments = LinearLayout(context).apply { gravity = Gravity.CENTER }
        card.addView(judgments, space(0))
        val strip = LinearLayout(context).apply {
            background = GradientDrawable().apply { setColor(MainActivity.BG); cornerRadius = dp(2).toFloat() }
            clipToOutline = true
        }
        val grades = listOf(
            Triple(R.string.tally_perfect_plus, result.perfectPlusCount, AppLook.Field.PERFECT_PLUS),
            Triple(R.string.tally_perfect, result.perfectCount, AppLook.Field.PERFECT),
            Triple(R.string.tally_great, result.greatCount, AppLook.Field.GREAT),
            Triple(R.string.tally_miss, result.missCount, AppLook.Field.MISS)
        )
        for ((name, value, color) in grades) {
            val cell = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER }
            cell.addView(text(value.toString(), if (compact) AppLook.Type.SONG else 23, color, true))
            cell.addView(text(context.getString(name), if (compact) AppLook.Type.KICKER else AppLook.Type.NOTE, MainActivity.MUTED))
            judgments.addView(cell, LayoutParams(0, -2, 1f))
            if (value > 0) strip.addView(View(context).apply { setBackgroundColor(color) }, LayoutParams(0, -1, value.toFloat()))
        }
        if (!compact && strip.childCount > 0) {
            card.addView(strip, LayoutParams(-1, dp(4)).apply { setMargins(dp(12), dp(10), dp(12), 0) })
        }
        val stats = context.getString(R.string.result_stats, result.accuracyPercent, result.maxCombo, result.strayTapCount)
        card.addView(text(stats, if (compact) AppLook.Type.NOTE else AppLook.Type.SMALL, MainActivity.WHITE), space(if (compact) 3 else 9))
        return card
    }
    /** Task 8.2: a new personal record pulses a few times in gold, when animations are on. */
    fun celebrateRecord(animate: Boolean = true) {
        record.background = GradientDrawable().apply { cornerRadius=dp(13).toFloat(); setColor(AppLook.Palette.RECORD_FACE); setStroke(dp(1),MainActivity.GOLD) }
        val vertical = dp(if (compact) 2 else 5)
        record.setPadding(dp(14),vertical,dp(14),vertical)
        // A badge as wide as its text, in the middle.
        (record.layoutParams as? LayoutParams)?.let { it.width = LayoutParams.WRAP_CONTENT; it.gravity = Gravity.CENTER_HORIZONTAL; record.layoutParams = it }
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) return
        ValueAnimator.ofFloat(0f, 3f).apply {
            duration = 1500
            addUpdateListener {
                val phase = (it.animatedValue as Float) % 1f
                val scale = 1f + .14f * kotlin.math.sin(phase * Math.PI).toFloat()
                record.scaleX = scale; record.scaleY = scale
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { record.scaleX = 1f; record.scaleY = 1f }
            })
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tally?.start()
    }

    override fun onDetachedFromWindow() {
        tally?.end()
        tally = null
        super.onDetachedFromWindow()
    }

    private fun action(s: String, primary: Boolean, click: (() -> Unit)? = null, lines: Int = 1) = Button(context).apply {
        text=s; isAllCaps=false; minHeight=0; minimumHeight=0; setPadding(0,0,0,0)
        StageStyle.button(this, AppLook.Palette.RECAP_BUTTON, if(primary) MainActivity.BG else MainActivity.WHITE, primary, outline=true)
        fitGameLabel(if (primary) AppLook.Type.LEAD else AppLook.Type.BODY, lines)
        if (click != null) setOnClickListener { click() }
    }
    private fun text(s:String,size:Int,color:Int,bold:Boolean=false)=TextView(context).apply {
        text=Icons.spanned(s); textSize=size.toFloat(); gravity=Gravity.CENTER; setTextColor(color); includeFontPadding=false
        if(bold) typeface=Typeface.create("sans-serif-medium",Typeface.BOLD)
    }
    private fun space(top:Int)=LayoutParams(-1,-2).apply { topMargin=dp(top) }

    companion object {
        /** Task 8.2: "Do 4. hvězdy chybí 1 240 bodů", "Do zlata chybí 300 bodů". */
        fun goalLine(context: android.content.Context, goal: NextGoal): String {
            val target = goal.star?.let { context.getString(R.string.goal_star, it.toString()) } ?: context.getString(when (goal.medal) {
                Medal.BRONZE -> R.string.goal_bronze; Medal.SILVER -> R.string.goal_silver; Medal.GOLD -> R.string.goal_gold; Medal.PLATINUM -> R.string.goal_platinum
                Medal.DIAMOND -> R.string.goal_diamond; Medal.DIAMOND_PERFECT -> R.string.goal_diamond_perfect; else -> R.string.goal_other
            })
            val line = when (goal.missing) { 1 -> R.string.goal_one; in 2..4 -> R.string.goal_few; else -> R.string.goal_many }
            return context.getString(line, target, MainActivity.points(goal.missing))
        }

        /** Task 8.2: the furthest-progress line after a failed attempt, from what the store had before it. */
        fun bestLine(context: android.content.Context, progress: AttemptProgress, previousSeconds: Double?): String = when {
            previousSeconds == null || progress.playedSeconds > previousSeconds + 1e-6 -> context.getString(R.string.result_furthest_now)
            previousSeconds >= progress.playSeconds - 1e-6 -> context.getString(R.string.result_map_finished)
            else -> context.getString(R.string.result_furthest, MainActivity.clock(previousSeconds), MainActivity.clock(progress.playSeconds))
        }
    }
    private fun dp(n:Int)=(n*resources.displayMetrics.density+.5f).toInt()
}
