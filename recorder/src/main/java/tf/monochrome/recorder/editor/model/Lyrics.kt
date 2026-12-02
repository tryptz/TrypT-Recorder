package tf.monochrome.recorder.editor.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/**
 * A word or syllable of a word-timed line (enhanced LRC, WebVTT, TTML, ASS
 * karaoke): when it is sung. The words' texts, in order, make up the line.
 */
@Serializable
data class LyricWord(val text: String, val startUs: Long)

/**
 * One line of lyrics. A line pasted as text has no times yet
 * ([UNSYNCED]); it is not drawn until it has both a start and an end.
 */
@Serializable
data class LyricLine(
    val id: String,
    val text: String,
    val startUs: Long = UNSYNCED,
    val endUs: Long = UNSYNCED,
    /** Word timings from a word-timed file; empty when there are none. */
    val words: List<LyricWord> = emptyList(),
) {
    val synced: Boolean get() = startUs >= 0 && endUs > startUs

    /** Whether [words] still spell out [text] and fall inside the line, so karaoke can use them. */
    val wordsFit: Boolean
        get() = words.isNotEmpty() && synced && words.joinToString("") { it.text } == text &&
            words.all { it.startUs in startUs until endUs } && words.zipWithNext().all { (a, b) -> a.startUs <= b.startUs }

    companion object {
        const val UNSYNCED = -1L
    }
}

/** How a line comes on and goes off. */
enum class LyricAnimation {
    /** On and off at once. */
    NONE,
    FADE,
    /** Rises a little into place as it fades in. */
    SLIDE,
    /** Grows into place as it fades in. */
    POP,
    /** Letter by letter, over its first moments. */
    TYPEWRITER,
}

/** What keeps the words readable over the picture. */
enum class LyricOutline { NONE, SHADOW, GLOW, BOX }

/**
 * How the lyrics look. The defaults are the nightcore look: white, bold
 * italic, glowing, near the top. [y] is a share of the frame from the top;
 * [size] is relative to a 1080-pixel short side, as a title's is.
 */
@Serializable
data class LyricStyle(
    val y: Float = 0.12f,
    val size: Float = 0.6f,
    /** ARGB. */
    val color: Long = 0xFFFFFFFF,
    /** Words light up in [highlight] as they are sung. */
    val karaoke: Boolean = false,
    val highlight: Long = 0xFFFFB7D5,
    val outline: LyricOutline = LyricOutline.GLOW,
    /** How far the glow reaches, 0..1. */
    val glow: Float = 0.5f,
    val bold: Boolean = true,
    val italic: Boolean = true,
    val caps: Boolean = false,
    val animation: LyricAnimation = LyricAnimation.FADE,
    /** The line after, dimmed, below the one being sung. */
    val showNext: Boolean = false,
) {
    companion object {
        const val MIN_SIZE = 0.3f
        const val MAX_SIZE = 1.4f
    }
}

/** A song's lyrics on the video. Empty, and so drawing nothing, in drafts from before. */
@Serializable
data class Lyrics(
    val lines: List<LyricLine> = emptyList(),
    val style: LyricStyle = LyricStyle(),
    val visible: Boolean = true,
    /** From a file's tags (LRC [ti:], [ar:], [al:]); written back out with it. */
    val title: String = "",
    val artist: String = "",
    val album: String = "",
) {
    val syncedCount: Int get() = lines.count { it.synced }

    /** The line showing at [timeUs]: the latest begun of those not yet over, or null. */
    fun lineAt(timeUs: Long): LyricLine? =
        lines.filter { it.synced && timeUs >= it.startUs && timeUs < it.endUs }.maxByOrNull { it.startUs }

    companion object {
        /** No line is shorter than this. */
        const val MIN_LINE_US = 100_000L
        /** A line with nothing after it to end it lasts this long. */
        const val LAST_LINE_US = 4_000_000L
    }
}

/** Which end of a line a nudge moves; [BOTH] moves the whole line. */
enum class LyricEdge { START, END, BOTH }

// ── Editing ─────────────────────────────────────────────────────────────
// Pure, so every rule is held by JVM tests (LyricsEditTest).

/** Lines from plain text, one a line; blank lines and section labels such as "[Chorus]" are left out. */
fun lyricLinesOf(text: String, newId: () -> String = ::newId): List<LyricLine> =
    text.replace("\r\n", "\n").replace('\r', '\n').lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !(it.startsWith("[") && it.endsWith("]")) }
        .map { LyricLine(newId(), it) }

