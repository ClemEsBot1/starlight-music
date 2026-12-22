package dev.starlight.music

import java.text.Normalizer

enum class SearchIn(val label: String) { ALL("Everything"), TITLE("Song"), ARTIST("Artist"), ALBUM("Album") }
enum class SortBy(val label: String) { ALBUM("Album"), TITLE("Song"), ARTIST("Artist"), YEAR("Year"), LENGTH("Length") }
enum class LyricChoice(val label: String) { ANY("Any"), WITH("Has lyrics"), TIMED("Word timing"), WITHOUT("Lyrics missing") }

/** What the Library shows: search, filters and order. Pure; see LogicTest. */
data class LibraryQuery(
    val songs: Boolean = false, // songs instead of albums
    val text: String = "",
    val searchIn: SearchIn = SearchIn.ALL,
    val years: IntRange? = null,
    val artists: Set<String> = emptySet(),
    val genres: Set<String> = emptySet(),
    val lyrics: LyricChoice = LyricChoice.ANY,
    val sort: SortBy = SortBy.ALBUM,
    val reversed: Boolean = false,
) {
    /** Number of filters in use, for the button. Search and order don't count. */
    val filters get() = listOf(years != null, artists.isNotEmpty(), genres.isNotEmpty(), lyrics != LyricChoice.ANY).count { it }

    fun apply(tracks: List<Track>): List<Track> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val found = tracks.filter { t ->
            (years == null || t.year != null && t.year in years) &&
                (artists.isEmpty() || t.mainArtist in artists) &&
                (genres.isEmpty() || t.genre in genres) &&
                when (lyrics) {
                    LyricChoice.ANY -> true
                    LyricChoice.WITH -> t.lyricState >= LyricState.TEXT
                    LyricChoice.TIMED -> t.lyricState == LyricState.WORDS
                    LyricChoice.WITHOUT -> t.lyricState == LyricState.NONE
                } && (words.isEmpty() || matches(t, words))
        }
        val byAlbum = compareBy<Track>({ it.albumKey == UNSORTED }, { it.albumKey.lowercase() }, { it.disc }, { it.trackNumber }, { plain(it.title) })
        val order: Comparator<Track> = when (sort) {
            SortBy.ALBUM -> byAlbum
            SortBy.TITLE -> compareBy<Track> { plain(it.title) }.then(byAlbum)
            SortBy.ARTIST -> compareBy<Track> { plain(it.artist) }.then(byAlbum)
            SortBy.YEAR -> compareBy<Track> { it.year ?: Int.MAX_VALUE }.then(byAlbum)
            SortBy.LENGTH -> compareBy<Track> { it.durationMs }.then(byAlbum)
        }
        return found.sortedWith(order).let { if (reversed) it.reversed() else it }
    }

    /** Every word must appear somewhere in the searched fields. Case, accents and punctuation don't matter: "jayz" finds "JAY-Z". */
    private fun matches(t: Track, words: List<String>): Boolean {
        val fields = when (searchIn) {
            SearchIn.ALL -> listOf(t.title, t.artist, t.albumArtist.orEmpty(), t.album)
            SearchIn.TITLE -> listOf(t.title)
            SearchIn.ARTIST -> listOf(t.artist, t.albumArtist.orEmpty())
            SearchIn.ALBUM -> listOf(t.album)
        }
        val simple = fields.map(::plain)
        return words.all { w ->
            val p = plain(w)
            if (p.isEmpty()) fields.any { it.contains(w, ignoreCase = true) } else simple.any { p in it } // "¥$" has no letters
        }
    }
}

val Track.mainArtist get() = albumArtist ?: artist

private val MARKS = Regex("[^\\p{L}\\p{N}]+")
private fun plain(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
