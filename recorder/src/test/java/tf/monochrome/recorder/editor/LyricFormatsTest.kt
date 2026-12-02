package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.LyricFormat
import tf.monochrome.recorder.editor.model.LyricFormats
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.LyricWord
import tf.monochrome.recorder.editor.model.Lyrics

class LyricFormatsTest {
    private var ids = 0
    private fun read(text: String, name: String? = null) = LyricFormats.read(text, name) { "id${ids++}" }
    private fun ms(v: Long) = v * 1000
    private fun spans(l: Lyrics) = l.lines.map { it.startUs / 1000 to it.endUs / 1000 }

    // ── Encodings ──

    @Test
    fun `text is read in whatever encoding it came in`() {
        val s = "Sakura – ちる"
        assertEquals(s, LyricFormats.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + s.toByteArray(Charsets.UTF_8)))
        assertEquals(s, LyricFormats.decode(s.toByteArray(Charsets.UTF_8)))
        assertEquals(s, LyricFormats.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + s.toByteArray(Charsets.UTF_16LE)))
        assertEquals(s, LyricFormats.decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + s.toByteArray(Charsets.UTF_16BE)))
        val longer = "[00:01.00]A line of lyrics long enough to tell\n"
        assertEquals(longer, LyricFormats.decode(longer.toByteArray(Charsets.UTF_16LE)))
        // Not UTF-8: an old Windows file.
        assertEquals("café", LyricFormats.decode(byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())))
    }

    // ── Detection ──

    @Test
    fun `the format is known by extension, or else by what the text looks like`() {
        assertEquals(LyricFormat.SRT, LyricFormats.detect("song.SRT", "anything"))
        assertEquals(LyricFormat.TTML, LyricFormats.detect("song.dfxp", ""))
        assertEquals(LyricFormat.VTT, LyricFormats.detect(null, "WEBVTT\n\n00:01.000 --> 00:02.000\nhi"))
        assertEquals(LyricFormat.ASS, LyricFormats.detect(null, "[Script Info]\nTitle: x"))
        assertEquals(LyricFormat.TTML, LyricFormats.detect(null, """<?xml version="1.0"?><tt xmlns="http://www.w3.org/ns/ttml">"""))
        assertEquals(LyricFormat.JSON, LyricFormats.detect(null, """[{"text":"a","start":0,"end":1}]"""))
        assertEquals(LyricFormat.LRC, LyricFormats.detect(null, "[ar:Someone]\n[00:12.00]line"))
        assertEquals(LyricFormat.ENHANCED_LRC, LyricFormats.detect(null, "[00:12.00]<00:12.00>a <00:12.50>b"))
        assertEquals(LyricFormat.SRT, LyricFormats.detect(null, "1\n00:00:01,000 --> 00:00:02,000\nhi"))
        assertEquals(LyricFormat.TEXT, LyricFormats.detect(null, "just\nwords"))
    }

    // ── LRC ──

    @Test
    fun `lrc lines run until the next begins, the last for four seconds`() {
        val l = read("[ti:Come Back Home]\n[ar:S3RL]\n[al:Nightcore]\n[00:12.00]First\n[00:15.50]Second\n[01:02.345]Third\n")
        assertEquals(listOf("First", "Second", "Third"), l.lines.map { it.text })
        assertEquals(listOf(12_000L to 15_500L, 15_500L to 62_345L, 62_345L to 66_345L), spans(l))
        assertEquals("Come Back Home", l.title)
        assertEquals("S3RL", l.artist)
        assertEquals("Nightcore", l.album)
    }

    @Test
    fun `lrc stamps take one, two or three digits after the seconds`() {
        val l = read("[00:01.5]a\n[00:02.05]b\n[00:03.005]c\n[00:04]d\n[00:05:20]e")
        assertEquals(listOf(1500L, 2050L, 3005L, 4000L, 5200L), l.lines.map { it.startUs / 1000 })
    }

    @Test
    fun `a line with several stamps is sung at each, and lines come out in time order`() {
        val l = read("[00:30.00][00:10.00]Chorus\n[00:20.00]Verse")
        assertEquals(listOf("Chorus", "Verse", "Chorus"), l.lines.map { it.text })
        assertEquals(listOf(10_000L, 20_000L, 30_000L), l.lines.map { it.startUs / 1000 })
    }

    @Test
    fun `an empty stamp ends the line before it, leaving a break`() {
        val l = read("[00:10.00]Sung\n[00:13.00]\n[00:20.00]Next")
        assertEquals(listOf(10_000L to 13_000L, 20_000L to 24_000L), spans(l))
    }

    @Test
    fun `an lrc offset moves every line sooner or later`() {
        assertEquals(9_500L, read("[offset:+500]\n[00:10.00]a").lines[0].startUs / 1000)
        assertEquals(10_250L, read("[offset:-250]\n[00:10.00]a").lines[0].startUs / 1000)
        assertEquals(0L, read("[offset:5000]\n[00:01.00]a").lines[0].startUs)
    }

    @Test
    fun `labels and lines without stamps are not lyrics`() {
        val l = read("[Chorus]\n[00:10.00]a\nloose text\n[00:12.00]b")
        assertEquals(listOf("a", "b"), l.lines.map { it.text })
    }

    @Test
    fun `enhanced lrc gives every word its own time, and the last stamp ends the line`() {
        val l = read("[00:12.00]<00:12.00>I <00:12.50>love <00:13.00>you<00:14.20>\n[00:20.00]next")
        val line = l.lines[0]
        assertEquals("I love you", line.text)
        assertEquals(listOf("I ", "love ", "you"), line.words.map { it.text })
        assertEquals(listOf(12_000L, 12_500L, 13_000L), line.words.map { it.startUs / 1000 })
        assertEquals(14_200L, line.endUs / 1000)
        assertTrue(line.wordsFit)
    }

    @Test
    fun `lrc is written with tags, line stamps and break stamps, and reads back the same`() {
        val l = read("[ti:T]\n[ar:A]\n[00:01.00]one\n[00:03.00]two\n[00:05.00]\n[00:09.00]three")
        val out = LyricFormats.write(l, LyricFormat.LRC)
        assertEquals("[ti:T]\n[ar:A]\n[00:01.00]one\n[00:03.00]two\n[00:05.00]\n[00:09.00]three\n[00:13.00]\n", out)
        assertEquals(spans(l), spans(read(out)))
    }

    @Test
    fun `enhanced lrc round trips its word times`() {
        val l = read("[00:12.00]<00:12.00>I <00:12.50>love <00:13.00>you<00:14.20>")
        val back = read(LyricFormats.write(l, LyricFormat.ENHANCED_LRC))
        assertEquals(l.lines[0].words, back.lines[0].words)
        assertEquals(l.lines[0].endUs, back.lines[0].endUs)
    }

    @Test
    fun `minutes past an hour still write and read`() {
        val l = Lyrics(lines = listOf(LyricLine("a", "late", ms(3_725_000), ms(3_727_000))))
        val out = LyricFormats.write(l, LyricFormat.LRC)
        assertTrue(out.startsWith("[62:05.00]late"))
        assertEquals(ms(3_725_000), read(out).lines[0].startUs)
    }

    // ── SRT ──

    @Test
    fun `srt cues keep their own ends, without markup`() {
        val srt = "1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>Hello</i>\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\n{\\an8}two\r\nlines\r\n"
        val l = read(srt)
        assertEquals(listOf("Hello", "two\nlines"), l.lines.map { it.text })
        assertEquals(listOf(1000L to 2500L, 3000L to 4000L), spans(l))
        assertEquals(spans(l), spans(read(LyricFormats.write(l, LyricFormat.SRT))))
    }

    // ── WebVTT ──

    @Test
    fun `vtt cues skip notes and styles, drop tags and decode entities`() {
        val vtt = "WEBVTT\nKind: captions\n\nNOTE made by hand\n\nSTYLE\n::cue { color: red }\n\nintro\n00:01.000 --> 00:02.000 align:start\n<v Singer>Rock &amp; roll</v>\n\n00:00:03.000 --> 00:00:04.000\n<c.yellow>Next</c>\n"
        val l = read(vtt)
        assertEquals(listOf("Rock & roll", "Next"), l.lines.map { it.text })
        assertEquals(listOf(1000L to 2000L, 3000L to 4000L), spans(l))
    }

    @Test
    fun `vtt karaoke stamps become word times, and are written back`() {
        val vtt = "WEBVTT\n\n00:00:10.000 --> 00:00:13.000\nNever <00:00:10.600>gonna <00:00:11.300>give\n"
        val line = read(vtt).lines[0]
        assertEquals("Never gonna give", line.text)
        assertEquals(listOf(10_000L, 10_600L, 11_300L), line.words.map { it.startUs / 1000 })
        val back = read(LyricFormats.write(Lyrics(lines = listOf(line)), LyricFormat.VTT)).lines[0]
        assertEquals(line.words, back.words)
    }

    // ── TTML ──

    @Test
    fun `ttml paragraphs, with spans timed relative to their paragraph`() {
        val ttml = """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE tt [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <tt xmlns="http://www.w3.org/ns/ttml" ttp:tickRate="10000000">
              <head><metadata><title>Not a lyric</title></metadata></head>
              <body><div>
                <p begin="00:00:05.000" end="00:00:08.000"><span begin="0s">Hello</span> <span begin="1.5s">world</span></p>
                <p begin="80000000t" dur="20000000t">Second&#x20;line<br/>broken &x;</p>
              </div></body>
            </tt>"""
        val l = read(ttml)
        assertEquals(2, l.lines.size)
        val first = l.lines[0]
        assertEquals("Hello world", first.text)
        assertEquals(5_000L to 8_000L, first.startUs / 1000 to first.endUs / 1000)
        assertEquals(listOf(5_000L, 6_500L), first.words.map { it.startUs / 1000 })
        // Ticks, a duration, a numeric character, a break — and an entity left as written, never fetched.
        assertEquals("Second line\nbroken &x;", l.lines[1].text)
        assertEquals(8_000L to 10_000L, l.lines[1].startUs / 1000 to l.lines[1].endUs / 1000)
    }

    @Test
    fun `apple music ttml, with absolute word times, keeps them`() {
        val ttml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word"><body><div begin="12.000" end="20.000">
            <p begin="12.000" end="14.500"><span begin="12.000" end="12.400">Up</span> <span begin="12.400" end="13.000">and</span> <span begin="13.000" end="14.500">away</span></p>
            <p begin="0:15.250" end="0:17.000">Second</p></div></body></tt>"""
        val l = read(ttml)
        assertEquals(listOf("Up and away", "Second"), l.lines.map { it.text })
        assertEquals(listOf(12_000L, 12_400L, 13_000L), l.lines[0].words.map { it.startUs / 1000 })
        assertEquals(15_250L, l.lines[1].startUs / 1000)
    }

    @Test
    fun `ttml times in every form`() {
        fun t(v: String) = LyricFormats.ttmlTimeUs(v, 25.0, 1000.0)!! / 1000
        assertEquals(3_723_500L, t("01:02:03.5"))
        assertEquals(3_723_040L, t("01:02:03:01"))
        assertEquals(90_000L, t("1.5m"))
        assertEquals(250L, t("250ms"))
        assertEquals(2_000L, t("2000t"))
        assertEquals(400L, t("10f"))
        assertEquals(75_250L, t("1:15.25"))
        assertEquals(12_345L, t("12.345"))
    }

    // ── ASS / SSA ──

    @Test
    fun `ass dialogue lines, with karaoke syllables timed from the line's start`() {
        val ass = """[Script Info]
            |Title: Nightcore
            |
            |[V4+ Styles]
            |Format: Name, Fontname
            |Style: Default,Arial
            |
            |[Events]
            |Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            |Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,not lyrics
            |Dialogue: 0,0:00:05.00,0:00:08.00,Default,,0,0,0,,{\k50}Sa{\k30}ku{\kf120}ra, {\i1}the{\i0}\Nwind
            |Dialogue: 0,0:00:10.50,0:00:12.00,Default,,0,0,0,,Plain, with a comma
            |""".trimMargin()
        val l = read(ass)
        assertEquals(listOf("Sakura, the\nwind", "Plain, with a comma"), l.lines.map { it.text })
        val words = l.lines[0].words
        assertEquals(listOf("Sa", "ku", "ra, the\nwind"), words.map { it.text })
        assertEquals(listOf(5_000L, 5_500L, 5_800L), words.map { it.startUs / 1000 })
        assertEquals(listOf(5_000L to 8_000L, 10_500L to 12_000L), spans(l))
    }

    // ── JSON ──

    @Test
    fun `vizzy json in seconds, and this app's with word times, round trip`() {
        val l = read("""[{"text": "Lyric 1", "start": 0, "end": 1}, {"text": "Lyric 2", "start": 1.25, "end": 2.5}]""")
        assertEquals(listOf(0L to 1000L, 1250L to 2500L), spans(l))
        val worded = Lyrics(lines = listOf(LyricLine("a", "hi you", ms(1000), ms(2000), listOf(LyricWord("hi ", ms(1000)), LyricWord("you", ms(1500))))))
        val back = read(LyricFormats.write(worded, LyricFormat.JSON))
        assertEquals(worded.lines[0].words, back.lines[0].words)
        assertEquals(listOf("Lyric"), read("""{"lines": [{"text": "Lyric", "start": 3, "end": 4}]}""").lines.map { it.text })
    }

    // ── Plain text ──

    @Test
    fun `plain text gives untimed lines, and timed lines are written as text too`() {
        val l = read("Line one\n\n[Chorus]\nLine two\n", "lyrics.txt")
        assertEquals(listOf("Line one", "Line two"), l.lines.map { it.text })
        assertTrue(l.lines.none { it.synced })
        assertEquals("Line one\nLine two\n", LyricFormats.write(l, LyricFormat.TEXT))
    }

    @Test
    fun `timed formats leave untimed lines out`() {
        val l = Lyrics(lines = listOf(LyricLine("a", "timed", 0, ms(1000)), LyricLine("b", "untimed")))
        assertFalse(LyricFormats.write(l, LyricFormat.SRT).contains("untimed"))
        assertFalse(LyricFormats.write(l, LyricFormat.LRC).contains("untimed"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a file with no lyrics in it is an error, not an empty import`() {
        read("[ar:Nobody]\n[ti:Nothing]\n")
    }
}
