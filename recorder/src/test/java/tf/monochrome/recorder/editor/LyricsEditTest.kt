package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.LyricEdge
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.LyricSyncSession
import tf.monochrome.recorder.editor.model.LyricWord
import tf.monochrome.recorder.editor.model.Lyrics
import tf.monochrome.recorder.editor.model.delete
import tf.monochrome.recorder.editor.model.filledEnds
import tf.monochrome.recorder.editor.model.insertAfter
import tf.monochrome.recorder.editor.model.lyricLinesOf
import tf.monochrome.recorder.editor.model.mergeWithNext
import tf.monochrome.recorder.editor.model.nudge
import tf.monochrome.recorder.editor.model.retimed
import tf.monochrome.recorder.editor.model.setEnd
import tf.monochrome.recorder.editor.model.setStart
import tf.monochrome.recorder.editor.model.setText
import tf.monochrome.recorder.editor.model.shifted
import tf.monochrome.recorder.editor.model.split
import tf.monochrome.recorder.editor.model.unsync

class LyricsEditTest {
    private var ids = 0
    private val nextId = { "n${ids++}" }

    private fun line(id: String, text: String, start: Long = LyricLine.UNSYNCED, end: Long = LyricLine.UNSYNCED, words: List<LyricWord> = emptyList()) =
        LyricLine(id, text, start, end, words)

    private fun timed(vararg spans: Pair<Long, Long>) =
        Lyrics(lines = spans.mapIndexed { i, (s, e) -> line("l$i", "line $i", s * SEC / 10, e * SEC / 10) })

    @Test
    fun `pasted text becomes untimed lines, without blanks or section labels`() {
        val lines = lyricLinesOf("[Verse 1]\r\nFirst line  \n\n  second line\n[Chorus]\nthird", nextId)
        assertEquals(listOf("First line", "second line", "third"), lines.map { it.text })
        assertTrue(lines.none { it.synced })
    }

    @Test
    fun `new text keeps word timings only while they still spell it`() {
        val words = listOf(LyricWord("hello ", 0), LyricWord("world", SEC / 2))
        val l = Lyrics(lines = listOf(line("a", "hello world", 0, SEC, words)))
        assertEquals(words, l.setText("a", "hello world").lines[0].words)
        assertTrue(l.setText("a", "hello there").lines[0].words.isEmpty())
    }

    @Test
    fun `starting an untimed line gives it four seconds, or up to the next timed line`() {
        val l = Lyrics(lines = listOf(line("a", "a"), line("b", "b", 3 * SEC, 5 * SEC)))
        val near = l.setStart("a", 2 * SEC).lines[0]
        assertEquals(2 * SEC, near.startUs)
        assertEquals(3 * SEC, near.endUs)
        val alone = Lyrics(lines = listOf(line("a", "a"))).setStart("a", SEC).lines[0]
        assertEquals(SEC + Lyrics.LAST_LINE_US, alone.endUs)
    }

    @Test
    fun `moving a timed line's start carries its length and its words`() {
        val l = Lyrics(lines = listOf(line("a", "hi you", SEC, 2 * SEC, listOf(LyricWord("hi ", SEC), LyricWord("you", 3 * SEC / 2)))))
        val moved = l.setStart("a", 4 * SEC).lines[0]
        assertEquals(5 * SEC, moved.endUs)
        assertEquals(listOf(4 * SEC, 9 * SEC / 2), moved.words.map { it.startUs })
        assertEquals(0L, l.setStart("a", -SEC).lines[0].startUs)
    }

    @Test
    fun `an end never comes before its start`() {
        val l = timed(10L to 20L)
        assertEquals(SEC + Lyrics.MIN_LINE_US, l.setEnd("l0", 0).lines[0].endUs)
        assertEquals(3 * SEC, l.setEnd("l0", 3 * SEC).lines[0].endUs)
        // An untimed line has no end to set.
        assertFalse(Lyrics(lines = listOf(line("u", "u"))).setEnd("u", SEC).lines[0].synced)
    }

