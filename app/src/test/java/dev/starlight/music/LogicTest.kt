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

    @Test fun plainLyricsAreNotSynced() = assertNull(parseLrc("just words\nno tags"))

    @Test fun safeFileNames() {
        assertEquals("AC_DC", Repo.safe("AC/DC"))
        assertEquals("What_", Repo.safe("What?..."))
        assertEquals("_", Repo.safe("   "))
    }

    @Test fun planToleratesCodeFenceAndUnknownKeys() {
        val text = "```json\n{\"format\":\"starlight-plan/1\",\"extra\":1,\"tracks\":[{\"id\":\"a\",\"title\":\"T\",\"notMusic\":true}]}\n```"
        val plan = json.decodeFromString(Plan.serializer(), text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
        assertEquals(true, plan.tracks.single().notMusic)
    }
}
