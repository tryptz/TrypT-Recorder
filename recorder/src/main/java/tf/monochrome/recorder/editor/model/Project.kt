package tf.monochrome.recorder.editor.model

import kotlinx.serialization.Serializable

/*
 * The editor's document. Plain immutable data with no android.* in it, so the
 * timeline operations, the export planner and undo are all JVM-testable, and
 * the whole thing round-trips through JSON for drafts.
 *
 * Times are microseconds throughout, matching Media3. A clip's *source* span
 * is the part of its file it plays (trimStart..trimEnd); its *duration* on the
 * timeline is that span divided by its speed.
 */

/** A media file as the editor knows it. Width and height are as displayed (rotation applied). */
@Serializable
data class MediaRef(
    val uri: String,
    val displayName: String,
    val durationUs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val hasVideo: Boolean = true,
    val hasAudio: Boolean = true,
    /** Frames per second while the picture moves; 0 when unknown (or from a draft made before this was read). */
    val frameRate: Float = 0f,
    /**
     * A still picture's type (image/jpeg, image/png, ...), or null for video
     * and sound. A picture has no length of its own: its clip lasts as long
     * as it is made, up to [STILL_MAX_US].
     */
    val stillMime: String? = null,
) {
    val isStill: Boolean get() = stillMime != null

    companion object {
        /** How long a picture's clip can be: an hour, past any song. */
        const val STILL_MAX_US = 3_600_000_000L
        /** A picture's length when the project has no sound for it to last. */
        const val STILL_DEFAULT_US = 10_000_000L
        /** Frames a second a picture is drawn at, so a visualizer over it moves smoothly. */
        const val STILL_FPS = 60f
    }
}

/** A piece of video on the main track. Clips play back to back, in order. */
@Serializable
data class VideoClip(
    val id: String,
    val source: MediaRef,
    val trimStartUs: Long,
    val trimEndUs: Long,
    val speed: Float = 1f,
    /** 0 = muted, 1 = as recorded, up to 2 = +6 dB. */
    val volume: Float = 1f,
    /** The sound has been split off onto an audio lane; this clip plays silent. */
    val audioDetached: Boolean = false,
    val picture: ClipPicture = ClipPicture(),
    val speedKeys: List<SpeedKey> = emptyList(),
    val angles: List<CameraAngle> = emptyList(),
    val angleId: String? = null,
    val role: AudioRole = AudioRole.DEVICE,
) {
    val sourceSpanUs: Long get() = trimEndUs - trimStartUs
    val timing by lazy(LazyThreadSafetyMode.PUBLICATION) { ClipTiming(trimStartUs, trimEndUs, speed, speedKeys) }
    val durationUs: Long get() = timing.durationUs

    /** Whether this clip puts its own sound on the main track. */
    val contributesAudio: Boolean get() = source.hasAudio && !audioDetached && volume > 0f
}

enum class AudioKind {
    /** Imported music or any audio file. */
    MUSIC,
    /** Sound separated from a video clip. */
    DETACHED,
}

/** A piece of audio placed freely on the timeline. Overlapping pieces mix. */
@Serializable
data class AudioClip(
    val id: String,
    val source: MediaRef,
    val trimStartUs: Long,
    val trimEndUs: Long,
    /** Where it starts on the timeline. */
    val startUs: Long,
    val volume: Float = 1f,
    val speed: Float = 1f,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
    val kind: AudioKind = AudioKind.MUSIC,
    /** For [AudioKind.DETACHED]: the clip it came from, so it can be put back. */
    val linkedClipId: String? = null,
    val speedKeys: List<SpeedKey> = emptyList(),
    val role: AudioRole? = null,
) {
    val sourceSpanUs: Long get() = trimEndUs - trimStartUs
    val timing by lazy(LazyThreadSafetyMode.PUBLICATION) { ClipTiming(trimStartUs, trimEndUs, speed, speedKeys) }
    val durationUs: Long get() = timing.durationUs
    val endUs: Long get() = startUs + durationUs
    val audioRole: AudioRole get() = role ?: if (kind == AudioKind.MUSIC) AudioRole.MUSIC else AudioRole.DEVICE
}

enum class TextPosition { TOP, CENTER, BOTTOM }

/** Text size relative to a 1080-pixel short side; scaled with the export. */
enum class TextSize(val scale: Float) { SMALL(0.45f), MEDIUM(0.65f), LARGE(0.9f), HUGE(1.25f) }

