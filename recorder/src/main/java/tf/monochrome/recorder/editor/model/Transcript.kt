package tf.monochrome.recorder.editor.model

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * What a speech-to-text model heard in a song, before it becomes lyrics: a
 * run of segments, each with its time, its text and — where the model gives
 * them — a time for each word. Engine-neutral, so the rules below hold for
 * any on-device model.
 */
data class TranscriptWord(val text: String, val startUs: Long)

data class TranscriptSegment(
    val startUs: Long,
    val endUs: Long,
    val text: String,
    val words: List<TranscriptWord> = emptyList(),
)

/**
 * Turns a transcript into lyric lines. Pure, so the rules are held by JVM
 * tests (TranscriptTest).
 *
 * Speech models hear music imperfectly, and some of what they write is not
 * lyrics at all:
 *  - **Non-lyrics.** Sound labels ("[Music]", "(instrumental)", "♪") and the
 *    sign-offs a model invents over music ("Thank you for watching",
 *    "Subtitles by …") are dropped; ♪ and bracketed labels inside a line are
 *    taken out of it.
 *  - **Loops.** A model can repeat one line many times over a stretch it
 *    cannot hear. A line sung again and again is real; the same line more
 *    than [MAX_REPEATS] times in a row is not, and the rest are dropped.
 *  - **Long lines.** A segment longer than [MAX_LINE_CHARS] is split at the
 *    word nearest its middle, by word time when the words are timed.
 *
 * Word times become [LyricWord]s, each keeping its trailing space, so a line
 * comes out ready for karaoke.
 */
object TranscriptLyrics {
    const val MAX_REPEATS = 4
    const val MAX_LINE_CHARS = 64

    private val labels = Regex("""\[[^\]]*]|\([^)]*\)|\*[^*]*\*|[♪♫♬]""")
    private val signOffs = listOf(
        "thank you for watching", "thanks for watching", "thank you for listening", "thanks for listening",
        "please subscribe", "subscribe to my channel", "like and subscribe", "subtitles by", "subtitled by",
        "translated by", "captions by", "transcribed by", "see you next time", "bye bye",
    )

    fun lines(segments: List<TranscriptSegment>, newId: () -> String = ::newId): List<LyricLine> {
        val kept = mutableListOf<LyricLine>()
        var repeats = 0
        for (segment in segments.sortedBy { it.startUs }) {
            for (piece in split(clean(segment) ?: continue)) {
                val previous = kept.lastOrNull()
                repeats = if (previous != null && normal(previous.text) == normal(piece.text)) repeats + 1 else 0
                if (repeats >= MAX_REPEATS) continue
                kept += toLine(piece, newId)
            }
        }
        return kept
    }

    /** A segment with its labels taken out, or null if nothing that is lyrics is left. */
    internal fun clean(s: TranscriptSegment): TranscriptSegment? {
        // The segment's own text is what was heard; its words are kept only where they spell it (toLine).
        val words = s.words.map { it.copy(text = it.text.replace(labels, "")) }.filter { it.text.isNotBlank() }
        val text = s.text.replace(labels, "").replace(Regex("""\s+"""), " ").trim()
        if (text.isEmpty() || text.none { it.isLetterOrDigit() }) return null
        if (signOffs.any { normal(text).startsWith(it) }) return null
        return s.copy(text = text, words = words)
    }

    /** Lowercase letters and digits only: how two lines are compared. */
    private fun normal(text: String) = text.lowercase().filter { it.isLetterOrDigit() || it == ' ' }.trim().replace(Regex(" +"), " ")

    private fun split(s: TranscriptSegment): List<TranscriptSegment> {
        if (s.text.length <= MAX_LINE_CHARS) return listOf(s)
        val middle = s.text.length / 2
        val spaces = s.text.indices.filter { s.text[it] == ' ' }
        val cut = spaces.minByOrNull { kotlin.math.abs(it - middle) } ?: return listOf(s)
        val head = s.text.substring(0, cut).trim()
        val tail = s.text.substring(cut).trim()
        val timed = wordsFit(s)
        val time = if (timed) {
            var chars = 0
            s.words.firstOrNull { w -> (chars >= cut).also { chars += w.text.length } }?.startUs
        } else {
            null
        } ?: (s.startUs + (s.endUs - s.startUs) * cut / s.text.length)
        val (a, b) = if (timed) s.words.partition { it.startUs < time } else emptyList<TranscriptWord>() to emptyList()
        return split(TranscriptSegment(s.startUs, time, head, a)) + split(TranscriptSegment(time, s.endUs, tail, b))
    }

    private fun wordsFit(s: TranscriptSegment) =
        s.words.isNotEmpty() && s.words.joinToString("") { it.text }.replace(Regex("""\s+"""), " ").trim() == s.text

    /**
     * A segment as a lyric line. Words are kept only if they spell the line
     * exactly (each with the spaces after it) and fall within it in order;
     * otherwise the line is timed as a whole.
     */
    private fun toLine(s: TranscriptSegment, newId: () -> String): LyricLine {
        val end = s.endUs.coerceAtLeast(s.startUs + Lyrics.MIN_LINE_US)
        val pieces = s.words.map { it.text.trim() }.filter { it.isNotEmpty() }
        val words = if (wordsFit(s) && pieces.isNotEmpty()) {
            val timed = s.words.filter { it.text.isNotBlank() }
            timed.mapIndexed { i, w -> LyricWord(w.text.trim() + if (i < timed.lastIndex) " " else "", w.startUs.coerceIn(s.startUs, end - 1)) }
        } else {
            emptyList()
        }
        val line = LyricLine(newId(), s.text, s.startUs.coerceAtLeast(0), end, words)
        return if (line.wordsFit) line else line.copy(words = emptyList())
    }
}

/**
 * The mixed soundtrack (48 kHz stereo) as speech models take sound: 16 kHz
 * mono. Each pair of channels is averaged, then every third sample is kept
 * after a low-pass filter — without it, sound above 8 kHz would fold back
 * into the result as noise. The filter is a 63-tap windowed sinc cutting off
 * at 7.2 kHz. Fed in blocks of any size; [finish] returns the samples.
 */
class Downsampler48to16(expectedFrames: Int = 0) {
    private val taps = 63
    private val kernel = FloatArray(taps).also { k ->
        val cutoff = 7_200.0 / 48_000.0
        val centre = (taps - 1) / 2.0
        var sum = 0.0
        for (i in 0 until taps) {
            val x = i - centre
            val sinc = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
            val window = 0.42 - 0.5 * cos(2 * PI * i / (taps - 1)) + 0.08 * cos(4 * PI * i / (taps - 1)) // Blackman
            k[i] = (sinc * window).toFloat()
            sum += k[i]
        }
        for (i in 0 until taps) k[i] = (k[i] / sum).toFloat()
    }
    private val history = FloatArray(taps)
    private var write = 0
    private var phase = 0
    private var out = FloatArray(maxOf(expectedFrames / 3 + 1, 1024))
    private var size = 0

    fun feed(left: Float, right: Float) {
        history[write] = (left + right) * 0.5f
        write = (write + 1) % taps
        if (phase == 0) {
            var acc = 0f
            var j = write
            for (i in 0 until taps) {
                acc += kernel[i] * history[j]
                j = if (j + 1 == taps) 0 else j + 1
            }
            if (size == out.size) out = out.copyOf(out.size * 2)
            out[size++] = acc
        }
        phase = (phase + 1) % 3
    }

    fun finish(): FloatArray = out.copyOf(size)
}
