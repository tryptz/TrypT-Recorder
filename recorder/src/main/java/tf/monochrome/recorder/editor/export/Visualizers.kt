package tf.monochrome.recorder.editor.export

import tf.monochrome.recorder.editor.model.SpectrumShape
import tf.monochrome.recorder.editor.model.Visualizer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** A [Visualizer] as the shader takes it, every value already in range; see [Visualizers]. */
data class PlannedVisualizer(
    val shape: SpectrumShape,
    val filled: Boolean,
    val mirror: Boolean,
    val x: Float,
    val y: Float,
    val size: Float,
    val height: Float,
    /** Line weight as a share of the short side, or a bar's share of its slot. */
    val thickness: Float,
    /** ARGB. */
    val color: Int,
    val glow: Float,
    val fringe: Float,
    val sensitivity: Float,
    /** How long a band takes to fall back to about a third after a peak. */
    val releaseUs: Long,
    val lowHz: Float,
    val highHz: Float,
    val bounce: Float,
    val shake: Float,
    val particles: Float,
    val comets: Float,
    val dream: Float,
    val vignette: Float,
)

/**
 * The rules between the [Visualizer] a person sets and what [MusicVisualizer]
 * draws. Pure, so they are held by JVM tests.
 */
object Visualizers {
    /** Thinnest and thickest line, in pixels of a 1080-pixel short side. */
    private const val THINNEST_PX = 1f
    private const val THICKEST_PX = 8f

    /** Release at no smoothing and at full smoothing. */
    const val SHORTEST_RELEASE_US = 30_000L
    const val LONGEST_RELEASE_US = 480_000L

    /** Bars across a full-width spectrum; fewer when it is narrower, never under [MIN_BARS]. */
    const val MAX_BARS = 64
    const val MIN_BARS = 12

    /** At full bounce the picture is drawn this much larger on the loudest beat. */
    const val MAX_ZOOM = 0.08f

    /** At full shake the picture moves this share of the short side. */
    const val MAX_SHAKE = 0.02f

    /** [v] held to its ranges, or null if it is off. */
    fun plan(v: Visualizer): PlannedVisualizer? {
        if (!v.enabled) return null
        val low = v.lowHz.coerceIn(Visualizer.MIN_HZ, Visualizer.MAX_HZ / 2)
        val high = v.highHz.coerceIn(low * 2, Visualizer.MAX_HZ)
        return PlannedVisualizer(
            shape = v.shape,
            filled = v.filled,
            mirror = v.mirror,
            x = v.x.coerceIn(0f, 1f),
            y = v.y.coerceIn(0f, 1f),
            size = v.size.coerceIn(0.05f, 1f),
            height = v.height.coerceIn(0.01f, 0.5f),
            thickness = v.thickness.coerceIn(0f, 1f),
            color = v.color.toInt(),
            glow = v.glow.coerceIn(0f, 1f),
            fringe = v.fringe.coerceIn(0f, 1f),
            sensitivity = v.sensitivity.coerceIn(0f, 1f),
            releaseUs = releaseUs(v.smoothing),
            lowHz = low,
            highHz = high,
            bounce = v.bounce.coerceIn(0f, 1f),
            shake = v.shake.coerceIn(0f, 1f),
            particles = v.particles.coerceIn(0f, 1f),
            comets = v.comets.coerceIn(0f, 1f),
            dream = v.dream.coerceIn(0f, 1f),
            vignette = v.vignette.coerceIn(0f, 1f),
        )
    }

    fun releaseUs(smoothing: Float): Long =
        SHORTEST_RELEASE_US + ((LONGEST_RELEASE_US - SHORTEST_RELEASE_US) * smoothing.coerceIn(0f, 1f)).toLong()

    /** Line weight as a share of the short side, the same at every export size. */
    fun lineWeight(thickness: Float): Float = (THINNEST_PX + (THICKEST_PX - THINNEST_PX) * thickness.coerceIn(0f, 1f)) / 1080f

    /** How many bars a spectrum [size] wide (a share of the frame's width) is split into. */
    fun bars(size: Float): Int = (MAX_BARS * size.coerceIn(0f, 1f)).toInt().coerceIn(MIN_BARS, MAX_BARS)

    /** A frequency slider's 0..1 as Hz, evenly in pitch from [Visualizer.MIN_HZ] to [Visualizer.MAX_HZ]. */
    fun hzAt(position: Float): Float =
        Visualizer.MIN_HZ * (Visualizer.MAX_HZ / Visualizer.MIN_HZ).pow(position.coerceIn(0f, 1f))

