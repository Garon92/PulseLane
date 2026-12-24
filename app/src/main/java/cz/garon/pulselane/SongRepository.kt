package cz.garon.pulselane

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import android.util.AtomicFile
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.MapFreshness
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.PreviousBest
import cz.garon.pulselane.core.Swipe
import cz.garon.pulselane.core.TimingLog
import cz.garon.pulselane.core.TimingRecord
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

data class LibrarySong(
    val id: String, val title: String, val createdAt: Long,
    val charts: Map<Difficulty, Chart>, val isDemo: Boolean,
    val originalFingerprint: String = charts.values.firstOrNull()?.fingerprint.orEmpty(),
    val activeMapSetId: String = "original",
    val mapError: String? = null,
    internal val playbackMetadata: String? = null,
    /** Analysis version the charts were made from, as saved; null for songs saved before 0.20 (task 2.2). */
    internal val analysisVersion: String? = null,
    /** Best results on charts that mapper updates retired, per level (task 2.3). */
    val previousBests: Map<Difficulty, PreviousBest> = emptyMap(),
    /** Saved charts failed validation; the song stays listed and gets new charts from its audio (task 2.4). */
    val needsRecompute: Boolean = false,
    /** Task 8.8: the artist the shared link named (Spotify); null when only a title is known. */
    val artist: String? = null,
    /** Task 8.8: the canonical link the audio was downloaded from, so the same link is not downloaded again. */
    val source: String? = null,
    /** The player named the song (review of 30. 11. 2026): its title and artist stay as they are, whatever the file says. */
    val renamed: Boolean = false,
)

/** Task 8.8: the title and artist a shared link named, which the library keeps instead of the video's own title. */
internal data class SongName(val title: String, val artist: String) {
    companion object {
        /** Both parts trimmed and at most 180 characters, or null when either is missing. */
        fun of(title: String?, artist: String?): SongName? {
            val name = title?.trim()?.take(180)
            val by = artist?.trim()?.take(180)
            return if (name.isNullOrEmpty() || by.isNullOrEmpty()) null else SongName(name, by)
        }
    }
}

/** A synced directory rename commits the private audio copy and four current charts together. Import runs off the UI thread. */
class SongRepository(private val context: Context, private val root: File = File(context.filesDir, "songs")) {
    private val fingerprints = mutableMapOf<String, String>() // Immutable audio, accessed under the publication lock.
    private val sources = mutableMapOf<String, String>() // Task 8.8: each song's link ("" for none), under the same lock.
    init { check(root.isDirectory || root.mkdirs() || root.isDirectory) { "Knihovnu se nepodařilo otevřít." } }

