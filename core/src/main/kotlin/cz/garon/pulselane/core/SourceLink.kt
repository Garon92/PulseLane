package cz.garon.pulselane.core

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale

private val youtubeVideoId = Regex("[A-Za-z0-9_-]{11}")

/** A single video identity; user-supplied hosts, paths and query options never reach the downloader. */
@ConsistentCopyVisibility
data class YoutubeSource internal constructor(val videoId: String) {
    init {
        require(youtubeVideoId.matches(videoId)) { "Odkaz neobsahuje platné ID videa YouTube." }
    }

    val canonicalUrl: String get() = "https://www.youtube.com/watch?v=$videoId"
}

/** Local parsing only. A valid identity does not prove that a video exists or has a finite duration. */
object SourceLink {
    private const val MAX_TEXT_LENGTH = 16_384
    private const val SPOTIFY_MESSAGE =
        "Odkaz na Spotify je pouze reference. Pro hraní vyber zvukový soubor nebo vlož odkaz na YouTube."
    private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
    private val spotifyHosts = setOf("spotify.com", "www.spotify.com", "open.spotify.com", "play.spotify.com", "spotify.link")
    // Match complete authorities, not a YouTube-looking substring inside another hostname.
    // Other URLs count too, so shared text with two different destinations is never guessed at.
    // Android's ICU regex does not support Java's inline U flag; Unicode separators are explicit.
    private val links = Regex(
        """(?i)(?<![\p{L}\p{N}_@./-])(?:[a-z][a-z0-9+.-]*://|spotify:|(?:[a-z0-9-]+\.)+[a-z]{2,}(?=[:/?#.,;!?)\]}»"'“”‘’]|[\s\p{Z}]|$))[^\s\p{Z}<>"'“”‘’]*"""
    )
    private val videoPath = Regex("/(?:shorts|embed|live)/([A-Za-z0-9_-]{11})/?")
    private val shortPath = Regex("/([A-Za-z0-9_-]{11})/?")

    @JvmStatic
    fun parse(text: String): YoutubeSource {
        val candidate = singleCandidate(text)
        if (candidate.startsWith("spotify:", ignoreCase = true)) throw IllegalArgumentException(SPOTIFY_MESSAGE)

        val uri = try {
            URI(if (candidate.contains("://")) candidate else "https://$candidate")
        } catch (_: URISyntaxException) {
            throw IllegalArgumentException("Odkaz nemá platný formát. Zkopíruj celý odkaz na video YouTube.")
        }
        return parseUri(uri)
    }

    internal fun singleCandidate(text: String): String {
        require(text.length <= MAX_TEXT_LENGTH) { "Sdílený text je příliš dlouhý. Vlož jen odkaz na video." }
        require(text.none { it.isISOControl() && !it.isWhitespace() }) { "Odkaz obsahuje neplatné znaky." }
        val candidates = links.findAll(text).map { it.value.trimEnd('.', ',', ';', '!', '?', ')', ']', '}', '»') }.filter(::destination).toList()
        require(candidates.isNotEmpty()) { "Vlož jeden odkaz na konkrétní video YouTube." }
        require(candidates.size == 1) { "Text obsahuje více odkazů. Vlož pouze jeden odkaz na video YouTube." }
        return candidates.single()
    }

    /**
     * Task 8.8: whether a link-like word is a destination. A title with a dot between letters ("Mr.Brightside",
     * "will.i.am") looks like a bare domain; a bare domain counts only with a path, query or fragment, with "www." or as a
     * known YouTube or Spotify host. A scheme or a Spotify URI always counts.
     */
    private fun destination(candidate: String): Boolean {
        if (candidate.contains("://") || candidate.startsWith("spotify:", ignoreCase = true)) return true
        val host = candidate.substringBefore('/').substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return host.length < candidate.length || host.startsWith("www.") || host in youtubeHosts || host == "youtu.be" || host in spotifyHosts
    }

    private fun parseUri(uri: URI): YoutubeSource {
        require(uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https")) {
            "Použij webový odkaz na YouTube začínající https://."
        }
        require(uri.rawUserInfo == null) { "Odkaz nesmí obsahovat přihlašovací údaje." }
        require(uri.port == -1 && uri.rawAuthority?.contains(':') != true) { "Odkaz nesmí obsahovat vlastní port." }
        val host = uri.host?.lowercase(Locale.ROOT)
        require(host != null && uri.rawAuthority.equals(host, ignoreCase = true)) { "Odkaz nemá platnou doménu." }
        if (host in spotifyHosts) throw IllegalArgumentException(SPOTIFY_MESSAGE)
        require(host in youtubeHosts || host == "youtu.be") { "Podporovaný je pouze odkaz přímo na video YouTube." }

        val videoParameters = uri.rawQuery.orEmpty().split('&').mapNotNull { parameter ->
            val name = decode(parameter.substringBefore('='))
            if (name == "v") decode(parameter.substringAfter('=', "")) else null
        }
        require(videoParameters.size <= 1) { "Odkaz obsahuje více ID videa. Zkopíruj odkaz na jediné video." }
        val path = uri.rawPath.orEmpty()
        val id = when {
            host == "youtu.be" -> shortPath.matchEntire(path)?.groupValues?.get(1)
            path == "/watch" -> videoParameters.singleOrNull()
            path == "/playlist" -> throw IllegalArgumentException("Playlist nelze importovat. Vyber jedno konkrétní video.")
            else -> videoPath.matchEntire(path)?.groupValues?.get(1)
        }
        require(id != null && youtubeVideoId.matches(id)) {
            "Odkaz neobsahuje platné ID jednoho videa YouTube. Zkopíruj odkaz přes Sdílet u videa."
        }
        require(videoParameters.isEmpty() || videoParameters.single() == id) {
            "Odkaz obsahuje různá ID videa. Zkopíruj odkaz na jediné video."
        }
        return YoutubeSource(id)
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Odkaz obsahuje neplatně zapsané parametry.")
    }
}
