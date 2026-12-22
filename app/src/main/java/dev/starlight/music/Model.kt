package dev.starlight.music

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val json = Json { ignoreUnknownKeys = true; explicitNulls = false; prettyPrint = true; isLenient = true }

/** A music file the app knows about. `id` is a content fingerprint, so it survives moves and renames. */
@Serializable
data class Track(
    val id: String,
    val path: String,
    val title: String,
    val artist: String = "Unknown Artist",
    val album: String = "Unknown Album",
    val albumArtist: String? = null,
    val trackNumber: Int = 0,
    val disc: Int = 1,
    val year: Int? = null,
    val genre: String? = null,
    val durationMs: Long = 0,
    val lyrics: String? = null,
    /** Which lookup fetched the lyrics; anything older than [LYRICS_VERSION] is fetched again once. */
    val lyricsVersion: Int = 0,
    /** The [TIMING_VERSION] that last tried this song on the phone; 0 = not yet. */
    val timingVersion: Int = 0,
    /** The word timing was worked out on the phone. */
    val aiTimed: Boolean = false,
    val categorised: Boolean = false,
) {
    val albumKey get() = if (categorised) "${albumArtist ?: artist}\u0000$album" else UNSORTED
    /** Same song in the same album slot: treated as a duplicate file and hidden. */
    val dupKey get() = if (categorised) "$albumKey|$disc|$trackNumber|${title.lowercase()}" else id

    val isInterlude get() = title.contains("(interlude)", ignoreCase = true)
    /** An interlude, or a completed search that found nothing, counts as a song without lyrics. */
    val lyricState by lazy {
        if (isInterlude || lyrics == null && lyricsVersion >= LYRICS_VERSION) LyricState.WORDLESS else lyricState(lyrics)
    }
    val lyricLabel get() = when (lyricState) {
        LyricState.WORDLESS -> "Song has no lyrics"
        LyricState.NONE -> "Lyrics missing"
        LyricState.TEXT -> "Lyrics, no timing"
        LyricState.LINES -> "Lyrics, line timing"
        LyricState.SOME_WORDS -> "Lyrics, some word timing"
        LyricState.WORDS -> "Lyrics, word timing"
    } + if (aiTimed && lyricState != LyricState.WORDLESS) " (AI)" else ""
}

/** WORDLESS = the song has no lyrics to find; NONE = none found yet. */
enum class LyricState { WORDLESS, NONE, TEXT, LINES, SOME_WORDS, WORDS }

/** How good a song's lyrics are. WORDS = at least 90% of the lines have word timing. */
fun lyricState(lyrics: String?): LyricState = when {
    lyrics.isNullOrBlank() -> LyricState.NONE
    '<' in lyrics && parseLrc(lyrics)?.any { it.words != null } == true -> if (lacksWordTiming(lyrics)) LyricState.SOME_WORDS else LyricState.WORDS
    parseLrc(lyrics) != null -> LyricState.LINES
    else -> LyricState.TEXT
}

/** Library minus duplicate files (the first copy wins). */
fun List<Track>.visible() = distinctBy { it.dupKey }

/** Official tracklist of an album, from Claude's plan. Lets the album screen show songs you don't have. */
@Serializable
data class AlbumInfo(val album: String, val albumArtist: String, val tracks: List<String>) {
    val key get() = "$albumArtist\u0000$album"
}

/** One row of an album screen: a song you have, or a greyed-out missing one. */
sealed interface AlbumRow
data class Have(val track: Track) : AlbumRow
data class Missing(val number: Int, val title: String) : AlbumRow

fun albumRows(tracks: List<Track>, info: AlbumInfo?): List<AlbumRow> {
    if (info == null) return tracks.map(::Have)
    val byNum = tracks.groupBy { it.trackNumber }
    val rows = info.tracks.flatMapIndexed { i, title -> byNum[i + 1]?.map(::Have) ?: listOf(Missing(i + 1, title)) }
    return rows + tracks.filter { it.trackNumber !in 1..info.tracks.size }.map(::Have)
}

/** 3 = never accepts another artist's lyrics. */
const val LYRICS_VERSION = 3
/** 2 = isolates the voice first and times syllables. Raise it to have every song timed again. */
const val TIMING_VERSION = 2

const val UNSORTED = "\u0000unsorted"
/** The Liked Songs album. */
const val LIKED = "\u0000liked"

