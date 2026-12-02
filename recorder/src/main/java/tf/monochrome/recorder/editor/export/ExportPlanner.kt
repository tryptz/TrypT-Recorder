package tf.monochrome.recorder.editor.export

import kotlinx.serialization.Serializable

import tf.monochrome.recorder.editor.model.AudioClip
import tf.monochrome.recorder.editor.model.AudioRole
import tf.monochrome.recorder.editor.model.Mixer
import tf.monochrome.recorder.editor.model.activeAngle
import tf.monochrome.recorder.editor.model.AudioKind
import tf.monochrome.recorder.editor.model.CanvasSettings
import tf.monochrome.recorder.editor.model.AspectPreset
import tf.monochrome.recorder.editor.model.ClipPicture
import tf.monochrome.recorder.editor.model.ClipTiming
import tf.monochrome.recorder.editor.model.SpeedKey
import tf.monochrome.recorder.editor.model.OverlayClip
import tf.monochrome.recorder.editor.model.Filter
import tf.monochrome.recorder.editor.model.MediaRef
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.TextPosition
import tf.monochrome.recorder.editor.model.TimelineRate
import tf.monochrome.recorder.editor.model.assignLanes
import tf.monochrome.recorder.editor.model.durationUs
import tf.monochrome.recorder.media.VideoCodec
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What comes out of an export. VIDEO_ONLY and AUDIO_ONLY are the "separate
 * video and sound" exports.
 */
enum class ExportMode(val picture: Boolean, val sound: Boolean) {
    /** Picture and every sound, mixed. */
    VIDEO(picture = true, sound = true),
    /** Picture only — a silent MP4. */
    VIDEO_ONLY(picture = true, sound = false),
    /** Sound only — the mixed soundtrack as an M4A. */
    AUDIO_ONLY(picture = false, sound = true),
    /** Picture only, as a looping animated GIF. */
    GIF(picture = true, sound = false),
}

enum class ExportResolution(val shortSide: Int?) { ORIGINAL(null), P1080(1080), P720(720), P480(480) }

enum class ExportQuality(val bitsPerPixel: Double) { LOW(0.04), STANDARD(0.07), HIGH(0.12) }

/** A GIF's short side. Never more than the source's: upscaling only makes a GIF bigger. */
enum class GifSize(val shortSide: Int) { SMALL(320), MEDIUM(480), LARGE(640) }

/**
 * GIF frame rates. A GIF times its frames in hundredths of a second, and
 * browsers slow anything under two of those down, so the choices stop at 25.
 */
enum class GifFrameRate(val fps: Int) { FPS_10(10), FPS_15(15), FPS_20(20), FPS_25(25) }

@Serializable
data class ExportSettings(
    val mode: ExportMode = ExportMode.VIDEO,
    val resolution: ExportResolution = ExportResolution.ORIGINAL,
    val quality: ExportQuality = ExportQuality.STANDARD,
    val gifSize: GifSize = GifSize.MEDIUM,
    val gifFrameRate: GifFrameRate = GifFrameRate.FPS_15,
    val burnCaptions: Boolean = true,
    val aspectOverride: AspectPreset? = null,
    /** Frames per second of an exported video; null keeps every source frame at its own time. */
    val frameRate: TimelineRate? = null,
    /** With a [frameRate]: make the frames between source frames from their motion, rather than repeat the nearest. */
    val opticalFlow: Boolean = true,
    /** The picture's codec. A GIF's intermediate video is always H.264. */
    val videoCodec: VideoCodec = VideoCodec.H264,
)

/** A video export at a fixed [numerator] / [denominator] frames a second; see [FrameRetimer]. */
data class PlannedFrameRate(val numerator: Int, val denominator: Int, val opticalFlow: Boolean) {
    val fps: Float get() = numerator.toFloat() / denominator
}

