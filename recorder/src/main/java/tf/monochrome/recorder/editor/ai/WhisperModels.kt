package tf.monochrome.recorder.editor.ai

import tf.monochrome.recorder.editor.model.TranscriptSegment
import tf.monochrome.recorder.editor.model.TranscriptWord

/**
 * The speech models offered for transcribing lyrics: whisper.cpp's own
 * quantised builds of OpenAI's Whisper, all multilingual, as published at
 * huggingface.co/ggerganov/whisper.cpp. Each is checked against its size and
 * SHA-256 (as that repository lists them) before it is used, so a broken or
 * altered download is never loaded.
 */
enum class WhisperModel(
    val file: String,
    val bytes: Long,
    val sha256: String,
    /** Phones with less memory than this are warned that it may not fit. */
    val minRamBytes: Long,
) {
    TINY("ggml-tiny-q5_1.bin", 32_152_673, "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7", 2L shl 30),
    BASE("ggml-base-q5_1.bin", 59_707_625, "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", 3L shl 30),
    SMALL("ggml-small-q5_1.bin", 190_085_487, "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", 4L shl 30),
    LARGE_TURBO("ggml-large-v3-turbo-q5_0.bin", 574_041_195, "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", 6L shl 30),
    ;

    val url: String get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file"

    companion object {
        val DEFAULT = BASE
    }
}

/** Rules around running a model. Pure, so they are held by JVM tests. */
object WhisperRules {
    /** The longest song transcribed: half an hour. */
    const val MAX_SONG_US = 30L * 60 * 1_000_000

    /** A model file starts with whisper.cpp's magic number, 0x67676d6c, little-endian: "lmgg". */
    fun looksLikeModel(header: ByteArray): Boolean =
        header.size >= 4 && header[0] == 0x6c.toByte() && header[1] == 0x6d.toByte() &&
            header[2] == 0x67.toByte() && header[3] == 0x67.toByte()

    /**
     * Threads to run on: half the cores, between two and four. A phone's
     * fast cores are about half of them, and threads on the slow ones only
     * hold the fast ones up.
     */
    fun threads(cores: Int): Int = (cores / 2).coerceIn(2, 4)

    /** Language codes offered, the song's own first; "auto" lets the model tell. */
    val LANGUAGES = listOf("auto", "en", "ja", "ko", "zh", "es", "pt", "fr", "de", "it", "ru", "id")
}

/**
 * The transcript as the native bridge writes it (whisper_bridge.h): one
 * record a line, tab-separated, times in microseconds — `S start end text`
 * for a segment, `W start text` for each of its words. Read leniently: the
 * bytes are UTF-8 except where a model split a character, which reads as a
 * replacement character rather than failing.
 */
object WhisperTranscript {
    fun parse(bytes: ByteArray): List<TranscriptSegment> {
        val segments = mutableListOf<TranscriptSegment>()
        var current: TranscriptSegment? = null
        val words = mutableListOf<TranscriptWord>()
        fun close() {
            current?.let { segments += it.copy(words = words.toList()) }
            words.clear()
        }
        for (line in String(bytes, Charsets.UTF_8).split('\n')) {
            val fields = line.split('\t')
            when (fields[0]) {
                "S" -> if (fields.size >= 4) {
                    val start = fields[1].toLongOrNull() ?: continue
                    val end = fields[2].toLongOrNull() ?: continue
                    close()
                    current = TranscriptSegment(start, end, fields.drop(3).joinToString(" "))
                }
                "W" -> if (current != null && fields.size >= 3) {
                    val start = fields[1].toLongOrNull() ?: continue
                    words += TranscriptWord(fields.drop(2).joinToString(" "), start)
                }
            }
        }
        close()
        return segments
    }
}
