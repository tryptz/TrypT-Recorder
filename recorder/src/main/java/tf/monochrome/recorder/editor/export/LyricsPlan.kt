package tf.monochrome.recorder.editor.export

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.pow
import tf.monochrome.recorder.editor.model.LyricAnimation
import tf.monochrome.recorder.editor.model.LyricOutline
import tf.monochrome.recorder.editor.model.LyricStyle
import tf.monochrome.recorder.editor.model.Lyrics

/**
 * A line as the overlay draws it: its text (capitals applied) and time,
 * and for karaoke where each word ends in the text and when it is sung.
 * Lists rather than arrays, so plans compare by value and an unchanged
 * project never rebuilds the preview.
 */
data class PlannedLyricLine(
    val text: String,
    val startUs: Long,
    val endUs: Long,
    val wordEnds: List<Int> = emptyList(),
    val wordStarts: List<Long> = emptyList(),
)

/** The lyrics as [LyricsOverlay] takes them, every value already in range; see [LyricsPlanner]. */
data class PlannedLyrics(
    val lines: List<PlannedLyricLine>,
    /** Middle of the line, a share of the frame from the top. */
    val y: Float,
    /** Relative to Media3's 100-pixel text, as a title's is. */
    val scale: Float,
    val color: Int,
    val highlight: Int,
    val karaoke: Boolean,
    val outline: LyricOutline,
    /** Glow and shadow reach, in pixels of the 100-pixel text. */
    val glowPx: Float,
    val bold: Boolean,
    val italic: Boolean,
    val animation: LyricAnimation,
    val showNext: Boolean,
)

/** The rules between the lyrics a person sets and what is drawn. Pure, so they are held by JVM tests. */
object LyricsPlanner {
    /** Of a line's time, the share its words are spread over when the file gives no word times. */
    const val EVEN_SPREAD = 0.85f

    /** [lyrics] for a video [totalUs] long whose frame is [width] × [height]; null when nothing would show. */
    fun plan(lyrics: Lyrics, totalUs: Long, width: Int, height: Int): PlannedLyrics? {
        if (!lyrics.visible) return null
        val style = lyrics.style
        val lines = lyrics.lines
            .filter { it.synced && it.text.isNotBlank() && it.startUs < totalUs }
            .sortedBy { it.startUs }
            .map { line ->
                val end = line.endUs.coerceAtMost(totalUs)
                val pieces = if (line.wordsFit) line.words.map { it.text } else words(line.text)
                val shown = pieces.map { if (style.caps) it.uppercase(Locale.ROOT) else it }
                val text = shown.joinToString("")
                if (!style.karaoke) {
                    PlannedLyricLine(text, line.startUs, end)
                } else {
                    var at = 0
                    val ends = shown.map { at += it.length; at }
                    val starts = if (line.wordsFit) {
                        line.words.map { it.startUs }
                    } else {
                        val span = (end - line.startUs) * EVEN_SPREAD
                        List(shown.size) { i -> line.startUs + (span * i / shown.size).toLong() }
                    }
                    PlannedLyricLine(text, line.startUs, end, ends, starts)
                }
            }
            .filter { it.endUs > it.startUs }
        if (lines.isEmpty()) return null
        return PlannedLyrics(
            lines = lines,
            y = style.y.coerceIn(0f, 1f),
            scale = style.size.coerceIn(LyricStyle.MIN_SIZE, LyricStyle.MAX_SIZE) * min(width, height) / 1080f,
            color = style.color.toInt(),
            highlight = style.highlight.toInt(),
            karaoke = style.karaoke,
            outline = style.outline,
            glowPx = 4f + 16f * style.glow.coerceIn(0f, 1f),
            bold = style.bold,
            italic = style.italic,
            animation = style.animation,
            showNext = style.showNext,
        )
    }

    /** A line's words, each with the spaces after it, so together they are the line. */
    fun words(text: String): List<String> = Regex("""\s*\S+\s*""").findAll(text).map { it.value }.toList().ifEmpty { listOf(text) }
}

/**
 * When and how each line shows. Pure, so the preview, the export and the
 * tests agree on every frame; [LyricsOverlay] only draws what this says.
 */
object LyricsTiming {
    /** Fades and moves take this long in, and [OUT_US] out — less on a short line. */
    const val IN_US = 250_000L
    const val OUT_US = 200_000L
    /** A typewriter line is spelled out over at most this, or half the line. */
    const val TYPE_MAX_US = 800_000L
    /** How far below its place a sliding line starts, a share of the frame's height. */
    const val SLIDE = 0.03f
    /** How small a popping line starts. */
    const val POP_FROM = 0.85f

    /** How a line looks at a moment: its opacity, its size (1 = as set) and how far below its place it is. */
    data class Look(val alpha: Float, val scale: Float = 1f, val rise: Float = 0f)

    private val hidden = Look(0f)

