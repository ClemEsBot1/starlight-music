package dev.starlight.music

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogicTest {
    @Test fun parsesLrc() {
        val l = parseLrc("[ar:Queen]\n[00:01.50]Is this the real life?\n[00:05.00][01:00.00]Chorus <00:05.10>word\nplain")!!
        assertEquals(listOf(1500L, 5000L, 60000L), l.map { it.timeMs })
        assertEquals("Chorus word", l[1].text)
        assertEquals(-1, activeLine(l, 1000))
        assertEquals(1, activeLine(l, 5200))
    }

    @Test fun cleansTitlesForLyricSearch() {
        assertEquals("Gone", Repo.cleanTitle("Gone (feat. Consequence & Cam'ron)"))
        assertEquals("New God Flow.1", Repo.cleanTitle("New God Flow.1 - Album Version (Edited)"))
        assertEquals("Lost In The World", Repo.cleanTitle("Lost In The World (Album Version (Edited))"))
        assertEquals("Freeee (Ghost Town Pt. 2)", Repo.cleanTitle("Freeee (Ghost Town Pt. 2)"))
    }

    @Test fun plainLyricsAreNotSynced() = assertNull(parseLrc("just words\nno tags"))

    @Test fun mergeAppliesMetadataWithoutMoving() {
        val lib = Library(listOf(Track("a", "/x/a.mp3", "a"), Track("b", "/x/b.mp3", "b"), Track("c", "/x/c.mp3", "c")))
        val plan = Repo.parsePlan("""Here you go: {"tracks":[{"id":"a","album":"X","albumArtist":"Y","trackNumber":2},
            {"id":"b","album":"X","albumArtist":"Y","trackNumber":2,"title":"a"},{"id":"c","notMusic":true},{"id":"zz"}],
            "albums":[{"album":"X","albumArtist":"Y","tracks":["One","a","Three"]}]}""")
        val (out, msg) = Repo.merge(lib, plan)
        assertEquals("/x/a.mp3", out.tracks.first { it.id == "a" }.path)
        assertEquals(listOf("c"), out.blacklist.map { it.id })
        assertEquals("Sorted 2 songs. Ignored 1 non-music. 1 not in library.", msg)
        // a and b are the same song in the same slot: one is hidden. Tracks 1 and 3 show as missing.
        val visible = out.tracks.visible()
        assertEquals(1, visible.size)
        val rows = albumRows(visible, out.albums.single())
        assertEquals(listOf(Missing(1, "One"), Have(visible[0]), Missing(3, "Three")), rows)
    }

    @Test fun lyricsfileBecomesWordTimedLrc() {
        val yaml = """version: '1.0'
metadata:
  title: Good Morning
lines:
- text: Good morning
  start_ms: 11690
  end_ms: 13173
  words:
  - text: 'Good '
    start_ms: 11690
  - text: morning
    start_ms: 12528
- text: She said, "I can't
  start_ms: 14000
  end_ms: 15000
  words:
  - text: '"I '
    start_ms: 14000
  - text: 'can''t'
    start_ms: 14500
plain: |
  Good morning
"""
        val lrc = lyricsfileToLrc(yaml)!!
        assertEquals("[00:11.690]<00:11.690>Good <00:12.528>morning<00:13.173>\n[00:14.000]<00:14.000>\"I <00:14.500>can't<00:15.000>\n", lrc)
        val lines = parseLrc(lrc)!!
        assertEquals("Good morning", lines[0].text)
        assertEquals(listOf(Word(11690, "Good "), Word(12528, "morning")), lines[0].words)
        assertEquals(13173L, lines[0].endMs)
    }

    @Test fun lyricsfileIndentedStyleWithExtraKeys() {
        val yaml = """version: '1.0'
sections:
  - kind: refrain
    start_ms: 160982
lines:
  - text: Did you realize
    start_ms: 987
    end_ms: 2476
    vocalist:
      - v2
    words:
      - text: "Did "
        start_ms: 987
        end_ms: 1188
      - text: "you "
        start_ms: 1188
      - text: realize
        start_ms: 1500
  - text: No words here
    start_ms: 3000
    end_ms: 4000
plain: |-
  Did you realize
"""
        assertEquals("[00:00.987]<00:00.987>Did <00:01.188>you <00:01.500>realize<00:02.476>\n[00:03.000]No words here\n", lyricsfileToLrc(yaml))
    }

    @Test fun wordsFillAtTheirOwnPace() {
        val line = parseLrc("[00:00.000]<00:00.000>ab<00:00.200>cdef<00:01.000>")!!.single()
        fun white(pos: Long) = sungText(line, null, pos).spanStyles.filter { it.item.color == androidx.compose.ui.graphics.Color.White }.sumOf { it.end - it.start }
        assertEquals(2, white(200))   // first word sung fast (200 ms): already full
        assertEquals(4, white(600))   // second word (800 ms) half way: 2 of its 4 chars
        val plain = parseLrc("[00:01.00]no word timing")!!.single()
        assertEquals(plain.text.length, sungText(plain, 5000, 1000).spanStyles.single().let { it.end - it.start }) // whole line lit at once
    }

    @Test fun borrowsWordTimingOnlyFromTheSameRecording() {
        fun words(at: Long) = listOf(Word(at, "one "), Word(at + 700, "two"))
        val mine = (0..5).map { LyricLine(10_000L + it * 4000, "One two $it") }
        val longIntro = (0..5).map { LyricLine(25_000L + it * 4000, "one, two $it", words(25_000L + it * 4000), 26_500L + it * 4000) }
        val out = borrowTiming(mine, longIntro)!!
        assertEquals(listOf(14_000L, 14_700L), out[1].words!!.map { it.timeMs })
        assertEquals(15_500L, out[1].endMs)
        // A slower live take: the offset drifts, so nothing is borrowed.
        assertNull(borrowTiming(mine, longIntro.mapIndexed { i, l -> l.copy(timeMs = l.timeMs + i * 900) }))
        assertEquals(out[1].words, parseLrc(toLrc(out))!![1].words)
    }

    @Test fun alignsWordsToModelOutput() {
        // Fake model output: blank everywhere except "HI" at frame 50 and "YO" at frame 90.
        val lp = FloatArray(200 * SYMBOLS) { -12f }
        for (f in 0 until 200) lp[f * SYMBOLS] = -0.01f
        fun say(f: Int, symbol: Int) { lp[f * SYMBOLS] = -12f; lp[f * SYMBOLS + symbol] = -0.01f }
        say(50, 11); say(52, 10); say(60, 4); say(90, 22); say(92, 8)
        val a = alignWords(lp, 0, 200, listOf("Hi,", "808", "yo!"))!!
        assertEquals(listOf(50, -1, 90), a.start.toList())
        val line = parseLrc(addWordTiming("[00:01.000]Hi, 808 yo!\n[00:03.500]end", lp)!!)!![0]
        assertEquals(listOf(960L, 1060L, 1760L), line.words!!.map { it.timeMs })
        // Nothing resembling the words: leave the line alone rather than guess.
        assertNull(addWordTiming("[00:01.000]quick brown foxes", lp))
    }

    @Test fun lyricsMustBeByTheRightArtist() {
        val t = Track("a", "/a", "Home (Feat. Ant Clemons)", "Kanye West", "Yandhi")
        assertEquals(false, Repo.sameArtist(t, "Kanye West", "Ken Boothe & Stranger"))
        assertEquals(true, Repo.sameArtist(t, "Kanye West", "Ye, Ant Clemons"))
        assertEquals(true, Repo.sameArtist(t.copy(album = "Donda 2"), "Kanye West", "DONDA"))
    }

    @Test fun changelogCoversEveryVersion() {
        val all = parseChangelog(java.io.File("src/main/assets/CHANGELOG.md").readText())
        assertEquals((all.size downTo 1).map { "1.$it" }, all.map { it.version }) // newest first, no gaps
        assertEquals(emptyList<Release>(), all.filter { it.notes.isEmpty() || !it.date.matches(Regex("\\d{4}-\\d\\d-\\d\\d")) })
    }

    @Test fun libraryQuery() {
        fun t(id: String, title: String, artist: String, album: String, year: Int?, sec: Int, main: String = artist, genre: String = "Hip-Hop", lyrics: String? = null) =
            Track(id, "/$id", title, artist, album, main, 1, year = year, genre = genre, durationMs = sec * 1000L, categorised = true, lyrics = lyrics)
        val all = listOf(
            t("a", "Otis", "Kanye West & JAY-Z", "Watch the Throne", 2011, 195, "JAY-Z & Kanye West", lyrics = "[00:01.000]<00:01.000>word <00:01.500>timed"),
            t("b", "Graduation Day", "Kanye West", "The College Dropout", 2004, 81),
            t("c", "Stronger", "Kanye West", "Graduation", 2007, 311, lyrics = "plain text"),
            t("d", "Life of the Party", "Kanye West & André 3000", "Donda", 2021, 391, "Kanye West"),
            t("e", "BURN", "¥$", "VULTURES 1", 2024, 111),
            t("f", "Himno", "Coro", "Singles", null, 135, genre = "Anthem"),
        )
        fun ids(q: LibraryQuery) = q.apply(all).map { it.id }.joinToString("")
        assertEquals("a", ids(LibraryQuery(text = "jayz")))
        assertEquals("d", ids(LibraryQuery(text = "party andre")))        // words may be in different fields
        assertEquals("e", ids(LibraryQuery(text = "¥$")))
        assertEquals(setOf('b', 'c'), ids(LibraryQuery(text = "graduation")).toSet())
        assertEquals("b", ids(LibraryQuery(text = "graduation", searchIn = SearchIn.TITLE)))
        assertEquals("c", ids(LibraryQuery(text = "graduation", searchIn = SearchIn.ALBUM)))
        assertEquals("", ids(LibraryQuery(text = "graduation", searchIn = SearchIn.ARTIST)))
        assertEquals("ca", ids(LibraryQuery(years = 2005..2011, sort = SortBy.YEAR)))
        assertEquals("bcadef", ids(LibraryQuery(sort = SortBy.YEAR)))      // no year goes last
        assertEquals("dcafeb", ids(LibraryQuery(sort = SortBy.LENGTH, reversed = true)))
        assertEquals("f", ids(LibraryQuery(genres = setOf("Anthem"))))
        assertEquals("a", ids(LibraryQuery(lyrics = LyricChoice.TIMED)))
        assertEquals(setOf('a', 'c'), ids(LibraryQuery(lyrics = LyricChoice.WITH)).toSet())
        assertEquals("a", ids(LibraryQuery(artists = setOf("JAY-Z & Kanye West"))))
        assertEquals(2, LibraryQuery(text = "x", years = 2000..2001, genres = setOf("y")).filters)
    }

    @Test fun likes() {
        fun t(id: String, title: String) = Track(id, "/$id", title, album = "X", categorised = true)
        val a = t("a", "A"); val a2 = t("a2", "a"); val b = t("b", "B") // a2 is a duplicate file of a
        var lib = Library(listOf(a, a2, b)).like(listOf(a), true).like(listOf(b), true).like(listOf(b), true)
        assertEquals(listOf("b", "a"), lib.likedTracks().map { it.id }) // newest first, duplicates hidden
        lib = Repo.merge(lib, Plan(tracks = listOf(PlanTrack("b", title = "Better B")))).first
        assertEquals(listOf("Better B", "A"), lib.likedTracks().map { it.title }) // plans keep likes
        val gone = lib.copy(tracks = listOf(lib.tracks.first { it.id == "b" }))
        assertEquals(listOf("b"), gone.likedTracks().map { it.id })
        assertEquals(2, gone.copy(tracks = lib.tracks).likedTracks().size) // a file that comes back is still liked
        assertEquals(listOf("b"), lib.like(listOf(a2), false).liked) // unliking takes the duplicate too
    }

    @Test fun lyricStates() {
        assertEquals(LyricState.NONE, lyricState(null))
        assertEquals(LyricState.TEXT, lyricState("just some words\nand more"))
        assertEquals(LyricState.LINES, lyricState("[00:01.00]line one\n[00:02.00]line two"))
        assertEquals(LyricState.WORDS, lyricState("[00:01.000]<00:01.000>line <00:01.500>one"))
        assertEquals(LyricState.SOME_WORDS, lyricState("[00:01.000]<00:01.000>line <00:01.500>one\n[00:02.00]line two"))
        // No lyrics to find: interludes always, other songs once a search came back empty.
        val song = Track("a", "/a", "Runaway")
        assertEquals(LyricState.NONE, song.lyricState)
        assertEquals(LyricState.WORDLESS, song.copy(lyricsVersion = LYRICS_VERSION).lyricState)
        assertEquals(LyricState.WORDLESS, song.copy(title = "All of the Lights (Interlude)").lyricState)
        // ...until a plan corrects its name.
        val renamed = Repo.merge(Library(listOf(song.copy(lyricsVersion = LYRICS_VERSION))), Plan(tracks = listOf(PlanTrack("a", title = "Run Away")))).first
        assertEquals(LyricState.NONE, renamed.tracks[0].lyricState)
        // The cached state must survive saving and loading.
        val lib = Library(listOf(Track("a", "/a", "a", lyrics = "[00:01.00]line one")))
        val back = json.decodeFromString(Library.serializer(), json.encodeToString(Library.serializer(), lib))
        assertEquals(LyricState.LINES, back.tracks[0].lyricState)
        assertEquals(LyricState.NONE, back.tracks[0].copy(lyrics = null).lyricState)
    }

    @Test fun workQueue() {
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val log = mutableListOf<String>()
        val q = WorkQueue(CoroutineScope(Dispatchers.Unconfined), mapOf(Kind.LYRICS to 2, Kind.TIMING to 1)) { w ->
            val key = "${w.kind.name[0]}${w.id}"
            log += key
            gates.getOrPut(key) { CompletableDeferred() }.await()
            if (w.id == "bad") error("boom") else WorkState.GOOD to "ok"
        }
        fun state(id: String, k: Kind) = q.items.firstOrNull { it.id == id && it.kind == k }?.state
        fun done(key: String) { gates.getValue(key).complete(Unit) }

        q.add(listOf("a", "b", "c"), Kind.LYRICS)
        q.add(listOf("a", "a", "d"), Kind.TIMING)
        q.add(listOf("a"), Kind.LYRICS) // already running: ignored
        // Two searches at once; a's timing waits for a's search, so d is timed first.
        assertEquals(listOf("La", "Lb", "Td"), log)
        done("La")
        assertEquals(listOf("La", "Lb", "Td", "Lc"), log)
        q.add(listOf("bad"), Kind.TIMING, front = true)
        done("Td")
        assertEquals("Tbad", log.last()) // jumped ahead of a
        done("Tbad")
        assertEquals(WorkState.FAILED, state("bad", Kind.TIMING))
        assertEquals("Ta", log.last()) // one failure doesn't stop the queue
        q.stop()
        assertEquals(listOf("a", "d", "bad"), q.items.map { it.id }.sortedBy { listOf("a", "d", "bad").indexOf(it) })
        assertEquals(true, q.items.none { it.active })
        q.add(listOf("e"), Kind.TIMING)
        assertEquals("Te", log.last()) // still works after a stop

        q.add(listOf("f"), Kind.TIMING)
        q.pause()
        assertEquals(listOf(WorkState.QUEUED, WorkState.QUEUED), listOf("e", "f").map { state(it, Kind.TIMING) })
        q.add(listOf("g"), Kind.LYRICS)
        assertEquals("Te", log.last()) // nothing starts while paused
        q.resume()
        assertEquals(listOf("Lg", "Te"), log.takeLast(2)) // the interrupted song starts over
        assertEquals(WorkState.QUEUED, state("f", Kind.TIMING))
        q.cancel("e", Kind.TIMING)
        assertEquals(null, state("e", Kind.TIMING))
        assertEquals("Tf", log.last()) // the next song takes its place
    }

    @Test(expected = IllegalStateException::class) fun mergeRejectsForeignPlan() {
        Repo.merge(Library(listOf(Track("a", "/a", "a"))), Plan(tracks = listOf(PlanTrack("nope"))))
    }

    @Test fun planToleratesCodeFenceAndUnknownKeys() {
        val text = "```json\n{\"format\":\"starlight-plan/1\",\"extra\":1,\"tracks\":[{\"id\":\"a\",\"title\":\"T\",\"notMusic\":true}]}\n```"
        val plan = json.decodeFromString(Plan.serializer(), text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
        assertEquals(true, plan.tracks.single().notMusic)
    }
}
