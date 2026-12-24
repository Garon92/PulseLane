package cz.garon.pulselane

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.yausername.youtubedl_android.YoutubeDL
import cz.garon.pulselane.core.SourceLink
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Owns one private temporary directory until repository.importDownloaded has returned. */
data class DownloadedAudio(val file: File, val title: String, val sourceUrl: String, val cover: File? = null,
                           /** Task 8.8: the artist the shared link named; the video's own title has none. */
                           val artist: String? = null) : Closeable {
    override fun close() { file.parentFile?.deleteRecursively() }

    /** Task 8.8: with the title and artist a shared link named, when it named them. */
    internal fun named(name: SongName?): DownloadedAudio = name?.let { copy(title = it.title, artist = it.artist) } ?: this
}

data class YouTubeSearchResult(val videoId: String, val title: String, val durationSeconds: Double, val thumbnailUrl: String?,
                               /** Task 8.8: the channel that published the video, to tell an official upload from a cover. */
                               val channel: String? = null) {
    val canonicalUrl: String get() = "https://www.youtube.com/watch?v=$videoId"
}

/** Blocking worker API. No accounts, cookies, remote code updates, shell, or audio playback. */
object EmbeddedAudioDownloader {
    const val YTDLP_VERSION = "2026.12.12"
    const val YTDLP_SHA256 = "64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf"
    private const val MAX_BYTES = 100L * 1024 * 1024
    private const val MAX_SECONDS = 600
    private const val MAX_OUTPUT_BYTES = 8 * 1024 * 1024
    private const val METADATA_TIMEOUT_MS = 90_000L
    private const val DOWNLOAD_TIMEOUT_MS = 8 * 60_000L
    private const val FAILURE = "Zvuk z YouTube se nepodařilo stáhnout. Zkus to později nebo vyber vlastní zvukový soubor."

    /** A failure of the download that this module explains in Czech itself (FailureText keeps its message). */
    class Failure(message: String) : IOException(message)
    private const val ANOTHER = "Vyber jinou verzi nebo vlastní zvukový soubor."
    private const val ANOTHER_LOWER = "vyber jinou verzi nebo vlastní zvukový soubor."

    private data class Runtime(val python: File, val quickJs: File, val home: File, val script: File, val launcher: File, val diagnostics: File)

    @Volatile private var ready: Runtime? = null

    /** Fixed-input offline instrumentation hook. Does not expose URLs, credentials, or stderr. */
    internal fun runtimeDiagnostics(context: Context, cancelled: () -> Boolean = { false }, waitForCancellation: Boolean = false): JSONObject {
        val runtime = initialize(context.applicationContext)
        val work = File(context.cacheDir, "runtime-check-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val arguments = listOf(runtime.script.absolutePath, runtime.quickJs.absolutePath) +
                if (waitForCancellation) listOf("--wait-for-cancel") else emptyList()
            return JSONObject(execute(runtime, work, arguments, 30_000, cancelled, null, runtime.diagnostics).trim())
        } finally { work.deleteRecursively() }
    }

    /** Flat search metadata only. Selecting a result still requires the full download validation. */
    fun searchYouTube(context: Context, query: String, cancelled: () -> Boolean = { false }): List<YouTubeSearchResult> {
        val text = query.trim()
        require(text.length in 1..240 && text.none { it.isISOControl() }) { "Hledej podle krátkého názvu skladby a interpreta." }
        checkCancelled(cancelled)
        val runtime = initialize(context.applicationContext)
        val parent = File(context.cacheDir, "youtube-imports").apply { check(isDirectory || mkdirs()) }
        val work = File(parent, UUID.randomUUID().toString()).apply { check(mkdir()) }
        try {
            val output = execute(runtime, work, runtimeOptions(runtime) + listOf(
                "--flat-playlist", "--skip-download", "--dump-single-json", "--playlist-end", "5",
                "--ignore-errors", "ytsearch5:$text"
            ), METADATA_TIMEOUT_MS, cancelled, null)
            return parseSearchResults(JSONObject(output))
        } finally { work.deleteRecursively() }
    }

