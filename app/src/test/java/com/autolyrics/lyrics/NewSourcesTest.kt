package com.autolyrics.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewSourcesTest {

    @Test
    fun lrcWithWordTimesBecomesKaraoke() {
        val r = SourceResult.fromLrc(
            "[00:10.00]<00:10.00>I <00:10.50>am <00:11.00>titanium\n[00:15.00]Line without words"
        )!!
        assertTrue(r.synced)
        assertTrue(r.wordSynced)
        assertEquals(3, r.lines[0].words.size)
        assertEquals("Line without words", r.lines[1].text)   // not turned into ♪
    }

    @Test
    fun oddTimestampFormatsAreNormalised() {
        val r = SourceResult.fromLrc("[0:05]One\n[00:07:50]Two\n[00:09.5]Three")!!
        assertEquals(listOf(5_000L, 7_500L, 9_500L), r.lines.map { it.timeMs })
    }

    @Test
    fun plainTextIsUnsynced() {
        val r = SourceResult.fromPlain("Line one\n\nLine two\nLine three")!!
        assertFalse(r.synced)
        assertEquals(3, r.lines.size)
    }

    @Test
    fun kugouCreditsAreStripped() {
        val lrc = "[00:00.00]作词：Someone\n[00:00.50]作曲：Someone\n[00:12.00]First real line\n[00:15.00]Second line"
        val cleaned = KuGouClient.stripCredits(lrc)
        assertEquals("[00:12.00]First real line\n[00:15.00]Second line", cleaned)
    }

    @Test
    fun lyricsPlusWordReply() {
        val reply = LyricsPlusClient.Response(
            type = "Word",
            lyrics = listOf(
                LyricsPlusClient.Line(1000, "Hello world", listOf(
                    LyricsPlusClient.Syllable(1000, "Hello", false),
                    LyricsPlusClient.Syllable(1500, "world", false),
                    LyricsPlusClient.Syllable(1600, "(ooh)", true)
                )),
                LyricsPlusClient.Line(3000, "Second", null)
            )
        )
        val r = LyricsPlusClient.convert(reply)!!
        assertTrue(r.wordSynced)
        assertEquals(2, r.lines[0].words.size)   // background vocal dropped
        assertEquals(3000L, r.lines[1].timeMs)
    }

    @Test
    fun paxsenixRawLrc() {
        val r = PaxsenixClient.extract("[00:01.00]A\n[00:02.00]B\n[00:03.00]C")
        assertNotNull(r); assertTrue(r!!.synced)
    }

    @Test
    fun paxsenixJsonWithLrcString() {
        val r = PaxsenixClient.extract("""{"title":"x","lyrics":"[00:01.00]A\n[00:02.00]B\n[00:03.00]C"}""")
        assertNotNull(r); assertEquals(3, r!!.lines.size)
    }

    @Test
    fun paxsenixJsonLineArrayInSeconds() {
        val r = PaxsenixClient.extract(
            """{"lines":[{"time":1.5,"text":"A"},{"time":2.5,"text":"B"},{"time":3.5,"text":"C"}]}"""
        )!!
        assertTrue(r.synced)
        assertEquals(listOf(1_500L, 2_500L, 3_500L), r.lines.map { it.timeMs })
    }

    @Test
    fun paxsenixJsonLineArrayInMilliseconds() {
        val r = PaxsenixClient.extract(
            """[{"startTimeMs":"1500","words":"A"},{"startTimeMs":"2500","words":"B"},{"startTimeMs":"183000","words":"C"}]"""
        )!!
        assertEquals(183_000L, r.lines.last().timeMs)
    }

    @Test
    fun paxsenixPlainLyrics() {
        val r = PaxsenixClient.extract("""{"plainLyrics":"One\nTwo\nThree\nFour"}""")!!
        assertFalse(r.synced)
    }

    @Test
    fun paxsenixErrorIsNull() {
        assertNull(PaxsenixClient.extract("""{"error":"not found"}"""))
    }

    @Test
    fun youtubeVideoIdsPreferTitleMatch() {
        val ids = PaxsenixClient.findVideoIds(
            """{"results":[{"videoId":"AAAAAAAAAAA","title":"Something else"},{"videoId":"BBBBBBBBBBB","title":"Titanium (Official)"}]}""",
            "Titanium"
        )
        assertEquals(listOf("BBBBBBBBBBB", "AAAAAAAAAAA"), ids)
    }
}
