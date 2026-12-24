package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class SpotifyLinkTest {
    private val id = "11dFghVXANMlKmJXsNCbNl"
    @Test fun canonicalTrackLocalizedLinkAndUriPreserveOnlyIdentity() {
        for (text in listOf("Skladba\nhttps://open.spotify.com/track/$id?si=tracking",
            "https://open.spotify.com/intl-cs/track/$id", "spotify:track:$id")) {
            assertEquals("https://open.spotify.com/track/$id", SpotifyLink.parseOrNull(text)?.url)
            assertEquals(id, SpotifyLink.parseOrNull(text)?.trackId)
        }
        assertEquals("https://spotify.link/Abcd12", SpotifyLink.parseOrNull("https://spotify.link/Abcd12?si=tracking")?.url)
    }
    @Test fun youtubeStaysWithItsExistingParser() {
        assertNull(SpotifyLink.parseOrNull("https://youtu.be/aB3_dE5-fG7"))
        assertEquals("aB3_dE5-fG7", SourceLink.parse("https://youtu.be/aB3_dE5-fG7").videoId)
    }
    @Test fun playlistsCredentialsPortsBadIdsAndMultipleDestinationsAreRejected() {
        for (value in listOf("https://open.spotify.com/playlist/$id", "https://open.spotify.com/album/$id",
            "spotify:album:$id", "https://open.spotify.com/track/short", "http://open.spotify.com/track/$id",
            "https://user@open.spotify.com/track/$id", "https://open.spotify.com:443/track/$id",
            "https://open.spotify.com/track/$id https://youtu.be/aB3_dE5-fG7")) {
            try { SpotifyLink.parseOrNull(value); fail(value) } catch (_: IllegalArgumentException) { }
        }
        assertNull(SpotifyLink.parseOrNull("https://open.spotify.com.evil.test/track/$id"))
    }
    @Test fun unicodeSpacingHasTheSameSingleLinkBoundaryOnBothProviders() {
        for (space in listOf("\u00a0", "\u2003", "\u202f")) {
            assertEquals(id, SpotifyLink.parseOrNull("Skladba${space}https://open.spotify.com/track/$id${space}Spotify")?.trackId)
            try { SpotifyLink.parseOrNull("https://open.spotify.com/track/$id${space}https://example.org"); fail() }
            catch (_: IllegalArgumentException) { }
        }
    }
}
