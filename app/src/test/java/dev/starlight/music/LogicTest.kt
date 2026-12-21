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

    @Test(expected = IllegalStateException::class) fun mergeRejectsForeignPlan() {
        Repo.merge(Library(listOf(Track("a", "/a", "a"))), Plan(tracks = listOf(PlanTrack("nope"))))
    }

    @Test fun planToleratesCodeFenceAndUnknownKeys() {
        val text = "```json\n{\"format\":\"starlight-plan/1\",\"extra\":1,\"tracks\":[{\"id\":\"a\",\"title\":\"T\",\"notMusic\":true}]}\n```"
        val plan = json.decodeFromString(Plan.serializer(), text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
        assertEquals(true, plan.tracks.single().notMusic)
    }
}
