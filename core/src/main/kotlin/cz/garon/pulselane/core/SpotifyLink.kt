package cz.garon.pulselane.core

import java.net.URI
import java.util.Locale

/** A reference for a title/artist lookup, never an audio source. */
@ConsistentCopyVisibility
data class SpotifyReference internal constructor(val url: String, val trackId: String?)

object SpotifyLink {
    private val track = Regex("/(?:intl-[a-z]{2}/)?track/([A-Za-z0-9]{22})/?")
    private val short = Regex("/[A-Za-z0-9_-]{1,128}/?")

    /** Null only for a different provider. Malformed/ambiguous Spotify input is rejected. */
    fun parseOrNull(text: String): SpotifyReference? {
        val candidate = SourceLink.singleCandidate(text)
        if (candidate.startsWith("spotify:", true)) {
            val id = Regex("(?i:spotify:track:)([A-Za-z0-9]{22})").matchEntire(candidate)?.groupValues?.get(1)
            require(id != null) { "Sdílej jednu skladbu ze Spotify, ne album nebo playlist." }
            return SpotifyReference("https://open.spotify.com/track/$id", id)
        }
        val uri = try { URI(if (candidate.contains("://")) candidate else "https://$candidate") }
            catch (_: Exception) { throw IllegalArgumentException("Odkaz nemá platný formát.") }
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host !in setOf("open.spotify.com", "spotify.link")) return null
        require(uri.scheme.equals("https", true) && uri.rawUserInfo == null && uri.port == -1 &&
            uri.rawAuthority.equals(host, true)) { "Použij běžný odkaz na skladbu Spotify začínající https://." }
        if (host == "spotify.link") {
            require(short.matches(uri.rawPath.orEmpty())) { "Zkrácený odkaz Spotify není platný." }
            return SpotifyReference("https://spotify.link${uri.rawPath}", null)
        }
        val id = track.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1)
        require(id != null) { "Sdílej jednu skladbu ze Spotify, ne album nebo playlist." }
        return SpotifyReference("https://open.spotify.com/track/$id", id)
    }
}
