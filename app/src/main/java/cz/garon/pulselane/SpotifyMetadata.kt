package cz.garon.pulselane

import android.text.Html
import cz.garon.pulselane.core.SpotifyLink
import cz.garon.pulselane.core.SpotifyReference
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CancellationException

internal data class SpotifyTrack(val title: String, val artist: String) {
    val query: String get() = "${artist.take((239 - title.length).coerceAtLeast(1))} $title".trim().take(240)
}

/** Reads only public title/artist tags. No Spotify login, audio, preview or player API. */
internal object SpotifyMetadata {
    fun fetch(reference: SpotifyReference, cancelled: () -> Boolean = { false }): SpotifyTrack {
        val deadline = System.nanoTime() + 25_000_000_000L
        fun check() {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
            check(System.nanoTime() < deadline) { "Načtení názvu ze Spotify trvá příliš dlouho." }
        }
        var url = reference.url
        repeat(5) {
            check()
            val uri = URI(url)
            require(uri.scheme == "https" && uri.host in setOf("open.spotify.com", "spotify.link") &&
                uri.rawUserInfo == null && uri.port == -1) { "Spotify přesměrovalo mimo podporovanou stránku." }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 6_000
                connection.readTimeout = 6_000
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 PulseLane/0.19")
                connection.setRequestProperty("Accept-Language", "en")
                connection.setRequestProperty("Accept", "text/html")
                val code = connection.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location") ?: error("Chybí cíl odkazu Spotify.")
                    url = uri.resolve(location).toString()
                } else {
                    check(code == 200) { "Spotify nyní název skladby neposkytlo." }
                    val finalReference = SpotifyLink.parseOrNull(url)
                    require(finalReference?.trackId != null &&
                        (reference.trackId == null || finalReference.trackId == reference.trackId)) {
                        "Odkaz Spotify nevede na jednu skladbu."
                    }
                    check(connection.contentType.orEmpty().substringBefore(';').equals("text/html", true)) {
                        "Spotify nevrátilo stránku skladby."
                    }
                    val html = connection.inputStream.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            check()
                            val count = input.read(buffer)
                            if (count < 0) break
                            check(output.size() + count <= 2 * 1024 * 1024) { "Stránka Spotify je příliš velká." }
                            output.write(buffer, 0, count)
                        }
                        output.toString("UTF-8")
                    }
                    check()
                    return parse(html)
                }
            } finally { connection.disconnect() }
        }
        error("Odkaz Spotify se příliš často přesměrovává.")
    }

    internal fun parse(html: String): SpotifyTrack {
        require(html.length <= 2 * 1024 * 1024)
        val tags = linkedMapOf<String, MutableList<String>>()
        val attribute = Regex("""([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        for (match in Regex("""(?is)<meta\b(?:[^\"'>]|"[^"]*"|'[^']*'){0,8192}>""").findAll(html)) {
            val attrs = attribute.findAll(match.value).associate {
                it.groupValues[1].lowercase(java.util.Locale.ROOT) to it.groupValues[2].ifEmpty { it.groupValues[3] }
            }
            val key = (attrs["property"] ?: attrs["name"])?.lowercase(java.util.Locale.ROOT) ?: continue
            if (key !in setOf("og:title", "og:description", "music:musician_description")) continue
            val value = attrs["content"] ?: continue
            val clean = Html.fromHtml(value.replace("<", "&lt;").replace(">", "&gt;"), Html.FROM_HTML_MODE_LEGACY).toString()
                .replace(Regex("[\\s\\p{Z}\\p{Cc}]+"), " ").trim().take(240)
            if (clean.isNotEmpty()) tags.getOrPut(key) { mutableListOf() }.add(clean)
        }
        val title = tags["og:title"]?.firstOrNull()?.take(160)
        val artist = tags["music:musician_description"]?.distinct()?.joinToString(", ")?.take(240)
            ?: tags["og:description"]?.firstOrNull()?.split('·')?.takeIf { it.size >= 3 }?.first()?.trim()?.take(240)
        require(!title.isNullOrBlank() && !artist.isNullOrBlank() && title != "Spotify") {
            "Název a interpreta se nepodařilo načíst. Zadej je do vyhledávání."
        }
        return SpotifyTrack(title, artist)
    }
}
