package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.LyricAligner
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.Lyrics
import tf.monochrome.recorder.editor.model.TranscriptSegment
import tf.monochrome.recorder.editor.model.TranscriptWord

class LyricAlignTest {
    private fun lyrics(vararg lines: String) = Lyrics(lines = lines.mapIndexed { i, t -> LyricLine("l$i", t) })

    /** A segment whose words are heard every [stepMs] from [fromMs]. */
    private fun heard(text: String, fromMs: Long, stepMs: Long = 500): TranscriptSegment {
        val ws = text.split(' ').mapIndexed { i, w -> TranscriptWord(" $w", (fromMs + i * stepMs) * 1000) }
        return TranscriptSegment(fromMs * 1000, (fromMs + ws.size * stepMs) * 1000, text, ws)
    }

    private val song = 300 * SEC

    @Test
    fun `words heard as written take the times they were heard at`() {
        val l = lyrics("Fly me to the moon", "Let me play among the stars")
        val r = LyricAligner.align(l, listOf(heard("Fly me to the moon", 10_000), heard("Let me play among the stars", 14_000)), song)
        assertEquals(1f, r.matched, 0f)
        val (a, b) = r.lyrics.lines
        assertEquals(10 * SEC, a.startUs)
        assertEquals(listOf(10_000L, 10_500L, 11_000L, 11_500L, 12_000L), a.words.map { it.startUs / 1000 })
        assertEquals(14 * SEC, b.startUs)
        assertTrue(a.wordsFit && b.wordsFit)
        // A line ends with its last word, before the next begins.
        assertTrue(a.endUs <= b.startUs)
        assertEquals("Fly me to the moon", a.text)
    }

    @Test
    fun `the owner's words are kept, however the model heard them`() {
        val l = lyrics("Don't stop believing, hold on to that feeling")
        val r = LyricAligner.align(l, listOf(heard("dont stop believin hold onto that feelin", 5_000)), song)
        val line = r.lyrics.lines.single()
        assertEquals("Don't stop believing, hold on to that feeling", line.text)
        assertEquals(5 * SEC, line.startUs)
        assertTrue(r.matched > 0.6f)
        assertTrue(line.wordsFit)
        assertEquals("believing, ", line.words[2].text)
    }

    @Test
    fun `a word the model missed is timed between its neighbours`() {
        val r = LyricAligner.align(lyrics("one two three four"), listOf(heard("one three four", 1_000, stepMs = 1_000)), song)
        val words = r.lyrics.lines.single().words
        assertEquals(listOf(1_000L, 2_000L, 3_000L), listOf(words[0], words[2], words[3]).map { it.startUs / 1000 })
        assertTrue(words[1].startUs in 1_000_001L until 2_000_000L)
        assertEquals(0.75f, r.matched, 1e-6f)
    }

    @Test
    fun `words the singer adds, and noise, are passed over`() {
        val r = LyricAligner.align(
            lyrics("never gonna give you up"),
            listOf(heard("yeah yeah", 1_000), heard("never gonna give you up", 4_000), heard("oh oh", 8_000)),
            song,
        )
        assertEquals(4 * SEC, r.lyrics.lines.single().startUs)
        assertEquals(1f, r.matched, 0f)
    }

    @Test
    fun `a line before anything matched is spaced back from the first match, never before the song`() {
        val r = LyricAligner.align(lyrics("unheard intro words", "the chorus starts"), listOf(heard("the chorus starts", 1_000)), song)
        val (intro, chorus) = r.lyrics.lines
        assertEquals(1 * SEC, chorus.startUs)
        assertTrue(intro.startUs >= 0)
        assertTrue(intro.startUs < chorus.startUs)
        assertTrue(intro.endUs <= chorus.startUs)
    }

    @Test
    fun `lines after the last match follow on, never past the end of the song`() {
        val r = LyricAligner.align(lyrics("heard line", "outro never heard at all"), listOf(heard("heard line", 9_000)), 10 * SEC)
        val outro = r.lyrics.lines[1]
        assertTrue(outro.startUs >= 9 * SEC && outro.startUs <= 10 * SEC)
        assertTrue(outro.endUs <= 10 * SEC + LyricLineMinUs)
    }

    @Test
    fun `japanese is matched a character at a time`() {
        val l = lyrics("桜が咲く", "君を待つ")
        val segments = listOf(
            TranscriptSegment(2 * SEC, 4 * SEC, "桜が咲く", listOf(TranscriptWord("桜が咲く", 2 * SEC))),
            TranscriptSegment(6 * SEC, 8 * SEC, "君を待つ", listOf(TranscriptWord("君を待つ", 6 * SEC))),
        )
        val r = LyricAligner.align(l, segments, song)
        assertEquals(1f, r.matched, 0f)
        val (a, b) = r.lyrics.lines
        assertEquals(2 * SEC, a.startUs)
        assertEquals(6 * SEC, b.startUs)
        assertEquals(listOf("桜", "が", "咲", "く"), a.words.map { it.text })
        assertEquals(listOf(2_000L, 2_500L, 3_000L, 3_500L), a.words.map { it.startUs / 1000 })
    }

