package cz.garon.pulselane

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import cz.garon.pulselane.core.SourceLink
import cz.garon.pulselane.core.SpotifyLink
import cz.garon.pulselane.core.SpotifyReference
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The same import surfaces are used for pasted links and Android shares. */
internal class ImportMenu(
    private val activity: Activity,
    private val pickFiles: () -> Unit,
    private val importVideo: (String, SongName?) -> Unit
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var dialog: Dialog? = null
    private var kind: String? = null
    private var input: EditText? = null
    private var reference: SpotifyReference? = null
    /** Task 8.8: the title and artist Spotify gave for [reference]. */
    private var track: SpotifyTrack? = null
    private var searched = false
    private var errorMessage = ""
    private var alive = true

    /** The version search and the previews of what it finds; tests put offline fakes here. */
    internal var search: (String, () -> Boolean) -> List<YouTubeSearchResult> = { query, cancelled ->
        EmbeddedAudioDownloader.searchYouTube(activity.applicationContext, query, cancelled)
    }
    internal var previews: (String, () -> Boolean) -> android.graphics.Bitmap? = { id, cancelled ->
        EmbeddedAudioDownloader.preview(id, cancelled)
    }

    fun showSources() {
        val body = panel(string(R.string.import_sources_kicker), string(R.string.import_sources_title), string(R.string.import_sources_description), "sources")
        source(body, "♪", AppLook.Palette.LIME, string(R.string.import_files), string(R.string.import_files_detail)) { dismiss(); pickFiles() }
        source(body, "▶", AppLook.Palette.FAILURE_TEXT, string(R.string.import_youtube), string(R.string.import_youtube_detail)) { showLink(false) }
        source(body, "⌕", AppLook.Palette.MINT, string(R.string.import_spotify), string(R.string.import_spotify_detail)) { showLink(true) }
        button(body, string(R.string.action_close), false) { dismiss() }
    }

    private fun showLink(spotify: Boolean, value: String = "") {
        val body = panel(string(if (spotify) R.string.import_spotify_kicker else R.string.import_link_kicker),
            string(if (spotify) R.string.import_spotify_link_title else R.string.import_link_title),
            if (spotify) string(R.string.import_spotify_link_description)
            else string(R.string.import_link_description), if (spotify) "spotify_link" else "link")
        val field = edit(body, string(if (spotify) R.string.import_spotify_link_hint else R.string.import_link_hint), R.id.import_link)
        field.setText(value)
        // Task 8.8: one tap puts the copied link in the field (the system may show that the clipboard was read).
        button(body, string(R.string.import_paste), false, R.id.import_paste) {
            val clip = activity.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            if (text.isEmpty()) field.error = string(R.string.import_paste_empty)
            else { field.setText(text); field.setSelection(field.text.length); field.error = null }
        }
        button(body, string(if (spotify) R.string.import_find else R.string.import_prepare), true) {
            try {
                val spotifySource = SpotifyLink.parseOrNull(field.text.toString())
                if (spotifySource != null) showSpotify(spotifySource)
                else if (spotify) field.error = string(R.string.import_spotify_link_wrong)
                else {
                    val url = SourceLink.parse(field.text.toString()).canonicalUrl
                    dismiss(); importVideo(url, null)
                }
            } catch (error: IllegalArgumentException) { field.error = error.message }
        }
        button(body, string(R.string.action_back), false) { showSources() }
    }

    fun showSpotify(source: SpotifyReference, query: String = "", searchOnOpen: Boolean = false, known: SpotifyTrack? = null) {
        val body = panel(string(R.string.import_spotify_kicker), string(R.string.import_versions_title),
            string(R.string.import_versions_description), "spotify")
        reference = source
        track = known
        val field = edit(body, string(R.string.import_versions_hint), R.id.spotify_query, uri = false)
        field.setText(query)
        val status = text(string(if (query.isBlank()) R.string.import_versions_loading else R.string.import_versions_check), AppLook.Type.SMALL, MUTED)
        status.id = R.id.spotify_status
        body.addView(status, spacing(12))
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; id = R.id.spotify_results }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                generation.incrementAndGet()
                searched = false
                results.removeAllViews()
                status.text = string(R.string.import_versions_check)
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        fun search() {
            val value = field.text.toString().trim()
            if (value.length < 2) { field.error = string(R.string.import_versions_short); return }
            searched = true
            results.removeAllViews()
            status.text = string(R.string.import_versions_searching)
            async({ cancelled -> search(value, cancelled) }, { found ->
                status.text = if (found.isEmpty()) string(R.string.import_versions_none)
                    else string(R.string.import_versions_choose)
                for (video in found) version(results, video) {
                    // Task 8.8: the library keeps Spotify's title and artist when the search was Spotify's own.
                    val name = nameFor(field.text.toString(), track)
                    dismiss(); importVideo(video.canonicalUrl, name)
                }
            }, {
                status.text = string(R.string.import_versions_failed)
            })
        }
        button(body, string(R.string.import_versions_search), true, R.id.spotify_search) { search() }
        body.addView(results, spacing(4))
        button(body, string(R.string.import_versions_link), false) { showLink(false) }
        button(body, string(R.string.action_close), false) { dismiss() }
        if (query.isBlank()) {
            async({ cancelled -> SpotifyMetadata.fetch(source, cancelled) }, { found ->
                track = found
                // Typing is an explicit correction; never replace it with a late network response.
                if (field.text.isNullOrBlank()) { field.setText(found.query); search() }
                else status.text = string(R.string.import_versions_named, found.artist, found.title)
            }, {
                status.text = string(R.string.import_versions_unnamed)
            })
        } else if (searchOnOpen) search()
    }

    fun showError(message: String) {
        val body = panel(string(R.string.import_error_kicker), string(R.string.import_error_title), message, "error")
        errorMessage = message
        button(body, string(R.string.action_understood), true) { dismiss() }
    }

    fun hide() = dismiss()

    fun save(out: Bundle) {
        out.putString("import.menu", kind)
        out.putString("import.text", input?.text?.toString())
        out.putString("import.spotify", reference?.url)
        out.putString("import.spotify.title", track?.title)
        out.putString("import.spotify.artist", track?.artist)
        out.putBoolean("import.searched", searched)
        out.putString("import.error", errorMessage)
    }

    fun restore(saved: Bundle?) {
        val value = saved?.getString("import.text").orEmpty()
        when (saved?.getString("import.menu")) {
            "sources" -> showSources()
            "link" -> showLink(false, value)
            "spotify_link" -> showLink(true, value)
            "error" -> showError(saved.getString("import.error").orEmpty())
            "spotify" -> saved.getString("import.spotify")?.let { link ->
                runCatching { SpotifyLink.parseOrNull(link) }.getOrNull()?.let {
                    val known = SongName.of(saved.getString("import.spotify.title"), saved.getString("import.spotify.artist"))
                    showSpotify(it, value, saved.getBoolean("import.searched"), known?.let { name -> SpotifyTrack(name.title, name.artist) })
                }
            }
        }
    }

    private fun <T> async(work: (() -> Boolean) -> T, success: (T) -> Unit, failure: () -> Unit) {
        val token = generation.incrementAndGet()
        worker.execute {
            val cancelled = { generation.get() != token || Thread.currentThread().isInterrupted }
            try {
                if (cancelled()) return@execute
                val result = work(cancelled)
                activity.runOnUiThread { if (alive && !cancelled()) success(result) }
            } catch (_: CancellationException) { /* The next dialog/request owns the surface. */ }
            catch (_: Exception) { activity.runOnUiThread { if (alive && !cancelled()) failure() } }
        }
    }

    private fun panel(kicker: String, title: String, description: String, newKind: String): LinearLayout {
        dismiss()
        kind = newKind
        val (current, body) = Panels.open(activity, kicker, title, description) { closed ->
            if (dialog === closed) { generation.incrementAndGet(); dialog = null; kind = null; input = null; reference = null; track = null; searched = false }
        }
        dialog = current
        return body
    }

    private fun edit(body: LinearLayout, hint: String, id: Int, uri: Boolean = true): EditText {
        val field = EditText(activity).apply {
            this.id = id; this.hint = hint; textSize = AppLook.Type.LEAD.toFloat()
            setTextColor(WHITE); setHintTextColor(AppLook.Import.HINT)
            inputType = InputType.TYPE_CLASS_TEXT or if (uri) InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 3; minHeight = dp(56)
            filters = arrayOf(InputFilter.LengthFilter(if (uri) 8192 else 240))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(AppLook.Import.FIELD); cornerRadius = dp(16).toFloat(); setStroke(dp(1), AppLook.Import.FIELD_EDGE)
            }
            backgroundTintList = null
        }
        input = field
        body.addView(field, spacing(12))
        return field
    }

    private fun source(body: LinearLayout, glyph: String, tint: Int, title: String, detail: String, action: () -> Unit) {
        val card = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
            minimumHeight = dp(76)
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(AppLook.Import.RIPPLE),
                Panels.cardFace(activity), null)
            addView(text("", AppLook.Type.PLAY, tint).apply {
                text = Icons.spanned(glyph)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor((tint and 0xffffff) or 0x19000000)
                }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            val labels = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, AppLook.Type.HEADING, WHITE, true))
                addView(text(detail, AppLook.Type.NOTE, MUTED), spacing(4))
            }
            addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            addView(text("", AppLook.Type.HEADING, MUTED).apply { text = Icons.spanned("›") })
            isClickable = true; isFocusable = true; contentDescription = "$title. $detail"
            setOnClickListener { action() }
        }
        body.addView(card, spacing(12))
    }

    /**
     * Task 8.8: one found version: its preview, title, channel and length. The previews load one by one on the worker
     * after the results show; a new search or a closed panel drops the rest.
     */
    private fun version(body: LinearLayout, video: YouTubeSearchResult, action: () -> Unit) {
        val detail = listOfNotNull(video.channel, string(R.string.import_version_length, duration(video.durationSeconds)),
            string(R.string.import_version_tap)).joinToString(" · ")
        val preview = ImageView(activity).apply {
            id = R.id.spotify_preview
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { setColor(AppLook.Import.FIELD); cornerRadius = dp(10).toFloat() }
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(video.title, AppLook.Type.LEAD, WHITE, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            addView(text(detail, AppLook.Type.NOTE, MUTED).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, spacing(4))
        }
        val card = LinearLayout(activity).apply {
            id = R.id.spotify_result; orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(14), dp(12)); minimumHeight = dp(76)
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(AppLook.Import.RIPPLE), Panels.cardFace(activity), null)
            addView(preview, LinearLayout.LayoutParams(dp(112), dp(63)))
            addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            isClickable = true; isFocusable = true; contentDescription = "${video.title}. $detail"
            setOnClickListener { action() }
        }
        body.addView(card, spacing(12))
        val token = generation.get()
        worker.execute {
            if (!alive || generation.get() != token) return@execute
            val image = try { previews(video.videoId) { generation.get() != token || Thread.currentThread().isInterrupted } }
                catch (_: Exception) { null }
            if (image != null) activity.runOnUiThread { if (alive && generation.get() == token) preview.setImageBitmap(image) }
        }
    }

    private fun button(body: LinearLayout, title: String, primary: Boolean, id: Int = View.NO_ID, action: () -> Unit) {
        Panels.button(body, title, if (primary) Panels.Look.PRIMARY else Panels.Look.PLAIN, id, action)
    }

    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = Panels.text(activity, value, size, color, bold)
    private fun string(id: Int, vararg args: Any): String = if (args.isEmpty()) activity.getString(id) else activity.getString(id, *args)
    private fun spacing(top: Int) = Panels.spacing(activity, top)
    private fun dp(value: Int) = Panels.dp(activity, value)
    private fun duration(seconds: Double): String = "${seconds.toInt() / 60}:${(seconds.toInt() % 60).toString().padStart(2, '0')}"
    private fun dismiss() { generation.incrementAndGet(); dialog?.dismiss(); dialog = null; kind = null; input = null; reference = null; track = null; searched = false }
    override fun close() { alive = false; dismiss(); worker.shutdownNow() }

    companion object {
        private val WHITE = Panels.WHITE
        private val MUTED = Panels.MUTED

        /** Task 8.8: Spotify's title and artist for a version found by Spotify's own search; null once the search was edited. */
        internal fun nameFor(query: String, track: SpotifyTrack?): SongName? =
            track?.takeIf { query.trim() == it.query.trim() }?.let { SongName.of(it.title, it.artist) }
    }
}