    internal fun parseSearchResults(metadata: JSONObject): List<YouTubeSearchResult> {
        val entries = metadata.optJSONArray("entries") ?: return emptyList()
        return (0 until minOf(entries.length(), 5)).mapNotNull { index ->
            val item = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id")
            if (!id.matches(Regex("[A-Za-z0-9_-]{11}"))) return@mapNotNull null
            val duration = item.optDouble("duration", Double.NaN)
            if (!duration.isFinite() || duration <= 0 || duration > MAX_SECONDS || item.optBoolean("is_live") ||
                item.optString("live_status") in setOf("is_live", "is_upcoming", "post_live")) return@mapNotNull null
            val title = cleanTitle(item, id)
            YouTubeSearchResult(id, title, duration, thumbnailUrl(item, id), cleanChannel(item))
        }.distinctBy { it.videoId }
    }

    fun download(
        context: Context,
        url: String,
        cancelled: () -> Boolean,
        progress: (String) -> Unit
    ): DownloadedAudio {
        val source = SourceLink.parse(url)
        checkCancelled(cancelled)
        progress("Připravuji stahování…")
        val runtime = try { initialize(context.applicationContext) } catch (_: Exception) {
            throw Failure("Stahovací modul se nepodařilo připravit. Zkontroluj volné místo nebo aktualizuj aplikaci.")
        }
        checkCancelled(cancelled)
        val root = File(context.cacheDir, "youtube-imports").apply { mkdirs() }
        val work = File(root, UUID.randomUUID().toString())
        if (!work.mkdir()) throw Failure("Pro stažení zvuku není dost místa.")
        var transferred = false
        try {
            progress("Ověřuji video a délku…")
            val common = downloadOptions(runtime)
            val metadataText = execute(runtime, work,
                common + listOf("--skip-download", "--dump-single-json", source.canonicalUrl),
                METADATA_TIMEOUT_MS, cancelled, null)
            val metadata = try { JSONObject(metadataText.trim()) } catch (_: Exception) { throw Failure(FAILURE) }
            require(metadata.optString("id") == source.videoId && metadata.optString("_type", "video") == "video") {
                "Podporovaný je pouze jeden konkrétní videozáznam."
            }
            val live = metadata.optString("live_status")
            require(!metadata.optBoolean("is_live") && live !in setOf("is_live", "is_upcoming", "post_live")) {
                "Živé vysílání ani nedokončený záznam zatím nelze importovat."
            }
            val duration = metadata.optDouble("duration", Double.NaN)
            require(duration.isFinite() && duration > 0 && duration <= MAX_SECONDS) {
                "Video musí mít známou délku nejvýše 10 minut."
            }
            require(metadata.optString("availability") !in setOf("private", "premium_only", "subscriber_only", "needs_auth")) {
                "Podporované je pouze veřejně dostupné video bez přihlášení."
            }
            require(metadata.optLong("filesize", 0L) <= MAX_BYTES) { "Zvuk je větší než 100 MB." }
            val title = cleanTitle(metadata, source.videoId)
            // Reuse this exact validated extraction. The pinned load-info-json path
            // sanitizes private filename fields; our output template is always private.
            // If a signed media URL expires, yt-dlp may re-extract this canonical URL.
            metadata.put("webpage_url", source.canonicalUrl)
            metadata.remove("additional_urls")
            val info = File(work, "source.info.json")
            info.writeText(metadata.toString())
            progress("Stahuji zvuk…")
            execute(runtime, work, common + listOf(
                "--no-continue", "--clean-info-json", "--max-filesize", MAX_BYTES.toString(),
                "--match-filter", "!is_live & duration <= $MAX_SECONDS",
                "--output", File(work, "audio.%(ext)s").absolutePath,
                "--load-info-json", info.absolutePath
            ), DOWNLOAD_TIMEOUT_MS, cancelled, progress)
            checkCancelled(cancelled)
            val audio = work.listFiles().orEmpty().filter {
                it.isFile && it.name.startsWith("audio.") && it.extension.lowercase() in setOf("m4a", "webm", "opus", "ogg", "mp4", "aac")
            }.singleOrNull() ?: throw Failure(FAILURE)
            require(audio.length() in 1..MAX_BYTES) { "Zvuk je prázdný nebo větší než 100 MB." }
            progress("Připravuji obal skladby…")
            val cover = thumbnailUrl(metadata, source.videoId)?.let { fetchThumbnail(it, work, cancelled) }
            info.delete()
            checkCancelled(cancelled)
            transferred = true
            return DownloadedAudio(audio, title, source.canonicalUrl, cover)
        } finally {
            if (!transferred) work.deleteRecursively()
        }
    }