    @Test
    fun `short words only match themselves`() {
        assertEquals(0.0, LyricAligner.similarity("a", "i"), 0.0)
        assertEquals(1.0, LyricAligner.similarity("i", "i"), 0.0)
        assertEquals(2.0 * 3 / 9, LyricAligner.similarity("night", "nite"), 1e-9)
        assertTrue(LyricAligner.similarity("night", "nite") >= LyricAligner.MIN_SIMILARITY)
        assertTrue(LyricAligner.similarity("love", "dove") >= LyricAligner.MIN_SIMILARITY)
        assertTrue(LyricAligner.similarity("love", "storm") < LyricAligner.MIN_SIMILARITY)
    }

    @Test
    fun `words are pieces that spell the line exactly, punctuation riding along`() {
        // Punctuation alone goes with the piece before it.
        assertEquals(listOf("Hello, ", "world! — ", "ok"), LyricAligner.pieces("Hello, world! — ok"))
        assertEquals(listOf("“Run, ", "run”"), LyricAligner.pieces("“Run, run”"))
        assertEquals("Hello, world! — ok", LyricAligner.pieces("Hello, world! — ok").joinToString(""))
        assertEquals("dont", LyricAligner.key("Don't,"))
    }

    @Test
    fun `lines written by hand are timed by what whisper really heard`() {
        // The Tiny model's words and times for whisper.cpp's JFK sample, from the host test.
        val heard = listOf(
            " And" to 320, " so" to 350, " my" to 680, " fellow" to 810, " Americans" to 1510, " ask" to 3280,
            " not" to 4010, " what" to 4650, " your" to 5410, " country" to 5650, " can" to 6410, " do" to 6750,
            " for" to 7010, " you," to 7200, " ask" to 8190, " what" to 8630, " you" to 8910, " can" to 9000,
            " do" to 9300, " for" to 9500, " your" to 9720, " country." to 9990,
        ).map { (w, ms) -> TranscriptWord(w, ms * 1000L) }
        val segment = TranscriptSegment(0, 10_600_000, heard.joinToString("") { it.text }, heard)
        val l = lyrics("And so, my fellow Americans:", "ask not what your country can do for you —", "ask what you can do for your country.")
        val r = LyricAligner.align(l, listOf(segment), 11 * SEC)
        assertEquals(1f, r.matched, 0f)
        assertEquals(listOf(320L, 3_280L, 8_190L), r.lyrics.lines.map { it.startUs / 1000 })
        // The hand-written text, punctuation and all, with a time on every word.
        assertEquals("ask not what your country can do for you —", r.lyrics.lines[1].text)
        assertEquals(listOf(3_280L, 4_010L, 4_650L, 5_410L, 5_650L, 6_410L, 6_750L, 7_010L, 7_200L), r.lyrics.lines[1].words.map { it.startUs / 1000 })
        assertTrue(r.lyrics.lines.all { it.wordsFit })
        assertTrue(r.lyrics.lines[0].endUs <= r.lyrics.lines[1].startUs && r.lyrics.lines[1].endUs <= r.lyrics.lines[2].startUs)
    }

    @Test
    fun `the wrong song matches little, and says so`() {
        val r = LyricAligner.align(lyrics("completely different words here"), listOf(heard("nothing alike in this song", 1_000)), song)
        assertTrue(r.matched < LyricAligner.TRUSTED_SHARE)
    }

    @Test
    fun `nothing heard leaves the lyrics as they were`() {
        val l = lyrics("a line")
        val r = LyricAligner.align(l, emptyList(), song)
        assertEquals(l, r.lyrics)
        assertEquals(0f, r.matched, 0f)
        assertFalse(r.lyrics.lines.single().synced)
    }

    @Test
    fun `blank lines stay untimed, and times only ever go forward`() {
        val l = Lyrics(lines = listOf(LyricLine("a", "first words"), LyricLine("b", " "), LyricLine("c", "second words")))
        val r = LyricAligner.align(l, listOf(heard("first words", 1_000), heard("second words", 5_000)), song)
        assertFalse(r.lyrics.lines[1].synced)
        val starts = r.lyrics.lines.filter { it.synced }.flatMap { it.words }.map { it.startUs }
        assertEquals(starts.sorted(), starts)
    }

    @Test
    fun `a whole song's worth aligns`() {
        val verse = "the quick brown fox jumps over the lazy dog every single day"
        val text = (0 until 40).map { "$verse $it" }
        val segments = text.mapIndexed { i, t -> heard(t, i * 7_000L) }
        val r = LyricAligner.align(lyrics(*text.toTypedArray()), segments, 400 * SEC)
        assertEquals(1f, r.matched, 0f)
        assertEquals(273 * SEC, r.lyrics.lines[39].startUs)
    }

    private companion object {
        val LyricLineMinUs = tf.monochrome.recorder.editor.model.Lyrics.MIN_LINE_US
    }
}
