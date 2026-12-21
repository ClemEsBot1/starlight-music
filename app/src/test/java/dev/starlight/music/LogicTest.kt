package dev.starlight.music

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

    @Test fun lyricFillIsSequentialAndSkipsLongGaps() {
        val line = LyricLine(0, "x".repeat(10)) // natural pace: 10*80+500 = 1300 ms
        assertEquals(0.5f, lineProgress(line, 2000, 1000), 0.01f)          // short gap: spread over the gap
        assertEquals(1f, lineProgress(line, 20_000, 1950), 0.01f)          // long gap: done at 1.5x natural
        assertEquals("abc", sungText("abcdef", 0.5f).spanStyles.first().let { "abcdef".substring(it.start, it.end) })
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