/** One piece of media in a sequence, already in Media3's terms. */
data class PlannedMedia(
    val uri: String,
    val sourceDurationUs: Long,
    val clipStartUs: Long,
    val clipEndUs: Long,
    val speed: Float,
    val removeAudio: Boolean,
    val removeVideo: Boolean,
    /** Linear gain, 0..2. */
    val gain: Float,
    /** Item-local, after speed. */
    val fadeInUs: Long,
    val fadeOutUs: Long,
    /** Where this item lands on the output timeline, and for how long. */
    val timelineStartUs: Long,
    val durationUs: Long,
    val picture: ClipPicture = ClipPicture(),
    val speedKeys: List<SpeedKey> = emptyList(),
    /** Source time of the clip's original angle at the beginning of this item. */
    val pictureSourceStartUs: Long = clipStartUs,
    val role: AudioRole = AudioRole.DEVICE,
    /** A still picture's type, shown for [durationUs] at [stillFps] frames a second; null for video. */
    val stillMime: String? = null,
    val stillFps: Int = 0,
) {
    val timing by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ClipTiming(pictureSourceStartUs, pictureSourceStartUs + clipEndUs - clipStartUs, speed, speedKeys)
    }
}

sealed interface Segment {
    val durationUs: Long

    data class Media(val media: PlannedMedia) : Segment {
        override val durationUs: Long get() = media.durationUs
    }

    data class Gap(override val durationUs: Long) : Segment
}

data class PlannedText(
    val text: String,
    val startUs: Long,
    val endUs: Long,
    val position: TextPosition,
    /** Overlay scale relative to Media3's 100 px text. */
    val scale: Float,
    val color: Int,
    val background: Boolean,
)

/** Everything about the picture that is the same for every clip. */
data class PlannedVisuals(
    val width: Int,
    val height: Int,
    val fill: Boolean,
    val canvas: CanvasSettings,
    val filter: Filter,
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val totalUs: Long,
    val texts: List<PlannedText>,
    /** Film grain, or null for none; see [Grain]. */
    val grain: PlannedGrain? = null,
    /** The music visualizer, or null for none; see [Visualizers]. */
    val visualizer: PlannedVisualizer? = null,
    /** The song's lyrics, or null for none; see [LyricsPlanner]. */
    val lyrics: PlannedLyrics? = null,
)

data class ExportPlan(
    val mode: ExportMode,
    /** The main track: the clips in order (gaps only in an audio-only export). */
    val primary: List<Segment>,
    val primaryHasVideo: Boolean,
    val primaryHasAudio: Boolean,
    /** Free-placed audio, packed into non-overlapping lanes, each led by a gap. */
    val lanes: List<List<Segment>>,
    /** Null for an audio-only export. */
    val visuals: PlannedVisuals?,
    val durationUs: Long,
    val videoBitrate: Int,
    val audioBitrate: Int,
    /** Frames per second of the GIF made from the rendered video; null unless [mode] is GIF. */
    val gifFrameRate: Int? = null,
    /** The chosen frame rate of a video export; null keeps the source's frames. Never set for a GIF. */
    val frameRate: PlannedFrameRate? = null,
    val overlays: List<OverlayClip> = emptyList(),
    val mixer: Mixer? = null,
    /**
     * Asked of Media3, which writes the next one down ([VideoCodec.fallbacks])
     * if the phone has no encoder for it. Irrelevant to a sound-only export.
     */
    val videoCodec: VideoCodec = VideoCodec.H264,
) {
    val hasAudio: Boolean get() = primaryHasAudio || lanes.isNotEmpty()
}

sealed interface PlanResult {
    data class Ok(val plan: ExportPlan) : PlanResult
    data class Nothing(val reason: Reason) : PlanResult

    enum class Reason { NO_CLIPS, NO_AUDIO }
}

/**
 * Turns a [Project] into an [ExportPlan]. Pure, so every rule below is
 * covered by JVM tests; [CompositionFactory] maps the plan onto Media3.
 *
 * The rules that matter:
 *  - A clip whose sound is detached, muted, or excluded by the mode has its
 *    audio *removed*; Media3 fills the main track with silence for it, so
 *    later clips' sound stays in sync. A clip is never stripped of both.
 *  - Free audio is packed into lanes ([assignLanes]); gaps put each piece at
 *    its time. Anything past the end of the video is cut off there.
 *  - In an audio-only export the main track keeps its timing too: a clip with
 *    no sound to give becomes a gap of the same length.
 *  - A GIF is planned as a silent video at the GIF's size, rendered with
 *    every frame and plenty of bits: it is only the source the GIF's frames
 *    are taken from, at its own frame rate, by GifTranscoder.
 *  - A video keeps every source frame unless a frame rate is chosen; then it
 *    carries exactly that many a second ([FrameRetimer]) and its bitrate is
 *    sized for them. A GIF never takes the video frame rate: it has its own.
 */
