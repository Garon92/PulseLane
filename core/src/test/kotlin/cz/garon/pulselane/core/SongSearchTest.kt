package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongSearchTest {
    @Test fun caseAndDiacriticsDoNotMatter() {
        assertTrue(SongSearch.matches("ctvrta", "Čtvrtá zkouška", null))
        assertTrue(SongSearch.matches("ŘÍJEN", "Malý říjen", "Kapela"))
        assertEquals("maj hudba", SongSearch.fold("Máj — hudba!"))
    }

    @Test fun everyWordMustBeInTheTitleOrTheArtist() {
        assertTrue(SongSearch.matches("tame morgenrot", "Morgenrot Morgenrot", "Tame Impala"))
        assertFalse(SongSearch.matches("tame love", "Morgenrot Morgenrot", "Tame Impala"))
        assertTrue("A part of a word is enough", SongSearch.matches("morg", "Morgenrot", null))
    }

    @Test fun anEmptyQueryFindsEverySong() {
        assertTrue(SongSearch.matches("", "Any", null))
        assertTrue(SongSearch.matches("  ·  ", "Any", "One"))
    }
}
