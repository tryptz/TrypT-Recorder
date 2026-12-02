package tf.monochrome.recorder.editor.export

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The soundtrack as the visualizer sees it: [BANDS] bands spaced evenly in
 * pitch from [LOW_HZ] to [HIGH_HZ], measured [RATE] times a second from the
 * mixed Master ([SpectrumAnalyzer]), kept as one byte a band
 * ([SpectrumTimeline]) and read back for a video frame by its time
 * ([SpectrumReader]). Pure, so the rules are held by JVM tests.
 *
 * Only what the sound decides is measured. Everything a person adjusts —
 * sensitivity, smoothing, frequency range — is applied when a frame is read,
 * so moving a slider never measures the song again.
 */
object Spectrum {
    const val BANDS = 64
    const val FFT_SIZE = 2048
    /** Measurements a second. */
    const val RATE = 60
    /** Samples between measurements. */
    const val HOP = MIX_SAMPLE_RATE / RATE
    const val LOW_HZ = 30f
    const val HIGH_HZ = 16_000f
    /** Levels are kept from here up to full scale, about a third of a dB a step. */
    const val FLOOR_DB = -96f

    /** The bands' edges in Hz, [BANDS] + 1 of them, each a fixed ratio above the one before. */
    val edges: FloatArray = FloatArray(BANDS + 1) { LOW_HZ * (HIGH_HZ / LOW_HZ).pow(it / BANDS.toFloat()) }

    fun centreHz(band: Int): Float = sqrt(edges[band] * edges[band + 1])

    /** Where in the bands (0 = the middle of the lowest, fractional between) [hz] lies. */
    fun bandPosition(hz: Float): Float = ln(hz / LOW_HZ) / ln(HIGH_HZ / LOW_HZ) * BANDS - 0.5f

    /** Measurement [index]'s time: the middle of the window it was taken over. */
    fun frameUs(index: Int): Long = index.toLong() * HOP * 1_000_000L / MIX_SAMPLE_RATE

    /** Which measurement [timeUs] falls on, fractional between two. */
    fun framePosition(timeUs: Long): Double = timeUs.toDouble() * MIX_SAMPLE_RATE / 1_000_000.0 / HOP

    /** Measurements that cover [durationUs], with one to spare past the end. */
    fun frameCount(durationUs: Long): Int = floor(framePosition(durationUs.coerceAtLeast(0))).toInt() + 2

    fun quantize(db: Float): Byte =
        (((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f) * 255f).roundToInt().toByte()

    fun level(stored: Byte): Float = (stored.toInt() and 0xFF) / 255f * -FLOOR_DB + FLOOR_DB
}

/** A radix-2 FFT of a fixed power-of-two [size], in place. */
internal class Fft(private val size: Int) {
    private val bits = Integer.numberOfTrailingZeros(size)
    private val cosines = FloatArray(size / 2) { cos(2.0 * PI * it / size).toFloat() }
    private val sines = FloatArray(size / 2) { sin(2.0 * PI * it / size).toFloat() }
    private val reversed = IntArray(size) { Integer.reverse(it) ushr (32 - bits) }

    init {
        require(size >= 2 && size and (size - 1) == 0) { "FFT size must be a power of two" }
    }

