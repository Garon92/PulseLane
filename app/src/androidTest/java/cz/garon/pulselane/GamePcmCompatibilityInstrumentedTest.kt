package cz.garon.pulselane

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Judgement
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Two real Activity cases; no injected decoder, session, clock or production hooks. */
@RunWith(AndroidJUnit4::class)
class GamePcmCompatibilityInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private val fixtures = linkedMapOf<String, Fixture>() // Registered before launch, read by main callbacks.
    private val activities = linkedSetOf<GameActivity>() // Main only.
    private val workers = linkedSetOf<ExecutorService>()
    private val players = linkedSetOf<GameAudioPlayer>()
    private val cacheDirectories = linkedSetOf<File>()
    private val cancelObserved = AtomicReference<Result<JSONObject>?>()
    private val cancelDone = CountDownLatch(1)
    private var cancelId: String? = null // Main only after registration.
    private var settings: ActivityScenario<MainActivity>? = null
    private var settingsWorker: ExecutorService? = null
    private lateinit var evidence: File
    private lateinit var report: JSONObject
    private var deadline = Long.MAX_VALUE
    private data class Fixture(val id: String, val directory: File, val chart: Chart, val charts: List<Chart>,
        val sourceSha: String, val documentSha: String)
    private data class Attempt(val activity: GameActivity, val owner: PlayablePcmAudioFile, val source: PcmPlaybackSource,
        val audio: GameAudioPlayer, val backend: GuardedPcmAudioTrackPlayer, val game: HoldGame)
    private class Inconclusive(message: String) : RuntimeException(message)
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, state: Bundle?) { remember(a) }
        override fun onActivityStarted(a: Activity) { remember(a) }
        override fun onActivityResumed(a: Activity) {
            remember(a)
            if (a !is GameActivity || a.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) != cancelId || cancelObserved.get() != null) return
            cancelObserved.set(runCatching {
                val owner = field<PlayablePcmAudioFile?>(a, "preparedPcm")
                val audio = field<GameAudioPlayer?>(a, "player")
                val value = JSONObject().put("mode", mode(a)).put("activity", System.identityHashCode(a))
                    .put("uptime_ms", SystemClock.uptimeMillis()).put("system_nanos", System.nanoTime())
                    .put("owner_published", owner != null).put("facade_published", audio != null)
                    .put("transport_published", audio?.let { field<GuardedPcmAudioTrackPlayer?>(it, "transport") != null } ?: false)
                    .put("callback", "actual onActivityResumed; finish in this same main callback")
                    .put("calibration_seconds", field<Double>(a, "calibrationSeconds"))
                report.put("cancellation_observation", value)
                requireScenario(mode(a) == "LOADING" && owner == null && audio == null,
                    "Actual LOADING before owner/transport publication was not observed")
                check(field<Double>(a, "calibrationSeconds") == 0.0)
                value.put("finish_requested_uptime_ms", SystemClock.uptimeMillis())
                a.finish()
                value.put("finishing_after_request", a.isFinishing)
                check(a.isFinishing)
                value
            })
            cancelDone.countDown()
        }
        override fun onActivityPaused(a: Activity) { remember(a) }
        override fun onActivityStopped(a: Activity) { remember(a) }
        override fun onActivityDestroyed(a: Activity) { remember(a) }
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    }

    @Test fun metadataMonoLabelActualHitAndRetryRetainPreparedOwner() = runCase("mono_ui_hit_retry", 80_000) {
        val ordinary = createFixture(8, 1)
        launch(ordinary)
        val direct = awaitReady(ordinary)
        onGame(ordinary) { a ->
            val value = readAttempt(a)
            check(value.owner.preparationMode == PcmPreparationMode.DIRECT_KNOWN && value.owner.channelCount == 1)
            check(field<TextView>(a, "compatibilityLabel").visibility == View.GONE)
            report.put("ordinary_mono_control", identities(value).put("compatibility_label_gone", true))
        }
        closeActivities() // Own direct-control consumers join before the next source is prepared.
        check(!direct.owner.directory.exists())
        val fixture = createFixture(8, 3)
        launch(fixture); awaitReady(fixture); restartThroughUi(fixture)
        awaitGame(fixture, "fresh retry countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
        val value = onGame(fixture, ::readAttempt)
        val metadata = JSONObject(value.owner.metadataJson)
        check(value.owner.preparationMode == PcmPreparationMode.COMPATIBILITY_MONO_V1)
        check(value.owner.sampleRate == 48000 && value.owner.channelCount == 1 && value.owner.encoding == RawPcmEncoding.F32_LE)
        check(value.owner.frameCount == 8L * 48000)
        check(metadata.getString("source_sha256") == fixture.sourceSha)
        check(metadata.getString("compatibility_reason") == "layout_not_in_verified_direct_table")
        check(!metadata.getBoolean("additional_gapless_trim") && !metadata.getBoolean("resampled"))
        report.put("compatibility_prepared", identities(value).put("metadata", metadata))
        awaitGame(fixture, "native playback") { it.playbackActive }
        check(value.backend.outputNegotiation.status == GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.ACCEPTED)
        check(value.backend.outputNegotiation.actualChannelCount == 1 && value.backend.outputNegotiation.actualEncoding == AudioFormat.ENCODING_PCM_FLOAT)
        report.put("actual_output", JSONObject().put("channels", value.backend.outputNegotiation.actualChannelCount)
            .put("encoding", value.backend.outputNegotiation.actualEncoding).put("sample_rate", value.backend.outputNegotiation.actualSampleRate))
        tapKnownNote(fixture, value)
        captureLabel(fixture, value)
        val cacheHash = sha(File(value.owner.directory, "audio.pcm"))
        check(cacheHash == value.owner.pcmSha256)
        restartThroughUi(fixture)
        awaitGame(fixture, "second fresh retry countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
        val retry = onGame(fixture, ::readAttempt)
        check(retry.owner === value.owner && retry.owner.directory == value.owner.directory && retry.owner.pcmSha256 == cacheHash)
        check(retry.source !== value.source && retry.audio !== value.audio && retry.backend !== value.backend && retry.game !== value.game)
        check(retry.game.score == 0 && retry.game.judgedEndpoints == 0 && retry.game.strayTapCount == 0)
        check(sha(File(retry.owner.directory, "audio.pcm")) == cacheHash)
        onGame(fixture) { a -> check(field<TextView>(a, "compatibilityLabel").visibility == View.VISIBLE) }
        report.put("retry", identities(retry).put("same_owner_and_bytes", true).put("new_view_facade_backend_game", true))
        checkFixtureUnchanged(fixture)
    }

    @Test fun destroyDuringObservedLoadingCancelsBeforeOwnerPublication() = runCase("cancel_loading", 45_000) {
        val fixture = createFixture(20, 3)
        mainCall { cancelId = fixture.id }
        launch(fixture, waitForResumed = false)
        requireScenario(cancelDone.await(minOf(10_000L, remaining()), TimeUnit.MILLISECONDS), "Loading cancellation callback not observed")
        requireNotNull(cancelObserved.get()).getOrThrow()
        closeActivities()
        checkFixtureUnchanged(fixture)
        check(fixture.charts.all { recordPaths(it).none(File::exists) })
        report.put("cancellation_proven", true).put("partial_write_observed", false)
            .put("cancellation_scope", "Actual Activity LOADING before published owner/transport, finish then joined cleanup; no partial-write claim")
    }

    private fun runCase(name: String, budget: Long, action: () -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("gamePcmCompatibilityQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val token = requireNotNull(args.getString("gamePcmCompatibilityOwnerToken")); require(token.matches(Regex("[a-f0-9]{32}")))
        evidence = File(context.cacheDir, "game-pcm-compatibility-evidence-${UUID.randomUUID()}").apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 1).put("owner_token", token).put("case", name).put("status", "running")
            .put("evidence_directory", evidence.absolutePath).put("fixtures", JSONArray()).put("captures", JSONArray()).put("cleanup", JSONObject())
            .put("scope", "Actual compatibility metadata preparation, Activity UI and ownership; no output fallback or physical latency claim")
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadCalibration = prefs.contains("calibration_ms"); val oldCalibration = prefs.getInt("calibration_ms", 0)
        report.put("calibration_before", JSONObject().put("present", hadCalibration).put("value_ms", oldCalibration))
        val app = context.applicationContext as Application
        val cacheBefore = pcmCacheNames(); var registered = false; var failure: Throwable? = null
        publish(); announce()
        try {
            setZeroCalibration()
            mainCall { app.registerActivityLifecycleCallbacks(lifecycle); registered = true }
            deadline = SystemClock.elapsedRealtime() + budget
            action(); report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error; report.put("status", if (error is Inconclusive) "inconclusive" else "failed").put("error", error.toString())
        } finally {
            deadline = Long.MAX_VALUE
            fun clean(label: String, block: () -> Unit) {
                try { block(); report.getJSONObject("cleanup").put(label, true) }
                catch (error: Throwable) { report.getJSONObject("cleanup").put(label, false).put(label + "_error", error.toString())
                    report.put("status", "failed"); if (failure == null) failure = error else failure!!.addSuppressed(error) }
            }
            clean("activities_consumers_joined") { closeActivities() }
            clean("lifecycle_removed") { mainCall { if (registered) app.unregisterActivityLifecycleCallbacks(lifecycle) } }
            clean("calibration_restored") {
                val edit = prefs.edit(); if (hadCalibration) edit.putInt("calibration_ms", oldCalibration) else edit.remove("calibration_ms")
                check(edit.commit()); check(prefs.contains("calibration_ms") == hadCalibration && prefs.getInt("calibration_ms", 0) == oldCalibration)
            }
            if (report.getJSONObject("cleanup").optBoolean("activities_consumers_joined")) {
                clean("owned_records_removed") { fixtures.values.forEach { fixture -> fixture.charts.forEach { chart ->
                    AtomicFile(recordPaths(chart).first()).delete(); check(recordPaths(chart).none(File::exists)) } } }
                clean("owned_fixtures_removed") { fixtures.values.forEach { fixture ->
                    checkFixtureUnchanged(fixture); check(fixture.directory.canonicalFile == File(context.filesDir.canonicalFile, "songs/${fixture.id}"))
                    check(fixture.directory.deleteRecursively() && !fixture.directory.exists()) } }
                clean("no_new_prepared_directories") {
                    val after = pcmCacheNames(); report.put("prepared_directories_before", JSONArray(cacheBefore)).put("prepared_directories_after", JSONArray(after))
                    check(after == cacheBefore) { "Prepared cache inventory changed; preserve unidentified paths" }
                }
            }
            report.put("partial_write_observed", report.optBoolean("partial_write_observed", false))
            publish(); announce()
            val json = report.toString(); check(json.toByteArray().size < 64 * 1024)
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nGame PCM compatibility: $json\n") })
        }
        failure?.let { throw AssertionError("Compatibility evidence ${evidence.absolutePath}", it) }
    }

    private fun createFixture(seconds: Int, channels: Int): Fixture {
        SongRepository(context)
        val id = UUID.randomUUID().toString(); val fingerprint = sha(id.toByteArray())
        val charts = Difficulty.entries.associateWith { level -> Chart(seconds.toDouble(), level, fingerprint,
            "compatibility-ui-fixture-v1", 0, null, listOf(Stage(0, 0.0, seconds.toDouble())), listOf(Note(1.0, 0, 0), Note(6.0, 2, 0))) }
        val directory = File(context.filesDir, "songs/$id"); check(!directory.exists() && directory.mkdir())
        try {
            charts.values.forEach { check(recordPaths(it).none(File::exists)) }
            writeWave(File(directory, "audio.source"), seconds, channels)
            val document = JSONObject().put("schemaVersion", 1).put("id", id).put("title", "Compatibility fixture $id")
                .put("createdAt", System.currentTimeMillis()).put("isDemo", false)
                .put("charts", JSONObject().apply { charts.forEach { (d,c) -> put(d.name, JSONObject(c.toCanonicalJson())) } })
            File(directory, "song.json").writeText(document.toString())
            val value = Fixture(id, directory, charts.getValue(Difficulty.NORMAL), charts.values.toList(),
                sha(File(directory, "audio.source")), sha(File(directory, "song.json")))
            fixtures[id] = value
            check(SongRepository(context).get(id, "original").charts.getValue(Difficulty.NORMAL) == value.chart)
            report.getJSONArray("fixtures").put(JSONObject().put("id", id).put("source_channels", channels).put("seconds", seconds)
                .put("source_sha256", value.sourceSha).put("document_sha256", value.documentSha).put("chart", JSONObject(value.chart.toCanonicalJson())))
            return value
        } catch (problem: Throwable) { if (id !in fixtures) runCatching { check(directory.deleteRecursively()) }.onFailure(problem::addSuppressed); throw problem }
    }
    private fun writeWave(file: File, seconds: Int, channels: Int) {
        val frames = seconds * 48000; val bytes = frames * channels * 2; val h = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(60 + bytes).put("WAVEfmt ".toByteArray()).putInt(40)
            .putShort(0xfffe.toShort()).putShort(channels.toShort()).putInt(48000).putInt(48000 * channels * 2)
            .putShort((channels * 2).toShort()).putShort(16).putShort(22).putShort(16).putInt(0)
            .putInt(1).putShort(0).putShort(0x0010).put(byteArrayOf(0x80.toByte(),0,0,0xaa.toByte(),0,0x38,0x9b.toByte(),0x71))
            .put("data".toByteArray()).putInt(bytes)
        val cycle = intArrayOf(0, 8192, 16384, 8192, 0, -8192, -16384, -8192)
        FileOutputStream(file).use { out ->
            out.write(h.array()); val block = ByteBuffer.allocate(1024 * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            var frame = 0
            while (frame < frames) {
                remaining(); block.clear(); val count = minOf(1024, frames - frame)
                repeat(count) { i -> repeat(channels) { channel -> block.putShort((if (channel == 0) cycle[(frame + i) % cycle.size] else 0).toShort()) } }
                out.write(block.array(), 0, count * channels * 2); frame += count
            }
        }
    }
    private fun launch(fixture: Fixture, waitForResumed: Boolean = true) {
        mainCall { context.startActivity(Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, fixture.id)
            .putExtra(GameActivity.EXTRA_MAP_SET_ID, "original").putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        if (waitForResumed) await("owned resumed Activity", 10_000) {
            mainCall { activities.any { it.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == fixture.id && !it.isDestroyed && !it.isFinishing && field<Boolean>(it, "foreground") } }
        }
    }
    private fun awaitReady(fixture: Fixture): Attempt {
        awaitGame(fixture, "prepared owner and transport") { a ->
            check(mode(a) != "ERROR") { "Actual preparation failed" }
            field<PlayablePcmAudioFile?>(a,"preparedPcm") != null && field<GameAudioPlayer?>(a,"player")?.let { field<GuardedPcmAudioTrackPlayer?>(it,"transport") != null } == true
        }
        return onGame(fixture, ::readAttempt)
    }
    private fun readAttempt(a: GameActivity): Attempt {
        val fixture = requireNotNull(fixtures[requireNotNull(a.intent.getStringExtra(GameActivity.EXTRA_SONG_ID))])
        check(field<Chart>(a, "chart") == fixture.chart && field<Double>(a, "calibrationSeconds") == 0.0)
        val owner = requireNotNull(field<PlayablePcmAudioFile?>(a,"preparedPcm")); val audio = requireNotNull(field<GameAudioPlayer?>(a,"player"))
        val source = requireNotNull(field<PcmPlaybackSource?>(audio,"prepared")); val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio,"transport"))
        check(field<PcmPlaybackSource>(backend,"pcm") === source && source.layout === owner.layout && source.frameCount == owner.frameCount)
        return Attempt(a,owner,source,audio,backend,requireNotNull(field<HoldGame?>(a,"game")))
    }
    private fun identities(a: Attempt) = JSONObject().put("owner",System.identityHashCode(a.owner)).put("source_view",System.identityHashCode(a.source))
        .put("facade",System.identityHashCode(a.audio)).put("backend",System.identityHashCode(a.backend)).put("game",System.identityHashCode(a.game))
        .put("directory",a.owner.directory.name).put("pcm_sha256",a.owner.pcmSha256)
    private fun tapKnownNote(f: Fixture, a: Attempt) {
        val end = minOf(deadline, SystemClock.elapsedRealtime()+10_000); var dispatch: JSONObject? = null
        while (dispatch == null) {
            requireScenario(SystemClock.elapsedRealtime()<end,"Known current tap missed its bounded scheduling window")
            val preview = a.audio.positionAtEventTime(SystemClock.uptimeMillis())
            if (!preview.isFinite() || preview<1.0) { SystemClock.sleep(2); continue }
            dispatch=onGame(f) { activity ->
                requireScenario(activity.playbackActive && activity.hasWindowFocus() && mode(activity)=="PLAYING","Actual input surface unavailable")
                check(readAttempt(activity)==a && !a.audio.attemptInvalid && a.game.headJudgementAt(0)==null)
                val view=activity.findViewById<GameView>(R.id.game_field);requireScenario(view.acceptsInput && fullyVisible(view),"Field clipped/unavailable")
                val time=SystemClock.uptimeMillis();val source=a.audio.positionAtEventTime(time)
                if (!source.isFinite()) return@onGame JSONObject().put("waiting",true)
                requireScenario(kotlin.math.abs(source-1.0)<=.080,"Current tap missed unchanged80ms dispatch window")
                val p=IntArray(2).also(view::getLocationInWindow);val x=p[0]+field<Float>(view,"side")+field<Float>(view,"laneWidth")/2;val y=p[1]+field<Float>(view,"hitY")
                val data=JSONObject().put("event_uptime_ms",time).put("system_nanos",System.nanoTime()).put("source_preview",source).put("score_before",a.game.score).put("strays_before",a.game.strayTapCount)
                touch(activity,time,x,y);data
            }.takeUnless { it.optBoolean("waiting") }
        }
        report.put("actual_tap",dispatch)
        awaitGame(f,"actual hit committed") { a.game.headJudgementAt(0)!=null }
        check(a.game.headJudgementAt(0)!=Judgement.MISS && a.game.score>requireNotNull(dispatch).getInt("score_before") && a.game.strayTapCount==dispatch!!.getInt("strays_before"))
        report.put("hit",JSONObject().put("judgement",a.game.headJudgementAt(0)).put("score",a.game.score).put("record_key",ScoreStore.identity(f.chart)))
    }
    private fun restartThroughUi(f: Fixture) {
        awaitGame(f,"pause control") { a -> when(mode(a)) { "PAUSED","RESULTS"->true; "COUNTDOWN","PLAYING"->clickIfReady(a,a.findViewById(R.id.game_pause));else->false } }
        awaitGame(f,"retry control") { a -> clickIfReady(a,when(mode(a)) { "PAUSED"->a.findViewById(R.id.game_restart);"RESULTS"->a.findViewById(R.id.result_retry);else->null }) }
    }
    private fun clickIfReady(a: GameActivity,v: View?):Boolean {
        if(!a.hasWindowFocus() || v==null || !v.isEnabled || !fullyVisible(v))return false
        val p=IntArray(2).also(v::getLocationInWindow);touch(a,SystemClock.uptimeMillis(),p[0]+v.width/2f,p[1]+v.height/2f);return true
    }
    private fun touch(a: GameActivity,time:Long,x:Float,y:Float) { for(action in intArrayOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
        val event=MotionEvent.obtain(time,time,action,x,y,0);try { check(a.dispatchTouchEvent(event)) } finally { event.recycle() } } }

    private data class LabelTarget(val activity: GameActivity, val text: String, val window: Rect, val screen: Rect)
    private fun labelTarget(f: Fixture, value: Attempt): LabelTarget = onGame(f) { a ->
        requireScenario(mode(a)=="PLAYING" && a.hasWindowFocus() && readAttempt(a)==value, "Playing label target is not current")
        val label=field<TextView>(a,"compatibilityLabel")
        check(label.text.toString()=="Přehrávání v mono" && label.visibility==View.VISIBLE && fullyVisible(label))
        check(label.layout != null && (0 until label.layout.lineCount).all { label.layout.getEllipsisCount(it)==0 })
        val w=IntArray(2).also(label::getLocationInWindow);val s=IntArray(2).also(label::getLocationOnScreen)
        LabelTarget(a,label.text.toString(),Rect(w[0],w[1],w[0]+label.width,w[1]+label.height),Rect(s[0],s[1],s[0]+label.width,s[1]+label.height))
    }
    /** Same committed-frame + strict static-ROI RGB contract as the existing UI screenshot test. */
    private fun captureLabel(f: Fixture, value: Attempt) {
        val end=minOf(deadline,SystemClock.elapsedRealtime()+6_000);val attempts=JSONArray();report.put("capture_attempts",attempts)
        for(index in 1..6) {
            remaining(end);val row=JSONObject().put("attempt",index);attempts.put(row)
            val first=awaitCommittedFrame(value.activity,end);val second=awaitCommittedFrame(value.activity,end);check(second>first)
            val before=labelTarget(f,value);val reference=copyWindowRegion(value.activity,before.window,end)
            var display:Bitmap?=null;var readable:Bitmap?=null;var afterPixels:Bitmap?=null
            try {
                val begin=SystemClock.uptimeMillis();display=requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val finish=SystemClock.uptimeMillis();readable=requireNotNull(display.copy(Bitmap.Config.ARGB_8888,false))
                afterPixels=copyWindowRegion(value.activity,before.window,end)
                val after=labelTarget(f,value)
                val expected=rgb(reference,Rect(0,0,reference.width,reference.height))
                val confirmed=rgb(afterPixels,Rect(0,0,afterPixels.width,afterPixels.height));val actual=rgb(readable,before.screen)
                val stable=expected.indices.count { expected[it]!=confirmed[it] };val mismatch=expected.indices.count { expected[it]!=actual[it] }
                row.put("frames",JSONArray(listOf(first,second))).put("text",before.text)
                    .put("window_rect",rectJson(before.window)).put("screen_rect",rectJson(before.screen))
                    .put("reference_different_pixels",stable).put("display_different_pixels",mismatch)
                    .put("target_stable",before==after).put("capture_start_uptime_ms",begin).put("capture_end_uptime_ms",finish)
                if(before==after && stable==0 && mismatch==0) {
                    check(display.width==540 && display.height==1200);remaining(end)
                    val file=File(evidence,"compatibility-mono.png");check(!file.exists())
                    FileOutputStream(file).use { check(display.compress(Bitmap.CompressFormat.PNG,100,it)) }
                    report.getJSONArray("captures").put(JSONObject().put("file",file.name).put("sha256",sha(file))
                        .put("width",display.width).put("height",display.height).put("presented_label_verified",true).put("matched_attempt",index))
                    publish();return
                }
            } finally { reference.recycle();afterPixels?.recycle();readable?.recycle();display?.recycle() }
        }
        error("Actual mono label pixels did not match within6 attempts/6s")
    }
    private fun awaitCommittedFrame(activity: Activity, end: Long): Long {
        val done=CountDownLatch(1);val result=AtomicReference<Result<Long>>();var observer:ViewTreeObserver?=null
        var choreographer:Choreographer?=null;val frameTime=AtomicLong()
        val commit=Runnable { result.set(Result.success(frameTime.get()));done.countDown() }
        val frame=Choreographer.FrameCallback { time -> try {
            frameTime.set(time);val decor=activity.window.decorView;observer=decor.viewTreeObserver
            observer!!.registerFrameCommitCallback(commit);decor.invalidate()
        } catch(error:Throwable) {result.set(Result.failure(error));done.countDown()} }
        try {
            mainCall(remaining(end)) {check(activity.window.decorView.isHardwareAccelerated);choreographer=Choreographer.getInstance();choreographer!!.postFrameCallback(frame)}
            check(done.await(minOf(1_000L,remaining(end)),TimeUnit.MILLISECONDS));return requireNotNull(result.get()).getOrThrow()
        } finally {
            val cleanup=Runnable {choreographer?.removeFrameCallback(frame);observer?.takeIf {it.isAlive}?.unregisterFrameCommitCallback(commit)}
            val left=end-SystemClock.elapsedRealtime();if(left>0)mainCall(minOf(1_000L,left)){cleanup.run()}else main.post(cleanup)
        }
    }
    private fun copyWindowRegion(activity: Activity, rect: Rect, end: Long): Bitmap {
        val bitmap=Bitmap.createBitmap(rect.width(),rect.height(),Bitmap.Config.ARGB_8888);val done=CountDownLatch(1)
        val lock=Any();var abandoned=false;var submitted=false;var status=PixelCopy.ERROR_UNKNOWN
        try {
            mainCall(remaining(end)) {
                synchronized(lock) {if(abandoned)return@mainCall;submitted=true}
                try {PixelCopy.request(activity.window,Rect(rect),bitmap,{ code -> synchronized(lock) {
                    status=code;if(abandoned)bitmap.recycle();done.countDown() } },main)}
                catch(error:Throwable) {synchronized(lock){if(abandoned)bitmap.recycle();done.countDown()};throw error}
            }
            check(done.await(minOf(1_000L,remaining(end)),TimeUnit.MILLISECONDS) && status==PixelCopy.SUCCESS)
            return bitmap
        } catch(error:Throwable) {
            synchronized(lock) {abandoned=true;if(!submitted || done.count==0L)bitmap.recycle()};throw error
        }
    }
    private fun rgb(bitmap:Bitmap,rect:Rect):IntArray {
        check(rect.width()>0 && rect.height()>0 && Rect(0,0,bitmap.width,bitmap.height).contains(rect))
        return IntArray(rect.width()*rect.height()).also {p -> bitmap.getPixels(p,0,rect.width(),rect.left,rect.top,rect.width(),rect.height());p.indices.forEach {p[it]=p[it] and 0xffffff} }
    }
    private fun rectJson(rect:Rect)=JSONArray(listOf(rect.left,rect.top,rect.right,rect.bottom))

    private fun setZeroCalibration() {
        val prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE)
        if(prefs.getInt("calibration_ms",0)==0) {report.put("calibration_setup","already_zero");return}
        settings=ActivityScenario.launch(MainActivity::class.java);lateinit var activity:MainActivity
        settings!!.onActivity {a -> activity=a;settingsWorker=field(a,"background")
            val bar=requireNotNull(findCalibration(a.window.decorView))
            val args=Bundle().apply {putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,250f)}
            if(bar.progress!=250)check(bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,args));check(bar.progress==250) }
        val end=SystemClock.elapsedRealtime()+20_000
        while(!mainCall(remaining(end)){!field<Boolean>(activity,"libraryLoading")})SystemClock.sleep(20)
        settings!!.close();settings=null;check(settingsWorker!!.awaitTermination(5,TimeUnit.SECONDS));check(prefs.getInt("calibration_ms",0)==0)
        report.put("calibration_setup","actual_settings_ui")
    }
    private fun findCalibration(view:View):SeekBar? {
        if(view is SeekBar && view.contentDescription?.toString()=="Kalibrace synchronizace v milisekundách")return view
        if(view is ViewGroup)repeat(view.childCount){findCalibration(view.getChildAt(it))?.let {v -> return v}}
        return null
    }
    private fun remember(activity:Activity) {
        if(activity !is GameActivity)return
        val id=activity.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) ?: return
        if(id !in fixtures)return
        activities+=activity;workers+=field<ExecutorService>(activity,"worker")
        field<PlayablePcmAudioFile?>(activity,"preparedPcm")?.let {cacheDirectories+=it.directory}
        field<GameAudioPlayer?>(activity,"player")?.let {players+=it}
    }
    private fun closeActivities() {
        mainCall {activities.forEach {remember(it);if(!it.isDestroyed && !it.isFinishing)it.finish()} }
        settings?.close();settings=null
        val end=SystemClock.elapsedRealtime()+8_000
        while(!mainCall(remaining(end)){activities.all {it.isDestroyed}})SystemClock.sleep(10)
        val owned=mainCall {Triple(workers.toList(),players.toList(),cacheDirectories.toList())}
        (owned.first+listOfNotNull(settingsWorker)).distinct().forEach {check(it.awaitTermination(remaining(end),TimeUnit.MILLISECONDS))}
        owned.second.forEach {check(it.awaitReleased(remaining(end)))}
        mainCall(remaining(end)) {activities.forEach {check(it.pcmCleanupFailure==null)} }
        owned.third.forEach {check(!it.exists())}
    }
    private fun checkFixtureUnchanged(f:Fixture) {check(sha(File(f.directory,"audio.source"))==f.sourceSha && sha(File(f.directory,"song.json"))==f.documentSha)}
    private fun recordPaths(chart:Chart):List<File> {val f=File(context.filesDir,"records/${ScoreStore.identity(chart)}.json");return listOf(f,File(f.path+".new"),File(f.path+".bak"))}
    private fun pcmCacheNames():List<String> = requireNotNull(context.cacheDir.listFiles()).filter {it.name.matches(Regex("pcm-[a-f0-9-]{36}"))}.map {it.name}.sorted()
    private fun fullyVisible(view:View):Boolean {val r=Rect();return view.isShown && view.alpha>0 && view.width>0 && view.height>0 && view.getGlobalVisibleRect(r) && r.width()==view.width && r.height()==view.height}
    private fun mode(a:GameActivity)=field<Any>(a,"mode").toString()
    private fun requireScenario(ok:Boolean,message:String) {if(!ok)throw Inconclusive(message)}
    private fun remaining(end:Long=deadline):Long = if(end==Long.MAX_VALUE)5_000 else (end-SystemClock.elapsedRealtime()).also {check(it>0){"Bounded compatibility observation timed out"}}
    private fun await(label:String,millis:Long,condition:()->Boolean) {
        val end=minOf(deadline,SystemClock.elapsedRealtime()+millis)
        do {if(condition())return;SystemClock.sleep(5)}while(SystemClock.elapsedRealtime()<end)
        throw Inconclusive("Timeout: $label")
    }
    private fun <T:Any> onGame(f:Fixture,action:(GameActivity)->T):T {
        check(remaining()>=5_000);return GameTestUi(f.id).onActivity {a -> remember(a);try {action(a)}finally {remember(a)}}
    }
    private fun awaitGame(f:Fixture,label:String,condition:(GameActivity)->Boolean)=await(label,10_000){onGame(f,condition)}
    private fun <T:Any> mainCall(maximum:Long=5_000,action:()->T):T {
        check(Looper.myLooper()!=Looper.getMainLooper());val done=CountDownLatch(1);val value=AtomicReference<Result<T>>()
        val task=Runnable {try {value.set(runCatching(action))}finally {done.countDown()}}
        check(main.post(task));if(!done.await(minOf(5_000L,maximum),TimeUnit.MILLISECONDS)){main.removeCallbacks(task);error("Bounded main observation timed out")}
        return requireNotNull(value.get()).getOrThrow()
    }
    private fun publish() {val bytes=report.toString(2).toByteArray();check(bytes.size<64*1024);File(evidence,"report.json").writeBytes(bytes)}
    private fun announce()=instrumentation.sendStatus(2,Bundle().apply {putString("stream","\nGame PCM compatibility evidence: ${evidence.absolutePath}\n")})
    private fun sha(file:File):String {val d=MessageDigest.getInstance("SHA-256");file.inputStream().use {stream -> val b=ByteArray(65536);while(true){val n=stream.read(b);if(n<0)break;d.update(b,0,n)}};return d.digest().joinToString(""){"%02x".format(it.toInt() and 255)}}
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
    @Suppress("UNCHECKED_CAST")private fun <T> field(owner:Any,name:String):T=owner.javaClass.getDeclaredField(name).apply {isAccessible=true}.get(owner) as T
}