    /**
     * Task 8.8: the audio yt-dlp takes, best first: AAC in stereo, any stereo, then AAC, then any audio. A mono upload
     * no longer wins over a stereo one just for its container, nor (since 21. 12. 2026) a surround track over stereo: it is
     * three times the size, and a phone would only mix it down.
     */
    internal const val AUDIO_FORMAT = "bestaudio[ext=m4a][audio_channels=2]/bestaudio[audio_channels=2]/" +
        "bestaudio[ext=m4a][audio_channels>2]/bestaudio[audio_channels>2]/bestaudio[ext=m4a]/bestaudio"

    private fun downloadOptions(runtime: Runtime) = runtimeOptions(runtime) + listOf(
        "--no-playlist",
        "--format", AUDIO_FORMAT, "--fixup", "never"
    )

    /**
     * Task 8.8: the format id yt-dlp picks from a saved video description [info] with the download's own options, offline
     * (`--load-info-json`, `--simulate`); for the tests of [AUDIO_FORMAT].
     */
    internal fun chosenFormat(context: Context, info: JSONObject): String {
        val runtime = initialize(context.applicationContext)
        val parent = File(context.cacheDir, "youtube-imports").apply { check(isDirectory || mkdirs()) }
        val work = File(parent, UUID.randomUUID().toString()).apply { check(mkdir()) }
        try {
            val file = File(work, "source.info.json").apply { writeText(info.toString()) }
            return execute(runtime, work, downloadOptions(runtime) + listOf("--simulate", "--print", "format_id",
                "--load-info-json", file.absolutePath), METADATA_TIMEOUT_MS, { false }, null).trim()
        } finally { work.deleteRecursively() }
    }

    private fun runtimeOptions(runtime: Runtime) = listOf(
        "--ignore-config", "--no-plugin-dirs", "--no-remote-components", "--no-cache-dir",
        "--no-colors", "--no-warnings", "--no-progress", "--socket-timeout", "15", "--retries", "2",
        "--fragment-retries", "2", "--concurrent-fragments", "1", "--no-js-runtimes",
        "--js-runtimes", "quickjs:${runtime.quickJs}"
    )

    private fun cleanTitle(metadata: JSONObject, id: String) = metadata.optString("title", "YouTube $id")
        .filterNot { it.isISOControl() }.trim().take(180).ifBlank { "YouTube $id" }

    private fun cleanChannel(metadata: JSONObject): String? = metadata.optString("channel").ifBlank { metadata.optString("uploader") }
        .filterNot { it.isISOControl() }.trim().take(80).ifBlank { null }

    /** Task 8.8: the small preview of a found video (320 × 180), from YouTube's own image host. */
    internal fun previewUrl(id: String): String? = trustedThumbnailUrl("https://i.ytimg.com/vi/$id/mqdefault.jpg", id)