    /** Where [hz] sits on a frequency slider: [hzAt] the other way round. */
    fun positionOf(hz: Float): Float =
        (ln(hz.coerceIn(Visualizer.MIN_HZ, Visualizer.MAX_HZ) / Visualizer.MIN_HZ) / ln(Visualizer.MAX_HZ / Visualizer.MIN_HZ))

    /** How much larger the picture is drawn at [bass] (0..1). */
    fun zoom(bounce: Float, bass: Float): Float = 1f + MAX_ZOOM * bounce * bass

    /**
     * The picture's jolt at [seconds], as shares of the short side: two
     * sines at unrelated rates, so it never settles into a visible rhythm,
     * scaled by how hard the bass hits.
     */
    fun shake(shake: Float, bass: Float, seconds: Double): Pair<Float, Float> {
        val k = MAX_SHAKE * shake * bass
        return (k * sin(seconds * 37.0).toFloat()) to (k * cos(seconds * 29.0 + 1.3).toFloat())
    }

    /**
     * Extra zoom that keeps a shaken picture's edges out of frame. Drawn
     * `z` times its size about the middle, the picture reaches `(1 - 1/z)/2`
     * of itself past each edge; that must cover the most [shake] can move it,
     * a share of the short side and so never more of either side.
     */
    fun coverZoom(shake: Float): Float = 1f / (1f - 2f * MAX_SHAKE * shake.coerceIn(0f, 1f))
}

/**
 * Streaks of light that cross the picture now and then, placed from the time
 * alone so preview, export and a seek agree. Comet `i` comes round every
 * [PERIODS]`[i]` seconds and takes [FLIGHT_S] to cross; where it starts and
 * which way it slants follow from which time round it is.
 */
object Comets {
    const val MAX = 3
    const val FLIGHT_S = 1.8
    private val PERIODS = doubleArrayOf(5.3, 7.9, 11.3)
    private val OFFSETS = doubleArrayOf(1.1, 4.2, 8.6)

    /** Values per comet in [at]'s output. */
    const val STRIDE = 8

    /**
     * Writes [MAX] comets into [out]: head x, y (shares of the frame, y
     * down), direction x, y (a unit vector in pixels; [aspect] is width /
     * height), tail length (share of the short side), brightness 0..1, and
     * two spare zeros. A comet beyond what [amount] allows, or between its
     * flights, has brightness 0.
     */
    fun at(seconds: Double, amount: Float, aspect: Float, out: FloatArray) {
        out.fill(0f)
        val count = min(MAX, ceil(amount.coerceIn(0f, 1f) * MAX - 1e-4f).toInt())
        for (i in 0 until count) {
            val t = seconds + OFFSETS[i]
            val round = floor(t / PERIODS[i])
            val since = t - round * PERIODS[i]
            if (since >= FLIGHT_S) continue
            val progress = (since / FLIGHT_S).toFloat()
            val seed = round.toLong() * 7919L + i * 104_729L
            val leftward = hash(seed, 0) < 0.5f
            // Mostly level, sloping gently down: a shooting star, not a rain streak.
            val angle = (0.06 + 0.32 * hash(seed, 1)) * PI
            val dx = cos(angle).toFloat() * (if (leftward) -1f else 1f)
            val dy = sin(angle).toFloat()
            val startY = 0.08f + 0.5f * hash(seed, 2)
            // Off one side at the start, past the other by the end.
            val span = 1.4f
            val startX = if (leftward) 1.15f else -0.15f
            val travel = span * progress
            val o = i * STRIDE
            out[o] = startX + dx * travel
            // Vertical travel in frame heights for the same distance in pixels.
            out[o + 1] = startY + dy * travel * aspect
            out[o + 2] = dx
            out[o + 3] = dy
            out[o + 4] = 0.08f + 0.1f * amount
            out[o + 5] = sin(PI * progress).toFloat() * (0.5f + 0.5f * amount)
        }
    }

    /** A number in 0..1 that depends only on [seed] and [salt]. */
    internal fun hash(seed: Long, salt: Int): Float {
        var x = seed * -0x61c8864680b583ebL + salt * 0x9E3779B1L
        x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L
        x = x xor (x ushr 31)
        return ((x ushr 40).toFloat() / (1L shl 24).toFloat())
    }
}