object ExportPlanner {
    /** Gaps shorter than this are rounding noise and are dropped. */
    private const val MIN_GAP_US = 1_000L
    private const val MIN_PIECE_US = 10_000L
    /** Common hardware encoders top out here. */
    private const val MAX_LONG_SIDE = 3840
    /** Frame rate assumed for a clip whose rate could not be read. */
    private const val NOMINAL_FPS = 60f
    private const val MAX_FPS = 240f

    /** AAC for every export, matching the recorder's 320 kbps. Media3's own default is 128. */
    const val AUDIO_BITRATE = 320_000

    fun plan(project: Project, settings: ExportSettings, retainMutedInputs: Boolean = false): PlanResult {
        if (project.clips.isEmpty()) return PlanResult.Nothing(PlanResult.Reason.NO_CLIPS)
        val total = project.durationUs
        val mode = settings.mode
        val keepClipAudio = mode.sound

        var cursor = 0L
        val angleAudio = mutableListOf<AudioClip>()
        // A picture has no frames of its own: it is drawn as often as the video needs them.
        val stillFps = when {
            mode == ExportMode.GIF -> settings.gifFrameRate.fps
            settings.frameRate != null -> ceil(settings.frameRate.numerator.toDouble() / settings.frameRate.denominator).toInt()
            else -> MediaRef.STILL_FPS.toInt()
        }
        val primary = project.clips.map { c ->
            val start = cursor
            cursor += c.durationUs
            val angle = c.activeAngle.takeIf { mode.picture }
            val audible = keepClipAudio && c.contributesAudio && c.volume > 0f &&
                (retainMutedInputs || project.mixer.isRouted(c.role))
            val withSound = audible && angle == null
            if (angle != null && audible) {
                angleAudio += AudioClip(
                    id = c.id, source = c.source, trimStartUs = c.trimStartUs, trimEndUs = c.trimEndUs,
                    startUs = start, volume = c.volume, speed = c.speed, speedKeys = c.speedKeys,
                    kind = AudioKind.DETACHED, role = c.role,
                )
            }
            val pictureSource = angle?.source ?: c.source
            val offset = angle?.offsetUs ?: 0
            if (mode == ExportMode.AUDIO_ONLY && !withSound) {
                Segment.Gap(c.durationUs)
            } else if (pictureSource.isStill) {
                // Shown from its start, at normal speed, for exactly the clip's length on the timeline.
                Segment.Media(
                    PlannedMedia(
                        uri = pictureSource.uri,
                        sourceDurationUs = c.durationUs,
                        clipStartUs = 0,
                        clipEndUs = c.durationUs,
                        speed = 1f,
                        removeAudio = true,
                        removeVideo = false,
                        gain = 1f,
                        role = c.role,
                        fadeInUs = 0,
                        fadeOutUs = 0,
                        timelineStartUs = start,
                        durationUs = c.durationUs,
                        picture = if (mode.picture) c.picture else ClipPicture(),
                        stillMime = pictureSource.stillMime,
                        stillFps = stillFps,
                    ),
                )
            } else {
                Segment.Media(
                    PlannedMedia(
                        uri = pictureSource.uri,
                        sourceDurationUs = pictureSource.durationUs,
                        clipStartUs = c.trimStartUs + offset,
                        clipEndUs = c.trimEndUs + offset,
                        pictureSourceStartUs = c.trimStartUs,
                        speed = c.speed,
                        speedKeys = c.speedKeys,
                        removeAudio = pictureSource.hasAudio && !withSound,
                        removeVideo = mode == ExportMode.AUDIO_ONLY,
                        gain = if (withSound) c.volume else 1f,
                        role = c.role,
                        fadeInUs = 0,
                        fadeOutUs = 0,
                        timelineStartUs = start,
                        durationUs = c.durationUs,
                        picture = if (mode.picture) c.picture else ClipPicture(),
                    ),
                )
            }
        }
        val primaryHasAudio = keepClipAudio && project.clips.any {
            it.contributesAudio && it.volume > 0f && (retainMutedInputs || project.mixer.isRouted(it.role)) &&
                (!mode.picture || it.activeAngle == null)
        }
        val lanes = if (keepClipAudio) {
            lanes(project.audio + angleAudio, total, project.mixer, retainMutedInputs)
        } else {
            emptyList()
        }

        if (mode == ExportMode.AUDIO_ONLY) {
            if (!primaryHasAudio && lanes.isEmpty()) return PlanResult.Nothing(PlanResult.Reason.NO_AUDIO)
            return PlanResult.Ok(
                ExportPlan(
                    mode = mode,
                    // A main track of nothing but gaps adds nothing; the lanes carry their own timing.
                    primary = if (primaryHasAudio) primary else emptyList(),
                    primaryHasVideo = false,
                    primaryHasAudio = primaryHasAudio,
                    lanes = lanes,
                    visuals = null,
                    durationUs = total,
                    videoBitrate = 0,
                    audioBitrate = AUDIO_BITRATE,
                    mixer = project.mixer,
                ),
            )
        }

        val gif = mode == ExportMode.GIF
        // A GIF's video is decoded straight back into the GIF: a smaller file
        // gains nothing there, and H.264 decodes fastest on every phone.
        val codec = if (gif) VideoCodec.H264 else settings.videoCodec
        val frameRate = settings.frameRate?.takeUnless { gif }
            ?.let { PlannedFrameRate(it.numerator, it.denominator, settings.opticalFlow) }
        val first = project.clips.first().source
        val canvas = settings.aspectOverride?.let { project.canvas.copy(aspect = it) } ?: project.canvas
        val (w, h) = if (gif) {
            canvasSize(first.width, first.height, canvas, settings.gifSize.shortSide, upscale = false)
        } else {
            canvasSize(first.width, first.height, canvas, settings.resolution)
        }
        val visuals = PlannedVisuals(
            width = w,
            height = h,
            fill = canvas.fill,
            canvas = canvas,
            filter = project.look.filter,
            brightness = project.look.brightness,
            contrast = project.look.contrast,
            saturation = project.look.saturation,
            fadeInUs = project.look.fadeInUs.coerceIn(0, total / 2),
            fadeOutUs = project.look.fadeOutUs.coerceIn(0, total / 2),
            totalUs = total,
            grain = Grain.plan(project.look),
            visualizer = Visualizers.plan(project.visualizer),
            lyrics = LyricsPlanner.plan(project.lyrics, total, w, h),
            texts = project.texts.filter { settings.burnCaptions || !it.caption }.mapNotNull { t ->
                val s = t.startUs.coerceIn(0, total)
                val e = t.endUs.coerceIn(0, total)
                if (t.text.isBlank() || e - s <= 0) null
                else PlannedText(
                    text = t.text,
                    startUs = s,
                    endUs = e,
                    position = t.position,
                    scale = t.size.scale * min(w, h) / 1080f,
                    color = t.color.toInt(),
                    background = t.background,
                )
            },
        )
        return PlanResult.Ok(
            ExportPlan(
                mode = mode,
                primary = primary,
                primaryHasVideo = true,
                primaryHasAudio = primaryHasAudio,
                lanes = lanes,
                visuals = visuals,
                durationUs = total,
                // A GIF's source is rendered as well as it can be: the palette is the only loss it should see.
                videoBitrate = bitrate(
                    w, h, if (gif) ExportQuality.HIGH else settings.quality,
                    frameRate?.fps ?: outputFrameRate(project),
                    codec,
                ),
                audioBitrate = AUDIO_BITRATE,
                gifFrameRate = if (gif) settings.gifFrameRate.fps else null,
                frameRate = frameRate,
                overlays = visibleOverlays(project.overlays, total),
                mixer = project.mixer.takeIf { keepClipAudio && (primaryHasAudio || lanes.isNotEmpty()) },
                videoCodec = codec,
            ),
        )
    }