fun Lyrics.update(id: String, change: (LyricLine) -> LyricLine): Lyrics =
    copy(lines = lines.map { if (it.id == id) change(it) else it })

/** New text for a line; its word timings go if they no longer spell it. */
fun Lyrics.setText(id: String, text: String): Lyrics = update(id) { line ->
    val words = if (line.words.joinToString("") { it.text } == text) line.words else emptyList()
    line.copy(text = text, words = words)
}

/**
 * Starts the line at [timeUs]. A timed line keeps its length and its words
 * move with it; an untimed line gets [Lyrics.LAST_LINE_US], or runs up to the
 * next timed line if that comes sooner.
 */
fun Lyrics.setStart(id: String, timeUs: Long): Lyrics {
    val start = timeUs.coerceAtLeast(0)
    val index = lines.indexOfFirst { it.id == id }
    if (index < 0) return this
    val line = lines[index]
    val next = lines.drop(index + 1).firstOrNull { it.synced && it.startUs > start }?.startUs
    val moved = if (line.synced) {
        val delta = start - line.startUs
        line.copy(startUs = start, endUs = line.endUs + delta, words = line.words.map { it.copy(startUs = it.startUs + delta) })
    } else {
        val end = (next ?: Long.MAX_VALUE).coerceAtMost(start + Lyrics.LAST_LINE_US)
        line.copy(startUs = start, endUs = end.coerceAtLeast(start + Lyrics.MIN_LINE_US), words = emptyList())
    }
    return copy(lines = lines.toMutableList().also { it[index] = moved })
}

/** Ends the line at [timeUs], never before its start (by at least [Lyrics.MIN_LINE_US]); words after the end go. */
fun Lyrics.setEnd(id: String, timeUs: Long): Lyrics = update(id) { line ->
    if (line.startUs < 0) {
        line
    } else {
        val end = timeUs.coerceAtLeast(line.startUs + Lyrics.MIN_LINE_US)
        line.copy(endUs = end, words = if (line.words.all { it.startUs < end }) line.words else emptyList())
    }
}

/** Moves one end of a timed line, or all of it, by [deltaUs]. */
fun Lyrics.nudge(id: String, edge: LyricEdge, deltaUs: Long): Lyrics {
    val line = lines.firstOrNull { it.id == id }?.takeIf { it.synced } ?: return this
    return when (edge) {
        LyricEdge.START -> {
            val start = (line.startUs + deltaUs).coerceIn(0, line.endUs - Lyrics.MIN_LINE_US)
            update(id) { it.copy(startUs = start, words = if (it.words.all { w -> w.startUs >= start }) it.words else emptyList()) }
        }
        LyricEdge.END -> setEnd(id, line.endUs + deltaUs)
        LyricEdge.BOTH -> setStart(id, line.startUs + deltaUs)
    }
}

/**
 * Every timed line moved by [deltaUs] — a whole file early or late. Never
 * before the song starts: the move is held where the first line reaches 0.
 */
fun Lyrics.shifted(deltaUs: Long): Lyrics {
    val first = lines.filter { it.synced }.minOfOrNull { it.startUs } ?: return this
    val delta = deltaUs.coerceAtLeast(-first)
    if (delta == 0L) return this
    return copy(lines = lines.map { line ->
        if (!line.synced) line
        else line.copy(
            startUs = line.startUs + delta, endUs = line.endUs + delta,
            words = line.words.map { it.copy(startUs = it.startUs + delta) },
        )
    })
}

/**
 * Lyrics timed to a song as it was, retimed for it played at [speed]: a
 * nightcore edit at 1.25× sings every line sooner and quicker, so every time
 * is divided by 1.25.
 */
fun Lyrics.retimed(speed: Float): Lyrics {
    if (!(speed > 0f) || speed == 1f) return this
    fun t(us: Long) = (us / speed.toDouble()).roundToLong()
    return copy(lines = lines.map { line ->
        if (!line.synced) line
        else line.copy(startUs = t(line.startUs), endUs = t(line.endUs), words = line.words.map { it.copy(startUs = t(it.startUs)) })
    })
}

