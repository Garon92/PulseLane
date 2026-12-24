package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.8: the embedded yt-dlp, with the download's own options, picks stereo audio first. Offline: it reads a saved video
 * description (`--load-info-json`) and only simulates.
 */
@RunWith(AndroidJUnit4::class)
class StereoChoiceInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun format(id: String, ext: String, codec: String, abr: Int, channels: Int?) = JSONObject()
        .put("format_id", id).put("ext", ext).put("acodec", codec).put("vcodec", "none").put("abr", abr).put("tbr", abr)
        .put("asr", if (ext == "m4a") 44100 else 48000).put("protocol", "https")
        .put("url", "https://example.invalid/videoplayback/$id").apply { channels?.let { put("audio_channels", it) } }

    private fun choose(vararg formats: JSONObject): String {
        val info = JSONObject().put("id", "aB3_dE5-fG7").put("title", "Stereo choice").put("duration", 200)
            .put("extractor", "youtube").put("extractor_key", "Youtube").put("_type", "video")
            .put("webpage_url", "https://www.youtube.com/watch?v=aB3_dE5-fG7")
            .put("formats", JSONArray().apply { formats.forEach { put(it) } })
        return EmbeddedAudioDownloader.chosenFormat(context, info)
    }

    @Test fun stereoAacComesFirst() {
        assertEquals("140", choose(format("139", "m4a", "mp4a.40.5", 48, 1), format("140", "m4a", "mp4a.40.2", 129, 2),
            format("251", "webm", "opus", 160, 2)))
    }

    @Test fun anyStereoBeatsMonoAac() {
        assertEquals("251", choose(format("140", "m4a", "mp4a.40.2", 129, 1), format("251", "webm", "opus", 160, 2)))
    }

    /** Found on 21. 12. 2026: the current downloader sees surround tracks too, and "two channels or more" took one of 29 MB. */
    @Test fun stereoComesBeforeSurround() {
        assertEquals("140", choose(format("140", "m4a", "mp4a.40.2", 129, 2), format("258", "m4a", "mp4a.40.2", 387, 6),
            format("251", "webm", "opus", 160, 2)))
        assertEquals("251", choose(format("258", "m4a", "mp4a.40.2", 387, 6), format("251", "webm", "opus", 160, 2)))
        assertEquals("Surround before mono", "258", choose(format("139", "m4a", "mp4a.40.5", 48, 1), format("258", "m4a", "mp4a.40.2", 387, 6)))
    }

    @Test fun withoutStereoAacStaysTheFallback() {
        assertEquals("140", choose(format("140", "m4a", "mp4a.40.2", 129, 1), format("249", "webm", "opus", 50, 1)))
        assertEquals("140", choose(format("140", "m4a", "mp4a.40.2", 129, null), format("251", "webm", "opus", 160, null)))
    }
}
