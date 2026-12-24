package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Task 8.8: a failed YouTube download says what happened and what to try, from the downloader's own output; no network. */
@RunWith(AndroidJUnit4::class)
class DownloadErrorsInstrumentedTest {
    private fun explain(vararg lines: String) = EmbeddedAudioDownloader.explain(lines.joinToString("\n"))

    @Test fun everyKnownCauseGetsItsOwnMessage() {
        val cases = listOf(
            "ERROR: [youtube] dQw4w9WgXcQ: Sign in to confirm you’re not a bot. Use --cookies-from-browser or --cookies for the authentication." to "robota",
            "ERROR: [youtube] aB3_dE5-fG7: Sign in to confirm your age. This video may be inappropriate for some users." to "věkem",
            "ERROR: [youtube] aB3_dE5-fG7: Private video. Sign in if you've been granted access to this video" to "soukromé",
            "ERROR: [youtube] aB3_dE5-fG7: Join this channel to get access to members-only content like this video, and other exclusive perks." to "členy kanálu",
            "ERROR: [youtube] aB3_dE5-fG7: Video unavailable. The uploader has not made this video available in your country" to "této zemi",
            "ERROR: [youtube] aB3_dE5-fG7: Video unavailable. This video contains content from SME, who has blocked it on copyright grounds" to "autorským",
            "ERROR: [youtube] aB3_dE5-fG7: Video unavailable. This video has been removed by the uploader" to "už není",
            "ERROR: [youtube] aB3_dE5-fG7: Video unavailable. This video is no longer available because the YouTube account associated with this video has been terminated." to "už není",
            "ERROR: [youtube] aB3_dE5-fG7: This live event will begin in 2 hours." to "Živé vysílání",
            "ERROR: [youtube] aB3_dE5-fG7: Unable to download API page: HTTP Error 429: Too Many Requests" to "příliš mnoho požadavků",
            "ERROR: unable to write data: [Errno 28] No space left on device" to "došlo místo",
            "ERROR: [download] File is larger than max-filesize (104857600 bytes > 104857600 bytes). Aborting." to "100 MB",
            "ERROR: [youtube] aB3_dE5-fG7: Requested format is not available. Use --list-formats for a list of available formats" to "nenabídl zvuk",
            "ERROR: unable to download video data: HTTP Error 403: Forbidden" to "odmítl",
            "ERROR: [youtube] aB3_dE5-fG7: Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>" to "připojení k internetu",
            "ERROR: [youtube] aB3_dE5-fG7: Unable to extract initial player response; please report this issue on https://github.com/yt-dlp/yt-dlp/issues" to "aktualizace aplikace",
        )
        val messages = mutableSetOf<String>()
        for ((output, expected) in cases) {
            val message = explain("[youtube] Extracting URL: https://www.youtube.com/watch?v=aB3_dE5-fG7", output)
            assertTrue("$output -> $message", message.contains(expected))
            assertTrue(message, message.length <= 240 && message.endsWith("."))
            messages += message
        }
        // Different causes, different advice; removed and terminated videos share one.
        assertEquals(cases.size - 1, messages.size)
    }

    @Test fun aYouTubeChangeHidingTheFormatsIsNotCalledAMissingAudio() {
        val message = explain("WARNING: [youtube] aB3_dE5-fG7: nsig extraction failed: Some formats may be missing",
            "ERROR: [youtube] aB3_dE5-fG7: Requested format is not available. Use --list-formats for a list of available formats")
        assertTrue(message, message.contains("aktualizace aplikace"))
    }

    @Test fun theErrorLineDecidesNotAnEarlierWarning() {
        val message = explain("WARNING: [youtube] Sign in to confirm your age (cached response)",
            "ERROR: [youtube] aB3_dE5-fG7: Unable to download webpage: The read operation timed out")
        assertTrue(message, message.contains("připojení k internetu"))
        // Without an ERROR line the whole output counts.
        assertTrue(explain("Private video. Sign in if you've been granted access").contains("soukromé"))
    }

    @Test fun anUnknownFailureKeepsTheGeneralAdvice() {
        val message = explain("ERROR: something unexpected happened")
        assertTrue(message, message.startsWith("Zvuk z YouTube se nepodařilo stáhnout."))
    }
}