/**
 * Each timed line runs until the next begins, the last for
 * [Lyrics.LAST_LINE_US] (but not past [songEndUs]): what an LRC file means,
 * since it gives starts only, and the quick way to close gaps after syncing.
 */
fun Lyrics.filledEnds(songEndUs: Long = Long.MAX_VALUE): Lyrics {
    val timed = lines.filter { it.startUs >= 0 }.sortedBy { it.startUs }
    val ends = HashMap<String, Long>()
    timed.forEachIndexed { i, line ->
        val next = timed.drop(i + 1).firstOrNull { it.startUs > line.startUs }?.startUs
        val end = next ?: minOf(line.startUs + Lyrics.LAST_LINE_US, songEndUs.coerceAtLeast(line.startUs + Lyrics.MIN_LINE_US))
        ends[line.id] = end.coerceAtLeast(line.startUs + Lyrics.MIN_LINE_US)
    }
    return copy(lines = lines.map { line ->
        val end = ends[line.id] ?: return@map line
        line.copy(endUs = end, words = line.words.filter { it.startUs < end }.takeIf { it.size == line.words.size } ?: emptyList())
    })
}

/** Takes a line's times away, so it is synced again. */
fun Lyrics.unsync(id: String): Lyrics = update(id) { it.copy(startUs = LyricLine.UNSYNCED, endUs = LyricLine.UNSYNCED, words = emptyList()) }

fun Lyrics.unsyncAll(): Lyrics = copy(lines = lines.map { it.copy(startUs = LyricLine.UNSYNCED, endUs = LyricLine.UNSYNCED, words = emptyList()) })

fun Lyrics.delete(id: String): Lyrics = copy(lines = lines.filterNot { it.id == id })

/** [line] placed after the line [afterId], or first when that is null. */
fun Lyrics.insertAfter(afterId: String?, line: LyricLine): Lyrics {
    val index = if (afterId == null) -1 else lines.indexOfFirst { it.id == afterId }
    return copy(lines = lines.toMutableList().apply { add(index + 1, line) })
}

/**
 * Cuts a line in two at character [at] of its text (spaces at the cut are
 * dropped). A timed line is cut in time too: where the first word of the
 * second half is sung if the words are timed, otherwise in proportion to
 * the letters on each side.
 */
fun Lyrics.split(id: String, at: Int, newId: () -> String = ::newId): Lyrics {
    val index = lines.indexOfFirst { it.id == id }
    if (index < 0) return this
    val line = lines[index]
    val cut = at.coerceIn(0, line.text.length)
    val head = line.text.substring(0, cut).trimEnd()
    val tail = line.text.substring(cut).trimStart()
    if (head.isEmpty() || tail.isEmpty()) return this
    var first = line.copy(text = head, words = emptyList())
    var second = LyricLine(newId(), tail)
    if (line.synced) {
        val timedCut = if (line.wordsFit) {
            var chars = 0
            line.words.firstOrNull { w -> (chars >= cut).also { chars += w.text.length } }?.startUs
        } else {
            null
        }
        val time = (timedCut ?: (line.startUs + (line.endUs - line.startUs) * cut / line.text.length.coerceAtLeast(1)))
            .coerceIn(line.startUs + Lyrics.MIN_LINE_US, (line.endUs - Lyrics.MIN_LINE_US).coerceAtLeast(line.startUs + Lyrics.MIN_LINE_US))
        first = first.copy(endUs = time)
        second = second.copy(startUs = time, endUs = line.endUs.coerceAtLeast(time + Lyrics.MIN_LINE_US))
        if (line.wordsFit && timedCut != null) {
            val (a, b) = line.words.partition { it.startUs < time }
            if (a.joinToString("") { it.text }.trimEnd() == head) first = first.copy(words = a.mapLastText { it.trimEnd() })
            if (b.joinToString("") { it.text }.trimStart() == tail) second = second.copy(words = b.mapFirstText { it.trimStart() })
        }
    }
    return copy(lines = lines.toMutableList().apply { set(index, first); add(index + 1, second) })
}

