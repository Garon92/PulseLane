package cz.garon.pulselane.core

import java.text.Normalizer

/**
 * The library overview's search: a query finds a song when every word of it is part of the
 * title or the artist, ignoring case and diacritics, so "ctvrta" finds "Čtvrtá".
 */
object SongSearch {
    /** Lower case without diacritics and with runs of other characters as single spaces. */
    fun fold(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    fun matches(query: String, title: String, artist: String?): Boolean {
        val words = fold(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val haystack = fold(title + " " + artist.orEmpty())
        return words.all { it in haystack }
    }
}