    fun visibleOverlays(overlays: List<OverlayClip>, durationUs: Long): List<OverlayClip> =
        overlays.mapNotNull { clip ->
            val length = minOf(clip.durationUs, durationUs - clip.startUs)
            if (length <= 0) null else clip.copy(trimEndUs = clip.trimStartUs + length)
        }

    /** Free audio, cut off at [limitUs] and packed into gap-led lanes. */
    fun lanes(
        pieces: List<AudioClip>,
        limitUs: Long,
        mixer: Mixer = Mixer(),
        retainMutedInputs: Boolean = false,
    ): List<List<Segment>> {
        val usable = pieces.mapNotNull { clampTo(it, limitUs) }
            .filter { it.volume > 0f && (retainMutedInputs || mixer.isRouted(it.audioRole)) }
        return assignLanes(usable).map { lane ->
            val out = mutableListOf<Segment>()
            var cursor = 0L
            for (a in lane) {
                val gap = a.startUs - cursor
                if (gap >= MIN_GAP_US) out += Segment.Gap(gap)
                out += Segment.Media(
                    PlannedMedia(
                        uri = a.source.uri,
                        sourceDurationUs = a.source.durationUs,
                        clipStartUs = a.trimStartUs,
                        clipEndUs = a.trimEndUs,
                        speed = a.speed,
                        speedKeys = a.speedKeys,
                        removeAudio = false,
                        removeVideo = a.source.hasVideo,
                        gain = a.volume,
                        role = a.audioRole,
                        fadeInUs = a.fadeInUs,
                        fadeOutUs = a.fadeOutUs,
                        timelineStartUs = a.startUs,
                        durationUs = a.durationUs,
                    ),
                )
                cursor = a.startUs + a.durationUs
            }
            out
        }
    }

