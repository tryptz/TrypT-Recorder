package tf.monochrome.recorder.editor.model

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** The lyrics files read and written. */
enum class LyricFormat(val extension: String, val mime: String, val writable: Boolean) {
    LRC("lrc", "application/octet-stream", true),
    /** LRC with a time on every word, for karaoke. */
    ENHANCED_LRC("lrc", "application/octet-stream", true),
    SRT("srt", "application/x-subrip", true),
    VTT("vtt", "text/vtt", true),
    /** TTML / DFXP, as Apple Music and many subtitle tools give them. */
    TTML("ttml", "application/ttml+xml", false),
    /** ASS / SSA subtitles, with their \k karaoke. */
    ASS("ass", "text/x-ssa", false),
    /** Vizzy's lyrics JSON: [{"text", "start", "end"}], in seconds. */
    JSON("json", "application/json", true),
    TEXT("txt", "text/plain", true),
}

/**
 * Reads and writes lyrics files. Pure, so every format is held by JVM tests
 * (LyricFormatsTest). Reading is forgiving — a file that is mostly right
 * gives the lines it can — but a file with no lyrics in it at all is an
 * error ([read] throws), so an import never quietly does nothing.
 */
object LyricFormats {
    /** Larger than any lyrics file; a guard against picking a video by mistake. */
    const val MAX_BYTES = 2 * 1024 * 1024

    // ── Text encodings ──────────────────────────────────────────────────

