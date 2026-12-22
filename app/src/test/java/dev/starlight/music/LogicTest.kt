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

    @Test fun libraryFromVersion118StillLoads() {
        val old = """{"tracks":[{"id":"a","path":"/a","title":"A","lyrics":"[00:04.000]<00:04.000>Hi <00:04.500>you<00:05.000>","lyricsVersion":3,"timingVersion":2,"aiTimed":true},
            {"id":"b","path":"/b","title":"B","lyrics":"[00:01.00]fine","lyricsVersion":3}],"liked":["b"],"timingQueued":2,
            "pending":[{"id":"a","kind":"TIMING"}],"paused":false}"""
        val lib = json.decodeFromString(Library.serializer(), old).dropWordTiming()
        assertEquals("[00:04.000]Hi you", lib.tracks[0].lyrics)
        assertEquals(true, lib.tracks[0].lyricsVersion < LYRICS_VERSION) // its line times may have been moved: fetched again
        assertEquals("[00:01.00]fine", lib.tracks[1].lyrics)
        assertEquals(LYRICS_VERSION, lib.tracks[1].lyricsVersion)
        assertEquals(listOf("b"), lib.liked)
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
            t("a", "Otis", "Kanye West & JAY-Z", "Watch the Throne", 2011, 195, "JAY-Z & Kanye West", lyrics = "[00:01.00]synced"),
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
        val q = WorkQueue(CoroutineScope(Dispatchers.Unconfined), 2) { w ->
            log += w.id
            gates.getOrPut(w.id) { CompletableDeferred() }.await()
            if (w.id == "bad") error("boom") else WorkState.GOOD to "ok"
        }
        fun state(id: String) = q.items.firstOrNull { it.id == id }?.state
        fun done(id: String) { gates.getValue(id).complete(Unit) }

        q.add(listOf("a", "bad", "c", "d"))
        q.add(listOf("a", "c")) // running and waiting already: ignored
        assertEquals(listOf("a", "bad"), log) // two at a time
        done("bad")
        assertEquals(WorkState.FAILED, state("bad"))
        assertEquals(listOf("a", "bad", "c"), log) // one failure doesn't stop the queue
        q.pause()
        assertEquals(listOf(WorkState.QUEUED, WorkState.QUEUED), listOf("a", "c").map(::state))
        q.add(listOf("e"))
        assertEquals("c", log.last()) // nothing starts while paused
        q.resume()
        assertEquals(listOf("a", "c"), log.takeLast(2)) // interrupted songs start over
        q.cancel("a")
        assertEquals(null, state("a"))
        assertEquals("d", log.last()) // the next song takes its place
        q.stop()
        assertEquals(listOf("bad"), q.items.map { it.id }) // results stay
        q.add(listOf("f"))
        assertEquals("f", log.last()) // still works after a stop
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
