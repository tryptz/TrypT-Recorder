package tf.monochrome.recorder.editor.model

import kotlin.math.max
import kotlin.math.min

/**
 * Times lyrics the owner already has — pasted or imported, right word for
 * word — by what a speech model heard in the song. The model's text is not
 * kept, only its timing: the lyrics' words are matched to the heard ones, in
 * order, and take their times.
 *
 *  - **Words are compared loosely**: lowercase, letters and digits only, so
 *    "Don't," is "dont". Two words match if at least half their letters do,
 *    in order ([similarity]); a word of one or two letters only if it is the
 *    same word, so a stray "a" or "I" never pins a line to the wrong place.
 *  - **Chinese and Japanese**, written without spaces, are matched a
 *    character at a time, on both sides; a heard run of them is spread over
 *    its time by character.
 *  - **The match keeps both orders** (Needleman–Wunsch): a word the singer
 *    adds is passed over, one the model missed is left out of the match.
 *  - **Words not matched are timed between their matched neighbours**, by
 *    how many letters lie between; before the first and after the last they
 *    are spaced at [SECONDS_PER_CHAR], never before the song starts or after
 *    it ends.
 *  - **A line** starts on its first word, ends with its last (or where the
 *    next line starts, if sooner), and keeps every word's time for karaoke.
 *
 * Pure, so every rule is held by JVM tests (LyricAlignTest).
 */
object LyricAligner {
    /** How long a character takes to sing where nothing heard says otherwise. */
    const val SECONDS_PER_CHAR = 0.06
    /** Two words match when at least this share of their letters do. */
    const val MIN_SIMILARITY = 0.5
    /** Less room than this a letter after the word before, and that word shares its time. */
    private const val MIN_CHAR_US = 40_000L
    /** Below this share of the lyrics' words heard, the sync is not to be trusted. */
    const val TRUSTED_SHARE = 0.3f

    /** The lyrics timed, and the share (0..1) of their words that were matched to something heard. */
    data class Result(val lyrics: Lyrics, val matched: Float)

    private class Token(val line: Int, val text: String, val key: String)

    private class Heard(val key: String, val startUs: Long, val endUs: Long)

    /** [lyrics] timed by [segments] in a song [songUs] long; lines with no words stay as they were. */
    fun align(lyrics: Lyrics, segments: List<TranscriptSegment>, songUs: Long): Result {
        val tokens = lyrics.lines.flatMapIndexed { i, line -> if (line.text.isBlank()) emptyList() else tokens(i, line.text) }
        val heard = heard(segments)
        if (tokens.isEmpty() || heard.isEmpty()) return Result(lyrics, 0f)

        val match = match(tokens.map { it.key }, heard.map { it.key })
        val anchored = match.count { it >= 0 }
        if (anchored == 0) return Result(lyrics, 0f)

        // Every token's start and end, from what it matched or from its neighbours.
        val starts = LongArray(tokens.size)
        val ends = LongArray(tokens.size)
        val rateUs = (SECONDS_PER_CHAR * 1_000_000).toLong()
        val anchors = tokens.indices.filter { match[it] >= 0 }
        for (i in anchors) {
            starts[i] = heard[match[i]].startUs
            ends[i] = max(heard[match[i]].endUs, starts[i] + 1)
        }
        fun chars(i: Int) = tokens[i].key.length.coerceAtLeast(1)
        // Before the first match: spaced back from it.
        var t = starts[anchors.first()]
        for (i in anchors.first() - 1 downTo 0) {
            t = (t - chars(i) * rateUs).coerceAtLeast(0)
            starts[i] = t
            ends[i] = if (i + 1 < tokens.size) starts[i + 1] else t + chars(i) * rateUs
        }
        // Between matches: the gap shared out by letters. A model that missed a
        // word often stretched the word before over its time: when there is no
        // room after that word, it shares its own time with the missed ones.
        for ((a, b) in anchors.zipWithNext()) {
            if (b - a < 2) continue
            val total = (a + 1 until b).sumOf { chars(it) }.toDouble()
            var from = min(ends[a], starts[b])
            if (starts[b] - from < total * MIN_CHAR_US) {
                from = starts[a] + ((starts[b] - starts[a]) * chars(a) / (chars(a) + total)).toLong()
            }
            val span = starts[b] - from
            var done = 0
            for (i in a + 1 until b) {
                starts[i] = from + (span * done / total).toLong()
                done += chars(i)
                ends[i] = from + (span * done / total).toLong()
            }
            ends[a] = min(ends[a], starts[a + 1].coerceAtLeast(starts[a] + 1))
        }
        // After the last match: spaced on from it.
        t = ends[anchors.last()]
        for (i in anchors.last() + 1 until tokens.size) {
            starts[i] = t.coerceAtMost(songUs)
            t = (t + chars(i) * rateUs).coerceAtMost(songUs)
            ends[i] = t
        }
        // Never backwards: a match can only be as early as the one before it.
        for (i in 1 until tokens.size) if (starts[i] < starts[i - 1]) starts[i] = starts[i - 1]

        val byLine = tokens.indices.groupBy { tokens[it].line }
        val firstStarts = lyrics.lines.indices.map { li -> byLine[li]?.let { starts[it.first()] } }
        val lines = lyrics.lines.mapIndexed { li, line ->
            val own = byLine[li] ?: return@mapIndexed line
            val start = starts[own.first()]
            val next = firstStarts.drop(li + 1).firstOrNull { it != null && it > start }
            val end = max(ends[own.last()], starts[own.last()] + Lyrics.MIN_LINE_US)
                .let { if (next != null) min(it, next) else it }
                .coerceAtLeast(start + Lyrics.MIN_LINE_US)
            var last = start
            val words = own.map { i ->
                last = max(last, starts[i].coerceIn(start, end - 1))
                LyricWord(tokens[i].text, last)
            }
            val timed = line.copy(startUs = start, endUs = end, words = words)
            if (timed.wordsFit) timed else timed.copy(words = emptyList())
        }
        return Result(lyrics.copy(lines = lines), anchored.toFloat() / tokens.size)
    }

