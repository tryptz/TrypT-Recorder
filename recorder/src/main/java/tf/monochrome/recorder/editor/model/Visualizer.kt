package tf.monochrome.recorder.editor.model

import kotlinx.serialization.Serializable

/** What the music draws. */
enum class SpectrumShape {
    /** A line across the picture that rises with each band: low on the left. */
    LINE,
    /** Separate bars along a baseline. */
    BARS,
    /** A ring around a point that swells outwards. */
    CIRCLE,
    /** No spectrum: only the picture's movement, particles and comets follow the music. */
    NONE,
}

/** Starting points; every value can be changed after. */
enum class VisualizerPreset {
    /** A thin glowing line above the title, comets, a soft dreamy glow and colour fringe. */
    NIGHTCORE,
    /** A filled ring in the middle that swells with the music, particles, a strong bounce. */
    HALO,
    /** Bars along the bottom. */
    BARS,
    /** No spectrum: the picture bounces and shakes on the beat under particles and comets. */
    PULSE,
}

/**
 * A music visualizer drawn over the whole picture, on the GPU, from the
 * mixed soundtrack. Off by default, so drafts from before it open as they were.
 *
 * Positions are fractions of the frame (x from the left, y from the top).
 * Sizes are fractions of the frame's width for a line or bars, of its short
 * side for a ring's diameter and for every height and thickness — so a
 * portrait and a landscape export of the same project look alike. Amounts
 * are 0..1 unless said otherwise.
 */
@Serializable
data class Visualizer(
    val enabled: Boolean = false,
    /** The preset last chosen; shown as selected until a value is changed. */
    val preset: VisualizerPreset = VisualizerPreset.NIGHTCORE,
    val shape: SpectrumShape = SpectrumShape.LINE,
    /** Filled from the baseline (or the ring's middle) up to the spectrum, rather than an outline. */
    val filled: Boolean = true,
    /** Low frequencies in the middle, mirrored out to both ends. */
    val mirror: Boolean = false,
    val x: Float = 0.5f,
    val y: Float = 0.8f,
    val size: Float = 0.46f,
    /** How far the loudest band reaches. */
    val height: Float = 0.07f,
    /** Line weight, or how much of its slot a bar fills. */
    val thickness: Float = 0.2f,
    /** ARGB. */
    val color: Long = 0xFFFFFFFF,
    val glow: Float = 0.55f,
    /** Red and blue pulled apart, on the spectrum and at the picture's edges. */
    val fringe: Float = 0.5f,
    /** How little sound fills a bar. */
    val sensitivity: Float = 0.55f,
    /** How slowly a band falls back after a peak. */
    val smoothing: Float = 0.3f,
    val lowHz: Float = 30f,
    val highHz: Float = 12_000f,
    /** The picture zooms in on each beat. */
    val bounce: Float = 0.18f,
    /** The picture jolts on each beat. */
    val shake: Float = 0f,
    /** Specks of light drifting up, faster while the music is loud. */
    val particles: Float = 0.25f,
    /** Streaks of light crossing the picture now and then. */
    val comets: Float = 0.5f,
    /** A soft glow and haze over the picture. */
    val dream: Float = 0.45f,
    /** Darker corners. */
    val vignette: Float = 0.35f,
) {
    companion object {
        const val MIN_HZ = 20f
        const val MAX_HZ = 16_000f

        fun preset(preset: VisualizerPreset): Visualizer = when (preset) {
            VisualizerPreset.NIGHTCORE -> Visualizer(enabled = true)
            VisualizerPreset.HALO -> Visualizer(
                enabled = true, preset = preset, shape = SpectrumShape.CIRCLE, filled = true, mirror = true,
                x = 0.5f, y = 0.5f, size = 0.3f, height = 0.12f, thickness = 0.3f,
                glow = 0.6f, fringe = 0.2f, sensitivity = 0.5f, smoothing = 0.35f,
                bounce = 0.35f, shake = 0.1f, particles = 0.5f, comets = 0f, dream = 0.2f, vignette = 0.3f,
            )
            VisualizerPreset.BARS -> Visualizer(
                enabled = true, preset = preset, shape = SpectrumShape.BARS, filled = true, mirror = false,
                x = 0.5f, y = 0.93f, size = 0.9f, height = 0.22f, thickness = 0.6f,
                glow = 0.3f, fringe = 0.1f, sensitivity = 0.5f, smoothing = 0.25f,
                bounce = 0.1f, shake = 0f, particles = 0.15f, comets = 0f, dream = 0.1f, vignette = 0.25f,
            )
            VisualizerPreset.PULSE -> Visualizer(
                enabled = true, preset = preset, shape = SpectrumShape.NONE,
                glow = 0.4f, fringe = 0.35f, sensitivity = 0.5f, smoothing = 0.3f,
                bounce = 0.4f, shake = 0.25f, particles = 0.4f, comets = 0.3f, dream = 0.4f, vignette = 0.4f,
            )
        }
    }
}

/** Moved by [dx], [dy] (shares of the frame), as a drag on the preview does; never off the frame. */
fun Visualizer.movedBy(dx: Float, dy: Float): Visualizer =
    copy(x = (x + dx).coerceIn(0f, 1f), y = (y + dy).coerceIn(0f, 1f))

/** Grown or shrunk by [factor], as a pinch does: its width and its reach together, each kept in range. */
fun Visualizer.scaledBy(factor: Float): Visualizer {
    if (!(factor > 0f) || factor == 1f) return this
    return copy(size = (size * factor).coerceIn(0.05f, 1f), height = (height * factor).coerceIn(0.01f, 0.5f))
}