    @Test
    fun `a nudge moves one end, or the whole line`() {
        val l = timed(10L to 20L)
        val step = SEC / 10
        assertEquals(SEC + step, l.nudge("l0", LyricEdge.START, step).lines[0].startUs)
        assertEquals(2 * SEC, l.nudge("l0", LyricEdge.START, step).lines[0].endUs)
        assertEquals(2 * SEC - step, l.nudge("l0", LyricEdge.END, -step).lines[0].endUs)
        val both = l.nudge("l0", LyricEdge.BOTH, -step).lines[0]
        assertEquals(SEC - step to 2 * SEC - step, both.startUs to both.endUs)
        // The start can come no nearer the end than the shortest line.
        assertEquals(2 * SEC - Lyrics.MIN_LINE_US, l.nudge("l0", LyricEdge.START, 10 * SEC).lines[0].startUs)
    }

    @Test
    fun `shifting moves every timed line, but never before the song starts`() {
        val l = timed(20L to 30L, 40L to 50L).copy(lines = timed(20L to 30L, 40L to 50L).lines + line("u", "untimed"))
        val later = l.shifted(SEC)
        assertEquals(listOf(3 * SEC, 5 * SEC), later.lines.take(2).map { it.startUs })
        assertFalse(later.lines[2].synced)
        val early = l.shifted(-10 * SEC)
        assertEquals(0L, early.lines[0].startUs)
        assertEquals(2 * SEC, early.lines[1].startUs)
    }

    @Test
    fun `a nightcore speed-up brings every line sooner by the same factor`() {
        val l = timed(100L to 125L)
        val fast = l.retimed(1.25f).lines[0]
        assertEquals(8 * SEC, fast.startUs)
        assertEquals(10 * SEC, fast.endUs)
        assertEquals(l, l.retimed(1f))
        assertEquals(l, l.retimed(0f))
    }

    @Test
    fun `filled ends run each line to the next, the last for four seconds`() {
        val l = timed(10L to 12L, 30L to 31L, 50L to 51L).filledEnds()
        assertEquals(listOf(3 * SEC, 5 * SEC, 5 * SEC + Lyrics.LAST_LINE_US), l.lines.map { it.endUs })
        val clipped = timed(10L to 12L).filledEnds(songEndUs = 2 * SEC)
        assertEquals(2 * SEC, clipped.lines[0].endUs)
    }

    @Test
    fun `split cuts the text and the time where the letters fall`() {
        val l = Lyrics(lines = listOf(line("a", "abcd efgh", 0, 9 * SEC)))
        val s = l.split("a", 5, nextId)
        assertEquals(listOf("abcd", "efgh"), s.lines.map { it.text })
        assertEquals(5 * SEC, s.lines[0].endUs)
        assertEquals(5 * SEC, s.lines[1].startUs)
        assertEquals(9 * SEC, s.lines[1].endUs)
        // Nothing on one side: nothing to split.
        assertEquals(l, l.split("a", 0, nextId))
    }

    @Test
    fun `split at a timed word cuts where that word is sung, and keeps the words`() {
        val words = listOf(LyricWord("one ", 0), LyricWord("two ", 2 * SEC), LyricWord("three", 7 * SEC))
        val l = Lyrics(lines = listOf(line("a", "one two three", 0, 9 * SEC, words)))
        val s = l.split("a", 8, nextId)
        assertEquals(listOf("one two", "three"), s.lines.map { it.text })
        assertEquals(7 * SEC, s.lines[1].startUs)
        assertTrue(s.lines[0].wordsFit)
        assertTrue(s.lines[1].wordsFit)
    }

    @Test
    fun `merge joins a line with the next across both their times`() {
        val l = timed(10L to 20L, 30L to 40L)
        val m = l.mergeWithNext("l0")
        assertEquals(1, m.lines.size)
        assertEquals("line 0 line 1", m.lines[0].text)
        assertEquals(SEC to 4 * SEC, m.lines[0].startUs to m.lines[0].endUs)
        assertEquals(m, m.mergeWithNext("l0"))
    }

