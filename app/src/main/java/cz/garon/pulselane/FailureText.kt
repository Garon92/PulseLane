package cz.garon.pulselane

import android.content.Context
import android.media.MediaCodec
import android.system.ErrnoException
import android.system.OsConstants
import org.json.JSONException
import java.io.IOException

/**
 * The player's line for a failure (review of 30. 11. 2026). The app's own messages are Czech and stay; the system's are
 * English (a file, the storage or an archive failed, a codec gave up, a bare require or check) and become Czech:
 * a full storage says so, anything else says [fallback].
 */
internal object FailureText {
    /** Kotlin's own texts of a require, check or requireNotNull without a message: nothing this app wrote. */
    private val BARE = setOf("Failed requirement.", "Check failed.", "Required value was null.")

    fun of(context: Context, error: Throwable, fallback: Int): String {
        val message = error.message?.trim().orEmpty()
        return when {
            generateSequence(error) { it.cause }.take(8).any(::noSpace) -> context.getString(R.string.failure_no_space)
            error is MediaCodec.CodecException -> context.getString(R.string.failure_codec)
            (error is IOException && error !is EmbeddedAudioDownloader.Failure) || error is JSONException ||
                error is NumberFormatException || message.isEmpty() || message in BARE -> context.getString(fallback)
            else -> message.take(240)
        }
    }

    private fun noSpace(error: Throwable) =
        (error is ErrnoException && error.errno == OsConstants.ENOSPC) || error.message?.contains("ENOSPC") == true
}