    fun list(): List<LibrarySong> = synchronized(lock) { root.listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith('.') }
        .mapNotNull { runCatching { read(it) }.getOrNull() }
        .sortedByDescending { it.createdAt } }

    /** Repackage old files once. Only a mapper-version change can regenerate an existing chart. */
    fun ensureCurrent(song: LibrarySong, cancelled: () -> Boolean = { false }): LibrarySong = synchronized(songLock(song.id)) {
        requirePlayable(song, null)
        val dir = songDirectory(song.id)
        val before = readOriginal(dir)
        if (before.song.needsRecompute) return@synchronized recompute(dir, before, cancelled)
        val compact = before.json.getInt("schemaVersion") == 3
        val version = ChartGenerator.ALGORITHM_VERSION
        // Charts follow both the generator and the analysis they were made from (task 2.2).
        val analysisCurrent = MapFreshness.analysisOf(before.song.analysisVersion) == AudioAnalyzer.ANALYSIS_VERSION
        if (compact && MapFreshness.isCurrent(before.song.charts.values.map { it.algorithmVersion }, before.song.analysisVersion)) {
            synchronized(lock) { finishCompaction(dir) }
            return@synchronized before.song
        }
        val state = readMaps(dir, before)
        val active = state.song()
        val maps = listOf(active.charts, before.song.charts) + state.sets.map { it.charts }
        val latest = maps.takeIf { analysisCurrent }?.firstOrNull { set -> set.values.all { it.algorithmVersion == version } } ?: run {
            if (cancelled()) throw CancellationException()
            // A generator-only change reuses the analysis saved with the song; otherwise decode, analyse and save it.
            val stored = File(dir, AnalysisStore.FILE_NAME).takeIf { it.isFile }?.readBytes()
            val analysis = AnalysisStore.reusable(stored, before.song.originalFingerprint) ?: run {
                val (samples, playback) = AudioDecoder.decodeForLibrary(audioFile(song.id), cancelled)
                before.json.put("playback", playback.json())
                AudioAnalyzer.analyze(samples, AudioDecoder.SAMPLE_RATE, cancelled).also { fresh ->
                    if (cancelled()) throw CancellationException()
                    synchronized(lock) { atomicReplace(dir, AnalysisStore.FILE_NAME, AnalysisStore.encode(fresh)) }
                }
            }
            ChartGenerator.generateAll(analysis, active.charts.mapValues { it.value.variant }) {
                if (cancelled()) throw CancellationException()
            }
        }
        val keep = latest.values.flatMapTo(hashSetOf(), ScoreStore::identities)
        val retire = maps.flatMap { it.values }.flatMapTo(hashSetOf(), ScoreStore::identities) - keep
        // Before their records go, keep the best result per level as "record on the previous map" (task 2.3).
        val store = ScoreStore(context)
        val previous = Difficulty.entries.mapNotNull { level ->
            val retired = maps.mapNotNull { it[level] }.filter { chart -> ScoreStore.identities(chart).any { it in retire } }
            val best = retired.mapNotNull { chart -> store.best(chart)?.let { record ->
                runCatching { PreviousBest(record.score, record.accuracy, Medal.valueOf(record.medal), chart.algorithmVersion, record.playedAt) }.getOrNull()
            } }.fold(before.song.previousBests[level]) { kept, row -> PreviousBest.better(kept, row) }
            best?.let { level to it }
        }.toMap()
        val document = before.json.put("schemaVersion", 3).put("analysisVersion", AudioAnalyzer.ANALYSIS_VERSION)
        document.remove("analysis")
        document.put("charts", JSONObject().apply { latest.forEach { (d, map) -> put(d.name, JSONObject(map.toCanonicalJson())) } })
        if (cancelled()) throw CancellationException()
        synchronized(lock) {
            if (previous != before.song.previousBests) atomicReplace(dir, PreviousBest.FILE_NAME, PreviousBest.write(previous))
            atomicReplace(dir, "retire.json", JSONArray(retire).toString())
            atomicReplace(dir, "song.json", document.toString())
            finishCompaction(dir)
            read(dir)
        }
    }

    /**
     * New charts for a song whose saved charts failed validation, always from freshly decoded audio: the broken
     * charts cannot vouch for the stored analysis. Title, date, cover and previous-map records stay; records of the
     * unreadable charts cannot be identified and are left alone. Caller holds the song lock.
     */
    private fun recompute(dir: File, before: Original, cancelled: () -> Boolean): LibrarySong {
        if (cancelled()) throw CancellationException()
        val (samples, playback) = AudioDecoder.decodeForLibrary(audioFile(before.song.id), cancelled)
        val analysis = AudioAnalyzer.analyze(samples, AudioDecoder.SAMPLE_RATE, cancelled)
        val charts = ChartGenerator.generateAll(analysis) { if (cancelled()) throw CancellationException() }
        val document = before.json.put("schemaVersion", 3).put("playback", playback.json()).put("analysisVersion", analysis.analysisVersion)
            .put("charts", JSONObject().apply { charts.forEach { (level, chart) -> put(level.name, JSONObject(chart.toCanonicalJson())) } })
        document.remove("analysis")
        if (cancelled()) throw CancellationException()
        return synchronized(lock) {
            atomicReplace(dir, AnalysisStore.FILE_NAME, AnalysisStore.encode(analysis))
            atomicReplace(dir, "song.json", document.toString())
            finishCompaction(dir)
            fingerprints[dir.name] = analysis.fingerprint
            read(dir)
        }
    }

    internal fun ensurePlayback(song: LibrarySong, cancelled: () -> Boolean): LibrarySong = synchronized(songLock(song.id)) {
        if (PlaybackIndex.parse(song.playbackMetadata) != null) return@synchronized song
        val dir = songDirectory(song.id)
        val original = readOriginal(dir)
        if (PlaybackIndex.parse(original.song.playbackMetadata) == null) {
            val measure = PlaybackIndex.Measurement()
            AudioDecoder.visitBuffers(audioFile(song.id), cancelled) { data, format, _ -> measure.add(data, format) }
            if (cancelled()) throw CancellationException()
            original.json.put("playback", measure.finish(audioFile(song.id), cancelled).json())
            synchronized(lock) { atomicReplace(dir, "song.json", original.json.toString()) }
        }
        read(dir)
    }

    private fun atomicReplace(dir: File, name: String, text: String) = atomicReplace(dir, name, text.toByteArray(Charsets.UTF_8))

    private fun atomicReplace(dir: File, name: String, bytes: ByteArray) {
        val temp = File(dir, "$name.tmp")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        Os.rename(temp.path, File(dir, name).path)
        syncDirectory(dir)
    }

    private fun finishCompaction(dir: File) {
        // Only committed directories enter here, under the same lock as all writers.
        for (name in listOf("song.json.tmp", "retire.json.tmp", "delete-records.json.tmp", "delete-records.json", "${AnalysisStore.FILE_NAME}.tmp", "${PreviousBest.FILE_NAME}.tmp", "${TimingLog.FILE_NAME}.tmp")) {
            val leftover = File(dir, name)
            if (leftover.exists()) check(leftover.delete())
        }
        val journal = File(dir, "retire.json")
        if (journal.exists()) {
            removeRecords(journal)
            for (name in listOf("maps.json", "maps.json.new", "maps.json.bak"))
                File(dir, name).let { check(!it.exists() || it.delete()) }
            syncDirectory(dir)
            check(journal.delete())
            syncDirectory(dir)
        }
    }

    private fun removeRecords(journal: File) {
        val keys = JSONArray(journal.readText())
        ScoreStore(context).remove((0 until keys.length()).map { keys.getString(it) })
    }

    fun deleteSong(id: String) = synchronized(songLock(id)) {
        synchronized(lock) {
            val dir = songDirectory(id)
            val original = readOriginal(dir)
            val sets = runCatching { readMaps(dir, original).sets }.getOrDefault(emptyList())
            val keys = (original.song.charts.values + sets.flatMap { it.charts.values }).flatMapTo(hashSetOf(), ScoreStore::identities)
            File(dir, "retire.json").takeIf { it.isFile }?.let { journal ->
                val extra = JSONArray(journal.readText())
                for (i in 0 until extra.length()) keys += extra.getString(i)
            }
            atomicReplace(dir, "delete-records.json", JSONArray(keys).toString())
            val tomb = File(root, ".deleted-$id")
            Os.rename(dir.path, tomb.path)
            syncDirectory(root)
            purgeDeleted(tomb)
        }
        changed()
    }

    /**
     * The player's own name for a song (review of 30. 11. 2026): the title and artist the library shows from now on,
     * instead of the file's name or tags. An empty artist shows none.
     */
    fun rename(id: String, title: String, artist: String) = synchronized(songLock(id)) {
        val name = title.trim().take(180)
        require(name.isNotEmpty()) { "Název nesmí být prázdný." }
        synchronized(lock) {
            val dir = songDirectory(id)
            val json = readOriginal(dir).json.put("title", name).put("renamed", true)
            artist.trim().take(180).let { if (it.isEmpty()) json.remove("artist") else json.put("artist", it) }
            atomicReplace(dir, "song.json", json.toString())
        }
        // The sleeve keeps the name it read from the song; the next read takes the new one.
        SleeveStore.remove(context, id)
        changed()
    }

    fun cleanupDeleted() = synchronized(lock) {
        LibraryBackup.purgeLeftovers(root)
        for (dir in root.listFiles().orEmpty()) {
            if (dir.name.startsWith(".deleted-")) purgeDeleted(dir)
            if (dir.name.startsWith(".import-") && dir.absolutePath !in activeImports) {
                val id = dir.name.removePrefix(".import-")
                if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
                    check(dir.deleteRecursively()) { "Dočasný import nelze uklidit." }
            }
        }
    }

    private fun purgeDeleted(dir: File) {
        val id = dir.name.removePrefix(".deleted-")
        require(UUID.fromString(id).toString() == id)
        val recordList = File(dir, "delete-records.json")
        if (recordList.exists()) removeRecords(recordList)
        SleeveStore.remove(context, id)
        check(dir.deleteRecursively())
        syncDirectory(root)
    }

    fun get(id: String, expectedMapSetId: String? = null): LibrarySong = synchronized(lock) {
        read(songDirectory(id)).also { requirePlayable(it, expectedMapSetId) }
    }

    /** Timing errors of the song's recent attempts (task 3.5); a missing or unreadable file is empty. */
    fun timing(id: String): List<TimingRecord> =
        runCatching { TimingLog.read(File(songDirectory(id), TimingLog.FILE_NAME).readText()) }.getOrDefault(emptyList())

    /**
     * Adds one attempt to the song's timing log; the log goes with the song when it is deleted. Under the publication lock
     * alone: a song lock can be held by a map conversion that waits for the game to leave the screen (PlayGate), and the
     * game saves its timing while it is on screen. Deleting a song and every write into its folder take this lock too.
     */
    fun saveTiming(id: String, record: TimingRecord) = synchronized(lock) {
        val dir = songDirectory(id)
        check(dir.isDirectory) { "Skladba už není v knihovně." }
        val previous = File(dir, TimingLog.FILE_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        atomicReplace(dir, TimingLog.FILE_NAME, TimingLog.append(previous, record))
    }

    fun audioFile(id: String): File = File(songDirectory(id), "audio.source").also {
        require(it.isFile && it.length() > 0) { "Zvuk skladby nebyl nalezen." }
    }

    private fun songDirectory(id: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) { "Neplatná skladba." }
        return File(root, id)
    }

    fun importUri(uri: Uri, cancelled: () -> Boolean = { false }, progress: (String) -> Unit = {}): LibrarySong {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.takeIf { uri.scheme == "file" && it.isNotBlank() }
            ?: "Moje skladba"
        return importStream(name, { context.contentResolver.openInputStream(uri) ?: error("Soubor nelze otevřít.") }, false, cancelled, progress)
    }

    fun importFile(file: File, title: String = file.name, cancelled: () -> Boolean = { false }, progress: (String) -> Unit = {}): LibrarySong =
        importStream(title, { file.inputStream() }, false, cancelled, progress)

    /** The caller retains the downloaded directory until this method returns, including cancellation. */
    fun importDownloaded(audio: DownloadedAudio, cancelled: () -> Boolean = { false }, progress: (String) -> Unit = {}): LibrarySong =
        importStream(audio.title, { audio.file.inputStream() }, false, cancelled, progress, audio.cover, audio.artist, audio.sourceUrl)

    /**
     * Task 8.8: the newest playable song downloaded from [url] (a canonical link), so that sharing the same link again opens it
     * instead of downloading the audio again; null when there is none.
     */
    fun findBySource(url: String): LibrarySong? = synchronized(lock) {
        val dirs = root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith('.') }
        sources.keys.retainAll(dirs.map { it.name }.toSet())
        dirs.filter { dir ->
            val link = sources[dir.name] ?: runCatching { readOriginal(dir).json.optString("source") }.getOrNull()?.also { sources[dir.name] = it }
            link == url
        }.mapNotNull { runCatching { read(it) }.getOrNull() }
            .filter { song -> runCatching { requirePlayable(song, null) }.isSuccess && audioFile(song.id).length() > 0 }
            .maxByOrNull { it.createdAt }
    }

    fun createDemo(cancelled: () -> Boolean = { false }, progress: (String) -> Unit = {}): LibrarySong {
        val fixture = File.createTempFile("pulse-demo-", ".wav", context.cacheDir)
        try {
            writeDemo(fixture)
            return importStream("Neon Steps · syntetické demo", { fixture.inputStream() }, true, cancelled, progress)
        } finally { fixture.delete() }
    }

    private fun importStream(title: String, open: () -> InputStream, demo: Boolean, cancelled: () -> Boolean,
                             progress: (String) -> Unit, cover: File? = null, artist: String? = null, source: String? = null): LibrarySong {
        // The constructor can create songs on the UI thread. Confirm its parent here,
        // in the import worker, including when another repository instance created it.
        syncDirectory(requireNotNull(root.absoluteFile.parentFile))
        val id = UUID.randomUUID().toString()
        val staging = File(root, ".import-$id")
        synchronized(lock) {
            check(staging.mkdirs()) { "Není možné vytvořit místo pro skladbu." }
            activeImports.add(staging.absolutePath)
        }
        fun checkCancelled() { if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException() }
        try {
            checkCancelled()
            progress(ImportStep.COPYING)
            val audio = File(staging, "audio.source")
            open().use { input ->
                FileOutputStream(audio).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var count = 0L
                    while (true) {
                        checkCancelled()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        count += read
                        require(count <= AudioDecoder.MAX_FILE_BYTES) { "Soubor je větší než 100 MB." }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            progress(ImportStep.DECODING)
            val (pcm, playback) = AudioDecoder.decodeForLibrary(audio, cancelled)
            checkCancelled()
            progress(ImportStep.ANALYSING)
            // Task 8.3: a cancel or a game on screen reaches into the analysis too.
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE, cancelled)
            checkCancelled()
            // The optional image is normalized into this unpublished owner, never into
            // a global cache. Invalid artwork cannot turn valid audio into a failed import.
            val stagedCover = SongCover.copyNormalized(cover, staging, cancelled)
            synchronized(lock) { findDuplicate(analysis.fingerprint) }?.let {
                val current = ensureCurrent(it, cancelled)
                attachMissingCover(current.id, stagedCover, cancelled)
                return current
            }
            progress(ImportStep.MAPPING)
            val charts = ChartGenerator.generateAll(analysis, beforeChart = ::checkCancelled)
            val result = LibrarySong(id, title.take(180).ifBlank { "Moje skladba" }, System.currentTimeMillis(), charts, demo,
                analysisVersion = analysis.analysisVersion, artist = artist?.trim()?.take(180)?.takeIf { it.isNotEmpty() }, source = source)
            // Saved with the song and deleted with it, so a generator-only change needs no decoding (task 2.1).
            FileOutputStream(File(staging, AnalysisStore.FILE_NAME)).use {
                it.write(AnalysisStore.encode(analysis))
                it.fd.sync()
            }
            val document = JSONObject().put("schemaVersion", 3).put("id", id).put("title", result.title)
                .put("createdAt", result.createdAt).put("isDemo", demo).put("playback", playback.json())
                .put("analysisVersion", analysis.analysisVersion)
                .put("charts", JSONObject().apply { charts.forEach { (level, chart) -> put(level.name, JSONObject(chart.toCanonicalJson())) } })
            result.artist?.let { document.put("artist", it) }
            source?.let { document.put("source", it) }
            FileOutputStream(File(staging, "song.json")).use {
                it.write(document.toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            // File fsync alone does not make their directory entries durable.
            syncDirectory(staging)
            checkCancelled()
            val published = synchronized(lock) {
                // Another import may have committed while decode/generation ran outside the lock.
                findDuplicate(analysis.fingerprint) ?: run {
                    checkCancelled()
                    check(staging.renameTo(File(root, id))) { "Skladbu se nepodařilo bezpečně uložit." }
                    // Do not delete data after an uncertain directory confirmation.
                    syncDirectory(root)
                    fingerprints[id] = analysis.fingerprint
                    result.copy(playbackMetadata = playback.json().toString())
                }
            }
            return if (published.id == id) published else ensureCurrent(published, cancelled).also {
                attachMissingCover(it.id, stagedCover, cancelled)
            }
        } finally {
            synchronized(lock) {
                if (staging.exists()) staging.deleteRecursively()
                activeImports.remove(staging.absolutePath)
            }
        }
    }

    /** Existing identity/audio/maps/records survive deduplication. Only a missing optional cover is added. */
    private fun attachMissingCover(id: String, staged: File?, cancelled: () -> Boolean) {
        if (staged == null) return
        synchronized(songLock(id)) { synchronized(lock) {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
            val dir = songDirectory(id)
            if (!dir.isDirectory || File(dir, SongCover.FILE_NAME).exists()) return
            try {
                check(staged.renameTo(File(dir, SongCover.FILE_NAME)))
                syncDirectory(dir)
                SleeveStore.remove(context, id)
            } catch (_: Exception) { /* Existing playable audio is never rejected for optional artwork. */ }
        } }
    }

    /** Caller holds lock. The library's folders whose immutable original has this audio; a broken sidecar does not hide one. */
    private fun originalDirectories(fingerprint: String): Sequence<File> {
        val dirs = root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith('.') }
        fingerprints.keys.retainAll(dirs.map { it.name }.toSet())
        return dirs.asSequence().filter { dir ->
            // A song waiting for new charts has no fingerprint yet; it is not cached as empty (task 2.4).
            val key = fingerprints[dir.name] ?: runCatching { readOriginal(dir).song.originalFingerprint }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.also { fingerprints[dir.name] = it }
            key == fingerprint
        }
    }

    /**
     * Whether the library has a song of this audio, under any id: a restore must not add a song again that this phone
     * imported itself (LibraryBackup, review of 30. 11. 2026).
     */
    internal fun hasOriginal(fingerprint: String): Boolean = synchronized(lock) { originalDirectories(fingerprint).any() }

    /** Caller holds lock. Even a broken sidecar must deduplicate by the immutable original. */
    private fun findDuplicate(fingerprint: String): LibrarySong? {
        return originalDirectories(fingerprint).map(::read).maxByOrNull { it.createdAt }?.also {
            requirePlayable(it, null)
            syncDirectory(root)
            syncDirectory(songDirectory(it.id))
        }
    }

    private data class Original(val bytes: ByteArray, val json: JSONObject, val song: LibrarySong)
    private data class MapSet(val id: String, val charts: Map<Difficulty, Chart>)
    private data class MapsState(val original: Original,
        val activeId: String, val sets: List<MapSet>) {
        fun song(): LibrarySong {
            val base = original.song
            return base.copy(charts = if (activeId == "original") base.charts else sets.single { it.id == activeId }.charts,
                activeMapSetId = activeId)
        }
    }

    private fun read(directory: File): LibrarySong {
        val original = readOriginal(directory)
        return try { readMaps(directory, original).song() }
        catch (error: Exception) {
            original.song.copy(charts = emptyMap(), mapError =
                "Historii map se nepodařilo načíst. Původní skladba a soubory map zůstaly zachované.")
        }
    }

    private fun readOriginal(directory: File): Original {
        require(File(directory, "audio.source").isFile && File(directory, "audio.source").length() > 0)
        val bytes = File(directory, "song.json").readBytes()
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        require(int(json, "schemaVersion") in 1..3 && string(json, "id") == directory.name)
        val createdAt = long(json, "createdAt")
        require(createdAt >= 0)
        val title = string(json, "title")
        // Charts that fail validation no longer hide a song with valid audio and document (task 2.4).
        val charts = runCatching {
            val chartsJson = json.getJSONObject("charts")
            Difficulty.entries.associateWith { parseChart(chartsJson.getJSONObject(it.name), it) }.also { parsed ->
                require(parsed.values.map { it.fingerprint }.distinct().size == 1)
                require(parsed.values.map { it.durationSeconds }.distinct().size == 1)
            }
        }.getOrNull()
        return Original(bytes, json, LibrarySong(string(json, "id"), title, createdAt,
            charts.orEmpty(), json.optBoolean("isDemo"), playbackMetadata = json.optJSONObject("playback")?.toString(),
            needsRecompute = charts == null,
            analysisVersion = json.optString("analysisVersion").takeIf { it.isNotEmpty() },
            artist = json.optString("artist").trim().take(180).takeIf { it.isNotEmpty() },
            source = json.optString("source").takeIf { it.isNotEmpty() },
            renamed = json.optBoolean("renamed"),
            previousBests = File(directory, PreviousBest.FILE_NAME).takeIf { it.isFile }
                ?.let { file -> runCatching { PreviousBest.read(file.readText()) }.getOrNull() }.orEmpty()))
    }

    /** Raw reads only: AtomicFile.openRead would delete/restore interrupted-write evidence. */
    private fun readMaps(directory: File, original: Original): MapsState {
        if (original.json.getInt("schemaVersion") == 3) return MapsState(original, "original", emptyList())
        val target = File(directory, "maps.json")
        check(!pathExists(File(target.path + ".new")) && !pathExists(File(target.path + ".bak"))) {
            "Zápis map zůstal nedokončený (.new/.bak). Soubory jsou zachované."
        }
        if (!pathExists(target)) return MapsState(original, "original", emptyList())
        require(OsConstants.S_ISREG(Os.lstat(target.path).st_mode)) { "maps.json není běžný soubor." }
        val bytes = target.readBytes()
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        require(int(json, "schemaVersion") in 1..2) { "Nepodporovaný formát historie map." }
        require(string(json, "sourceDocumentSha256") == sha256(original.bytes)) { "Historie neodpovídá původní skladbě." }
        val values = json.getJSONArray("sets")
        val sets = List(values.length()) { index ->
            val item = values.getJSONObject(index)
            val id = string(item, "id")
            val createdAt = long(item, "createdAt")
            require(createdAt >= 0)
            val saved = item.getJSONObject("charts")
            require(saved.length() == Difficulty.entries.size) { "Sada musí obsahovat právě čtyři mapy." }
            val canonical = Difficulty.entries.associateWith { string(saved, it.name) }
            val charts = canonical.mapValues { (level, text) ->
                parseChart(JSONObject(text), level).also { chart ->
                    require(chart.toCanonicalJson() == text) { "Historická mapa nemá stabilní kanonický tvar." }
                    require(chart.fingerprint == original.song.originalFingerprint &&
                        chart.durationSeconds == original.song.charts.getValue(level).durationSeconds) { "Mapa patří jinému zvuku." }
                    require(chart.variant == original.song.charts.getValue(level).variant) { "Varianta mapy neodpovídá originálu." }
                }
            }
            require(charts.values.map { it.algorithmVersion }.distinct().size == 1) { "Sada mísí verze generátoru." }
            require(id == setId(canonical)) { "Otisk sady nesouhlasí." }
            MapSet(id, charts)
        }
        require(sets.map { it.id }.distinct().size == sets.size) { "Historie obsahuje duplicitní sadu." }
        require(sets.map { versionKey(it.charts) }.distinct().size == sets.size) { "Historie obsahuje rozpornou verzi generátoru." }
        val active = string(json, "activeMapSetId")
        require(active == "original" || sets.any { it.id == active }) { "Aktivní sada v historii chybí." }
        return MapsState(original, active, sets)
    }

    companion object {
        private val lock = Any()
        /** Runs [block] while no song is published, renamed or removed, for a consistent backup (LibraryBackup). */
        internal fun <T> published(block: () -> T): T = synchronized(lock, block)
        /**
         * Counts the library's changes that a screen loaded before would not see: a song deleted, renamed or restored (review
         * of 30. 11. 2026: a second library screen deleted a song that the one under the game kept showing).
         */
        @Volatile internal var revision = 0
            private set
        internal fun changed() = synchronized(lock) { revision++ }
        /** The audio a song folder's song.json names (its maps' fingerprint), also in a restore's staging; null without one. */
        internal fun fingerprintIn(directory: File): String? = runCatching {
            val charts = JSONObject(File(directory, "song.json").readText()).getJSONObject("charts")
            charts.keys().asSequence().map { charts.getJSONObject(it).getString("fingerprint") }.first()
        }.getOrNull()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
        /** This thread is inside the publication lock, which a game on screen needs: work must not wait for the game here (PlayGate). */
        internal fun holdsPublication(): Boolean = Thread.holdsLock(lock)
        private val activeImports = mutableSetOf<String>()
        // Writers take the song lock before the publication lock. Independent decodes can overlap.
        // One lock per song: a map conversion keeps its song's lock while it waits for a game to leave the screen
        // (PlayGate), and that must never hold up another song, least of all the one being played.
        private val songLocks = HashMap<String, Any>()
        private fun songLock(id: String): Any = synchronized(songLocks) { songLocks.getOrPut(id) { Any() } }

        private fun requirePlayable(song: LibrarySong, expectedMapSetId: String?) {
            check(song.mapError == null) { song.mapError ?: "Mapy nejsou dostupné." }
            check(expectedMapSetId == null || song.activeMapSetId == expectedMapSetId) {
                "Aktivní mapy se mezitím změnily. Načti knihovnu znovu."
            }
        }

        private fun versionKey(charts: Map<Difficulty, Chart>) = Difficulty.entries.map {
            charts.getValue(it).let { chart -> chart.algorithmVersion to chart.variant }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        private fun setId(canonical: Map<Difficulty, String>): String = sha256(
            Difficulty.entries.joinToString("\n") { canonical.getValue(it) }.toByteArray(Charsets.UTF_8))

        private fun pathExists(file: File): Boolean = try { Os.lstat(file.path); true }
        catch (error: ErrnoException) { if (error.errno == OsConstants.ENOENT) false else throw error }

        private fun string(json: JSONObject, key: String): String = json.get(key).let {
            require(it is String) { "Neplatné textové pole $key." }; it
        }

        private fun number(json: JSONObject, key: String): Double = json.get(key).let {
            require(it is Number) { "Neplatné číselné pole $key." }
            it.toDouble().also { value -> require(value.isFinite()) { "Nekonečná hodnota $key." } }
        }

        private fun int(json: JSONObject, key: String): Int = number(json, key).let {
            require(it >= Int.MIN_VALUE.toDouble() && it <= Int.MAX_VALUE.toDouble() && it == it.toInt().toDouble())
            it.toInt()
        }

        private fun long(json: JSONObject, key: String): Long = json.get(key).let {
            require(it is Number)
            if (it is Long || it is Int) it.toLong() else {
                val value = it.toDouble()
                require(value.isFinite() && value >= Long.MIN_VALUE.toDouble() && value < Long.MAX_VALUE.toDouble() &&
                    value == value.toLong().toDouble())
                value.toLong()
            }
        }

        private fun positive(json: JSONObject, key: String): Double = number(json, key).also { require(it > 0.0) }

        private fun nullablePositive(json: JSONObject, key: String): Double? {
            require(json.has(key)) { "Chybějící pole $key." }
            return if (json.isNull(key)) null else positive(json, key)
        }

        private fun parseChart(json: JSONObject, difficulty: Difficulty): Chart {
            require(string(json, "difficulty") == difficulty.name) { "Mapa má jinou obtížnost než její klíč." }
            val stagesJson = json.getJSONArray("stages")
            val notesJson = json.getJSONArray("notes")
            val chart = Chart(number(json, "durationSeconds"), difficulty, string(json, "fingerprint"),
                string(json, "algorithmVersion"), int(json, "variant"), nullablePositive(json, "estimatedBpm"),
                List(stagesJson.length()) { i -> stagesJson.getJSONObject(i).let {
                    Stage(int(it, "index"), number(it, "startSeconds"), number(it, "endSeconds"))
                } },
                List(notesJson.length()) { i -> notesJson.getJSONObject(i).let {
                    Note(number(it, "timeSeconds"), int(it, "lane"), int(it, "stage"),
                        if (it.has("endTimeSeconds")) number(it, "endTimeSeconds") else null,
                        if (it.has("swipe")) Swipe.valueOf(string(it, "swipe")) else null)
                } }, if (json.has("playStart") || json.has("playEnd"))
                    cz.garon.pulselane.core.SongWindow(number(json, "playStart"), number(json, "playEnd")) else null,
                if (json.has("scrollPace")) number(json, "scrollPace") else null)
            chart.scrollPace?.let { require(it in .94..1.06) }
            chart.window?.let { w ->
                require(w.end <= chart.durationSeconds && chart.notes.all { it.timeSeconds >= w.start && it.timeSeconds < w.end })
                require(chart.stages.drop(1).all { it.startSeconds > w.start && it.startSeconds < w.end })
            }
            require(chart.durationSeconds >= 0 && chart.fingerprint.matches(Regex("[a-f0-9]{64}")) && chart.algorithmVersion.isNotBlank())
            require(if (chart.durationSeconds == 0.0) chart.stages.isEmpty() else chart.stages.isNotEmpty())
            require(chart.stages.withIndex().all { (index, stage) ->
                stage.index == index && stage.startSeconds >= 0 && stage.endSeconds > stage.startSeconds &&
                    stage.endSeconds <= chart.durationSeconds && (index != 0 || stage.startSeconds == 0.0)
            } && chart.stages.zipWithNext().all { (a, b) -> a.endSeconds == b.startSeconds } &&
                (chart.stages.isEmpty() || chart.stages.last().endSeconds == chart.durationSeconds)) { "Fáze mapy jsou poškozené." }
            require(chart.notes.all { it.timeSeconds >= 0 && it.timeSeconds < chart.durationSeconds &&
                it.lane in 0..2 && it.stage in chart.stages.indices } &&
                chart.notes.zipWithNext().all { (a, b) -> a.timeSeconds <= b.timeSeconds }) { "Noty mapy jsou poškozené." }
            var groupTime = Double.NaN
            var groupLanes = 0
            var groupSize = 0
            for (note in chart.notes) {
                val stage = chart.stages[note.stage]
                require(note.timeSeconds >= stage.startSeconds && note.timeSeconds < stage.endSeconds) { "Nota nepatří do deklarované fáze." }
                if (note.timeSeconds != groupTime) { groupTime = note.timeSeconds; groupLanes = 0; groupSize = 0 }
                require(groupSize < 2 && groupLanes and (1 shl note.lane) == 0) { "Souběh not nelze zahrát dvěma palci." }
                groupLanes = groupLanes or (1 shl note.lane)
                groupSize++
            }
            HoldGame.validateChart(chart)
            return chart
        }

        private fun syncDirectory(directory: File) {
            val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
            var failure: Throwable? = null
            try {
                check(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) { "Expected a library directory." }
                Os.fsync(descriptor)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try { Os.close(descriptor) }
                catch (closeError: Throwable) {
                    if (failure != null) failure.addSuppressed(closeError) else throw closeError
                }
            }
        }

        /** Our own test signal: 24 seconds, 120 BPM, changing timbres. It is never played here. */
        fun writeDemo(file: File) {
            val rate = 22050
            val frames = rate * 24
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(frames * 2)
            FileOutputStream(file).buffered().use { output ->
                output.write(header.array())
                val chunk = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until frames) {
                    val t = i.toDouble() / rate
                    val phase = t % 0.5
                    val section = (t / 4.8).toInt()
                    val kick = sin(2 * PI * 72 * phase) * exp(-phase * 32)
                    val bell = sin(2 * PI * (330 + section * 55) * phase) * exp(-phase * 12) * 0.22
                    val offbeat = if (section >= 2) sin(2 * PI * 1700 * (t % 0.25)) * exp(-(t % 0.25) * 110) * 0.10 else 0.0
                    chunk.putShort(((kick * 0.7 + bell + offbeat).coerceIn(-1.0, 1.0) * 32767).toInt().toShort())
                    if (!chunk.hasRemaining()) { output.write(chunk.array()); chunk.clear() }
                }
                if (chunk.position() > 0) output.write(chunk.array(), 0, chunk.position())
            }
        }
    }
}