@Serializable
data class Blocked(val id: String, val name: String, val reason: String = "Removed by you")

@Serializable
data class Library(val tracks: List<Track> = emptyList(), val blacklist: List<Blocked> = emptyList(), val albums: List<AlbumInfo> = emptyList(),
    /** Lyric and timing jobs still waiting when the file was written, so they survive a restart or an update. */
    val pending: List<Pending> = emptyList(),
    val paused: Boolean = false,
    /** Ids of liked songs, newest first. Kept apart from [tracks] so a like outlives a file that is missing for a while. */
    val liked: List<String> = emptyList(),
    /** The [TIMING_VERSION] for which all songs were queued by themselves, so a cancelled queue stays cancelled. */
    val timingQueued: Int = 0,
) {
    /**
     * Word times from before [TIMING_VERSION] 2 came from LRCLIB, where many are machine-made and far off, or from
     * listening without isolating the voice. Keep the line times only; the phone works out the rest again.
     */
    fun dropOldTiming() = copy(tracks = tracks.map {
        if (it.timingVersion >= 2 || it.lyrics == null || '<' !in it.lyrics) it else it.copy(lyrics = stripWords(it.lyrics), aiTimed = false)
    })

    /** Likes or unlikes [songs], together with hidden duplicate files of them. */
    fun like(songs: List<Track>, on: Boolean): Library {
        val keys = songs.map { it.dupKey }.toSet()
        val copies = tracks.filter { it.dupKey in keys }.groupBy { it.dupKey }
        val ids = songs.flatMap { s -> copies[s.dupKey].orEmpty().map { it.id } }.distinct()
        return copy(liked = if (on) ids.filter { it !in liked } + liked else liked - ids.toSet())
    }

    fun likedTracks(): List<Track> {
        val byId = tracks.associateBy { it.id }
        return liked.mapNotNull { byId[it] }.visible()
    }
}

@Serializable
data class Pending(val id: String, val kind: Kind)

// ---- File the app writes for Claude ----
@Serializable
data class ExportTrack(
    val id: String,
    val fileName: String,
    val folder: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val trackNumber: Int?,
    val durationSec: Long,
    val alreadySorted: Boolean,
)

@Serializable
data class ExportFile(
    val format: String = "starlight-library/1",
    val instructions: String = CLAUDE_INSTRUCTIONS,
    val tracks: List<ExportTrack>,
)

// ---- File Claude writes back for the app ----
@Serializable
data class PlanTrack(
    val id: String,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val trackNumber: Int? = null,
    val disc: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val lyrics: String? = null,
    val notMusic: Boolean = false,
)

@Serializable
data class Plan(val format: String = "starlight-plan/1", val tracks: List<PlanTrack>, val albums: List<AlbumInfo> = emptyList())

const val CLAUDE_INSTRUCTIONS = """You are organising a music library for the Starlight Android app.
For every entry in "tracks", work out the real song from fileName, folder, the existing tags and durationSec.
Reply with ONE downloadable JSON file named starlight-plan.json, in exactly this shape:
{"format":"starlight-plan/1","tracks":[{"id":"<unchanged id>","title":"","artist":"","album":"","albumArtist":"","trackNumber":1,"disc":1,"year":2020,"genre":"","notMusic":false}],"albums":[{"album":"","albumArtist":"","tracks":["Track 1 title","Track 2 title"]}]}
Rules:
- Keep every id exactly as given. Include one entry per track.
- album = the official album the song first appeared on. Songs that are not on any album (singles, one-offs) go in album "Singles" with albumArtist "Various Artists", numbered by release date. Do not list "Singles" in "albums".
- trackNumber follows the album's official tracklist (look it up if you can).
- "albums": one entry per album used, with album/albumArtist exactly as in tracks and the full official tracklist in order. The app shows songs the user lacks as greyed-out "Missing" rows.
- Duplicate files of the same song: give them identical fields; the app hides the extra copies.
- albumArtist = the album's main artist, so featured artists do not split an album.
- notMusic = true for voice memos, call recordings, podcasts, audiobooks, sound effects and other non-music audio. The app will ignore those files.
- Leave out any field you are not confident about.
- "lyrics" is optional. Only include lyrics you may reproduce (e.g. public domain or the user's own songs), in LRC format ([mm:ss.xx]line) if you know the timings. Otherwise leave it out: the app downloads synced lyrics from LRCLIB using the clean title/artist/album you give it."""
