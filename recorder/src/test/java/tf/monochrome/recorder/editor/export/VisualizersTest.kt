package tf.monochrome.recorder.editor.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.SpectrumShape
import tf.monochrome.recorder.editor.model.Visualizer
import tf.monochrome.recorder.editor.model.VisualizerPreset
import tf.monochrome.recorder.editor.model.movedBy
import tf.monochrome.recorder.editor.model.scaledBy
import tf.monochrome.recorder.editor.project
import tf.monochrome.recorder.editor.store.ProjectStore
import tf.monochrome.recorder.editor.video
import kotlin.math.abs
import kotlin.math.hypot

class VisualizersTest {
    @Test
    fun `a visualizer that is off plans to nothing`() {
        assertNull(Visualizers.plan(Visualizer()))
        assertNotNull(Visualizers.plan(Visualizer(enabled = true)))
    }

    @Test
    fun `every value is held to its range`() {
        val wild = Visualizer(
            enabled = true, x = -1f, y = 3f, size = 9f, height = 9f, thickness = -2f, glow = 4f, fringe = -1f,
            sensitivity = 2f, smoothing = -1f, lowHz = 1f, highHz = 99_000f, bounce = 5f, shake = -3f,
            particles = 2f, comets = 7f, dream = -1f, vignette = 2f,
        )
        val p = Visualizers.plan(wild)!!
        assertEquals(0f, p.x, 0f)
        assertEquals(1f, p.y, 0f)
        assertEquals(1f, p.size, 0f)
        assertEquals(0.5f, p.height, 0f)
        assertEquals(0f, p.thickness, 0f)
        assertEquals(1f, p.glow, 0f)
        assertEquals(0f, p.fringe, 0f)
        assertEquals(1f, p.sensitivity, 0f)
        assertEquals(Visualizers.SHORTEST_RELEASE_US, p.releaseUs)
        assertEquals(Visualizer.MIN_HZ, p.lowHz, 0f)
        assertEquals(Visualizer.MAX_HZ, p.highHz, 0f)
        assertEquals(1f, p.bounce, 0f)
        assertEquals(0f, p.shake, 0f)
        assertEquals(1f, p.comets, 0f)
    }

    @Test
    fun `the range always spans at least an octave`() {
        val p = Visualizers.plan(Visualizer(enabled = true, lowHz = 5000f, highHz = 6000f))!!
        assertEquals(10_000f, p.highHz, 0f)
        val q = Visualizers.plan(Visualizer(enabled = true, lowHz = 15_000f, highHz = 1000f))!!
        assertTrue(q.highHz >= 2 * q.lowHz)
        assertTrue(q.highHz <= Visualizer.MAX_HZ)
    }

    @Test
    fun `smoothing runs the release from 30 ms to 480 ms`() {
        assertEquals(30_000L, Visualizers.releaseUs(0f))
        assertEquals(255_000L, Visualizers.releaseUs(0.5f))
        assertEquals(480_000L, Visualizers.releaseUs(1f))
    }

    @Test
    fun `lines run from 1 to 8 pixels on a 1080-pixel short side, at any export size`() {
        assertEquals(1f, Visualizers.lineWeight(0f) * 1080f, 1e-4f)
        assertEquals(8f, Visualizers.lineWeight(1f) * 1080f, 1e-4f)
        // A share of the short side: the 720p preview draws it two thirds as many pixels thick.
        assertEquals(Visualizers.lineWeight(0.5f) * 720f, Visualizers.lineWeight(0.5f) * 1080f * 2f / 3f, 1e-5f)
    }

    @Test
    fun `a narrower spectrum has fewer bars, within limits`() {
        assertEquals(Visualizers.MAX_BARS, Visualizers.bars(1f))
        assertEquals(32, Visualizers.bars(0.5f))
        assertEquals(Visualizers.MIN_BARS, Visualizers.bars(0.05f))
    }