    // ── Words ───────────────────────────────────────────────────────────

    /** Lowercase letters and digits: how two words are compared. */
    internal fun key(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    private fun isCjk(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }

    /**
     * Pieces that together spell [text] exactly: each word with the spaces
     * after it, a Chinese or Japanese character on its own, and punctuation
     * with the piece before it.
     */
    internal fun pieces(text: String): List<String> {
        val out = mutableListOf<String>()
        for (word in Regex("""\s*\S+\s*""").findAll(text).map { it.value }) {
            if (word.none(::isCjk)) {
                out += word
                continue
            }
            val sb = StringBuilder()
            for (c in word) {
                if (isCjk(c) && sb.any { it.isLetterOrDigit() }) {
                    out += sb.toString()
                    sb.clear()
                }
                sb.append(c)
            }
            if (sb.isNotEmpty()) out += sb.toString()
        }
        // Punctuation alone has nothing to match: it goes with the piece before it.
        val merged = mutableListOf<String>()
        for (p in out) {
            if (key(p).isEmpty() && merged.isNotEmpty()) merged[merged.lastIndex] = merged.last() + p else merged += p
        }
        if (merged.size > 1 && key(merged.first()).isEmpty()) {
            merged[1] = merged.first() + merged[1]
            merged.removeAt(0)
        }
        return merged
    }

    private fun tokens(line: Int, text: String) = pieces(text).map { Token(line, it, key(it)) }

    /** What was heard, as words with times; a run of Chinese or Japanese split into characters over its time. */
    private fun heard(segments: List<TranscriptSegment>): List<Heard> {
        val out = mutableListOf<Heard>()
        for (s in segments.sortedBy { it.startUs }) {
            val words = s.words.ifEmpty {
                // No word times: the segment's words spread evenly over it.
                val parts = Regex("""\S+""").findAll(s.text).map { it.value }.toList()
                parts.mapIndexed { i, w -> TranscriptWord(w, s.startUs + (s.endUs - s.startUs) * i / parts.size.coerceAtLeast(1)) }
            }
            words.forEachIndexed { i, w ->
                val end = max(words.getOrNull(i + 1)?.startUs ?: s.endUs, w.startUs + 1)
                val ps = pieces(w.text.trim()).map(::key).filter { it.isNotEmpty() }
                ps.forEachIndexed { j, k ->
                    val a = w.startUs + (end - w.startUs) * j / ps.size
                    val b = w.startUs + (end - w.startUs) * (j + 1) / ps.size
                    out += Heard(k, a, b)
                }
            }
        }
        return out
    }

    /**
     * How alike two keys are, 0..1: the letters they share in order (their
     * longest common subsequence), twice, over both their lengths — as
     * difflib's ratio. "night" and "nite" share "nit": 0.67. A key of one or
     * two letters is only like itself.
     */
    internal fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length <= 2 || b.length <= 2) return 0.0
        val prev = IntArray(b.length + 1)
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else max(prev[j], cur[j - 1])
            }
            cur.copyInto(prev)
        }
        return 2.0 * prev[b.length] / (a.length + b.length)
    }

    /**
     * For each lyric key, the heard key it is matched to, or -1: the cheapest
     * way through both lists in order, where a match costs how unalike the two
     * are, passing a word over costs 1, and words too unalike cannot match.
     */
    internal fun match(lyric: List<String>, heard: List<String>): IntArray {
        val n = lyric.size
        val m = heard.size
        val gap = 1f
        // Floats: a half-hour song's grid is millions of cells.
        val cost = FloatArray((n + 1) * (m + 1))
        val step = ByteArray((n + 1) * (m + 1)) // 0 match, 1 lyric word passed over, 2 heard word passed over
        fun at(i: Int, j: Int) = i * (m + 1) + j
        for (i in 1..n) {
            cost[at(i, 0)] = i * gap
            step[at(i, 0)] = 1
        }
        for (j in 1..m) {
            cost[at(0, j)] = j * gap
            step[at(0, j)] = 2
        }
        for (i in 1..n) {
            for (j in 1..m) {
                val sim = similarity(lyric[i - 1], heard[j - 1])
                val diagonal = if (sim >= MIN_SIMILARITY) cost[at(i - 1, j - 1)] + (1f - sim.toFloat()) else Float.MAX_VALUE
                val skipLyric = cost[at(i - 1, j)] + gap
                val skipHeard = cost[at(i, j - 1)] + gap
                when {
                    diagonal <= skipLyric && diagonal <= skipHeard -> { cost[at(i, j)] = diagonal; step[at(i, j)] = 0 }
                    skipLyric <= skipHeard -> { cost[at(i, j)] = skipLyric; step[at(i, j)] = 1 }
                    else -> { cost[at(i, j)] = skipHeard; step[at(i, j)] = 2 }
                }
            }
        }
        val out = IntArray(n) { -1 }
        var i = n
        var j = m
        while (i > 0 && j > 0) {
            when (step[at(i, j)].toInt()) {
                0 -> { out[i - 1] = j - 1; i--; j-- }
                1 -> i--
                else -> j--
            }
        }
        return out
    }
}
