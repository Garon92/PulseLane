package cz.garon.pulselane

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Host-mediated two-boot test. CREATE only publishes its ACK to stdout after import;
 * VERIFY receives that host-held ACK in a new owned AVD run. No audio is played.
 */
@RunWith(AndroidJUnit4::class)
class SongPersistenceInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test fun acknowledgedImportSurvivesOwnedStop() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only an explicit owned-AVD persistence probe may enable this test",
            args.getString("repositoryPersistence") == "true")
        val probe = token(args.getString("persistenceProbeToken"), "probe")
        val owner = token(args.getString("persistenceOwnerToken"), "owner")
        val parent = File(context.filesDir, "persistence-probe-$probe")
        val root = File(parent, "songs")
        val input = File(parent, "input.wav")
        when (args.getString("persistencePhase")) {
            "create" -> create(probe, owner, parent, root, input)
            "verify" -> {
                val encoded = requireNotNull(args.getString("persistenceExpectedBase64"))
                require(encoded.length in 1..65_536) { "Expected ACK exceeds its input budget" }
                val expected = JSONObject(Base64.decode(encoded, Base64.NO_WRAP).toString(Charsets.UTF_8))
                verify(probe, owner, parent, root, input, expected)
            }
            else -> error("persistencePhase must be create or verify")
        }
    }

    private fun create(probe: String, owner: String, parent: File, root: File, input: File) {
        check(!parent.exists()) { "Probe path already exists; refusing to reuse or delete it" }
        check(parent.mkdir() && root.mkdir())
        // Establish this empty test root BEFORE the operation under test. A missing
        // root must not be mistaken for failure of the final imported-song rename.
        syncDirectory(root)
        syncDirectory(parent)
        syncDirectory(context.filesDir)
        writeWave(input, probe)
        val repository = SongRepository(context, root)
        check(repository.list().isEmpty())
        val song = repository.importFile(input, "Persistence probe $probe")
        val returnedAt = SystemClock.elapsedRealtime()
        val returnedWallTime = System.currentTimeMillis()

        // Everything after import through ACK is read/hash/stdout only. In particular,
        // no ScoreStore.save or synced report may accidentally commit directory metadata.
        val expected = snapshot(root, song.id)
            .put("schema_version", 1).put("probe_token", probe).put("create_owner_token", owner)
            .put("repository_relative_root", "persistence-probe-$probe/songs")
            .put("input_name", "input.wav").put("record_scope", "identity only; no record file written")
            .put("import_return_elapsed_ms", returnedAt).put("import_return_wall_ms", returnedWallTime)
        assertEquals(song.id, SongRepository(context, root).get(song.id).id)
        assertEquals(song.id, repository.list().single().id)
        assertEquals(setOf(song.id), root.listFiles().orEmpty().map { it.name }.toSet())
        expected.put("ack_elapsed_ms", SystemClock.elapsedRealtime())
        emit("Persistence ACK", expected)
        // Leave input + fixture intact. Cleanup belongs to a successful post-boot VERIFY.
    }

    private fun verify(probe: String, owner: String, parent: File, root: File, input: File, expected: JSONObject) {
        require(expected.getInt("schema_version") == 1 && expected.getString("probe_token") == probe)
        require(expected.getString("repository_relative_root") == "persistence-probe-$probe/songs")
        require(expected.getString("input_name") == "input.wav")
        val createOwner = token(expected.getString("create_owner_token"), "create owner")
        require(owner != createOwner) { "VERIFY requires a new owned run; host must prove stop/start" }
        val id = canonicalId(expected.getString("library_id"))
        val report = JSONObject().put("schema_version", 1).put("probe_token", probe)
            .put("create_owner_token", createOwner).put("verify_owner_token", owner)
            .put("phase", "verify").put("status", "running").put("fixture_removed", false)
            .put("raw_parent_exists", parent.isDirectory).put("raw_root_exists", root.isDirectory)
            .put("raw_final_exists", File(root, id).isDirectory)
            .put("raw_staging_exists", File(root, ".import-$id").exists())
        try {
            // Assert raw existence BEFORE constructing SongRepository: its mkdirs must
            // never conceal a lost probe root. Preserve failure evidence, including staging.
            assertTrue("Previously confirmed probe parent survived", parent.isDirectory)
            assertTrue("Previously confirmed repository root survived", root.isDirectory)
            // Android may expose /data/user/0 as the /data/data alias. Resolve only
            // that trusted base; child paths must still match their exact owned names.
            assertEquals(File(context.filesDir.canonicalFile, "persistence-probe-$probe"), parent.canonicalFile)
            assertEquals(File(parent.canonicalFile, "songs"), root.canonicalFile)
            assertTrue("Acknowledged final song directory survived", File(root, id).isDirectory)
            assertFalse("Publication must not roll back into staging", File(root, ".import-$id").exists())
            assertEquals(setOf(id), root.listFiles().orEmpty().map { it.name }.toSet())

            val actual = snapshot(root, id)
            report.put("actual", actual)
            for (key in listOf("library_id", "audio_sha256", "document_sha256", "analysis_sha256", "title"))
                assertEquals("Persisted $key", expected.getString(key), actual.getString(key))
            for (key in listOf("audio_bytes", "document_bytes", "analysis_bytes"))
                assertEquals("Persisted $key", expected.getLong(key), actual.getLong(key))
            Difficulty.entries.forEach { difficulty ->
                val before = expected.getJSONObject("charts").getJSONObject(difficulty.name)
                val after = actual.getJSONObject("charts").getJSONObject(difficulty.name)
                for (key in listOf("canonical_sha256", "record_identity", "algorithm_version", "fingerprint"))
                    assertEquals("Persisted ${difficulty.name}/$key", before.getString(key), after.getString(key))
            }
            assertEquals(id, SongRepository(context, root).list().single().id)

            // Only the exact newly owned probe directory may be removed. No default
            // files/songs or records directory is used anywhere in this test.
            assertTrue(parent.listFiles().orEmpty().all { it.name in setOf("songs", "input.wav") })
            if (input.exists()) assertEquals(File(parent.canonicalFile, "input.wav"), input.canonicalFile)
            assertTrue("Owned fixture cleanup", parent.deleteRecursively())
            assertFalse(parent.exists())
            // This is AFTER post-boot verification; it only confirms fixture cleanup.
            syncDirectory(context.filesDir)
            report.put("fixture_removed", true).put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
                .put("preserved_for_diagnostics", parent.exists())
            throw error
        } finally {
            emit("Persistence VERIFY", report)
        }
    }

    private fun snapshot(root: File, id: String): JSONObject {
        canonicalId(id)
        val directory = File(root, id)
        check(directory.isDirectory) { "Missing final directory: $id" }
        check(directory.canonicalFile == File(root.canonicalFile, id)) { "Unexpected fixture directory link" }
        val audio = File(directory, "audio.source")
        val document = File(directory, "song.json")
        val analysis = File(directory, AnalysisStore.FILE_NAME)
        for (file in listOf(audio, document, analysis)) {
            check(file.isFile && file.length() > 0) { "Missing/non-file/empty ${file.name}" }
            check(file.canonicalFile == File(directory.canonicalFile, file.name)) { "Unexpected fixture file link" }
        }
        check(directory.listFiles().orEmpty().map { it.name }.toSet() == setOf("audio.source", AnalysisStore.FILE_NAME, "song.json"))
        val song = SongRepository(context, root).get(id)
        assertEquals(Difficulty.entries.toSet(), song.charts.keys)
        val charts = JSONObject()
        Difficulty.entries.forEach { difficulty ->
            val chart = song.charts.getValue(difficulty)
            charts.put(difficulty.name, JSONObject()
                .put("canonical_sha256", digest(chart.toCanonicalJson().toByteArray(Charsets.UTF_8)))
                .put("record_identity", ScoreStore.identity(chart))
                .put("algorithm_version", chart.algorithmVersion).put("fingerprint", chart.fingerprint))
        }
        return JSONObject().put("library_id", id).put("title", song.title)
            .put("audio_bytes", audio.length()).put("audio_sha256", digest(audio))
            .put("document_bytes", document.length()).put("document_sha256", digest(document))
            .put("analysis_bytes", analysis.length()).put("analysis_sha256", digest(analysis))
            .put("charts", charts)
    }

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        var failure: Throwable? = null
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
            Os.fsync(fd)
        }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            try { Os.close(fd) }
            catch (closeError: Throwable) { if (failure != null) failure.addSuppressed(closeError) else throw closeError }
        }
    }

    private fun token(value: String?, name: String): String = requireNotNull(value) { "Missing $name token" }.also {
        require(it.matches(Regex("[0-9a-f]{32}"))) { "Invalid $name token" }
    }
    private fun canonicalId(value: String) = value.also { require(UUID.fromString(it).toString() == it) }
    private fun emit(prefix: String, value: JSONObject) = instrumentation.sendStatus(2, Bundle().apply {
        putString("stream", "\n$prefix: ${Base64.encodeToString(value.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)}\n")
    })
    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) { val read = input.read(bytes); if (read < 0) break; if (read > 0) digest.update(bytes, 0, read) }
        }
        return hex(digest.digest())
    }
    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun writeWave(file: File, probe: String) {
        check(file.createNewFile())
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val seed = probe.chunked(8).fold(0L) { state, part -> state * 31 + part.toLong(16) }
        val noise = Random(seed)
        repeat(frames) { index ->
            val time = index.toDouble() / rate
            val phase = (time - .6) % .5
            val pulse = if (time >= .6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * .7 else 0.0
            bytes.putShort(((pulse + noise.nextDouble(-.0005, .0005)) * 32767).toInt().toShort())
        }
        FileOutputStream(file).use { it.write(bytes.array()) }
    }
}