    @Test
    fun `the picture only bounces on the bass, as much as asked`() {
        assertEquals(1f, Visualizers.zoom(1f, 0f), 0f)
        assertEquals(1f, Visualizers.zoom(0f, 1f), 0f)
        assertEquals(1f + Visualizers.MAX_ZOOM, Visualizers.zoom(1f, 1f), 1e-6f)
    }

    @Test
    fun `a shaken picture never uncovers the edge of the frame`() {
        for (shake in listOf(0f, 0.3f, 1f)) {
            // How far past each edge the zoomed picture reaches, as a share of the frame.
            val margin = (1f - 1f / Visualizers.coverZoom(shake)) / 2f
            var t = 0.0
            while (t < 10.0) {
                val (dx, dy) = Visualizers.shake(shake, 1f, t)
                assertTrue(abs(dx) <= margin + 1e-6f && abs(dy) <= margin + 1e-6f)
                t += 0.013
            }
        }
        val (still, stillY) = Visualizers.shake(1f, 0f, 3.0)
        assertEquals(0f, still, 0f)
        assertEquals(0f, stillY, 0f)
    }

    @Test
    fun `presets switch the visualizer on, each with its own shape`() {
        for (preset in VisualizerPreset.entries) {
            val v = Visualizer.preset(preset)
            assertTrue(v.enabled)
            assertEquals(preset, v.preset)
        }
        assertEquals(SpectrumShape.LINE, Visualizer.preset(VisualizerPreset.NIGHTCORE).shape)
        assertEquals(SpectrumShape.CIRCLE, Visualizer.preset(VisualizerPreset.HALO).shape)
        assertEquals(SpectrumShape.BARS, Visualizer.preset(VisualizerPreset.BARS).shape)
        assertEquals(SpectrumShape.NONE, Visualizer.preset(VisualizerPreset.PULSE).shape)
        // Switching on with no preset chosen gives the Nightcore look.
        assertEquals(Visualizer.preset(VisualizerPreset.NIGHTCORE), Visualizer().copy(enabled = true))
    }

    @Test
    fun `no comets at zero, more as the amount rises`() {
        val out = FloatArray(Comets.MAX * Comets.STRIDE)
        fun lit(amount: Float): Int {
            // Count the comets that fly at any time in a minute.
            val seen = BooleanArray(Comets.MAX)
            var t = 0.0
            while (t < 60.0) {
                Comets.at(t, amount, 16f / 9f, out)
                for (i in 0 until Comets.MAX) if (out[i * Comets.STRIDE + 5] > 0f) seen[i] = true
                t += 0.05
            }
            return seen.count { it }
        }
        assertEquals(0, lit(0f))
        assertEquals(1, lit(0.2f))
        assertEquals(2, lit(0.5f))
        assertEquals(3, lit(1f))
    }

    @Test
    fun `comets are placed by the time alone`() {
        val a = FloatArray(Comets.MAX * Comets.STRIDE)
        val b = FloatArray(Comets.MAX * Comets.STRIDE)
        Comets.at(12.345, 1f, 9f / 16f, a)
        Comets.at(99.0, 1f, 9f / 16f, b)
        Comets.at(12.345, 1f, 9f / 16f, b)
        assertArrayEquals(a, b, 0f)
    }

    @Test
    fun `a comet crosses the frame along its own direction, brightest midway`() {
        val out = FloatArray(Comets.MAX * Comets.STRIDE)
        // Find the moment the first comet lights up: dark a millisecond before, lit now.
        var t = 0.0
        var before = 1f
        while (true) {
            Comets.at(t, 1f, 16f / 9f, out)
            if (before == 0f && out[5] > 0f) break
            before = out[5]
            t += 0.001
        }
        val startX = out[0]
        val startY = out[1]
        val dx = out[2]
        val dy = out[3]
        assertEquals(1f, hypot(dx, dy), 1e-5f)
        assertTrue("starts off screen", startX < 0f || startX > 1f)
        Comets.at(t + Comets.FLIGHT_S / 2, 1f, 16f / 9f, out)
        val mid = out[5]
        assertTrue(out[0] in 0f..1f)
        // Moved the way it points: x along dx; y along dy, in frame heights.
        assertTrue((out[0] - startX) * dx > 0f)
        assertTrue((out[1] - startY) * dy >= 0f)
        Comets.at(t + Comets.FLIGHT_S * 0.9, 1f, 16f / 9f, out)
        assertTrue(mid > out[5])
    }

