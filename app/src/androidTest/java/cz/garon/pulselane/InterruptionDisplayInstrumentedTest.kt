package cz.garon.pulselane

import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Stage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual silent native transport plus the real pause-panel method. Deliberately injected
 * mutation failure tests presentation/diagnostics only, not the cause of a user's interruption. */
@RunWith(AndroidJUnit4::class)
class InterruptionDisplayInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun nativeInterruptionPreservesDisplayedPanelTimeAndReasonWithoutAuthorizingScore() = withPlayer("native-panel", 64) { run ->
        run.seek(32.0)
        run.start(32.12)
        val shown = run.interrupt()
        assertTrue(shown in 32.0..33.0)
        assertEquals(shown, run.audio.interruptionDisplaySeconds(), 0.0)
        assertEquals("Ordinary cursor fallback is not replaced with a UI cache", 32.0, run.audio.positionSeconds(), 0.0)
        val cause = requireNotNull(run.audio.interruption)
        assertEquals("advance_mutation_failed", cause.reason)
        run.ui.onActivity { activity ->
            val chart = Chart(64.0, Difficulty.NORMAL, "display-fixture", "display-fixture", 0, null,
                listOf(Stage(0, 0.0, 64.0)), emptyList())
            val previousPlayer = field<GameAudioPlayer?>(activity, "player")
            val previousChart = field<Chart?>(activity, "chart")
            try {
                setField(activity, "player", run.audio)
                setField(activity, "chart", chart)
                GameActivity::class.java.getDeclaredMethod("showPausePanel", String::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(activity, "Přerušení testu", true)
                val text = textOf(field(activity, "overlay"))
                assertTrue("Actual interruption panel must retain 0:32: $text", text.contains("0:32 / 1:04"))
            } finally {
                setField(activity, "player", previousPlayer)
                setField(activity, "chart", previousChart)
            }
            var mutations = 0
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED,
                run.audio.advanceWatermark(64.0) { mutations++ })
            assertEquals(0, mutations)
            assertFalse(run.audio.canPublishResult())
            assertEquals(0L, run.audio.requestInput(SystemClock.uptimeMillis(), run.audio.inputEpoch))
            true
        }
        await("local diagnostic after earlier invalidation CAS") {
            runCatching {
                val records = JSONArray(File(context.filesDir, AudioInterruptionDiagnostics.FILE_NAME).readText())
                (0 until records.length()).any { index ->
                    records.getJSONObject(index).let { it.getLong("observedNanos") == cause.observedNanos &&
                        it.getString("reason") == cause.reason && it.getDouble("displaySeconds") == shown }
                }
            }.getOrDefault(false)
        }
        verifyBoundedPrivateDiagnostics(cause, run.backend.snapshot, shown)
    }

    @Test fun backwardSeekPendingCallbackAndFreshAttemptNeverReuseOldDisplayedTime() {
        withPlayer("backward-seek", 8) { run ->
            run.seek(4.0)
            run.start(4.12)
            val before = run.audio.positionSeconds()
            val oldEpoch = run.audio.inputEpoch
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                field<Handler>(run.audio, "worker").post {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // Actual native position command, with its facade acknowledgement deliberately
                // held behind the gate. The old facade fallback remains 4.0 until that callback.
                run.backend.seekToFrame(48_000)
                await("new native seek epoch before facade callback") { run.backend.snapshot.epoch != oldEpoch }
                assertTrue(before >= 4.12)
                assertEquals("Read the stale ordinary cursor while its callback is pending", 4.0,
                    run.audio.positionSeconds(), 0.0)
                assertEquals("Old displayed epoch must not survive the backward seek", 1.0,
                    run.audio.interruptionDisplaySeconds(), 0.0)
            } finally { release.countDown() }
            run.healthy("seek acknowledgement") { run.audio.state == GameAudioPlayer.State.PAUSED }
            run.start(1.12)
            val shown = run.interrupt()
            assertTrue(shown in 1.0..2.0)
            assertEquals(shown, run.audio.interruptionDisplaySeconds(), 0.0)
        }
        withPlayer("fresh-attempt", 2) { run ->
            assertEquals(0.0, run.audio.positionSeconds(), 0.0)
            run.ui.onActivity { run.audio.invalidateAttempt(AttemptBreak.UNKNOWN); true }
            assertEquals("A fresh attempt owns a fresh display cursor", 0.0, run.audio.interruptionDisplaySeconds(), 0.0)
        }
    }

    @Test fun nativeCompletionTailAndResumedSilentPostrollKeepTheirOwnDisplayedPosition() {
        for (resumeSilent in listOf(false, true)) withPlayer(if (resumeSilent) "silent-postroll" else "native-tail", 1) { run ->
            run.start(.15)
            run.healthy("native EOF") { run.audio.state == GameAudioPlayer.State.COMPLETED }
            run.healthy("visible native tail") { run.audio.positionSeconds() >= 1.12 }
            if (resumeSilent) {
                val oldEpoch = run.audio.inputEpoch
                val id = run.ui.onActivity { run.audio.pauseAtEventTime(SystemClock.uptimeMillis()) }
                assertTrue(id > 0)
                run.healthy("silent pause acknowledgement") { run.audio.pauseAcknowledgement?.requestId == id }
                val paused = requireNotNull(run.audio.pauseAcknowledgement).actualSeconds
                assertTrue(paused > 1.0)
                run.audio.play()
                run.healthy("silent postroll resume") {
                    run.audio.hasSilentPostroll && run.audio.inputEpoch != oldEpoch &&
                        run.audio.state == GameAudioPlayer.State.PLAYING && run.audio.positionSeconds() >= paused + .08
                }
            }
            val shown = run.interrupt()
            assertTrue("Tail must be retained beyond native file duration", shown > 1.0)
            assertEquals(shown, run.audio.interruptionDisplaySeconds(), 0.0)
            SystemClock.sleep(80)
            assertEquals("Interrupted panel must not keep extrapolating a silent clock", shown,
                run.audio.interruptionDisplaySeconds(), 0.0)
        }
    }

    private inner class Run(val audio: GameAudioPlayer, val ui: GameTestUi, val error: AtomicReference<String?>) {
        val backend get() = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
        fun healthy(label: String, predicate: () -> Boolean) = await(label) {
            assertNull(error.get())
            assertFalse("Unexpected interruption: ${audio.interruption}", audio.attemptInvalid)
            predicate()
        }
        fun seek(seconds: Double) {
            val oldEpoch = audio.inputEpoch
            audio.seekTo(seconds)
            healthy("positioned at $seconds") { audio.state == GameAudioPlayer.State.PAUSED && audio.inputEpoch != oldEpoch }
        }
        fun start(minimumSeconds: Double) {
            audio.play()
            healthy("actual native source time") { audio.state == GameAudioPlayer.State.PLAYING && audio.positionSeconds() >= minimumSeconds }
        }
        fun interrupt(): Double {
            var shown = Double.NaN
            var caused = false
            await("intentional native interruption") {
                ui.onActivity {
                    assertFalse("Unexpected earlier interruption: ${audio.interruption}", audio.attemptInvalid)
                    shown = audio.positionSeconds()
                    try { audio.advanceWatermark(shown) { throw IntendedMutationFailure() } }
                    catch (_: IntendedMutationFailure) {
                        caused = true
                        assertEquals("Cause is immediately readable before onInterrupted callback", "advance_mutation_failed",
                            audio.interruption?.reason)
                        // Win the facade CAS before the queued native callback. Its later cause/log must survive.
                        audio.invalidateAttempt(AttemptBreak.UNKNOWN)
                    }
                    caused
                }
            }
            await("facade terminal state") { audio.state == GameAudioPlayer.State.INTERRUPTED }
            assertFalse(audio.canPublishResult())
            return shown
        }
    }
    private class IntendedMutationFailure : RuntimeException()

    private fun withPlayer(label: String, seconds: Int, action: (Run) -> Unit) {
        assumeTrue("Requires the project's silent AVD", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val id = UUID.randomUUID().toString()
        var player: GameAudioPlayer? = null
        var pcm: PcmAudioFile? = null
        var worker: ExecutorService? = null
        var scenario: ActivityScenario<GameActivity>? = null
        var failure: Throwable? = null
        var joined = false
        var fixtureRemoved = false
        val error = AtomicReference<String?>()
        val report = JSONObject().put("case", label).put("scope", "Actual native clock, forced mutation failure and display-only interruption cache")
            .put("fixtureSeconds", seconds).put("sampleRate", 48_000).put("channels", 1)
        val ui = GameTestUi(id)
        try {
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("foreground error host without library import") { ui.onActivity {
                worker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            val prepared = fixture(seconds, report).also { pcm = it }
            val audio = GameAudioPlayer(context, prepared.asPlaybackSource(), object : GameAudioPlayer.Listener {
                override fun onError(message: String) { error.set(message) }
            }, terminalTailSeconds = 2.0).also { player = it }
            val run = Run(audio, ui, error)
            audio.prepare()
            run.healthy("prepared") { audio.state == GameAudioPlayer.State.READY }
            action(run)
        } catch (problem: Throwable) {
            failure = problem
        } finally {
            fun cleanup(action: () -> Unit) {
                try { action() } catch (problem: Throwable) {
                    if (failure == null) failure = problem else failure!!.addSuppressed(problem)
                }
            }
            cleanup {
                report.put("facadeState", player?.state?.name ?: JSONObject.NULL)
                    .put("facadeError", error.get() ?: JSONObject.NULL)
                val backend = player?.let { field<GuardedPcmAudioTrackPlayer?>(it, "transport") }
                report.put("nativeState", backend?.state?.name ?: JSONObject.NULL)
                    .put("nativeError", backend?.error ?: JSONObject.NULL)
                    .put("interruptionReason", backend?.interruption?.reason ?: JSONObject.NULL)
                    .put("nativeEpoch", backend?.activeInputEpoch ?: JSONObject.NULL)
            }
            cleanup { player?.release() }
            cleanup { joined = player == null || player!!.awaitReleased(6_000); check(joined) { "Native consumer did not join" } }
            if (joined) cleanup {
                pcm?.close()
                fixtureRemoved = report.optString("fixtureDirectory").takeIf(String::isNotBlank)
                    ?.let { !File(it).exists() } ?: true
            }
            cleanup { scenario?.close() }
            cleanup { check(worker?.awaitTermination(5, TimeUnit.SECONDS) != false) { "Activity worker did not join" } }
            report.put("playerJoined", joined).put("fixtureRemoved", fixtureRemoved)
                .put("status", if (failure == null) "passed" else "failed")
                .put("failure", failure?.toString() ?: JSONObject.NULL)
                .put("suppressed", JSONArray(failure?.suppressed?.map(Throwable::toString) ?: emptyList<String>()))
            cleanup { File(context.filesDir, "interruption-display-$label.json").writeText(report.toString(2)) }
        }
        failure?.let { throw it }
    }

    private fun verifyBoundedPrivateDiagnostics(cause: GuardedPcmAudioTrackPlayer.Interruption,
        snapshot: GuardedPcmAudioTrackPlayer.Snapshot, shown: Double) {
        val directory = File(context.cacheDir, "interruption-log-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            repeat(8) { index ->
                val record = AudioInterruptionDiagnostics.record(cause.copy(epoch = index.toLong(),
                    reason = if (index == 7) "/private/song-name/audio.wav" else cause.reason), shown,
                    snapshot.copy(firstWritePrefixHex = "SECRET_AUDIO_BYTES", firstWriteSourceFrame = 123))
                AudioInterruptionDiagnostics.append(directory, record)
            }
            val file = File(directory, AudioInterruptionDiagnostics.FILE_NAME)
            val text = file.readText()
            val records = JSONArray(text)
            assertEquals(3, records.length())
            assertEquals(listOf(5L, 6L, 7L), (0 until records.length()).map { records.getJSONObject(it).getLong("epoch") })
            assertEquals("unclassified", records.getJSONObject(2).getString("reason"))
            assertTrue(file.length() <= 16 * 1024)
            assertFalse(text.contains("SECRET_AUDIO_BYTES"))
            assertFalse(text.contains("song-name"))
            assertFalse(text.contains("firstWrite"))
        } finally { check(directory.deleteRecursively()) }
    }
    private fun fixture(seconds: Int, report: JSONObject): PcmAudioFile {
        val rate = 48_000
        val directory = File(context.cacheDir.canonicalFile, "pcm-${UUID.randomUUID()}")
        report.put("fixtureDirectory", directory.path)
        check(directory.mkdir() && directory.canonicalFile == directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            // Known zero PCM drives actual AudioTrack timing without any audible fixture.
            val block = ByteArray(rate * 2)
            FileOutputStream(File(directory, "audio.pcm")).use { output ->
                repeat(seconds) { output.write(block); digest.update(block) }
            }
            val metadata = "{\"fixture\":\"zero_pcm_native_clock\"}"
            File(directory, "metadata.json").writeText(metadata)
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\tpresentation_time_us\tflags\n")
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            return PcmAudioFile(directory, rate, 1, rate.toLong() * seconds, hash, metadata)
        } catch (problem: Throwable) {
            runCatching { PcmAudioDecoder.removeOwnedDirectory(directory) }.onFailure(problem::addSuppressed)
            throw problem
        }
    }
    private fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
            SystemClock.sleep(5)
        }
    }
    private fun textOf(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString("\n") { textOf(view.getChildAt(it)) }
        else -> ""
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun setField(owner: Any, name: String, value: Any?) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
}
