package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.Downsampler48to16
import tf.monochrome.recorder.editor.model.TranscriptLyrics
import tf.monochrome.recorder.editor.model.TranscriptSegment
import tf.monochrome.recorder.editor.model.TranscriptWord
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class TranscriptTest {
    private var ids = 0
    private fun lines(vararg s: TranscriptSegment) = TranscriptLyrics.lines(s.toList()) { "t${ids++}" }
    private fun seg(text: String, s: Long, e: Long, words: List<TranscriptWord> = emptyList()) = TranscriptSegment(s * SEC, e * SEC, text, words)

    @Test
    fun `segments become timed lines, in time order`() {
        val l = lines(seg(" Second line", 4, 6), seg("First line ", 1, 3))
        assertEquals(listOf("First line", "Second line"), l.map { it.text })
        assertEquals(listOf(SEC to 3 * SEC, 4 * SEC to 6 * SEC), l.map { it.startUs to it.endUs })
    }

    @Test
    fun `sound labels and invented sign-offs are not lyrics`() {
        val l = lines(
            seg("[Music]", 0, 5), seg("(instrumental)", 5, 8), seg("♪ ♪", 8, 9),
            seg("♪ Fly me to the moon ♪", 10, 12), seg("Thank you for watching!", 50, 52), seg("Subtitles by the Amara.org community", 52, 55),
        )
        assertEquals(listOf("Fly me to the moon"), l.map { it.text })
    }

    @Test
    fun `labels inside a line are taken out of it`() {
        assertEquals("Hold me close and", TranscriptLyrics.clean(seg("Hold me (Oh!) close [Guitar] and", 0, 1))?.text)
        assertNull(TranscriptLyrics.clean(seg("  ", 0, 1)))
        assertNull(TranscriptLyrics.clean(seg("...", 0, 1)))
    }

    @Test
    fun `a line sung again stays, but a loop the model is stuck in does not`() {
        val chorus = (0 until 3).map { seg("Never gonna give you up", it * 2L, it * 2L + 2) }.toTypedArray()
        assertEquals(3, lines(*chorus).size)
        val loop = (0 until 12).map { seg("La la la.", it.toLong(), it + 1L) }.toTypedArray()
        assertEquals(TranscriptLyrics.MAX_REPEATS, lines(*loop).size)
    }

    @Test
    fun `word times become karaoke words, each with the space after it`() {
        val words = listOf(TranscriptWord(" Hello", 1 * SEC), TranscriptWord(" there", 3 * SEC / 2), TranscriptWord(" friend", 2 * SEC))
        val line = lines(seg("Hello there friend", 1, 3, words)).single()
        assertEquals(listOf("Hello ", "there ", "friend"), line.words.map { it.text })
        assertEquals(listOf(SEC, 3 * SEC / 2, 2 * SEC), line.words.map { it.startUs })
        assertTrue(line.wordsFit)
    }

    @Test
    fun `words that do not spell the line are dropped, keeping the line`() {
        val line = lines(seg("Hello there", 1, 3, listOf(TranscriptWord(" Goodbye", SEC)))).single()
        assertEquals("Hello there", line.text)
        assertTrue(line.words.isEmpty())
    }

    @Test
    fun `a long segment is split near its middle, by its word times`() {
        val text = "This is a very long line of lyrics that a model heard as one single breath"
        val ws = text.split(' ').mapIndexed { i, w -> TranscriptWord(" $w", (10 + i) * SEC / 2) }
        val l = lines(TranscriptSegment(5 * SEC, 20 * SEC, text, ws))
        assertEquals(2, l.size)
        assertTrue(l.all { it.text.length <= TranscriptLyrics.MAX_LINE_CHARS })
        assertEquals(text, l.joinToString(" ") { it.text })
        assertEquals(l[0].endUs, l[1].startUs)
        assertEquals(l[1].words.first().startUs, l[1].startUs)
        assertTrue(l.all { it.wordsFit })
    }

    @Test
    fun `a long segment without word times is split by its letters`() {
        val text = "a".repeat(40) + " " + "b".repeat(40)
        val l = lines(TranscriptSegment(0, 81 * SEC, text))
        assertEquals(listOf(0L to 40 * SEC, 40 * SEC to 81 * SEC), l.map { it.startUs to it.endUs })
    }

    // ── Downsampling ──

    private fun rms(x: FloatArray, from: Int) = sqrt(x.drop(from).map { it * it }.average()).toFloat()

    private fun downsample(hz: Double, seconds: Double = 0.5): FloatArray {
        val d = Downsampler48to16()
        val n = (48_000 * seconds).toInt()
        for (i in 0 until n) {
            val v = sin(2 * PI * hz * i / 48_000).toFloat()
            d.feed(v, v)
        }
        return d.finish()
    }

    @Test
    fun `stereo at 48 kHz becomes mono at 16 kHz, a third as many samples`() {
        val d = Downsampler48to16()
        repeat(48_000) { d.feed(0.5f, -0.5f) }
        val out = d.finish()
        assertEquals(16_000, out.size)
        // The two channels cancel: averaged, not added.
        assertEquals(0f, out.maxOf { kotlin.math.abs(it) }, 1e-6f)
    }

    @Test
    fun `voices pass, and what a 16 kHz rate cannot carry is filtered out`() {
        val voice = downsample(1_000.0)
        assertEquals(sqrt(0.5).toFloat(), rms(voice, 100), 0.01f)
        // 10 kHz would fold back to 6 kHz without the filter.
        val high = downsample(10_000.0)
        assertTrue("10 kHz leaks at ${rms(high, 100)}", rms(high, 100) < 0.01f)
    }
}