    @Test
    fun `a drag moves the spectrum but never off the frame`() {
        val v = Visualizer(x = 0.5f, y = 0.8f)
        assertEquals(0.6f, v.movedBy(0.1f, 0f).x, 1e-6f)
        assertEquals(0.7f, v.movedBy(0f, -0.1f).y, 1e-6f)
        val far = v.movedBy(-3f, 5f)
        assertEquals(0f, far.x, 0f)
        assertEquals(1f, far.y, 0f)
    }

    @Test
    fun `a pinch grows width and reach together, within their ranges`() {
        val v = Visualizer(size = 0.4f, height = 0.1f)
        val bigger = v.scaledBy(1.5f)
        assertEquals(0.6f, bigger.size, 1e-6f)
        assertEquals(0.15f, bigger.height, 1e-6f)
        val huge = v.scaledBy(100f)
        assertEquals(1f, huge.size, 0f)
        assertEquals(0.5f, huge.height, 0f)
        val tiny = v.scaledBy(0.001f)
        assertEquals(0.05f, tiny.size, 0f)
        assertEquals(0.01f, tiny.height, 0f)
        assertEquals(v, v.scaledBy(0f))
        assertEquals(v, v.scaledBy(Float.NaN))
    }

    @Test
    fun `the frequency slider runs evenly in pitch, both ways`() {
        assertEquals(Visualizer.MIN_HZ, Visualizers.hzAt(0f), 1e-3f)
        assertEquals(Visualizer.MAX_HZ, Visualizers.hzAt(1f), 0.5f)
        // Halfway in pitch between 20 Hz and 16 kHz is their geometric mean.
        assertEquals(kotlin.math.sqrt(Visualizer.MIN_HZ * Visualizer.MAX_HZ), Visualizers.hzAt(0.5f), 0.5f)
        for (hz in listOf(30f, 440f, 12_000f)) assertEquals(hz, Visualizers.hzAt(Visualizers.positionOf(hz)), hz * 1e-4f)
    }

    @Test
    fun `the plan carries the visualizer with the picture, and not in a sound-only export`() {
        val on = project(video("a", 10)).copy(visualizer = Visualizer.preset(VisualizerPreset.HALO))
        val video = (ExportPlanner.plan(on, ExportSettings()) as PlanResult.Ok).plan
        assertEquals(SpectrumShape.CIRCLE, video.visuals!!.visualizer!!.shape)
        val sound = (ExportPlanner.plan(on, ExportSettings(mode = ExportMode.AUDIO_ONLY)) as PlanResult.Ok).plan
        assertNull(sound.visuals)
        val off = (ExportPlanner.plan(project(video("a", 10)), ExportSettings()) as PlanResult.Ok).plan
        assertNull(off.visuals!!.visualizer)
    }

    @Test
    fun `drafts from before the visualizer load with it off, and it survives a round trip`() {
        val json = """{"id":"x","name":"n","createdAt":1,"updatedAt":2}"""
        assertEquals(Visualizer(), ProjectStore.JSON.decodeFromString(Project.serializer(), json).visualizer)
        val p = project(video("a", 3)).copy(visualizer = Visualizer.preset(VisualizerPreset.BARS).copy(color = 0xFF66CCFF))
        val back = ProjectStore.JSON.decodeFromString(Project.serializer(), ProjectStore.JSON.encodeToString(Project.serializer(), p))
        assertEquals(p.visualizer, back.visualizer)
    }
}