    @Test
    fun `lines are inserted, deleted and untimed by id`() {
        val l = timed(10L to 20L, 30L to 40L)
        val ins = l.insertAfter("l0", line("x", "new"))
        assertEquals(listOf("l0", "x", "l1"), ins.lines.map { it.id })
        assertEquals(listOf("x", "l0", "l1"), l.insertAfter(null, line("x", "new")).lines.map { it.id })
        assertEquals(listOf("l1"), l.delete("l0").lines.map { it.id })
        assertFalse(l.unsync("l0").lines[0].synced)
    }

    @Test
    fun `the line showing is the latest begun of those not yet over`() {
        val l = timed(10L to 50L, 20L to 30L)
        assertEquals("l0", l.lineAt(15 * SEC / 10)?.id)
        assertEquals("l1", l.lineAt(25 * SEC / 10)?.id)
        assertEquals("l0", l.lineAt(35 * SEC / 10)?.id)
        assertNull(l.lineAt(6 * SEC))
    }

    private fun untimed(n: Int) = Lyrics(lines = (0 until n).map { line("l$it", "line $it") })

    @Test
    fun `tapping sync times lines back to back`() {
        val s = LyricSyncSession(untimed(3))
        s.tap(SEC)
        s.tap(3 * SEC)
        s.tap(6 * SEC)
        s.rest(8 * SEC)
        val lines = s.lyrics.lines
        assertEquals(listOf(SEC to 3 * SEC, 3 * SEC to 6 * SEC, 6 * SEC to 8 * SEC), lines.map { it.startUs to it.endUs })
        assertTrue(s.done)
    }

    @Test
    fun `holding sync times a line from press to release, leaving breaks`() {
        val s = LyricSyncSession(untimed(2))
        s.press(SEC)
        s.release(2 * SEC)
        s.press(5 * SEC)
        s.release(7 * SEC)
        assertEquals(listOf(SEC to 2 * SEC, 5 * SEC to 7 * SEC), s.lyrics.lines.map { it.startUs to it.endUs })
    }

    @Test
    fun `a line still open shows until something ends it`() {
        val s = LyricSyncSession(untimed(2))
        s.tap(SEC)
        assertTrue(s.lyrics.lines[0].synced)
        assertEquals(SEC + Lyrics.LAST_LINE_US, s.lyrics.lines[0].endUs)
        assertEquals(0, s.open)
    }

    @Test
    fun `undo takes back one step at a time and says when it was`() {
        val start = untimed(3)
        val s = LyricSyncSession(start)
        s.tap(SEC)
        s.tap(3 * SEC)
        assertEquals(3 * SEC, s.undo())
        assertEquals(1, s.next)
        assertEquals(0, s.open)
        assertFalse(s.lyrics.lines[1].synced)
        assertEquals(SEC, s.undo())
        assertEquals(start, s.lyrics)
        assertNull(s.undo())
        assertFalse(s.changed)
    }

    @Test
    fun `sync starts at the first untimed line, or wherever asked`() {
        val l = timed(10L to 20L).copy(lines = timed(10L to 20L).lines + line("u", "u"))
        assertEquals(1, LyricSyncSession(l).next)
        val s = LyricSyncSession(l)
        s.startFrom(0)
        s.tap(5 * SEC)
        assertEquals(5 * SEC, s.lyrics.lines[0].startUs)
    }

    @Test
    fun `taps are taken as early as a finger is late`() {
        val s = LyricSyncSession(untimed(2))
        s.reactionUs = SEC / 10
        s.tap(SEC)
        s.tap(3 * SEC)
        assertEquals(9 * SEC / 10, s.lyrics.lines[0].startUs)
        assertEquals(29 * SEC / 10, s.lyrics.lines[0].endUs)
        // Never before the song starts.
        val early = LyricSyncSession(untimed(1)).apply { reactionUs = SEC }
        early.tap(SEC / 2)
        assertEquals(0L, early.lyrics.lines[0].startUs)
    }

    @Test
    fun `a tap too soon after the last still leaves the shortest line`() {
        val s = LyricSyncSession(untimed(2))
        s.tap(SEC)
        s.tap(SEC + 10_000)
        assertEquals(SEC + Lyrics.MIN_LINE_US, s.lyrics.lines[0].endUs)
    }
}