    private fun clampTo(a: AudioClip, limitUs: Long): AudioClip? {
        if (a.startUs >= limitUs) return null
        if (a.endUs <= limitUs) return a
        val keepUs = limitUs - a.startUs
        if (keepUs < MIN_PIECE_US) return null
        val trimmed = a.copy(trimEndUs = a.timing.sourceAt(keepUs))
        val half = trimmed.durationUs / 2
        return trimmed.copy(fadeInUs = a.fadeInUs.coerceAtMost(half), fadeOutUs = a.fadeOutUs.coerceAtMost(half))
    }

    /**
     * Output frame size. Starts from the first clip as it will look after
     * crop and rotation, takes the chosen aspect (or keeps that one), and
     * sets the short side from the chosen resolution (or keeps the source's).
     */
    fun canvasSize(sourceW: Int, sourceH: Int, canvas: CanvasSettings, resolution: ExportResolution): Pair<Int, Int> =
        canvasSize(sourceW, sourceH, canvas, resolution.shortSide, upscale = true)

    /**
     * The same, for a short side of [shortSide] pixels (null keeps the
     * source's). Without [upscale] the short side never exceeds the source's.
     */
    fun canvasSize(sourceW: Int, sourceH: Int, canvas: CanvasSettings, shortSide: Int?, upscale: Boolean): Pair<Int, Int> {
        val w0 = if (sourceW > 0) sourceW else 1920
        val h0 = if (sourceH > 0) sourceH else 1080
        val crop = canvas.crop
        var bw = w0 * (1f - crop.left - crop.right)
        var bh = h0 * (1f - crop.top - crop.bottom)
        if (canvas.rotation % 180 != 0) bw = bh.also { bh = bw }

        val aspect = canvas.aspect.ratio ?: (bw / bh)
        val sourceShort = min(bw, bh)
        val short = shortSide?.toFloat()?.let { if (upscale) it else min(it, sourceShort) } ?: sourceShort
        var w = if (aspect >= 1f) short * aspect else short
        var h = if (aspect >= 1f) short else short / aspect
        val long = max(w, h)
        if (long > MAX_LONG_SIDE) {
            val k = MAX_LONG_SIDE / long
            w *= k
            h *= k
        }
        return even(w) to even(h)
    }

