package cz.garon.pulselane

import android.media.MediaCodec
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.EOFException
import java.io.IOException
import java.util.zip.ZipException

/** A review of 30. 11. 2026: the player reads the app's own Czech messages, never the system's English ones. */
@RunWith(AndroidJUnit4::class)
class FailureTextInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun shown(error: Throwable) = FailureText.of(context, error, R.string.import_failed)

    @Test fun theSystemsEnglishBecomesCzech() {
        val full = context.getString(R.string.failure_no_space)
        assertEquals(full, shown(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals("Also inside another failure", full, shown(IllegalStateException("x", IOException("y", ErrnoException("write", OsConstants.ENOSPC)))))
        val general = context.getString(R.string.import_failed)
        for (error in listOf(IOException("Failed to instantiate extractor."), ZipException("invalid entry compressed size"),
            EOFException("Unexpected end of ZLIB input stream"), JSONException("Value x of type java.lang.String cannot be converted"),
            NumberFormatException("For input string: \"x\""), IllegalArgumentException("Failed requirement."),
            IllegalStateException("Check failed."), IllegalStateException(), IllegalArgumentException("  ")))
            assertEquals(error.toString(), general, shown(error))
        assertEquals(context.getString(R.string.failure_codec), shown(MediaCodec.CodecException::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }
            .newInstance(-1, 0, "Error 0xffffffea")))
    }

    @Test fun theAppsOwnMessagesStay() {
        assertEquals("Zatím podporujeme skladby do 10 minut.", shown(IllegalArgumentException("Zatím podporujeme skladby do 10 minut.")))
        assertEquals("Soubor neobsahuje podporované audio.", shown(IllegalStateException("Soubor neobsahuje podporované audio.")))
        assertEquals("The downloader explains itself in Czech", "Zvuk je větší než 100 MB.", shown(EmbeddedAudioDownloader.Failure("Zvuk je větší než 100 MB.")))
    }
}
