package tf.monochrome.recorder.editor.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.Visualizer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

class SpectrumTest {
    private val second = 1_000_000L

    /** Feeds [seconds] of [sample] (by sample index) to a fresh analyzer as both channels. */
    private fun analyse(seconds: Double, sample: (Int) -> Float): SpectrumTimeline {
        val count = (seconds * MIX_SAMPLE_RATE).toInt()
        val a = SpectrumAnalyzer((seconds * second).toLong())
        for (i in 0 until count) sample(i).let { a.feed(it, it) }
        return a.finish()
    }

    private fun sine(hz: Double, amplitude: Float = 1f): (Int) -> Float =
        { i -> amplitude * sin(2 * PI * hz * i / MIX_SAMPLE_RATE).toFloat() }

    private fun bandOf(hz: Float) = (0 until Spectrum.BANDS).first { Spectrum.edges[it] <= hz && hz < Spectrum.edges[it + 1] }

    private fun look(sensitivity: Float = 0.5f, smoothing: Float = 0f, lowHz: Float = Spectrum.LOW_HZ, highHz: Float = Spectrum.HIGH_HZ) =
        Visualizers.plan(Visualizer(enabled = true, sensitivity = sensitivity, smoothing = smoothing, lowHz = lowHz, highHz = highHz))!!

    @Test
    fun `the fft finds a cosine in its bin and nowhere else`() {
        val n = 64
        val re = FloatArray(n) { kotlin.math.cos(2 * PI * 5 * it / n).toFloat() }
        val im = FloatArray(n)
        Fft(n).forward(re, im)
        for (k in 0 until n) {
            val magnitude = hypot(re[k], im[k])
            val expected = if (k == 5 || k == n - 5) n / 2f else 0f
            assertEquals("bin $k", expected, magnitude, 1e-3f)
        }
    }

    @Test
    fun `bands run from 30 hz to 16 khz, each the same ratio wider than the last`() {
        assertEquals(Spectrum.LOW_HZ, Spectrum.edges.first(), 1e-3f)
        assertEquals(Spectrum.HIGH_HZ, Spectrum.edges.last(), 0.5f)
        val ratio = Spectrum.edges[1] / Spectrum.edges[0]
        for (b in 1 until Spectrum.BANDS) assertEquals(ratio, Spectrum.edges[b + 1] / Spectrum.edges[b], 1e-4f)
        assertEquals(0f, Spectrum.bandPosition(Spectrum.centreHz(0)), 1e-3f)
        assertEquals(40f, Spectrum.bandPosition(Spectrum.centreHz(40)), 1e-3f)
    }

    @Test
    fun `a full-scale sine reads 0 db in its band, and far less two octaves away`() {
        val timeline = analyse(1.0, sine(1000.0))
        val frame = Spectrum.RATE / 2
        assertEquals(0f, timeline.db(frame, bandOf(1000f)), 1.5f)
        assertTrue(timeline.db(frame, bandOf(250f)) < -50f)
        assertTrue(timeline.db(frame, bandOf(4000f)) < -50f)
    }

    @Test
    fun `a sine 20 db down reads 20 db down`() {
        val timeline = analyse(1.0, sine(1000.0, amplitude = 0.1f))
        assertEquals(-20f, timeline.db(Spectrum.RATE / 2, bandOf(1000f)), 1.5f)
    }

    @Test
    fun `the lowest bands, narrower than one fft bin, still hear a bass note`() {
        val timeline = analyse(1.0, sine(45.0))
        assertTrue(timeline.db(Spectrum.RATE / 2, bandOf(45f)) > -6f)
    }

    @Test
    fun `silence reads the floor, and so does any time outside the song`() {
        val timeline = analyse(0.5) { 0f }
        assertEquals(Spectrum.FLOOR_DB, timeline.db(10, 20), 0f)
        assertEquals(Spectrum.FLOOR_DB, timeline.db(-1, 20), 0f)
        assertEquals(Spectrum.FLOOR_DB, timeline.db(timeline.frames, 20), 0f)
    }

    @Test
    fun `a drum hit lands on the frame it is heard on, not half a window late`() {
        // 20 ms of a loud 100 Hz note, starting at 1.0 s, in silence.
        val hit = sine(100.0)
        val timeline = analyse(2.0) { i -> if (i in MIX_SAMPLE_RATE until MIX_SAMPLE_RATE + 960) hit(i) else 0f }
        val band = bandOf(100f)
        val loudest = (0 until timeline.frames).maxBy { timeline.db(it, band) }
        val heard = Spectrum.framePosition(1_010_000L)
        assertTrue("loudest at $loudest, heard at $heard", abs(loudest - heard) <= 1.0)
    }

