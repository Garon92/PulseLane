package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class SourceLinkTest {
    private val id = "aB3_dE5-fG7"
    private val otherId = "ZyX987_-abc"
    private val canonical = "https://www.youtube.com/watch?v=$id"

    @Test fun `known YouTube hosts and video routes have one canonical identity`() {
        for (host in listOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")) {
            for (path in listOf("watch?v=$id", "shorts/$id", "embed/$id", "live/$id")) {
                assertSource("https://$host/$path")
            }
        }
        assertSource("https://youtu.be/$id")
        assertSource("https://youtu.be/$id/")
        assertSource("https://www.youtube.com/shorts/$id/")
    }

    @Test fun `HTTP and explicit bare hosts normalize to HTTPS without network access`() {
        assertSource("http://m.youtube.com/watch?v=$id")
        assertSource("HTTP://YOUTU.BE/$id")
        assertSource("www.youtube.com/watch?v=$id")
        assertSource("music.youtube.com/watch?v=$id")
        assertSource("youtu.be/$id")
    }

    @Test fun `shared titles Unicode whitespace and surrounding punctuation are accepted`() {
        for (text in listOf(
            "  $canonical\n", "Název skladby\n$canonical\nSdíleno z YouTube",
            "Poslechni si ($canonical).", "Odkaz: <$canonical>",
            "„$canonical“", "Video\u00a0$canonical\u2003díky", "[video]($canonical)"
        )) assertSource(text)
    }

    @Test fun `titles with a dot between letters are not taken for a second link`() {
        // Task 8.8: a shared title such as "Mr.Brightside" or "will.i.am" looks like a bare domain.
        for (text in listOf(
            "The Killers - Mr.Brightside\n$canonical", "will.i.am - Scream & Shout $canonical",
            "Dr.Dre ft.Snoop Dogg $canonical", "Shape.of.You (Official Video)\n$canonical\nSdíleno z YouTube",
            "St.Vincent – Los Ageless: $canonical"
        )) assertSource(text)
        // A bare domain with a path, with www. or a known host stays a destination.
        for (text in listOf("$canonical example.org/audio.mp3", "$canonical www.example.org", "$canonical open.spotify.com"))
            assertTrue(text, reject(text).contains("více odkazů"))
    }

    @Test fun `playlist time tracking and fragments cannot change a selected video`() {
        assertSource("https://music.youtube.com/watch?list=PLabc&v=$id&index=9&t=42&si=tracking#t=50")
        assertSource("https://youtu.be/$id?list=PLabc&start=60&feature=shared")
        assertSource("https://www.youtube.com/embed/$id?autoplay=1&v=$id")
        assertSource("$canonical&next=https%3A%2F%2Fexample.org%2Faudio.mp3")
        assertEquals(canonical, SourceLink.parse("$canonical&list=PLabc").canonicalUrl)
    }

    @Test fun `one URL encoded video parameter is decoded once`() {
        assertSource("https://www.youtube.com/watch?%76=%61B3_dE5-fG7")
        reject("https://www.youtube.com/watch?v=%2561B3_dE5-fG7")
        reject("https://www.youtube.com/watch?v=$id%")
        reject("https://www.youtube.com/watch?v=$id&x=%Q0")
    }

    @Test fun `playlist and channel pages are not mistaken for individual videos`() {
        assertTrue(reject("https://www.youtube.com/playlist?list=PLabc").contains("Playlist"))
        for (path in listOf("watch?list=PLabc", "@artist", "channel/UCabc", "feed/trending", "", "results?search_query=$id")) {
            reject("https://www.youtube.com/$path")
        }
    }

    @Test fun `IDs have exactly eleven ASCII URL safe characters`() {
        for (invalid in listOf("", id.dropLast(1), id + "0", "aB3_dE5-fGé", "aB3_dE5/fG7", "$id+", "%2F$id")) {
            reject("https://www.youtube.com/watch?v=$invalid")
            reject("https://youtu.be/$invalid")
        }
        assertSource("https://www.youtube.com/watch?v=___________", "___________")
        assertSource("https://youtu.be/-----------", "-----------")
    }

    @Test fun `multiple links including repeated or unsupported destinations are rejected`() {
        for (text in listOf(
            "$canonical https://youtu.be/$otherId", "$canonical\n$canonical",
            "$canonical https://example.org/audio.mp3", "https://example.org $canonical",
            "$canonical www.example.org", "$canonical a www.example.org.", "$canonical (www.example.org)",
            "https://open.spotify.com/track/abc $canonical"
        )) assertTrue(reject(text).contains("více odkazů"))
    }

    @Test fun `duplicate video parameters and conflicting path IDs are ambiguous`() {
        for (url in listOf(
            "$canonical&v=$otherId", "$canonical&v=$id", "$canonical&%76=$id",
            "https://youtu.be/$id?v=$otherId", "https://www.youtube.com/shorts/$id?v=$otherId",
            "https://www.youtube.com/live/$id?v=", "https://www.youtube.com/watch?v=&v=$id"
        )) reject(url)
    }

    @Test fun `lookalike hosts embedded destinations and credentials are never accepted`() {
        for (url in listOf(
            "https://youtube.com.evil.example/watch?v=$id", "https://notyoutube.com/watch?v=$id",
            "https://evil.youtube.com/watch?v=$id", "https://www.youtu.be/$id",
            "https://youtube.com./watch?v=$id", "https://yоutube.com/watch?v=$id",
            "https://youtube%2ecom/watch?v=$id", "https://127.0.0.1/watch?v=$id",
            "https://example.org/youtube.com/watch?v=$id", "https://example.org/?url=$canonical",
            "https://www.youtube.com@evil.example/watch?v=$id", "https://user@youtube.com/watch?v=$id",
            "https://user:password@www.youtube.com/watch?v=$id", "youtube.com.evil.example/watch?v=$id"
        )) reject(url)
    }

    @Test fun `explicit ports and non web schemes are rejected even on an allowed hostname`() {
        for (url in listOf(
            "https://youtube.com:443/watch?v=$id", "http://youtube.com:80/watch?v=$id",
            "https://youtube.com:/watch?v=$id", "https://youtube.com:bad/watch?v=$id",
            "ftp://youtube.com/watch?v=$id", "file://youtube.com/watch?v=$id",
            "content://youtube.com/watch?v=$id", "//youtube.com/watch?v=$id"
        )) reject(url)
    }

    @Test fun `redirect endpoints encoded paths and extra path segments are not followed`() {
        for (url in listOf(
            "https://www.youtube.com/redirect?q=$canonical",
            "https://www.youtube.com/attribution_link?u=%2Fwatch%3Fv%3D$id",
            "https://www.youtube.com/%77atch?v=$id", "https://www.youtube.com/embed%2F$id",
            "https://youtu.be/$id/extra", "https://www.youtube.com/live/$id/extra",
            "https://www.youtube.com/../watch?v=$id", "https://www.youtube.com//watch?v=$id"
        )) reject(url)
    }

    @Test fun `Spotify is explained as a reference instead of an audio import`() {
        for (url in listOf(
            "https://open.spotify.com/track/abc?si=shared", "https://spotify.link/abc",
            "spotify:track:abc", "Sdílím spotify:album:abc", "open.spotify.com/track/abc"
        )) {
            val message = reject(url)
            assertTrue(message.contains("Spotify"))
            assertTrue(message.contains("reference"))
            assertTrue(message.contains("zvukový soubor"))
        }
    }

    @Test fun `empty malformed oversized and control character inputs have a readable rejection`() {
        for (input in listOf("", "  \n\t", id, "Jen název skladby", "https://", "x".repeat(16_385),
            "$canonical\u0000", "https://youtube.com\\@evil.example/watch?v=$id")) reject(input)
    }

    @Test fun `canonical output is stable and cannot retain arbitrary input options`() {
        for (host in listOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")) {
            val parsed = SourceLink.parse("http://$host/watch?si=xyz&v=$id&list=PLabc&t=180#ignored")
            assertEquals(parsed, SourceLink.parse(parsed.canonicalUrl))
            assertEquals(canonical, parsed.canonicalUrl)
            assertEquals(id, parsed.videoId)
        }
    }

    private fun assertSource(input: String, expectedId: String = id) {
        val source = SourceLink.parse(input)
        assertEquals(input, expectedId, source.videoId)
        assertEquals(input, "https://www.youtube.com/watch?v=$expectedId", source.canonicalUrl)
    }

    private fun reject(input: String): String {
        try {
            SourceLink.parse(input)
            fail("Expected rejection for $input")
        } catch (error: IllegalArgumentException) {
            val message = error.message.orEmpty()
            assertTrue("Rejection needs a readable reason for $input", message.length > 15)
            return message
        }
        error("Expected IllegalArgumentException")
    }
}
