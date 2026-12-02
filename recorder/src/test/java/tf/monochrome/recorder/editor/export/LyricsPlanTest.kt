package tf.monochrome.recorder.editor.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.SEC
import tf.monochrome.recorder.editor.model.LyricAnimation
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.LyricStyle
import tf.monochrome.recorder.editor.model.LyricWord
import tf.monochrome.recorder.editor.model.Lyrics
import tf.monochrome.recorder.editor.project
import tf.monochrome.recorder.editor.video

class LyricsPlanTest {
    private fun lyrics(vararg lines: LyricLine, style: LyricStyle = LyricStyle()) = Lyrics(lines = lines.toList(), style = style)
    private fun line(text: String, s: Long, e: Long, words: List<LyricWord> = emptyList()) = LyricLine(text, text, s, e, words)

    @Test
    fun `only timed lines with words in them are drawn, in time order, within the video`() {
        val l = lyrics(line("late", 5 * SEC, 6 * SEC), line("early", SEC, 2 * SEC), LyricLine("u", "untimed"), line(" ", 3 * SEC, 4 * SEC), line("past", 20 * SEC, 21 * SEC))
        val p = LyricsPlanner.plan(l, 10 * SEC, 1920, 1080)!!
        assertEquals(listOf("early", "late"), p.lines.map { it.text })
        assertNull(LyricsPlanner.plan(l.copy(visible = false), 10 * SEC, 1920, 1080))
        assertNull(LyricsPlanner.plan(lyrics(LyricLine("u", "untimed")), 10 * SEC, 1920, 1080))
    }

    @Test
    fun `a line running past the end of the video is cut there`() {
        val p = LyricsPlanner.plan(lyrics(line("a", 8 * SEC, 15 * SEC)), 10 * SEC, 1920, 1080)!!
        assertEquals(10 * SEC, p.lines[0].endUs)
    }

    @Test
    fun `lyrics are sized to the frame's short side, as titles are`() {
        val style = LyricStyle(size = 0.6f)
        val portrait = LyricsPlanner.plan(lyrics(line("a", 0, SEC), style = style), SEC, 1080, 1920)!!
        val small = LyricsPlanner.plan(lyrics(line("a", 0, SEC), style = style), SEC, 720, 1280)!!
        assertEquals(0.6f, portrait.scale, 1e-6f)
        assertEquals(0.4f, small.scale, 1e-6f)
    }

    @Test
    fun `capitals apply to the drawn text, keeping karaoke's word ends right`() {
        val p = LyricsPlanner.plan(lyrics(line("hi you", 0, SEC), style = LyricStyle(caps = true, karaoke = true)), SEC, 1920, 1080)!!
        assertEquals("HI YOU", p.lines[0].text)
        assertEquals(listOf(3, 6), p.lines[0].wordEnds)
    }

    @Test
    fun `karaoke uses the file's word times, or spreads the words evenly`() {
        val timed = line("one two", 0, 2 * SEC, listOf(LyricWord("one ", 0), LyricWord("two", SEC / 2)))
        val plain = line("a b c d", 0, 4 * SEC)
        val p = LyricsPlanner.plan(lyrics(timed, line("x", 5 * SEC, 6 * SEC), style = LyricStyle(karaoke = true)), 10 * SEC, 1920, 1080)!!
        assertEquals(listOf(0L, SEC / 2), p.lines[0].wordStarts)
        val even = LyricsPlanner.plan(lyrics(plain, style = LyricStyle(karaoke = true)), 10 * SEC, 1920, 1080)!!.lines[0]
        // Spread over 85 % of the line: the last word still has time to be sung.
        assertEquals(listOf(0L, 850_000L, 1_700_000L, 2_550_000L), even.wordStarts)
        assertEquals(listOf(2, 4, 6, 7), even.wordEnds)
        val off = LyricsPlanner.plan(lyrics(plain), 10 * SEC, 1920, 1080)!!.lines[0]
        assertTrue(off.wordStarts.isEmpty())
    }

    @Test
    fun `words keep their spaces, so together they are the line`() {
        assertEquals(listOf("Hello ", "there, ", "you"), LyricsPlanner.words("Hello there, you"))
        assertEquals("Hello there, you", LyricsPlanner.words("Hello there, you").joinToString(""))
    }

    @Test
    fun `the line showing is the latest begun of those not yet over`() {
        val lines = listOf(
            PlannedLyricLine("a", 0, 5 * SEC), PlannedLyricLine("b", 2 * SEC, 3 * SEC), PlannedLyricLine("c", 6 * SEC, 7 * SEC),
        )
        assertEquals(0, LyricsTiming.showing(lines, SEC))
        assertEquals(1, LyricsTiming.showing(lines, 2 * SEC))
        assertEquals(0, LyricsTiming.showing(lines, 4 * SEC))
        assertEquals(-1, LyricsTiming.showing(lines, 11 * SEC / 2))
        assertEquals(-1, LyricsTiming.showing(lines, 8 * SEC))
        // Unseen between lines, the last begun is held; before any, the first.
        assertEquals(1, LyricsTiming.held(lines, 11 * SEC / 2))
        assertEquals(0, LyricsTiming.held(lines, -SEC))
    }

    private val tenth = SEC / 10