    fun forward(re: FloatArray, im: FloatArray) {
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var half = 1
        while (half < size) {
            val stride = size / (half * 2)
            var start = 0
            while (start < size) {
                for (k in 0 until half) {
                    val wr = cosines[k * stride]
                    val wi = -sines[k * stride]
                    val a = start + k
                    val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                }
                start += half * 2
            }
            half *= 2
        }
    }
}

/**
 * Measures stereo samples, fed one frame at a time, into a [SpectrumTimeline]
 * [durationUs] long. Each measurement is a Hann-windowed FFT of the mono mix
 * *centred* on its time, so a drum hit lands on the frame it is heard on
 * rather than half a window late. The level of a band is its mean square,
 * scaled so a full-scale sine reads 0 dB in its band; a band narrower than
 * one FFT bin (the lowest few) reads the spectrum at its centre.
 */
internal class SpectrumAnalyzer(durationUs: Long) {
    private val frames = Spectrum.frameCount(durationUs)
    private val levels = ByteArray(frames * Spectrum.BANDS)
    private val travel = FloatArray(frames)
    private val size = Spectrum.FFT_SIZE
    private val fft = Fft(size)
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2.0 * PI * it / size)).toFloat() }
    private val scale = 4f / (size * window.sumOf { (it * it).toDouble() }.toFloat())
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val power = FloatArray(size / 2 + 1)

    // The window before the start is silence: half a window of zeros is already in.
    private val ring = FloatArray(size)
    private var write = size / 2
    private var count = (size / 2).toLong()
    private var next = 0
    private var moved = 0f

    private val binHz = MIX_SAMPLE_RATE.toFloat() / size
    private val firstBin = IntArray(Spectrum.BANDS)
    private val endBin = IntArray(Spectrum.BANDS)
    private val centreBin = FloatArray(Spectrum.BANDS)

    init {
        for (b in 0 until Spectrum.BANDS) {
            firstBin[b] = ceil(Spectrum.edges[b] / binHz).toInt()
            endBin[b] = ceil(Spectrum.edges[b + 1] / binHz).toInt().coerceAtMost(size / 2 + 1)
            centreBin[b] = Spectrum.centreHz(b) / binHz
        }
    }

    fun feed(left: Float, right: Float) {
        if (next >= frames) return
        ring[write] = (left + right) * 0.5f
        write = (write + 1) and (size - 1)
        count++
        if (count == size + next.toLong() * Spectrum.HOP) measure()
    }

    /** The rest is silence: measures it, up to the end. */
    fun finish(): SpectrumTimeline {
        while (next < frames) feed(0f, 0f)
        return SpectrumTimeline(frames, levels, travel)
    }

    private fun measure() {
        // Oldest first: the ring's next slot to write is its oldest sample.
        for (i in 0 until size) {
            re[i] = ring[(write + i) and (size - 1)] * window[i]
            im[i] = 0f
        }
        fft.forward(re, im)
        var total = 0f
        for (k in power.indices) {
            power[k] = re[k] * re[k] + im[k] * im[k]
            total += power[k]
        }
        val row = next * Spectrum.BANDS
        for (b in 0 until Spectrum.BANDS) {
            val sum = if (endBin[b] > firstBin[b]) {
                var s = 0f
                for (k in firstBin[b] until endBin[b]) s += power[k]
                s
            } else {
                val c = centreBin[b]
                val k = c.toInt()
                val f = c - k
                power[k] * (1f - f) + power[(k + 1).coerceAtMost(power.lastIndex)] * f
            }
            levels[row + b] = Spectrum.quantize(decibels(sum))
        }
        // How far particles drift: faster while the music is loud (SpectrumReader.travel).
        moved += ((decibels(total) + 60f) / 60f).coerceIn(0f, 1f) / Spectrum.RATE
        travel[next] = moved
        next++
    }

    private fun decibels(sum: Float): Float = 10f * log10((sum * scale).coerceAtLeast(1e-12f))
}

/**
 * The measured spectrum, addressed by time. [frames] measurements of
 * [Spectrum.BANDS] bands, a byte each, and how far the music has carried the
 * particles by each one: the sum of its loudness (0..1) over time.
 */
class SpectrumTimeline internal constructor(
    val frames: Int,
    private val levels: ByteArray,
    private val travel: FloatArray,
) {
    /** Band [band]'s level at measurement [frame], in dB; silence outside the song. */
    fun db(frame: Int, band: Int): Float =
        if (frame < 0 || frame >= frames) Spectrum.FLOOR_DB else Spectrum.level(levels[frame * Spectrum.BANDS + band])

    /** Seconds of full-loudness music up to [timeUs]; grows only while there is sound. */
    fun travel(timeUs: Long): Float {
        val position = Spectrum.framePosition(timeUs.coerceAtLeast(0))
        val i = position.toInt().coerceAtMost(frames - 1)
        val j = (i + 1).coerceAtMost(frames - 1)
        return travel[i] + (travel[j] - travel[i]) * (position - i).toFloat()
    }

    companion object {
        /** Builds a timeline straight from levels in dB, `levels[frame][band]`: for tests and previews. */
        fun of(levels: Array<FloatArray>, travel: FloatArray = FloatArray(levels.size)): SpectrumTimeline {
            val bytes = ByteArray(levels.size * Spectrum.BANDS)
            levels.forEachIndexed { f, row -> row.forEachIndexed { b, db -> bytes[f * Spectrum.BANDS + b] = Spectrum.quantize(db) } }
            return SpectrumTimeline(levels.size, bytes, travel)
        }
    }
}

