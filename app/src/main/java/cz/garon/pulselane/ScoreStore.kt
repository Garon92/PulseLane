package cz.garon.pulselane

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.GameResult
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.TapGame
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class PlayRecord(val score: Int, val accuracy: Double, val maxCombo: Int, val medal: String, val playedAt: Long)

/** Records belong to exact chart bytes. A previous scoring revision remains a personal best until beaten. Call off the UI thread. */
class ScoreStore(context: Context) {
    private val directory = File(context.filesDir, "records")

    fun best(chart: Chart): PlayRecord? = synchronized(lock) { read(chart) }

    internal fun remove(keys: Collection<String>) = synchronized(lock) {
        if (directory.isDirectory && keys.isNotEmpty()) {
            keys.forEach { key ->
                require(key.matches(Regex("[a-f0-9]{64}")))
                for (file in listOf(File(directory, "$key.json"), File(directory, "$key$PROGRESS"))) {
                    AtomicFile(file).delete()
                    check(!file.exists() && !File(file.path + ".bak").exists() && !File(file.path + ".new").exists())
                }
            }
            syncDirectory(directory)
        }
    }

    /**
     * Task 8.2: keeps how far into the chart's play window any attempt got, in seconds, when [seconds] is further than
     * before, and returns the furthest before this attempt (null for the first attempt).
     */
    fun reach(chart: Chart, seconds: Double): Double? = synchronized(lock) {
        require(seconds.isFinite() && seconds >= 0)
        val file = AtomicFile(File(directory, identity(chart) + PROGRESS))
        // How far the rules before got counts too, as their record does.
        val previous = identities(chart).firstNotNullOfOrNull { key -> runCatching {
            JSONObject(AtomicFile(File(directory, key + PROGRESS)).openRead().bufferedReader().use { it.readText() }).getDouble("furthestSeconds")
        }.getOrNull()?.takeIf { it.isFinite() && it >= 0 } }
        if (previous == null || seconds > previous) {
            check(directory.isDirectory || (directory.mkdirs() && directory.isDirectory)) { "Postup se nepodařilo uložit." }
            val output = file.startWrite()
            try {
                output.write(JSONObject().put("furthestSeconds", seconds).toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (error: Throwable) {
                file.failWrite(output)
                throw error
            }
        }
        previous
    }

    private fun read(chart: Chart): PlayRecord? = identities(chart).firstNotNullOfOrNull { key -> runCatching {
        val value = AtomicFile(File(directory, "$key.json")).openRead().bufferedReader().use { it.readText() }
        val json = JSONObject(value)
        val record = PlayRecord(json.getInt("score"), json.getDouble("accuracy"), json.getInt("maxCombo"), Medal.valueOf(json.getString("medal")).name, json.getLong("playedAt"))
        require(record.score in 0..TapGame.MAX_SCORE && record.accuracy.isFinite() && record.accuracy in 0.0..100.0 && record.maxCombo >= 0)
        record
    }.getOrNull() }

    /** Returns true only when this completed result improved the saved best. */
    fun save(chart: Chart, result: GameResult): Boolean = synchronized(lock) {
        require(result.completed && result.totalNotes > 0 && result.totalNotes == chart.notes.size) { "Only completed matching charts may set records" }
        val previous = read(chart)
        val improved = previous == null || result.score > previous.score ||
            (result.score == previous.score && result.accuracyPercent > previous.accuracy)
        if (improved) {
            val json = JSONObject().put("score", result.score).put("accuracy", result.accuracyPercent)
                .put("maxCombo", result.maxCombo).put("medal", result.medal.name).put("playedAt", System.currentTimeMillis())
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            check(directory.isDirectory || (directory.mkdirs() && directory.isDirectory)) { "Rekord se nepodařilo uložit." }
            val target = File(directory, "${identity(chart)}.json")
            val file = AtomicFile(target)
            val output = file.startWrite()
            try {
                output.write(bytes)
                output.fd.sync()
            } catch (error: Throwable) {
                try { file.failWrite(output) }
                catch (rollbackError: Throwable) { error.addSuppressed(rollbackError) }
                throw error
            }
            // Publication may already have happened when finishWrite returns or fails.
            // From here onward never roll back/delete an uncertain committed result.
            try { file.finishWrite(output) }
            catch (error: Throwable) {
                try { output.close() }
                catch (closeError: Throwable) { error.addSuppressed(closeError) }
                throw error
            }
            // AtomicFile can log sync/close/rename failures without throwing. A raw
            // read preserves evidence: openRead could restore .bak or delete .new.
            check(target.isFile && target.readBytes().contentEquals(bytes)) { "Uložení rekordu se nepodařilo ověřit." }
            check(!File(target.path + ".new").exists() && !File(target.path + ".bak").exists()) {
                "Uložení rekordu zůstalo nedokončené."
            }
        }
        if (improved) remove(identities(chart).drop(1))
        // Confirm the record name and, on first save, the records directory itself.
        // Also confirm a prior uncertain publication when a retry is not an improvement.
        syncDirectory(directory)
        syncDirectory(requireNotNull(directory.absoluteFile.parentFile))
        improved
    }

    private fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        var failure: Throwable? = null
        try {
            check(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) { "Expected a record directory." }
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

    companion object {
        private val lock = Any()
        private const val PROGRESS = ".progress.json"
        /** A record file: a map's best result or how far into it any attempt got. */
        internal val FILE_NAME = Regex("[a-f0-9]{64}(\\.json|\\.progress\\.json)")
        /** Runs [block] while no record is written, for a consistent backup (LibraryBackup). */
        internal fun <T> locked(block: () -> T): T = synchronized(lock, block)
        fun identity(chart: Chart): String = key(chart, HoldGame.scoringVersionFor(chart))
        internal fun identities(chart: Chart): List<String> {
            val version = HoldGame.scoringVersionFor(chart)
            // A record under the rules before stays the best until beaten: v1 before v2, and v5 before v6 (the owner's
            // choice of 30. 11. 2026, a missed hold breaks the combo once).
            val before = when {
                version == "tile-gesture-score-v6" -> "tile-gesture-score-v5"
                version.endsWith("-v2") -> version.removeSuffix("-v2") + "-v1"
                else -> null
            }
            return listOfNotNull(key(chart, version), before?.let { key(chart, it) })
        }
        private fun key(chart: Chart, version: String): String = MessageDigest.getInstance("SHA-256")
            .digest((version + "\n" + chart.toCanonicalJson()).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
