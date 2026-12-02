package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.ai.WhisperModel
import tf.monochrome.recorder.editor.ai.WhisperRules
import tf.monochrome.recorder.editor.ai.WhisperTranscript
import tf.monochrome.recorder.editor.model.TranscriptLyrics

class WhisperTest {
    @Test
    fun `every model is a whisper cpp build, pinned by size and sha-256, over https`() {
        for (m in WhisperModel.entries) {
            assertTrue(m.file.startsWith("ggml-") && m.file.endsWith(".bin"))
            assertTrue(m.url.startsWith("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"))
            assertTrue(m.bytes > 10_000_000)
            assertTrue(Regex("[0-9a-f]{64}").matches(m.sha256))
        }
        assertEquals(WhisperModel.entries.size, WhisperModel.entries.map { it.sha256 }.toSet().size)
        // Larger models want more memory, never less.
        assertEquals(WhisperModel.entries.sortedBy { it.bytes }, WhisperModel.entries.sortedBy { it.minRamBytes })
    }

    @Test
    fun `a model file starts with whisper cpp's magic number`() {
        assertTrue(WhisperRules.looksLikeModel(byteArrayOf(0x6c, 0x6d, 0x67, 0x67, 0x00)))
        assertFalse(WhisperRules.looksLikeModel("RIFF".toByteArray()))
        assertFalse(WhisperRules.looksLikeModel(byteArrayOf(0x6c, 0x6d)))
    }

    @Test
    fun `threads are half the cores, two to four`() {
        assertEquals(2, WhisperRules.threads(1))
        assertEquals(2, WhisperRules.threads(4))
        assertEquals(3, WhisperRules.threads(6))
        assertEquals(4, WhisperRules.threads(8))
        assertEquals(4, WhisperRules.threads(12))
    }

    @Test
    fun `the bridge's transcript reads back as segments with their words`() {
        // As whisper_bridge.cpp wrote it for the JFK recording (host test).
        val raw = "S\t0\t10600000\t And so my fellow Americans ask not\n" +
            "W\t320000\t And\nW\t350000\t so\nW\t680000\t my\nW\t810000\t fellow\nW\t1510000\t Americans\n" +
            "W\t3280000\t ask\nW\t4010000\t not\n" +
            "S\t10600000\t12000000\t Thank you.\nW\t10600000\t Thank\nW\t11000000\t you.\n"
        val segments = WhisperTranscript.parse(raw.toByteArray())
        assertEquals(2, segments.size)
        assertEquals(" And so my fellow Americans ask not", segments[0].text)
        assertEquals(7, segments[0].words.size)
        assertEquals(1_510_000L, segments[0].words[4].startUs)
        val line = TranscriptLyrics.lines(segments) { "x" }.first()
        assertEquals("And so my fellow Americans ask not", line.text)
        assertTrue(line.wordsFit)
        assertEquals(320_000L, line.words.first().startUs)
    }

    @Test
    fun `a character split by the model reads as a replacement, not a failure`() {
        // "愛" is E6 84 9B; a segment ending part-way through it.
        val raw = "S\t0\t1000000\t ".toByteArray() + byteArrayOf(0xE6.toByte(), 0x84.toByte()) + "\n".toByteArray()
        val segments = WhisperTranscript.parse(raw)
        assertEquals(1, segments.size)
        assertTrue(segments[0].text.contains('�'))
    }

    @Test
    fun `stray or broken records are skipped`() {
        val raw = "W\t5\torphan word\nS\tx\t1\tbad time\nS\t0\t1000\tgood\nW\tnope\tword\nQ\tunknown\n"
        val segments = WhisperTranscript.parse(raw.toByteArray())
        assertEquals(listOf("good"), segments.map { it.text })
        assertTrue(segments[0].words.isEmpty())
    }
}