    @Test
    fun `measurements cover the whole song, with one to spare`() {
        val timeline = analyse(1.0, sine(440.0))
        assertEquals(Spectrum.frameCount(second), timeline.frames)
        assertTrue(Spectrum.frameUs(timeline.frames - 1) >= second)
        assertEquals(second, Spectrum.frameUs(Spectrum.RATE))
    }

    @Test
    fun `a level keeps to a third of a db when stored, and is held to the range`() {
        for (db in listOf(-90f, -60.2f, -33.3f, -6f, 0f)) assertEquals(db, Spectrum.level(Spectrum.quantize(db)), 0.2f)
        assertEquals(Spectrum.FLOOR_DB, Spectrum.level(Spectrum.quantize(-200f)), 0f)
        assertEquals(0f, Spectrum.level(Spectrum.quantize(12f)), 0f)
    }

    @Test
    fun `particles drift while there is sound and rest in silence`() {
        val loud = sine(440.0, 0.5f)
        val timeline = analyse(3.0) { i -> if (i < MIX_SAMPLE_RATE) loud(i) else 0f }
        val atOne = timeline.travel(second)
        assertTrue(atOne > 0.5f)
        assertEquals(atOne, timeline.travel(2 * second), 0.06f)
        var last = 0f
        for (t in 0 until 3 * second step 50_000) {
            val v = timeline.travel(t)
            assertTrue(v >= last)
            last = v
        }
    }

    private fun flat(frames: Int, db: (frame: Int) -> Float) =
        SpectrumTimeline.of(Array(frames) { f -> FloatArray(Spectrum.BANDS) { db(f) } })

    @Test
    fun `sensitivity sets how little sound fills a bar`() {
        val timeline = flat(10) { -30f }
        val band = bandOf(1000f)
        val dull = SpectrumReader(timeline, look(sensitivity = 0f))
        val keen = SpectrumReader(timeline, look(sensitivity = 1f))
        assertTrue(keen.normalised(5, band) > dull.normalised(5, band))
        assertEquals(1f, keen.normalised(5, band), 0f)
        // -30 dB at 1 kHz is 24 dB under the least sensitive ceiling (-6), of a 50 dB range.
        assertEquals(1f - 24f / 50f, dull.normalised(5, band), 0.02f)
    }

    @Test
    fun `a band jumps up at once and falls back over the release`() {
        // One loud measurement at frame 30, then silence.
        val timeline = flat(120) { if (it == 30) -6f else Spectrum.FLOOR_DB }
        val reader = SpectrumReader(timeline, look(sensitivity = 0f, smoothing = 0.5f))
        val release = Visualizers.releaseUs(0.5f)
        reader.read(Spectrum.frameUs(30))
        val peak = reader.display.max()
        assertTrue(peak > 0.9f)
        reader.read(Spectrum.frameUs(30) + release)
        assertEquals(peak * exp(-1f), reader.display.max(), 0.03f)
        reader.read(Spectrum.frameUs(29))
        assertTrue(reader.display.max() < 0.5f)
    }

    @Test
    fun `a frame reads the same whatever was read before it`() {
        val timeline = analyse(2.0) { i -> sine(80.0)(i) * (if ((i / 12_000) % 2 == 0) 1f else 0.05f) }
        val a = SpectrumReader(timeline, look(smoothing = 0.6f))
        val b = SpectrumReader(timeline, look(smoothing = 0.6f))
        // a plays through at 60 fps; b jumps straight to the same moment.
        for (t in 0..1_234_567L step 16_667) a.read(t)
        a.read(1_234_567L)
        b.read(1_234_567L)
        assertArrayEquals(a.display, b.display, 0f)
        assertEquals(a.bass, b.bass, 0f)
    }

    @Test
    fun `bass follows the low bands, not the high ones`() {
        val low = SpectrumReader(analyse(1.0, sine(60.0, 0.7f)), look())
        val high = SpectrumReader(analyse(1.0, sine(5000.0, 0.7f)), look())
        low.read(second / 2)
        high.read(second / 2)
        assertTrue(low.bass > 0.5f)
        assertEquals(0f, high.bass, 0.01f)
    }

    @Test
    fun `the frequency range is spread across the whole display`() {
        val timeline = analyse(1.0, sine(1000.0))
        val narrow = SpectrumReader(timeline, look(lowHz = 500f, highHz = 2000f))
        narrow.read(second / 2)
        // 1 kHz is halfway (in pitch) between 500 Hz and 2 kHz.
        val loudest = narrow.display.indices.maxBy { narrow.display[it] }
        assertEquals(SpectrumReader.DISPLAY / 2f, loudest.toFloat(), 3f)
    }
}