/** A title or caption shown over the video between two times. */
@Serializable
data class TextItem(
    val id: String,
    val text: String,
    val startUs: Long,
    val endUs: Long,
    val position: TextPosition = TextPosition.BOTTOM,
    val size: TextSize = TextSize.MEDIUM,
    /** ARGB. */
    val color: Long = 0xFFFFFFFF,
    /** A dark box behind the text, for legibility over busy footage. */
    val background: Boolean = true,
    val caption: Boolean = false,
)

enum class Filter { NONE, MONO, SEPIA, VIVID, COOL, WARM, INVERT }

/** Colour and fades, applied to the whole video. */
@Serializable
data class VideoLook(
    val filter: Filter = Filter.NONE,
    /** -1..1, 0 = unchanged. */
    val brightness: Float = 0f,
    /** -1..1, 0 = unchanged. */
    val contrast: Float = 0f,
    /** -1..1, 0 = unchanged; -1 is greyscale. */
    val saturation: Float = 0f,
    /** Fade in from black at the start. */
    val fadeInUs: Long = 0,
    /** Fade out to black at the end. */
    val fadeOutUs: Long = 0,
    /** Film grain, 0 = none .. 1 = heavy. */
    val grain: Float = 0f,
    /** 0 = finest .. 1 = coarsest grain. */
    val grainSize: Float = DEFAULT_GRAIN_SIZE,
    /** The rest of the grain's character. */
    val grainDetail: GrainDetail = GrainDetail(),
) {
    companion object {
        /** "Fine": grains of about 1.5 px on a 1080-pixel short side. */
        const val DEFAULT_GRAIN_SIZE = 0.15f
    }
}

/** How often the grain's pattern changes. */
enum class GrainMotion(val fps: Int?) {
    /** A new pattern every video frame. */
    EVERY_FRAME(null),
    /** New 24 times a second, as on cinema film, whatever the video's own rate. */
    FILM_24(24),
    FILM_12(12),
    /** One pattern throughout, like dust on a lens. */
    STILL(0),
}

/**
 * Film grain's finer controls. Amount and size came first and stay in
 * [VideoLook] as `grain` and `grainSize`, so drafts from before keep their
 * grain. The defaults reproduce that first grain exactly.
 */
@Serializable
data class GrainDetail(
    /** 0 = soft-edged grains .. 1 = crisp, well-defined ones. */
    val sharpness: Float = 0f,
    /** A second layer of half-size grain: 0 = smooth clumps .. 1 = gritty. */
    val texture: Float = 0.5f,
    /** 0 = monochrome .. 1 = every colour channel its own grain. */
    val colour: Float = 0f,
    /** How strongly grain shows in shadows, midtones and highlights, 0..1. */
    val shadows: Float = 0.2f,
    val midtones: Float = 1f,
    val highlights: Float = 0.2f,
    /** Grain strength per channel, 0..2. In film the blue layer is usually the grainiest. */
    val red: Float = 1f,
    val green: Float = 1f,
    val blue: Float = 1f,
    val motion: GrainMotion = GrainMotion.EVERY_FRAME,
)

enum class AspectPreset(val ratio: Float?) {
    ORIGINAL(null),
    WIDE(16f / 9f),
    TALL(9f / 16f),
    SQUARE(1f),
    PORTRAIT(4f / 5f),
    CLASSIC(4f / 3f),
}

/** Fractions of the source cut off each edge, before rotation. */
@Serializable
data class CropInsets(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    val isNone: Boolean get() = left == 0f && top == 0f && right == 0f && bottom == 0f

    companion object {
        /** At least this much of either side survives a crop; any size and shape above it. */
        const val MIN_KEEP = 0.05f
    }
}

/** Frame geometry: shape of the output, crop, rotation and mirroring. */
@Serializable
data class CanvasSettings(
    val aspect: AspectPreset = AspectPreset.ORIGINAL,
    /** Fill the frame (cropping overflow) instead of fitting inside it (letterboxing). */
    val fill: Boolean = false,
    /** Clockwise: 0, 90, 180 or 270. */
    val rotation: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val crop: CropInsets = CropInsets(),
)

@Serializable
data class Project(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val clips: List<VideoClip> = emptyList(),
    val audio: List<AudioClip> = emptyList(),
    val texts: List<TextItem> = emptyList(),
    val look: VideoLook = VideoLook(),
    val canvas: CanvasSettings = CanvasSettings(),
    val overlays: List<OverlayClip> = emptyList(),
    val markers: List<EditMarker> = emptyList(),
    val mixer: Mixer = Mixer(),
    val frameRate: TimelineRate = TimelineRate.FPS_60,
    val musicLinks: List<VisualLink> = emptyList(),
    val visualizer: Visualizer = Visualizer(),
    val lyrics: Lyrics = Lyrics(),
)