    /** Which line shows at [timeUs]: the latest begun of those not yet over; -1 for none. */
    fun showing(lines: List<PlannedLyricLine>, timeUs: Long): Int {
        var best = -1
        for (i in lines.indices) {
            val l = lines[i]
            if (l.startUs > timeUs) break
            if (timeUs < l.endUs) best = i
        }
        return best
    }

    /**
     * The line to hold, unseen, when none shows: the last begun, or the
     * first while none has — Media3's text overlay cannot lay out no text,
     * and holding the same one means nothing is laid out again for it.
     */
    fun held(lines: List<PlannedLyricLine>, timeUs: Long): Int {
        var held = 0
        for (i in lines.indices) if (lines[i].startUs <= timeUs) held = i else break
        return held
    }

    fun look(line: PlannedLyricLine, timeUs: Long, animation: LyricAnimation): Look {
        if (timeUs < line.startUs || timeUs >= line.endUs) return hidden
        if (animation == LyricAnimation.NONE || animation == LyricAnimation.TYPEWRITER) return Look(1f)
        val length = line.endUs - line.startUs
        val inUs = min(IN_US, length / 3).coerceAtLeast(1)
        val outUs = min(OUT_US, length / 3).coerceAtLeast(1)
        val into = ((timeUs - line.startUs).toFloat() / inUs).coerceIn(0f, 1f)
        val outOf = ((line.endUs - timeUs).toFloat() / outUs).coerceIn(0f, 1f)
        val alpha = min(easeOutCubic(into), outOf)
        return when (animation) {
            LyricAnimation.SLIDE -> Look(alpha, rise = (1f - easeOutCubic(into)) * SLIDE)
            LyricAnimation.POP -> Look(alpha, scale = POP_FROM + (1f - POP_FROM) * easeOutBack(into))
            else -> Look(alpha)
        }
    }

    /** How many of a karaoke line's words have begun by [timeUs]. */
    fun sung(line: PlannedLyricLine, timeUs: Long): Int {
        var n = 0
        for (start in line.wordStarts) if (start <= timeUs) n++ else break
        return n
    }

    /** How many of a typewriter line's characters show at [timeUs]. */
    fun typed(line: PlannedLyricLine, timeUs: Long): Int {
        val length = line.text.length
        val over = min(TYPE_MAX_US, (line.endUs - line.startUs) / 2).coerceAtLeast(1)
        val share = ((timeUs - line.startUs).toFloat() / over).coerceIn(0f, 1f)
        return ceil(length * share).toInt().coerceIn(0, length)
    }

    private fun easeOutCubic(t: Float) = 1f - (1f - t).pow(3)

    /** Overshoots a little and settles: a pop. */
    private fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        return 1f + c3 * (t - 1f).pow(3) + c1 * (t - 1f).pow(2)
    }
}

/** Fitting a line to the frame. Pure: the width of text comes from the [measure] it is given. */
object LyricsLayout {
    /** The most lines one lyric is broken into. */
    const val MAX_LINES = 4

    /**
     * [text] with spaces turned into line breaks so that, where it can be,
     * no line is wider than [maxWidth]: as few lines as fit, as even as they
     * can be. Breaks already in the text stay. A space becomes a break, so
     * every character keeps its place — karaoke's word ends stay right.
     */
    fun wrap(text: String, maxWidth: Float, measure: (String) -> Float): String =
        text.split('\n').joinToString("\n") { wrapParagraph(it, maxWidth, measure) }

    private fun wrapParagraph(p: String, maxWidth: Float, measure: (String) -> Float): String {
        if (measure(p) <= maxWidth) return p
        val spaces = p.indices.filter { p[it] == ' ' }
        if (spaces.isEmpty()) return p
        var best = p
        var bestWidest = Float.MAX_VALUE
        for (k in 2..MAX_LINES) {
            if (k - 1 > spaces.size) break
            val total = measure(p)
            val breaks = mutableListOf<Int>()
            for (j in 1 until k) {
                val target = total * j / k
                val after = breaks.lastOrNull() ?: -1
                val candidates = spaces.filter { it > after }
                if (candidates.isEmpty()) break
                breaks += candidates.minBy { kotlin.math.abs(measure(p.substring(0, it)) - target) }
            }
            val chars = p.toCharArray()
            for (b in breaks) chars[b] = '\n'
            val wrapped = String(chars)
            val widest = wrapped.split('\n').maxOf(measure)
            if (widest < bestWidest) {
                best = wrapped
                bestWidest = widest
            }
            if (widest <= maxWidth) return wrapped
        }
        return best
    }

    /** How much a wrapped text must shrink so its widest line fits [maxWidth]: 1 when it already does. */
    fun fit(wrapped: String, maxWidth: Float, measure: (String) -> Float): Float {
        val widest = wrapped.split('\n').maxOf(measure)
        return if (widest <= maxWidth || widest <= 0f) 1f else maxWidth / widest
    }
}