/** Joins a line with the one after it in the list: one line, from the first's start to the second's end. */
fun Lyrics.mergeWithNext(id: String): Lyrics {
    val index = lines.indexOfFirst { it.id == id }
    if (index < 0 || index + 1 >= lines.size) return this
    val a = lines[index]
    val b = lines[index + 1]
    val text = listOf(a.text, b.text).filter { it.isNotBlank() }.joinToString(" ")
    val timed = a.synced || b.synced
    val start = if (a.synced) a.startUs else b.startUs
    val end = if (b.synced) b.endUs else a.endUs
    val words = if (a.wordsFit && b.wordsFit) a.words.mapLastText { "$it " } + b.words else emptyList()
    val merged = a.copy(
        text = text,
        startUs = if (timed) start else LyricLine.UNSYNCED,
        endUs = if (timed) maxOf(end, start + Lyrics.MIN_LINE_US) else LyricLine.UNSYNCED,
        words = if (words.joinToString("") { it.text } == text) words else emptyList(),
    )
    return copy(lines = lines.toMutableList().apply { set(index, merged); removeAt(index + 1) })
}

private fun List<LyricWord>.mapLastText(change: (String) -> String) =
    if (isEmpty()) this else dropLast(1) + last().let { it.copy(text = change(it.text)) }

private fun List<LyricWord>.mapFirstText(change: (String) -> String) =
    if (isEmpty()) this else listOf(first().let { it.copy(text = change(it.text)) }) + drop(1)

// ── Syncing ─────────────────────────────────────────────────────────────

/**
 * Times lines to the song as it plays, one tap (or press) at a time, in
 * list order. [next] is the line the next tap begins; [open] the line begun
 * and not yet ended. Every step can be taken back with [undo].
 *
 *  - [tap]: the line being sung ends, the next begins — lines back to back.
 *  - [press] and [release]: a line is sung while the finger is down.
 *  - [rest]: the line being sung ends and nothing begins: a break.
 *
 * A line still open has a provisional end ([Lyrics.LAST_LINE_US] on), so
 * it shows if the session ends before it is closed.
 */
class LyricSyncSession(start: Lyrics, firstLine: Int = start.lines.indexOfFirst { !it.synced }.takeIf { it >= 0 } ?: 0) {
    var lyrics: Lyrics = start
        private set
    var next: Int = firstLine.coerceIn(0, start.lines.size)
        private set
    var open: Int? = null
        private set

    /**
     * How late a finger comes after the ear: every tap, press and release is
     * taken as this much earlier than it landed.
     */
    var reactionUs: Long = 0L

    private data class Step(val lyrics: Lyrics, val next: Int, val open: Int?, val atUs: Long)

    private val history = ArrayDeque<Step>()

    /** Whether anything has been timed since the session began. */
    val changed: Boolean get() = history.isNotEmpty()

    val done: Boolean get() = next >= lyrics.lines.size && open == null

    fun tap(timeUs: Long) = step(timeUs) { t ->
        close(t)
        begin(t)
    }

    fun press(timeUs: Long) = step(timeUs) { t ->
        close(t)
        begin(t)
    }

    fun release(timeUs: Long) = step(timeUs) { t -> close(t) }

    fun rest(timeUs: Long) = step(timeUs) { t -> close(t) }

    /** Begins the session again from line [index]. */
    fun startFrom(index: Int) {
        next = index.coerceIn(0, lyrics.lines.size)
        open = null
    }

    /**
     * Takes back the last step and returns when it was made, so the song can
     * be played again from a little before it; null with nothing to undo.
     */
    fun undo(): Long? {
        val last = history.removeLastOrNull() ?: return null
        lyrics = last.lyrics
        next = last.next
        open = last.open
        return last.atUs
    }

    private inline fun step(landedUs: Long, action: (timeUs: Long) -> Unit) {
        val timeUs = (landedUs - reactionUs).coerceAtLeast(0)
        val before = Step(lyrics, next, open, timeUs)
        action(timeUs)
        if (lyrics != before.lyrics || next != before.next || open != before.open) history.addLast(before)
    }

    private fun close(timeUs: Long) {
        val i = open ?: return
        val line = lyrics.lines.getOrNull(i) ?: return
        lyrics = lyrics.update(line.id) { it.copy(endUs = timeUs.coerceAtLeast(it.startUs + Lyrics.MIN_LINE_US)) }
        open = null
    }

    private fun begin(timeUs: Long) {
        val line = lyrics.lines.getOrNull(next) ?: return
        val start = timeUs.coerceAtLeast(0)
        lyrics = lyrics.update(line.id) { it.copy(startUs = start, endUs = start + Lyrics.LAST_LINE_US, words = emptyList()) }
        open = next
        next++
    }
}