    /** The preview of video [id] for the version picker, at most [PREVIEW_EDGE] pixels wide; null when it cannot be had. */
    internal fun preview(id: String, cancelled: () -> Boolean = { false }): Bitmap? {
        val url = previewUrl(id) ?: return null
        val bytes = fetchImage(url, cancelled) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 4096 || bounds.outHeight > 4096) return null
        var scale = 1
        while (bounds.outWidth / scale > PREVIEW_EDGE) scale *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = scale })
    }

    private const val PREVIEW_EDGE = 320

    internal fun trustedThumbnailUrl(value: String, id: String): String? = runCatching {
        require(id.matches(Regex("[A-Za-z0-9_-]{11}")) && value.length in 1..4096)
        val uri = URI(value)
        require(uri.scheme == "https" && uri.rawUserInfo == null && uri.port == -1 && uri.rawFragment == null)
        require(uri.host in setOf("i.ytimg.com", "i1.ytimg.com", "i2.ytimg.com", "i3.ytimg.com", "i4.ytimg.com", "img.youtube.com"))
        require(uri.rawAuthority == uri.host)
        require(uri.rawPath.matches(Regex("/(?:vi|vi_webp)/${Regex.escape(id)}/[A-Za-z0-9_.-]+")))
        uri.toASCIIString()
    }.getOrNull()

    private fun thumbnailUrl(metadata: JSONObject, id: String): String? {
        val thumbnails = metadata.optJSONArray("thumbnails")
        val candidates = if (thumbnails == null) emptyList() else (0 until minOf(thumbnails.length(), 100))
            .mapNotNull { thumbnails.optJSONObject(it) }
            .sortedByDescending { minOf(it.optInt("width", 0), 1280).toLong() * minOf(it.optInt("height", 0), 720) }
            .map { it.optString("url") }
        return (candidates + metadata.optString("thumbnail")).firstNotNullOfOrNull { trustedThumbnailUrl(it, id) }
    }

    private fun fetchThumbnail(url: String, work: File, cancelled: () -> Boolean): File? {
        val pending = File(work, "cover.pending")
        try {
            val bytes = fetchImage(url, cancelled) ?: return null
            checkCancelled(cancelled)
            val normalized = SongCover.normalize(bytes, cancelled) ?: return null
            pending.outputStream().use { it.write(normalized) }
            checkCancelled(cancelled)
            val target = File(work, SongCover.FILE_NAME)
            check(pending.renameTo(target))
            return target
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { return null }
        finally { pending.delete() }
    }

    /** The bytes of a trusted image URL within 10 s and [SongCover.MAX_INPUT_BYTES]; null when that fails. */
    private fun fetchImage(url: String, cancelled: () -> Boolean): ByteArray? {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var connection: HttpURLConnection? = null
        try {
            fun checkpoint() {
                checkCancelled(cancelled)
                check(SystemClock.elapsedRealtime() < deadline) { "Thumbnail deadline" }
            }
            checkpoint()
            val remote = (URL(url).openConnection() as HttpURLConnection).also { connection = it }
            remote.instanceFollowRedirects = false
            remote.connectTimeout = 3_000; remote.readTimeout = 1_000
            remote.setRequestProperty("Accept", "image/jpeg,image/png,image/webp")
            check(remote.responseCode == HttpURLConnection.HTTP_OK)
            check(remote.contentLengthLong <= SongCover.MAX_INPUT_BYTES)
            val bytes = remote.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val block = ByteArray(8192)
                while (true) {
                    checkpoint()
                    val count = input.read(block)
                    if (count < 0) break
                    check(out.size() + count <= SongCover.MAX_INPUT_BYTES)
                    out.write(block, 0, count)
                }
                out.toByteArray()
            }
            checkpoint()
            return bytes
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { return null }
        finally { connection?.disconnect() }
    }

    /** The pinned bundle includes EJS; no GitHub/NPM code is fetched on the device. */
    @Synchronized private fun initialize(context: Context): Runtime {
        ready?.let { return it }
        val bin = File(context.applicationInfo.nativeLibraryDir)
        val provenance = JSONObject(context.assets.open("runtime/provenance.json").bufferedReader().use { it.readText() })
        val hashes = provenance.getJSONObject("nativeSha256")
        for (name in listOf("libpython.so", "libpython.zip.so", "libqjs.so")) {
            val actual = sha256(File(bin, name))
            check(hashes.keys().asSequence().any { it.endsWith("/$name") && hashes.getString(it) == actual }) { "Runtime integrity: $name" }
        }
        YoutubeDL.init(context)
        val home = File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr")
        check(File(home, "etc/tls/cert.pem").isFile)
        val dir = File(context.noBackupFilesDir, "pulselane-downloader").apply { mkdirs() }
        fun install(asset: String, hash: String): File {
            val target = File(dir, asset)
            if (!target.isFile || sha256(target) != hash) {
                val pending = File(dir, "$asset.pending")
                try {
                    context.assets.open("runtime/$asset").use { input -> pending.outputStream().use { input.copyTo(it) } }
                    check(sha256(pending) == hash)
                    check(pending.renameTo(target))
                } finally { pending.delete() }
            }
            return target
        }
        return Runtime(File(bin, "libpython.so"), File(bin, "libqjs.so"), home,
            install("yt-dlp", YTDLP_SHA256), install("launcher.py", provenance.getString("launcherSha256")),
            install("diagnostics.py", provenance.getString("diagnosticsSha256"))).also { ready = it }
    }

    private fun execute(
        runtime: Runtime, work: File, arguments: List<String>, timeoutMs: Long,
        cancelled: () -> Boolean, progress: ((String) -> Unit)?, entryPoint: File = runtime.script
    ): String {
        checkCancelled(cancelled)
        val pidFile = File(work, "process-${UUID.randomUUID()}.pid")
        val command = listOf(runtime.python.absolutePath, runtime.launcher.absolutePath, pidFile.absolutePath,
            entryPoint.absolutePath) + arguments
        val process = try {
            // yt-dlp can emit codec warnings even with --no-warnings. Mixing stderr into
            // --dump-single-json corrupts otherwise successful metadata.
            ProcessBuilder(command).directory(work).redirectErrorStream(false).apply {
                environment().apply {
                    put("PYTHONHOME", runtime.home.absolutePath)
                    put("LD_LIBRARY_PATH", File(runtime.home, "lib").absolutePath)
                    put("SSL_CERT_FILE", File(runtime.home, "etc/tls/cert.pem").absolutePath)
                    put("HOME", work.absolutePath)
                    put("TMPDIR", work.absolutePath)
                    put("PYTHONNOUSERSITE", "1")
                    put("PYTHONUNBUFFERED", "1")
                    remove("PYTHONPATH")
                }
            }.start()
        } catch (_: IOException) { throw Failure("Stahovací modul na tomto zařízení nelze spustit.") }
        process.outputStream.close()
        val output = ByteArrayOutputStream()
        val errors = ByteArrayOutputStream()
        val overflow = AtomicBoolean(false)
        fun readPipe(stream: InputStream, target: ByteArrayOutputStream, limit: Int, name: String) = thread(name = name, isDaemon = true) {
            try {
                stream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (target.size() + count <= limit) target.write(buffer, 0, count)
                        else overflow.set(true)
                    }
                }
            } catch (_: IOException) { /* Closing the process also closes its pipe. */ }
        }
        val reader = readPipe(process.inputStream, output, MAX_OUTPUT_BYTES, "youtube-output")
        val errorReader = readPipe(process.errorStream, errors, 512 * 1024, "youtube-error")
        val start = SystemClock.elapsedRealtime()
        var lastProgress = 0L
        try {
            while (true) {
                checkCancelled(cancelled)
                val now = SystemClock.elapsedRealtime()
                if (now - start > timeoutMs) throw Failure("Stažení trvá příliš dlouho. Zkus jinou síť nebo vlastní zvukový soubor.")
                val files = work.walkTopDown().filter { it.isFile }.toList()
                val bytes = files.filter { it.name.startsWith("audio.") }.sumOf { it.length() }
                if (bytes > MAX_BYTES || files.sumOf { it.length() } > MAX_BYTES + MAX_OUTPUT_BYTES + SongCover.MAX_INPUT_BYTES)
                    throw Failure("Zvuk je větší než 100 MB.")
                if (overflow.get()) throw Failure(FAILURE)
                if (progress != null && now - lastProgress >= 750) {
                    progress("Stahuji zvuk: ${bytes / (1024 * 1024)} MB")
                    lastProgress = now
                }
                if (process.waitFor(150, TimeUnit.MILLISECONDS)) break
            }
            reader.join(1_000)
            errorReader.join(1_000)
            checkCancelled(cancelled)
            if (reader.isAlive || errorReader.isAlive || overflow.get()) throw Failure(FAILURE)
            val text = output.toString(Charsets.UTF_8.name())
            if (process.exitValue() != 0) throw Failure(explain(text + "\n" + errors.toString(Charsets.UTF_8.name())))
            return text
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException()
        } finally {
            stopProcess(process, pidFile)
            process.inputStream.close()
            process.errorStream.close()
            // Do not return ownership or remove the job while its output reader is still active.
            val interrupted = Thread.interrupted()
            try {
                reader.join(1_000)
                errorReader.join(1_000)
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (interrupted) Thread.currentThread().interrupt()
            pidFile.delete()
        }
    }

    private fun stopProcess(process: Process, pidFile: File) {
        // Only our trusted launcher creates this PID inside the private unique job directory.
        val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull()
        fun signal(value: Int) {
            if (pid != null && pid > 1 && pid != android.os.Process.myPid()) {
                runCatching { Os.kill(-pid, value) }
            }
        }
        signal(OsConstants.SIGTERM)
        if (process.isAlive) process.destroy()
        try { process.waitFor(300, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        // Also terminate a remaining JS child after the parent has exited.
        signal(OsConstants.SIGKILL)
        if (process.isAlive) process.destroyForcibly()
        val interrupted = Thread.interrupted()
        try { process.waitFor(1_000, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    /**
     * Task 8.8: what a failed download means for the player, from the downloader's output. Its ERROR lines decide (a warning
     * may name a cause that did not stop it), the most specific cause first, and every message says what to try next.
     */
    internal fun explain(output: String): String {
        val all = output.lowercase()
        val text = output.lines().filter { it.trimStart().startsWith("ERROR:") }.joinToString("\n").lowercase().ifEmpty { all }
        fun has(vararg words: String) = words.any { it in text }
        return when {
            has("not a bot") -> "YouTube teď stahování z této sítě blokuje (chce ověřit, že nejde o robota). Zkus to později nebo přes jinou síť, případně vyber vlastní zvukový soubor."
            has("confirm your age", "age-restricted", "age restricted", "inappropriate for some users") ->
                "Video je omezené věkem a bez přihlášení ho stáhnout nejde. $ANOTHER"
            has("private video") -> "Video je soukromé. $ANOTHER"
            has("members-only", "channel's members", "join this channel") -> "Video je jen pro členy kanálu. $ANOTHER"
            has("music premium", "premium members", "requires payment") -> "Video je jen pro předplatitele. $ANOTHER"
            has("sign in", "login required", "needs_auth") -> "Video vyžaduje přihlášení. $ANOTHER"
            has("your country", "geo restrict", "geo-restrict", "your location") -> "Video není v této zemi dostupné. $ANOTHER"
            has("copyright") -> "Video je zablokované kvůli autorským právům. $ANOTHER"
            has("live event", "premieres in", "this live stream") -> "Živé vysílání ani premiéru zatím nelze importovat. Zkus to po jejím skončení."
            has("video unavailable", "video is unavailable", "this video is not available", "content isn't available",
                "has been removed", "has been terminated", "no longer available") ->
                "Video na YouTube už není (bylo odstraněno nebo skryto). $ANOTHER"
            has("http error 429", "too many requests") -> "YouTube teď odmítá další stahování (příliš mnoho požadavků). Zkus to za pár minut."
            has("no space left") -> "V telefonu došlo místo. Uvolni místo a zkus to znovu."
            has("max-filesize", "larger than") -> "Zvuk je větší než 100 MB."
            // A change of YouTube the pinned downloader does not follow yet; the formats then look missing too.
            "nsig extraction failed" in all || "signature extraction failed" in all || has("unable to extract", "please report this issue") ->
                "YouTube změnil svou stránku a vestavěný stahovač jí zatím nerozumí. Pomůže aktualizace aplikace; zatím vyber vlastní zvukový soubor."
            has("requested format is not available") -> "YouTube k tomuto videu nenabídl zvuk ke stažení. $ANOTHER"
            has("http error 403", "forbidden") -> "YouTube stažení odmítl. Zkus to za chvíli znovu, jinak $ANOTHER_LOWER"
            has("timed out", "network is unreachable", "name resolution", "failed to resolve", "no address associated", "connection reset",
                "connection refused", "no route to host", "unable to download webpage", "[ssl", "certificate verify failed") ->
                "Nepodařilo se spojit s YouTube. Zkontroluj připojení k internetu a zkus to znovu."
            else -> FAILURE
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