    private fun even(v: Float): Int = max(2, (v.roundToInt() / 2) * 2)

    /**
     * [texts] sorted into overlays. Each inner list is titles that never
     * share a moment, in time order: one overlay draws them all, showing
     * whichever is due ([slotIndexAt]), so a run of captions is one overlay
     * and not one each. Titles that do share a moment are in different lists
     * and keep their order: one listed later is in a later list, and is
     * still drawn over the earlier.
     *
     * Only titles that can show between [fromUs] and [toUs] are taken, so a
     * clip carries the titles over it rather than every title in the project
     * — and none at all, and no overlay pass, where it has none.
     */
    fun textSlots(texts: List<PlannedText>, fromUs: Long = Long.MIN_VALUE, toUs: Long = Long.MAX_VALUE): List<List<PlannedText>> {
        val shown = texts.filter { it.startUs < toUs && it.endUs > fromUs }
        val slots = mutableListOf<MutableList<PlannedText>>()
        val slotOf = IntArray(shown.size)
        for (i in shown.indices) {
            val title = shown[i]
            // One above every earlier-listed title it shares a moment with.
            // Nothing already there can meet it: that would be such a title.
            var slot = 0
            for (j in 0 until i) if (meet(shown[j], title)) slot = max(slot, slotOf[j] + 1)
            if (slot == slots.size) slots += mutableListOf<PlannedText>()
            slots[slot] += title
            slotOf[i] = slot
        }
        return slots.map { slot -> slot.sortedBy { it.startUs } }
    }

    /** On screen at a same moment; a title that ends as another begins is not. */
    private fun meet(a: PlannedText, b: PlannedText) = a.startUs < b.endUs && b.startUs < a.endUs

    /**
     * Which of one overlay's titles to hold at [timeUs], given their start
     * times in order: the last that has begun, or the first while none has.
     * Between two titles that is the one just over, kept unseen until the
     * next begins.
     */
    fun slotIndexAt(starts: LongArray, timeUs: Long): Int {
        var low = 0
        var high = starts.size - 1
        var found = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= timeUs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }

    /**
     * Frames per second the export will carry when no frame rate is chosen:
     * Transformer keeps every source frame, so it is the fastest clip's rate
     * times its speed (a 165 fps clip at 2× arrives at 330, held here to
     * [MAX_FPS]).
     */
    fun outputFrameRate(project: Project): Float =
        project.clips.maxOfOrNull { c -> (if (c.source.frameRate > 0f) c.source.frameRate else NOMINAL_FPS) * c.timing.peakRate }
            ?.coerceIn(24f, MAX_FPS) ?: NOMINAL_FPS

    /**
     * Sized for the frame rate actually exported, so a 165 fps recording keeps
     * the bits it needs; H.265 and AV1 get their share ([VideoCodec.bitrateFactor]).
     */
    fun bitrate(w: Int, h: Int, quality: ExportQuality, fps: Float, codec: VideoCodec = VideoCodec.H264): Int =
        (w.toLong() * h * fps * quality.bitsPerPixel * codec.bitrateFactor).toLong().coerceIn(1_000_000L, 50_000_000L).toInt()

    /** One 16-bit sample times [gain], saturating rather than wrapping. */
    fun scaleSample(sample: Short, gain: Float): Short =
        (sample * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    /** Linear fade gain at [posUs] of something [durUs] long. Shared by the video fades and the audio envelopes. */
    fun fadeGain(posUs: Long, durUs: Long, fadeInUs: Long, fadeOutUs: Long): Float {
        var g = 1f
        if (fadeInUs > 0 && posUs < fadeInUs) g = min(g, posUs.coerceAtLeast(0).toFloat() / fadeInUs)
        val fromEnd = durUs - posUs
        if (fadeOutUs > 0 && fromEnd < fadeOutUs) g = min(g, fromEnd.coerceAtLeast(0).toFloat() / fadeOutUs)
        return g.coerceIn(0f, 1f)
    }
}