    /**
     * [bytes] as text: by its byte-order mark if it has one; UTF-16 without
     * one when every other byte is zero; else UTF-8, or — for the old LRC
     * files that are neither — Windows-1252.
     */
    fun decode(bytes: ByteArray): String {
        fun starts(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        val text = when {
            starts(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            starts(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            starts(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            zeroShare(bytes, odd = true) > 0.4 && zeroShare(bytes, odd = false) < 0.05 -> String(bytes, Charsets.UTF_16LE)
            zeroShare(bytes, odd = false) > 0.4 && zeroShare(bytes, odd = true) < 0.05 -> String(bytes, Charsets.UTF_16BE)
            else -> strictUtf8(bytes) ?: String(bytes, Charset.forName("windows-1252"))
        }
        return text.removePrefix("\uFEFF")
    }

    private fun zeroShare(bytes: ByteArray, odd: Boolean): Double {
        val n = minOf(bytes.size, 1024)
        var zeros = 0
        var total = 0
        var i = if (odd) 1 else 0
        while (i < n) {
            if (bytes[i] == 0.toByte()) zeros++
            total++
            i += 2
        }
        return if (total < 8) 0.0 else zeros.toDouble() / total
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    // ── Reading ─────────────────────────────────────────────────────────

    /** Which format [text] is in: by [fileName]'s extension when it names one, else by what the text looks like. */
    fun detect(fileName: String?, text: String): LyricFormat {
        when (fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
            "lrc", "elrc" -> return if (wordStamp.containsMatchIn(text)) LyricFormat.ENHANCED_LRC else LyricFormat.LRC
            "srt" -> return LyricFormat.SRT
            "vtt" -> return LyricFormat.VTT
            "ttml", "dfxp", "xml" -> return LyricFormat.TTML
            "ass", "ssa" -> return LyricFormat.ASS
            "json" -> return LyricFormat.JSON
        }
        val head = text.trimStart()
        return when {
            head.startsWith("WEBVTT") -> LyricFormat.VTT
            head.startsWith("[Script Info]", ignoreCase = true) || text.contains("\nDialogue:") -> LyricFormat.ASS
            head.startsWith("<") && Regex("""<(\w+:)?tt[\s>]""").containsMatchIn(head) -> LyricFormat.TTML
            head.startsWith("[{") || head.startsWith("{") || Regex("""^\[\s*\{""").containsMatchIn(head) -> LyricFormat.JSON
            Regex("""(?m)^\s*\[\d{1,4}:\d{1,2}""").containsMatchIn(text) ->
                if (wordStamp.containsMatchIn(text)) LyricFormat.ENHANCED_LRC else LyricFormat.LRC
            text.contains("-->") -> LyricFormat.SRT
            else -> LyricFormat.TEXT
        }
    }

    /** The lyrics in [text], read as [detect] decides; throws if there are none. */
    fun read(text: String, fileName: String? = null, newId: () -> String = ::newId): Lyrics {
        val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lyrics = when (detect(fileName, clean)) {
            LyricFormat.LRC, LyricFormat.ENHANCED_LRC -> readLrc(clean, newId)
            LyricFormat.SRT -> readSrt(clean, newId)
            LyricFormat.VTT -> readVtt(clean, newId)
            LyricFormat.TTML -> readTtml(clean, newId)
            LyricFormat.ASS -> readAss(clean, newId)
            LyricFormat.JSON -> readJson(clean, newId)
            LyricFormat.TEXT -> Lyrics(lines = lyricLinesOf(clean, newId))
        }
        require(lyrics.lines.isNotEmpty()) { "No lyrics in the file" }
        return lyrics
    }

    /** A line as read, before ends are settled: its words' starts are absolute. */
    private class Draft(val startUs: Long, val text: String, val words: List<LyricWord>, val endUs: Long?)

    /**
     * Lines from [drafts]: sorted by start, each ending at its own end if it
     * has one, else where the next draft begins — an empty draft is only such
     * an end, a break — else [Lyrics.LAST_LINE_US] on. Words are kept only
     * if they spell the line and fall inside it.
     */
    private fun settle(drafts: List<Draft>, newId: () -> String): List<LyricLine> {
        val sorted = drafts.sortedBy { it.startUs }
        return sorted.mapIndexedNotNull { i, d ->
            if (d.text.isBlank()) return@mapIndexedNotNull null
            val next = sorted.drop(i + 1).firstOrNull { it.startUs > d.startUs }?.startUs
            val end = (d.endUs ?: next ?: (d.startUs + Lyrics.LAST_LINE_US)).coerceAtLeast(d.startUs + Lyrics.MIN_LINE_US)
            val line = LyricLine(newId(), d.text, d.startUs, end, d.words)
            if (line.wordsFit) line else line.copy(words = emptyList())
        }
    }

    // LRC ──────────────────────────────────────────────────────────────

    private val lrcStamp = Regex("""^(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?$""")
    private val wordStamp = Regex("""<(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val metaTag = Regex("""^([A-Za-z#]+):(.*)$""")

    private fun stampUs(minutes: String, seconds: String, fraction: String?): Long =
        (minutes.toLong() * 60 + seconds.toLong()) * 1_000_000 + fractionUs(fraction)

    /** "5" is half a second, "05" a twentieth, "005" five milliseconds. */
    private fun fractionUs(fraction: String?): Long {
        if (fraction.isNullOrEmpty()) return 0
        val digits = fraction.take(6).padEnd(6, '0')
        return digits.toLong()
    }

    private fun readLrc(text: String, newId: () -> String): Lyrics {
        val meta = HashMap<String, String>()
        val raw = mutableListOf<Pair<Long, String>>()
        for (source in text.lines()) {
            var rest = source.trim()
            val stamps = mutableListOf<Long>()
            while (rest.startsWith("[")) {
                val close = rest.indexOf(']')
                if (close < 0) break
                val tag = rest.substring(1, close).trim()
                val time = lrcStamp.matchEntire(tag)
                if (time != null) {
                    stamps += stampUs(time.groupValues[1], time.groupValues[2], time.groupValues[3])
                } else {
                    val m = metaTag.matchEntire(tag)
                    if (m != null && stamps.isEmpty()) meta[m.groupValues[1].lowercase(Locale.ROOT)] = m.groupValues[2].trim()
                    if (stamps.isEmpty()) rest = "" // A tag line, or a label such as [Chorus]: no lyrics on it.
                    break
                }
                rest = rest.substring(close + 1)
            }
            for (s in stamps) raw += s to rest
        }
        // [offset:+500] shows every line half a second sooner.
        val offsetUs = (meta["offset"]?.trim()?.removePrefix("+")?.toLongOrNull() ?: 0L) * 1000
        val drafts = raw.map { (stamp, body) ->
            val start = (stamp - offsetUs).coerceAtLeast(0)
            val (words, end) = timedWords(body, start, wordStamp) { m -> stampUs(m.groupValues[1], m.groupValues[2], m.groupValues[3]) - offsetUs }
            Draft(start, words.joinToString("") { it.text }, words.takeIf { body.contains('<') && wordStamp.containsMatchIn(body) } ?: emptyList(), end)
        }
        return Lyrics(lines = settle(drafts, newId), title = meta["ti"].orEmpty(), artist = meta["ar"].orEmpty(), album = meta["al"].orEmpty())
    }

    /**
     * Splits [body] at its inline time stamps into timed words; text before
     * the first stamp starts at [lineStartUs]. A stamp with no text after it
     * closes the line: its time is returned as the line's end. Spaces at the
     * line's two ends are dropped from the words, so they spell the trimmed
     * text exactly.
     */
    private fun timedWords(body: String, lineStartUs: Long, stamp: Regex, timeOf: (MatchResult) -> Long): Pair<List<LyricWord>, Long?> {
        val words = mutableListOf<LyricWord>()
        var end: Long? = null
        var cursor = 0
        var at = lineStartUs
        for (m in stamp.findAll(body)) {
            val piece = body.substring(cursor, m.range.first)
            if (piece.isNotEmpty()) words += LyricWord(piece, at)
            at = timeOf(m).coerceAtLeast(0)
            cursor = m.range.last + 1
        }
        val tail = body.substring(cursor)
        if (tail.isNotBlank()) words += LyricWord(tail, at) else if (cursor > 0) end = at
        val trimmed = words.filter { it.text.isNotEmpty() }.toMutableList()
        if (trimmed.isNotEmpty()) {
            trimmed[0] = trimmed[0].copy(text = trimmed[0].text.trimStart())
            trimmed[trimmed.lastIndex] = trimmed.last().copy(text = trimmed.last().text.trimEnd())
        }
        return trimmed.filter { it.text.isNotEmpty() } to end?.takeIf { it > lineStartUs }
    }

    // SRT and WebVTT ──────────────────────────────────────────────────────

    private val cueTime = Regex("""^(?:(\d+):)?(\d{1,2}):(\d{1,2})(?:[.,](\d{1,3}))?$""")
    private val vttWordStamp = Regex("""<((?:\d+:)?\d{1,2}:\d{1,2}[.,]\d{1,3})>""")
    private val markup = Regex("""<[^>]*>|\{\\[^}]*\}""")

    private fun cueUs(value: String): Long? {
        val m = cueTime.matchEntire(value.trim()) ?: return null
        val (h, mm, ss, frac) = m.destructured
        return ((h.ifEmpty { "0" }.toLong() * 60 + mm.toLong()) * 60 + ss.toLong()) * 1_000_000 + fractionUs(frac)
    }

    private fun readSrt(text: String, newId: () -> String): Lyrics = Lyrics(lines = settle(cues(text, vtt = false), newId))

    private fun readVtt(text: String, newId: () -> String): Lyrics = Lyrics(lines = settle(cues(text, vtt = true), newId))

    private fun cues(text: String, vtt: Boolean): List<Draft> {
        val blocks = text.trim().split(Regex("\n[ \t]*\n+"))
        return blocks.drop(if (vtt) 1 else 0).mapNotNull { block ->
            val lines = block.lines()
            if (vtt && lines.first().trim().let { it.startsWith("NOTE") || it == "STYLE" || it == "REGION" }) return@mapNotNull null
            val timing = lines.indexOfFirst { it.contains("-->") }
            if (timing < 0) return@mapNotNull null
            val (from, to) = lines[timing].split("-->", limit = 2)
            val start = cueUs(from) ?: return@mapNotNull null
            val end = cueUs(to.trim().substringBefore(' ').substringBefore('\t')) ?: return@mapNotNull null
            val body = lines.drop(timing + 1).joinToString("\n").trim()
            if (body.isEmpty() || end <= start) return@mapNotNull null
            if (vtt && vttWordStamp.containsMatchIn(body)) {
                val bare = entities(body.replace(Regex("""<(?!(?:\d+:)?\d{1,2}:\d{1,2}[.,]\d{1,3}>)[^>]*>"""), ""))
                val (words, _) = timedWords(bare, start, vttWordStamp) { cueUs(it.groupValues[1]) ?: start }
                Draft(start, words.joinToString("") { it.text }, words, end)
            } else {
                Draft(start, entities(body.replace(markup, "")).trim(), emptyList(), end)
            }
        }
    }

    private fun entities(s: String): String = s
        .replace(Regex("""&#x([0-9a-fA-F]+);""")) { m -> m.groupValues[1].toIntOrNull(16)?.let { codePoint(it) } ?: m.value }
        .replace(Regex("""&#(\d+);""")) { m -> m.groupValues[1].toIntOrNull()?.let { codePoint(it) } ?: m.value }
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&nbsp;", " ").replace("&lrm;", "").replace("&rlm;", "").replace("&amp;", "&")

    private fun codePoint(cp: Int): String = if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else ""

    // TTML ─────────────────────────────────────────────────────────────

    private val attribute = Regex("""([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")

    private class Element(val name: String, val attributes: Map<String, String>, val beginUs: Long, val endUs: Long?)

    /**
     * A small reader for the part of TTML lyrics use — `p`, `span`, `br` and
     * their times — rather than an XML parser: nothing in the file is
     * fetched or expanded but the five named characters and numeric ones,
     * whatever its DOCTYPE asks.
     *
     * Times on a `p` add to any begin on its `body` or `div`, and word times
     * on spans to their `p`, as TTML says — except in Apple Music's files
     * (they declare Apple's `itunes` namespace), which write every time as
     * absolute. From other tools, spans whose times all fall within their
     * `p` read as absolute are taken as absolute too.
     */
    private fun readTtml(xml: String, newId: () -> String): Lyrics {
        val drafts = mutableListOf<Draft>()
        val stack = ArrayDeque<Element>()
        var frameRate = 30.0
        var tickRate = 1.0
        var paragraph: Element? = null
        var apple = false
        val pieces = mutableListOf<Pair<Long?, String>>() // (raw span begin, text)
        var i = 0
        var inHead = 0
        fun time(v: String?): Long? = v?.let { ttmlTimeUs(it, frameRate, tickRate) }
        while (i < xml.length) {
            val lt = xml.indexOf('<', i)
            val textEnd = if (lt < 0) xml.length else lt
            if (paragraph != null && textEnd > i) {
                val spanBegin = stack.lastOrNull { it.name == "span" && it.attributes["begin"] != null }?.attributes?.get("begin")
                pieces += time(spanBegin) to entities(xml.substring(i, textEnd))
            }
            if (lt < 0) break
            when {
                xml.startsWith("<!--", lt) -> i = xml.indexOf("-->", lt).let { if (it < 0) xml.length else it + 3 }
                xml.startsWith("<![CDATA[", lt) -> {
                    val close = xml.indexOf("]]>", lt).let { if (it < 0) xml.length else it }
                    if (paragraph != null) pieces += null to xml.substring(lt + 9, close)
                    i = close + 3
                }
                xml.startsWith("<?", lt) || xml.startsWith("<!", lt) -> i = xml.indexOf('>', lt).let { if (it < 0) xml.length else it + 1 }
                else -> {
                    val gt = xml.indexOf('>', lt)
                    if (gt < 0) break
                    val raw = xml.substring(lt + 1, gt)
                    i = gt + 1
                    val closing = raw.startsWith("/")
                    val selfClosing = raw.endsWith("/")
                    val body = raw.removePrefix("/").removeSuffix("/").trim()
                    val name = body.substringBefore(' ').substringBefore('\n').substringBefore('\t').substringAfter(':').lowercase(Locale.ROOT)
                    val attrs = attribute.findAll(body).associate { m ->
                        m.groupValues[1].substringAfter(':').lowercase(Locale.ROOT) to entities(m.groupValues[2].ifEmpty { m.groupValues[3] })
                    }
                    if (closing) {
                        if (name == "head") inHead = (inHead - 1).coerceAtLeast(0)
                        if (name == "p" && paragraph != null) {
                            drafts += ttmlLine(paragraph, pieces, apple)
                            paragraph = null
                            pieces.clear()
                        }
                        val at = stack.indexOfLast { it.name == name }
                        if (at >= 0) while (stack.size > at) stack.removeLast()
                        continue
                    }
                    if (name == "tt") {
                        attrs["framerate"]?.toDoubleOrNull()?.let { frameRate = it }
                        attrs["tickrate"]?.toDoubleOrNull()?.let { tickRate = it }
                        apple = body.contains("itunes", ignoreCase = true) || body.contains("music.apple.com")
                    }
                    if (name == "head") inHead++
                    if (name == "br" && paragraph != null) pieces += null to "\n"
                    val base = stack.lastOrNull()?.beginUs ?: 0L
                    val ownBegin = time(attrs["begin"])
                    val begin = when {
                        name == "span" || ownBegin == null -> base
                        apple -> ownBegin
                        else -> base + ownBegin
                    }
                    val end = time(attrs["end"])?.let { if (apple) it else base + it }
                        ?: time(attrs["dur"])?.let { begin + it }
                    val element = Element(name, attrs, begin, end)
                    if (name == "p" && inHead == 0) {
                        paragraph = element
                        pieces.clear()
                    }
                    if (!selfClosing) stack.addLast(element)
                }
            }
        }
        return Lyrics(lines = settle(drafts, newId))
    }

    private fun ttmlLine(p: Element, pieces: List<Pair<Long?, String>>, apple: Boolean): Draft {
        val start = p.beginUs
        val end = p.endUs
        val raws = pieces.mapNotNull { it.first }
        val absolute = apple || (end != null && raws.isNotEmpty() && raws.all { it >= start && it < end })
        // Whitespace in XML text runs together; a <br/> is a line break.
        val collapsed = pieces.map { (begin, s) -> begin to if (s == "\n") s else s.replace(Regex("""\s+"""), " ") }
        val words = mutableListOf<LyricWord>()
        var current: Long? = null
        for ((begin, s) in collapsed) {
            val at = begin?.let { if (absolute) it else start + it }
            if (at != null && at != current) {
                words += LyricWord(s, at)
                current = at
            } else if (words.isNotEmpty()) {
                words[words.lastIndex] = words.last().copy(text = words.last().text + s)
            } else {
                words += LyricWord(s, start)
            }
        }
        val text = words.joinToString("") { it.text }
        val trimmed = text.trim().replace(Regex(""" *\n *"""), "\n")
        val timed = raws.isNotEmpty() && text == trimmed
        val fixed = if (raws.isNotEmpty() && !timed) trimWords(words) else words
        val finalText = fixed.joinToString("") { it.text }
        return Draft(start, finalText.ifBlank { trimmed }, if (raws.isNotEmpty() && finalText == trimmed) fixed else emptyList(), end)
    }

    /** Words with the line's outer spaces dropped and empties removed. */
    private fun trimWords(words: List<LyricWord>): List<LyricWord> {
        val w = words.filter { it.text.isNotEmpty() }.toMutableList()
        while (w.isNotEmpty() && w.first().text.isBlank()) w.removeAt(0)
        while (w.isNotEmpty() && w.last().text.isBlank()) w.removeAt(w.lastIndex)
        if (w.isEmpty()) return w
        w[0] = w[0].copy(text = w[0].text.trimStart())
        w[w.lastIndex] = w.last().copy(text = w.last().text.trimEnd())
        return w
    }

    private val offsetTime = Regex("""^(\d+(?:\.\d+)?)(h|ms|m|s|f|t)$""")
    private val clockTime = Regex("""^(\d+):(\d{1,2}):(\d{1,2})(?:\.(\d+))?$""")
    private val clockFrames = Regex("""^(\d+):(\d{1,2}):(\d{1,2}):(\d+)(?:\.\d+)?$""")
    private val shortClock = Regex("""^(\d+):(\d{1,2})(?:\.(\d+))?$""")

    /** A TTML time: clock time (with or without frames), an offset with its unit, or Apple's m:ss.fff and bare seconds. */
    internal fun ttmlTimeUs(value: String, frameRate: Double, tickRate: Double): Long? {
        val v = value.trim()
        offsetTime.matchEntire(v)?.let { m ->
            val n = m.groupValues[1].toDouble()
            val seconds = when (m.groupValues[2]) {
                "h" -> n * 3600
                "m" -> n * 60
                "s" -> n
                "ms" -> n / 1000
                "f" -> n / frameRate
                else -> n / tickRate
            }
            return (seconds * 1_000_000).roundToLong()
        }
        clockFrames.matchEntire(v)?.let { m ->
            val (h, mm, ss, f) = m.destructured
            return ((h.toLong() * 60 + mm.toLong()) * 60 + ss.toLong()) * 1_000_000 + (f.toDouble() / frameRate * 1_000_000).roundToLong()
        }
        clockTime.matchEntire(v)?.let { m ->
            val (h, mm, ss, frac) = m.destructured
            return ((h.toLong() * 60 + mm.toLong()) * 60 + ss.toLong()) * 1_000_000 + fractionUs(frac)
        }
        shortClock.matchEntire(v)?.let { m ->
            val (mm, ss, frac) = m.destructured
            return (mm.toLong() * 60 + ss.toLong()) * 1_000_000 + fractionUs(frac)
        }
        return v.toDoubleOrNull()?.let { (it * 1_000_000).roundToLong() }
    }

    // ASS / SSA ────────────────────────────────────────────────────────

    private val karaokeTag = Regex("""\\[kK][fo]?(\d+)""")

    /**
     * Dialogue lines from the [Events] section, fields named by its Format
     * line. Override blocks are dropped; their \k, \K, \kf and \ko tags time
     * each syllable from the line's start, in hundredths of a second. \N is a
     * line break, \h a space. Comments are not lyrics.
     */
    private fun readAss(text: String, newId: () -> String): Lyrics {
        var format = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        val drafts = mutableListOf<Draft>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            val key = line.substringBefore(':').trim().lowercase(Locale.ROOT)
            val value = line.substringAfter(':', "").trim()
            when (key) {
                "format" -> format = value.split(',').map { it.trim().lowercase(Locale.ROOT) }
                "dialogue" -> {
                    val fields = value.split(',', limit = format.size)
                    if (fields.size < format.size) continue
                    fun field(name: String) = fields.getOrNull(format.indexOf(name))?.trim()
                    val start = field("start")?.let(::cueUs) ?: continue
                    val end = field("end")?.let(::cueUs) ?: continue
                    val body = fields.getOrNull(format.indexOf("text")) ?: continue
                    assDraft(body, start, end)?.let { drafts += it }
                }
            }
        }
        return Lyrics(lines = settle(drafts, newId))
    }

    private fun assDraft(body: String, start: Long, end: Long): Draft? {
        val words = mutableListOf<LyricWord>()
        var karaoke = false
        var elapsedUs = 0L
        var i = 0
        val plain = StringBuilder()
        fun add(s: String) {
            val text = s.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            if (text.isEmpty()) return
            plain.append(text)
            if (karaoke && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(text = words.last().text + text)
        }
        while (i < body.length) {
            val open = body.indexOf('{', i)
            if (open < 0) {
                add(body.substring(i))
                break
            }
            add(body.substring(i, open))
            val close = body.indexOf('}', open).let { if (it < 0) body.length - 1 else it }
            for (m in karaokeTag.findAll(body.substring(open, close + 1))) {
                karaoke = true
                words += LyricWord("", start + elapsedUs)
                elapsedUs += m.groupValues[1].toLong() * 10_000
            }
            i = close + 1
        }
        val text = plain.toString().trim()
        if (text.isEmpty() || end <= start) return null
        return Draft(start, text, if (karaoke) trimWords(words) else emptyList(), end)
    }

    // JSON ─────────────────────────────────────────────────────────────

    /**
     * Vizzy's lyrics JSON, a list of {"text", "start", "end"} in seconds —
     * or an object holding that list as "lines" or "lyrics". Lines may carry
     * "words": [{"text", "start"}], as this app writes them.
     */
    private fun readJson(text: String, newId: () -> String): Lyrics {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(text)
        val list = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["lines"] ?: root["lyrics"]) as? JsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        fun seconds(e: JsonElement?) = (e as? JsonPrimitive)?.doubleOrNull?.let { (it * 1_000_000).roundToLong() }
        val drafts = list.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val body = (o["text"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val start = seconds(o["start"]) ?: return@mapNotNull null
            val words = (o["words"] as? JsonArray)?.mapNotNull { w ->
                val wo = w as? JsonObject ?: return@mapNotNull null
                LyricWord(wo["text"]?.jsonPrimitive?.content ?: return@mapNotNull null, seconds(wo["start"]) ?: return@mapNotNull null)
            }.orEmpty()
            Draft(start.coerceAtLeast(0), body.trim(), words, seconds(o["end"]))
        }
        return Lyrics(lines = settle(drafts, newId))
    }

    // ── Writing ─────────────────────────────────────────────────────────

    /** [lyrics] as [format]; only timed lines, in time order, except as plain text. */
    fun write(lyrics: Lyrics, format: LyricFormat): String {
        val timed = lyrics.lines.filter { it.synced && it.text.isNotBlank() }.sortedBy { it.startUs }
        return when (format) {
            LyricFormat.LRC -> lrc(lyrics, timed, words = false)
            LyricFormat.ENHANCED_LRC -> lrc(lyrics, timed, words = true)
            LyricFormat.SRT -> timed.mapIndexed { i, l ->
                "${i + 1}\n${cueTime(l.startUs, ',')} --> ${cueTime(l.endUs, ',')}\n${l.text}\n"
            }.joinToString("\n")
            LyricFormat.VTT -> "WEBVTT\n\n" + timed.joinToString("\n") { l ->
                val body = if (l.wordsFit) {
                    l.words.mapIndexed { i, w -> if (i == 0) w.text else "<${cueTime(w.startUs, '.')}>${w.text}" }.joinToString("")
                } else {
                    l.text
                }
                "${cueTime(l.startUs, '.')} --> ${cueTime(l.endUs, '.')}\n$body\n"
            }
            LyricFormat.JSON -> buildJsonArray {
                for (l in timed) addJsonObject {
                    put("text", l.text)
                    put("start", l.startUs / 1_000_000.0)
                    put("end", l.endUs / 1_000_000.0)
                    if (l.wordsFit) putJsonArray("words") {
                        for (w in l.words) addJsonObject {
                            put("text", w.text)
                            put("start", w.startUs / 1_000_000.0)
                        }
                    }
                }
            }.toString()
            LyricFormat.TEXT -> lyrics.lines.joinToString("\n") { it.text } + "\n"
            LyricFormat.TTML, LyricFormat.ASS -> throw IllegalArgumentException("$format is read, not written")
        }
    }

    /**
     * LRC: tags, then each line at its start. LRC has no end times, so a line
     * followed by silence (or the last) is closed with an empty stamp where
     * it ends, as LRC players read a break. Line breaks inside a line become
     * spaces. With [words], word-timed lines get A2 word stamps.
     */
    private fun lrc(lyrics: Lyrics, timed: List<LyricLine>, words: Boolean): String = buildString {
        if (lyrics.title.isNotBlank()) append("[ti:${lyrics.title.trim()}]\n")
        if (lyrics.artist.isNotBlank()) append("[ar:${lyrics.artist.trim()}]\n")
        if (lyrics.album.isNotBlank()) append("[al:${lyrics.album.trim()}]\n")
        timed.forEachIndexed { i, l ->
            val body = if (words && l.wordsFit) {
                l.words.joinToString("") { "<${lrcTime(it.startUs)}>${it.text}" } + "<${lrcTime(l.endUs)}>"
            } else {
                l.text
            }
            append('[').append(lrcTime(l.startUs)).append(']').append(body.replace('\n', ' ')).append('\n')
            val next = timed.getOrNull(i + 1)?.startUs
            if (next == null || next - l.endUs >= LRC_BREAK_US) append('[').append(lrcTime(l.endUs)).append("]\n")
        }
    }

    /** A silence shorter than this between two lines is not written as a break. */
    private const val LRC_BREAK_US = 200_000L

    private fun lrcTime(us: Long): String {
        val cs = (us.coerceAtLeast(0) + 5_000) / 10_000
        return String.format(Locale.ROOT, "%02d:%02d.%02d", cs / 6000, cs / 100 % 60, cs % 100)
    }

    private fun cueTime(us: Long, separator: Char): String {
        val ms = (us.coerceAtLeast(0) + 500) / 1000
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, separator, ms % 1000)
    }
}