/**
 * Reads [timeline] for one video frame at a time, the way [look] asks:
 *
 *  - **Sensitivity** sets the level that fills a bar: −6 dB at 0 down to
 *    −36 dB at 1, over a 50 dB range. Higher bands are tilted up 3 dB an
 *    octave from 1 kHz, as music carries less energy up there and a flat
 *    reading would leave the right half of a spectrum still.
 *  - **Smoothing** is a release: a band jumps up at once and falls back over
 *    [PlannedVisualizer.releaseUs]. It is worked out from the measurements
 *    before [read]'s time, each counted down by how long ago it was — never
 *    from the frame drawn last — so a seek, a 30 or a 165 fps export and the
 *    preview all read the same value at the same moment.
 *  - **Frequency range**: [display] spreads [PlannedVisualizer.lowHz] ..
 *    [PlannedVisualizer.highHz] over its [DISPLAY] values, evenly in pitch.
 *  - [bass] follows the bands below [BASS_HZ] with a short release of its
 *    own, for the beat-driven bounce and shake; [level] is the average.
 */
class SpectrumReader(private val timeline: SpectrumTimeline, private val look: PlannedVisualizer) {
    /** The spectrum to draw, 0..1, low to high. */
    val display = FloatArray(DISPLAY)
    var bass = 0f
        private set
    var level = 0f
        private set
    var travel = 0f
        private set

    private val ceilingDb = -6f - 30f * look.sensitivity
    private val tilt = FloatArray(Spectrum.BANDS) { 3f * log2(Spectrum.centreHz(it) / 1000f) }
    private val bassBands = (0 until Spectrum.BANDS).count { Spectrum.centreHz(it) < BASS_HZ }.coerceAtLeast(1)
    private val held = FloatArray(Spectrum.BANDS)
    private val hold = lookBack(look.releaseUs)
    private val bassHold = lookBack(BASS_RELEASE_US)
    private val displayPosition = FloatArray(DISPLAY) {
        val hz = look.lowHz * (look.highHz / look.lowHz).pow(it / (DISPLAY - 1f))
        Spectrum.bandPosition(hz).coerceIn(0f, Spectrum.BANDS - 1f)
    }

    /**
     * How a release counts measurements down: `decay[j]` for one taken `j`
     * measurements before the latest at or before the time read, and [perFrame]
     * for each whole measurement's length of time.
     */
    private class LookBack(val decay: FloatArray, val perFrame: Float)

    private fun lookBack(releaseUs: Long): LookBack {
        val frameUs = 1_000_000f / Spectrum.RATE
        val perFrame = frameUs / releaseUs.coerceAtLeast(1)
        val steps = ceil(4f / perFrame).toInt().coerceIn(0, MAX_LOOK_BACK)
        return LookBack(FloatArray(steps + 1) { exp(-it * perFrame) }, perFrame)
    }

    /** 0..1: how full a bar band [band] fills at measurement [frame]. */
    fun normalised(frame: Int, band: Int): Float =
        ((timeline.db(frame, band) + tilt[band] - ceilingDb) / RANGE_DB + 1f).coerceIn(0f, 1f)

    private fun bassOf(frame: Int): Float {
        var s = 0f
        for (b in 0 until bassBands) s += normalised(frame, b)
        return s / bassBands
    }

    /**
     * The released value at [position]: every measurement at or before it,
     * counted down by exactly how long ago it was taken, and the next one
     * rising in over the gap to it — so a peak falls to a third over one
     * release whatever the time read.
     */
    private inline fun released(position: Double, back: LookBack, value: (frame: Int) -> Float): Float {
        val k = floor(position).toInt()
        val f = (position - k).toFloat()
        var v = value(k + 1) * f
        val now = exp(-f * back.perFrame)
        for (j in back.decay.indices) v = maxOf(v, value(k - j) * back.decay[j] * now)
        return v
    }

    fun read(timeUs: Long) {
        val position = Spectrum.framePosition(timeUs)
        for (b in 0 until Spectrum.BANDS) held[b] = released(position, hold) { normalised(it, b) }
        var sum = 0f
        for (i in 0 until DISPLAY) {
            val p = displayPosition[i]
            val b = p.toInt().coerceAtMost(Spectrum.BANDS - 2)
            val f = p - b
            display[i] = held[b] * (1f - f) + held[b + 1] * f
            sum += display[i]
        }
        level = sum / DISPLAY
        // Quiet bass does nothing; a kick near the top of the range does it all.
        bass = smoothstep(0.25f, 0.95f, released(position, bassHold, ::bassOf))
        travel = timeline.travel(timeUs)
    }

    companion object {
        const val DISPLAY = 64
        const val BASS_HZ = 150f
        const val BASS_RELEASE_US = 120_000L
        const val RANGE_DB = 50f
        private const val MAX_LOOK_BACK = 60

        fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
