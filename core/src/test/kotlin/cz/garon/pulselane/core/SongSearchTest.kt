package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongSearchTest {
    @Test fun caseAndDiacriticsDoNotMatter() {
        assertTrue(SongSearch.matches("ctvrta", "Čtvrtá zkouška", null))
        assertTrue(SongSearch.matches("ŘÍJEN", "Malý říjen", "Kapela"))
        assertEquals("raj hudba", SongSearch.fold("Ráj — hudba!"))
    }

    @Test fun everyWordMustBeInTheTitleOrTheArtist() {
        assertTrue(SongSearch.matches("tame vielleicht", "Vielleicht Vielleicht", "Tame Impala"))
        assertFalse(SongSearch.matches("tame love", "Vielleicht Vielleicht", "Tame Impala"))
        assertTrue("A part of a word is enough", SongSearch.matches("viel", "Vielleicht", null))
    }

    @Test fun anEmptyQueryFindsEverySong() {
        assertTrue(SongSearch.matches("", "Any", null))
        assertTrue(SongSearch.matches("  ·  ", "Any", "One"))
    }
}
