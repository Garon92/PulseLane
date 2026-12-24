package cz.garon.pulselane

import android.content.Intent
import android.net.Uri
import cz.garon.pulselane.core.SourceLink
import cz.garon.pulselane.core.SpotifyLink
import cz.garon.pulselane.core.SpotifyReference

/** Decode external input before any work is scheduled; MIME is a hint, never proof of audio. */
internal sealed class SharedImport {
    data class Link(val url: String) : SharedImport()
    data class Spotify(val reference: SpotifyReference) : SharedImport()
    data class Files(val uris: List<Uri>) : SharedImport()

    companion object {
        @Suppress("DEPRECATION")
        fun read(intent: Intent): SharedImport? {
            if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
            val uris = linkedSetOf<Uri>()
            if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::add)
            else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::addAll)
            intent.clipData?.let { clip ->
                require(clip.itemCount <= ImportService.MAX_QUEUE) { "Sdílej nejvýše ${ImportService.MAX_QUEUE} skladeb." }
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
            }
            if (uris.isNotEmpty()) {
                require(uris.size <= ImportService.MAX_QUEUE) { "Sdílej nejvýše ${ImportService.MAX_QUEUE} skladeb." }
                require(uris.all { it.scheme == "content" }) { "Sdílej zvukový soubor z aplikace Soubory." }
                return Files(uris.toList())
            }
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
            require(!text.isNullOrBlank()) { "Sdílení neobsahuje odkaz ani zvukový soubor." }
            return SpotifyLink.parseOrNull(text)?.let { Spotify(it) } ?: Link(SourceLink.parse(text).canonicalUrl)
        }
    }
}
