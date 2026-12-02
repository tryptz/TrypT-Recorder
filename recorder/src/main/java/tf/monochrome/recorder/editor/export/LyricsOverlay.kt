@file:OptIn(UnstableApi::class)

package tf.monochrome.recorder.editor.export

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.StyleSpan
import android.text.style.UpdateAppearance
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextOverlay
import tf.monochrome.recorder.editor.model.LyricAnimation
import tf.monochrome.recorder.editor.model.LyricOutline

/**
 * The lyrics over the video: the line being sung ([next] false), or the one
 * after it, smaller and dimmed below ([next] true). [LyricsTiming] says
 * which line shows and how; this lays it out and draws it.
 *
 * Media3 lays text out again only when it is handed a different one, so a
 * line's text is built once for each thing that changes how it looks — a
 * karaoke word lighting up, a typewriter letter appearing — and handed over
 * as the same object until then. Fades, slides and pops are only overlay
 * settings: they cost nothing to change on every frame.
 *
 * Long lines are broken to fit 90 % of the frame's width ([LyricsLayout]),
 * measured with the same size and style Media3 lays them out in.
 */
class LyricsOverlay(
    private val lyrics: PlannedLyrics,
    private val lines: List<PlannedLyricLine>,
    private val next: Boolean,
) : TextOverlay() {
    init {
        require(lines.isNotEmpty())
    }

    private val typefaceStyle = when {
        lyrics.bold && lyrics.italic -> Typeface.BOLD_ITALIC
        lyrics.bold -> Typeface.BOLD
        lyrics.italic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TEXT_PX
        typeface = Typeface.create(Typeface.DEFAULT, typefaceStyle)
    }
    private var frameHeight = 1f
    private var wrapped: List<String> = lines.map { it.text }
    private var lineScale = FloatArray(lines.size) { lyrics.scale }
    private var heightPx = FloatArray(lines.size) { TEXT_PX }

    // The text last handed to Media3, and what it shows.
    private var shownKey = Long.MIN_VALUE
    private var shown: SpannableString? = null

    override fun configure(videoSize: Size) {
        super.configure(videoSize)
        frameHeight = videoSize.height.toFloat().coerceAtLeast(1f)
        // Room for the text, in pixels of the 100-pixel text it is laid out in.
        val room = WIDTH_SHARE * videoSize.width / (lyrics.scale * (if (next) NEXT_SCALE else 1f)).coerceAtLeast(0.01f)
        val measure: (String) -> Float = { paint.measureText(it) }
        wrapped = lines.map { LyricsLayout.wrap(it.text, room, measure) }
        lineScale = FloatArray(lines.size) { lyrics.scale * LyricsLayout.fit(wrapped[it], room, measure) }
        val lineHeight = paint.fontSpacing
        heightPx = FloatArray(lines.size) { wrapped[it].count { c -> c == '\n' }.plus(1) * lineHeight + 2 * pad() }
        shownKey = Long.MIN_VALUE
    }

    /** The line this overlay holds at [timeUs], and whether it is to be seen. */
    private fun lineAt(timeUs: Long): Pair<Int, Boolean> {
        val showing = LyricsTiming.showing(lines, timeUs)
        if (!next) return if (showing >= 0) showing to true else LyricsTiming.held(lines, timeUs) to false
        val after = showing + 1
        return if (showing >= 0 && after < lines.size) after to true else LyricsTiming.held(lines, timeUs).coerceAtMost(lines.lastIndex) to false
    }

    override fun getText(presentationTimeUs: Long): SpannableString {
        val (i, seen) = lineAt(presentationTimeUs)
        val line = lines[i]
        val sung = if (!next && seen && lyrics.karaoke) LyricsTiming.sung(line, presentationTimeUs) else 0
        val typed = if (!next && seen && lyrics.animation == LyricAnimation.TYPEWRITER) LyricsTiming.typed(line, presentationTimeUs) else line.text.length
        val key = (i.toLong() shl 40) or (sung.toLong() shl 20) or typed.toLong()
        shown?.let { if (key == shownKey) return it }
        return styled(i, sung, typed).also {
            shown = it
            shownKey = key
        }
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val (i, seen) = lineAt(presentationTimeUs)
        val centreY = 1f - 2f * lyrics.y
        if (!next) {
            val look = if (seen) LyricsTiming.look(lines[i], presentationTimeUs, lyrics.animation) else LyricsTiming.Look(0f)
            return StaticOverlaySettings.Builder()
                .setAlphaScale(look.alpha)
                .setScale(lineScale[i] * look.scale, lineScale[i] * look.scale)
                .setBackgroundFrameAnchor(0f, centreY - 2f * look.rise)
                .setOverlayFrameAnchor(0f, 0f)
                .build()
        }
        // Just under the line being sung, as dim as that line is faint.
        val current = LyricsTiming.showing(lines, presentationTimeUs)
        val look = if (seen && current >= 0) LyricsTiming.look(lines[current], presentationTimeUs, lyrics.animation) else LyricsTiming.Look(0f)
        val below = if (current >= 0) heightPx[current] * lineScale[current] / frameHeight else 0f
        val scale = lineScale[i] * NEXT_SCALE
        return StaticOverlaySettings.Builder()
            .setAlphaScale(look.alpha * NEXT_ALPHA)
            .setScale(scale, scale)
            .setBackgroundFrameAnchor(0f, centreY - below - NEXT_GAP)
            .setOverlayFrameAnchor(0f, 1f)
            .build()
    }

    /** Glow and shadow reach past the letters; the text is padded so they are not cut off at its edge. */
    private fun pad(): Float = if (lyrics.outline == LyricOutline.NONE) 0f else lyrics.glowPx + 2f

    /**
     * Line [i] as drawn with [sung] words lit and [typed] characters shown.
     * Every line of it gets a space either side — room for the glow, or
     * the box — so a character at `c` in the plan is at [at] (c) here.
     */
    private fun styled(i: Int, sung: Int, typed: Int): SpannableString {
        val plain = wrapped[i]
        val padded = " " + plain.replace("\n", " \n ") + " "
        fun at(c: Int) = c + 1 + 2 * plain.substring(0, c.coerceIn(0, plain.length)).count { it == '\n' }
        val s = SpannableString(padded)
        val all = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        val lit = if (sung > 0) lines[i].wordEnds.getOrElse(sung - 1) { plain.length } else 0
        val litEnd = at(lit)
        s.setSpan(ForegroundColorSpan(lyrics.color), 0, s.length, all)
        if (lit > 0) s.setSpan(ForegroundColorSpan(lyrics.highlight), 0, litEnd, all)
        if (typed < plain.length) s.setSpan(ForegroundColorSpan(Color.TRANSPARENT), at(typed), s.length, all)
        if (typefaceStyle != Typeface.NORMAL) s.setSpan(StyleSpan(typefaceStyle), 0, s.length, all)
        when (lyrics.outline) {
            LyricOutline.NONE -> Unit
            LyricOutline.BOX -> s.setSpan(BackgroundColorSpan(Color.argb(150, 0, 0, 0)), 0, s.length, all)
            LyricOutline.SHADOW -> s.setSpan(Shadow(lyrics.glowPx * 0.6f, 3f, 3f, Color.BLACK), 0, s.length, all)
            LyricOutline.GLOW -> {
                // An opaque glow fades with its letters: a hidden typewriter letter leaves none.
                s.setSpan(Shadow(lyrics.glowPx, 0f, 0f, opaque(lyrics.color)), litEnd, s.length, all)
                if (lit > 0) s.setSpan(Shadow(lyrics.glowPx, 0f, 0f, opaque(lyrics.highlight)), 0, litEnd, all)
            }
        }
        val pad = pad()
        if (pad > 0f) s.setSpan(Pad(pad.toInt()), 0, s.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        return s
    }

    private fun opaque(color: Int) = color or (0xFF shl 24)

    /** A glow or a drop shadow behind the letters. */
    private class Shadow(private val radius: Float, private val dx: Float, private val dy: Float, private val color: Int) :
        CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.setShadowLayer(radius, dx, dy, color)
        }
    }

    /** Room above the first line and below the last, so the glow is not cut off there either. */
    private class Pad(private val px: Int) : LineHeightSpan {
        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
            if (start == 0) {
                fm.ascent -= px
                fm.top -= px
            }
            if (end == text.length) {
                fm.descent += px
                fm.bottom += px
            }
        }
    }

    companion object {
        /** The size Media3's text overlay lays text out at. */
        const val TEXT_PX = 100f
        /** A lyric may be as wide as this share of the frame. */
        const val WIDTH_SHARE = 0.9f
        const val NEXT_SCALE = 0.7f
        const val NEXT_ALPHA = 0.5f
        /** Between the line and the next, in normalised device coordinates (2 is the frame's height). */
        const val NEXT_GAP = 0.02f

        /** The overlays for the lines that can show between [fromUs] and [toUs]; none where none can. */
        fun forRange(lyrics: PlannedLyrics, fromUs: Long, toUs: Long): List<LyricsOverlay> {
            val lines = lyrics.lines.filter { it.startUs < toUs && it.endUs > fromUs }
            if (lines.isEmpty()) return emptyList()
            // The next line comes from the whole song: the last line of one clip leads into the next clip's first.
            val withNext = if (!lyrics.showNext) lines else {
                val lastIndex = lyrics.lines.indexOf(lines.last())
                lines + listOfNotNull(lyrics.lines.getOrNull(lastIndex + 1))
            }
            return listOfNotNull(
                LyricsOverlay(lyrics, lines, next = false),
                if (lyrics.showNext && withNext.size > 1) LyricsOverlay(lyrics, withNext, next = true) else null,
            )
        }
    }
}