    @Test
    fun `a fade comes in and goes out, never beyond a third of a short line`() {
        val l = PlannedLyricLine("x", SEC, 3 * SEC)
        val fade = LyricAnimation.FADE
        assertEquals(0f, LyricsTiming.look(l, SEC - 1, fade).alpha, 0f)
        assertTrue(LyricsTiming.look(l, SEC + tenth, fade).alpha in 0.3f..0.99f)
        assertEquals(1f, LyricsTiming.look(l, 2 * SEC, fade).alpha, 0f)
        assertEquals(0.5f, LyricsTiming.look(l, 3 * SEC - tenth, fade).alpha, 1e-3f)
        assertEquals(0f, LyricsTiming.look(l, 3 * SEC, fade).alpha, 0f)
        val short = PlannedLyricLine("x", 0, 300_000)
        assertEquals(1f, LyricsTiming.look(short, 100_000, fade).alpha, 1e-3f)
    }

    @Test
    fun `no animation shows the whole line at once`() {
        val l = PlannedLyricLine("x", SEC, 3 * SEC)
        assertEquals(1f, LyricsTiming.look(l, SEC, LyricAnimation.NONE).alpha, 0f)
        assertEquals(0f, LyricsTiming.look(l, 3 * SEC, LyricAnimation.NONE).alpha, 0f)
    }

    @Test
    fun `a slide rises into place and a pop grows into it`() {
        val l = PlannedLyricLine("x", 0, 3 * SEC)
        val start = LyricsTiming.look(l, 0, LyricAnimation.SLIDE)
        assertEquals(LyricsTiming.SLIDE, start.rise, 1e-6f)
        assertEquals(0f, LyricsTiming.look(l, SEC, LyricAnimation.SLIDE).rise, 0f)
        assertEquals(LyricsTiming.POP_FROM, LyricsTiming.look(l, 0, LyricAnimation.POP).scale, 1e-6f)
        // It overshoots on the way, then settles at its size.
        val overshoot = (1..24).maxOf { LyricsTiming.look(l, it * 10_000L, LyricAnimation.POP).scale }
        assertTrue(overshoot > 1f)
        assertEquals(1f, LyricsTiming.look(l, SEC, LyricAnimation.POP).scale, 1e-6f)
    }

    @Test
    fun `karaoke lights each word as it begins`() {
        val l = PlannedLyricLine("a b c", 0, 3 * SEC, listOf(2, 4, 5), listOf(0, SEC, 2 * SEC))
        assertEquals(1, LyricsTiming.sung(l, 0))
        assertEquals(1, LyricsTiming.sung(l, SEC - 1))
        assertEquals(2, LyricsTiming.sung(l, SEC))
        assertEquals(3, LyricsTiming.sung(l, 3 * SEC))
    }

    @Test
    fun `a typewriter spells the line out over its first moments`() {
        val l = PlannedLyricLine("abcdefghij", 0, 4 * SEC)
        assertEquals(0, LyricsTiming.typed(l, 0))
        assertEquals(5, LyricsTiming.typed(l, LyricsTiming.TYPE_MAX_US / 2))
        assertEquals(10, LyricsTiming.typed(l, LyricsTiming.TYPE_MAX_US))
        // A short line is spelled out in its first half.
        assertEquals(10, LyricsTiming.typed(PlannedLyricLine("abcdefghij", 0, SEC), SEC / 2))
    }

    private val tenPerChar: (String) -> Float = { it.length * 10f }

    @Test
    fun `a long line breaks into as few, as even lines as fit`() {
        assertEquals("short", LyricsLayout.wrap("short", 100f, tenPerChar))
        assertEquals("aaa bbb\nccc ddd", LyricsLayout.wrap("aaa bbb ccc ddd", 80f, tenPerChar))
        assertEquals("aa bb\ncc dd\nee ff", LyricsLayout.wrap("aa bb cc dd ee ff", 60f, tenPerChar))
        // Breaks already there stay; a word longer than the room stays whole.
        assertEquals("one\ntwo", LyricsLayout.wrap("one\ntwo", 100f, tenPerChar))
        assertEquals("unbreakable", LyricsLayout.wrap("unbreakable", 50f, tenPerChar))
    }

    @Test
    fun `wrapping keeps every character in its place`() {
        val text = "The quick brown fox jumps over the lazy dog"
        val wrapped = LyricsLayout.wrap(text, 120f, tenPerChar)
        assertEquals(text.length, wrapped.length)
        assertEquals(text, wrapped.replace('\n', ' '))
    }

    @Test
    fun `what still does not fit is shrunk until it does`() {
        assertEquals(1f, LyricsLayout.fit("abc\nde", 50f, tenPerChar), 0f)
        assertEquals(0.5f, LyricsLayout.fit("unbreakable!", 60f, tenPerChar), 1e-6f)
    }

    @Test
    fun `the plan carries the lyrics with the picture`() {
        val p = project(video("a", 10)).copy(lyrics = lyrics(line("hello", SEC, 2 * SEC)))
        val plan = (ExportPlanner.plan(p, ExportSettings()) as PlanResult.Ok).plan
        assertEquals(listOf("hello"), plan.visuals!!.lyrics!!.lines.map { it.text })
    }
}
