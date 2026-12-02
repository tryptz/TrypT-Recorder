package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.export.ExportMode
import tf.monochrome.recorder.editor.export.ExportPlan
import tf.monochrome.recorder.editor.export.ExportPlanner
import tf.monochrome.recorder.editor.export.ExportQuality
import tf.monochrome.recorder.editor.export.ExportResolution
import tf.monochrome.recorder.editor.export.ExportSettings
import tf.monochrome.recorder.editor.export.GifFrameRate
import tf.monochrome.recorder.editor.export.GifSize
import tf.monochrome.recorder.editor.export.PlanResult
import tf.monochrome.recorder.editor.export.PlannedFrameRate
import tf.monochrome.recorder.editor.export.PlannedText
import tf.monochrome.recorder.editor.export.Segment
import tf.monochrome.recorder.editor.model.AspectPreset
import tf.monochrome.recorder.editor.model.CanvasSettings
import tf.monochrome.recorder.editor.model.CropInsets
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.TextPosition
import tf.monochrome.recorder.editor.model.TimelineRate
import tf.monochrome.recorder.editor.model.VideoLook
import tf.monochrome.recorder.editor.model.addAudio
import tf.monochrome.recorder.editor.model.addText
import tf.monochrome.recorder.editor.model.detachAudio
import tf.monochrome.recorder.editor.model.moveAudio
import tf.monochrome.recorder.editor.model.setClipSpeed
import tf.monochrome.recorder.editor.model.setClipVolume
import tf.monochrome.recorder.editor.store.ProjectStore
import tf.monochrome.recorder.media.VideoCodec

class ExportPlannerTest {
    private fun plan(p: Project, mode: ExportMode = ExportMode.VIDEO, res: ExportResolution = ExportResolution.ORIGINAL): ExportPlan =
        (ExportPlanner.plan(p, ExportSettings(mode = mode, resolution = res)) as PlanResult.Ok).plan

    private val ExportPlan.media get() = primary.filterIsInstance<Segment.Media>().map { it.media }

    @Test
    fun `nothing to export without clips`() {
        val r = ExportPlanner.plan(Project("p", "x", 0, 0), ExportSettings())
        assertEquals(PlanResult.Nothing(PlanResult.Reason.NO_CLIPS), r)
    }

    @Test
    fun `plain export keeps picture and sound`() {
        val pl = plan(project(video("a", 10), video("b", 5)))
        assertTrue(pl.primaryHasVideo)
        assertTrue(pl.primaryHasAudio)
        assertEquals(15 * SEC, pl.durationUs)
        assertEquals(listOf(0L, 10 * SEC), pl.media.map { it.timelineStartUs })
        assertTrue(pl.media.none { it.removeAudio || it.removeVideo })
        assertTrue(pl.lanes.isEmpty())
    }

    @Test
    fun `detached sound leaves the picture silent and plays from a lane at the same time`() {
        val base = project(video("a", 4), video("b", 6))
        val p = base.detachAudio(base.clips[1].id)
        val pl = plan(p)
        assertEquals(listOf(false, true), pl.media.map { it.removeAudio })
        val lane = pl.lanes.single()
        assertEquals(Segment.Gap(4 * SEC), lane[0])
        val piece = (lane[1] as Segment.Media).media
        assertTrue("the lane takes only the sound", piece.removeVideo)
        assertFalse(piece.removeAudio)
        assertEquals(4 * SEC, piece.timelineStartUs)
    }

    @Test
    fun `never strips an item of both tracks`() {
        val base = project(video("a", 4), video("b", 6, audio = false))
        val p = base.detachAudio(base.clips[0].id).setClipVolume(base.clips[1].id, 0f)
        for (mode in ExportMode.entries) {
            val r = ExportPlanner.plan(p, ExportSettings(mode = mode))
            if (r !is PlanResult.Ok) continue
            val all = r.plan.primary + r.plan.lanes.flatten()
            all.filterIsInstance<Segment.Media>().forEach { assertFalse("$mode", it.media.removeAudio && it.media.removeVideo) }
        }
    }

    @Test
    fun `video only drops every sound`() {
        val p = project(video("a", 10)).addAudio(music("song", 5), 0)
        val pl = plan(p, ExportMode.VIDEO_ONLY)
        assertFalse(pl.hasAudio)
        assertTrue(pl.media.all { it.removeAudio })
        assertTrue(pl.lanes.isEmpty())
    }

    @Test
    fun `audio only keeps timing with gaps for silent clips`() {
        val base = project(video("a", 4, audio = false), video("b", 6))
        val pl = plan(base, ExportMode.AUDIO_ONLY)
        assertNull(pl.visuals)
        assertFalse(pl.primaryHasVideo)
        assertEquals(Segment.Gap(4 * SEC), pl.primary[0])
        val m = (pl.primary[1] as Segment.Media).media
        assertTrue(m.removeVideo)
        assertFalse(m.removeAudio)
    }

    @Test
    fun `audio only needs some audio`() {
        val r = ExportPlanner.plan(project(video("a", 4, audio = false)), ExportSettings(mode = ExportMode.AUDIO_ONLY))
        assertEquals(PlanResult.Nothing(PlanResult.Reason.NO_AUDIO), r)
    }

    @Test
    fun `audio only with only lanes skips the empty main track`() {
        val base = project(video("a", 10))
        val p = base.detachAudio(base.clips[0].id)
        val pl = plan(p, ExportMode.AUDIO_ONLY)
        assertTrue(pl.primary.isEmpty())
        assertEquals(1, pl.lanes.size)
    }

    @Test
    fun `music past the end of the video is cut off there`() {
        val p = project(video("a", 10)).addAudio(music("song", 60), 0).let { it.moveAudio(it.audio[0].id, 4 * SEC) }
        val piece = (plan(p).lanes.single()[1] as Segment.Media).media
        assertEquals(6 * SEC, piece.clipEndUs - piece.clipStartUs)
        assertEquals(6 * SEC, piece.durationUs)
    }

    @Test
    fun `music starting after the end is dropped`() {
        val p = project(video("a", 10)).addAudio(music("song", 5), 0).let { it.moveAudio(it.audio[0].id, 11 * SEC) }
        assertTrue(plan(p).lanes.isEmpty())
    }

    @Test
    fun `speed shortens the timeline but not the source range`() {
        val base = project(video("a", 10))
        val p = base.setClipSpeed(base.clips[0].id, 2f)
        val m = plan(p).media.single()
        assertEquals(2f, m.speed)
        assertEquals(10 * SEC, m.clipEndUs)
        assertEquals(5 * SEC, m.durationUs)
    }

    @Test
    fun `canvas follows crop, rotation, aspect and resolution`() {
        val portrait = CanvasSettings()
        assertEquals(1080 to 2400, ExportPlanner.canvasSize(1080, 2400, portrait, ExportResolution.ORIGINAL))
        assertEquals(720 to 1600, ExportPlanner.canvasSize(1080, 2400, portrait, ExportResolution.P720))
        assertEquals(2400 to 1080, ExportPlanner.canvasSize(1080, 2400, portrait.copy(rotation = 90), ExportResolution.ORIGINAL))
        assertEquals(1080 to 1080, ExportPlanner.canvasSize(1080, 2400, portrait.copy(aspect = AspectPreset.SQUARE), ExportResolution.ORIGINAL))
        assertEquals(1920 to 1080, ExportPlanner.canvasSize(1080, 2400, portrait.copy(aspect = AspectPreset.WIDE), ExportResolution.P1080))
        val cropped = portrait.copy(crop = CropInsets(top = 0.25f, bottom = 0.25f))
        assertEquals(1080 to 1200, ExportPlanner.canvasSize(1080, 2400, cropped, ExportResolution.ORIGINAL))
        // Over-large sources are held to what encoders accept, and stay even.
        val (w, h) = ExportPlanner.canvasSize(7681, 4321, portrait, ExportResolution.ORIGINAL)
        assertEquals(3840, w)
        assertEquals(0, h % 2)
    }

    @Test
    fun `titles are clamped to the timeline and scaled to the canvas`() {
        val p = project(video("a", 10)).addText("Hi", 8 * SEC, 5 * SEC).addText("  ", 0)
        val t = plan(p, res = ExportResolution.P720).visuals!!.texts.single()
        assertEquals(10 * SEC, t.endUs)
        assertEquals(0.65f * 720 / 1080f, t.scale, 1e-4f)
    }

    @Test
    fun `grain reaches the picture, held to its range`() {
        assertNull(plan(project(video("a", 10))).visuals!!.grain)
        val p = project(video("a", 10)).copy(look = VideoLook(grain = 1.5f, grainSize = -0.2f))
        val g = plan(p).visuals!!.grain!!
        assertEquals(1f, g.amount)
        assertEquals(0f, g.size)
        assertFalse("never exported as grain-only", g.solo)
        // Silent video and GIF carry it too.
        assertEquals(1f, plan(p, ExportMode.GIF).visuals!!.grain!!.amount)
    }

    @Test
    fun `whole-video fades are held to half the length`() {
        val p = project(video("a", 10)).copy(look = VideoLook(fadeInUs = 9 * SEC, fadeOutUs = 1 * SEC))
        val v = plan(p).visuals!!
        assertEquals(5 * SEC, v.fadeInUs)
        assertEquals(1 * SEC, v.fadeOutUs)
    }

    @Test
    fun `fade gain ramps in and out`() {
        assertEquals(0f, ExportPlanner.fadeGain(0, 10 * SEC, 2 * SEC, 2 * SEC), 1e-6f)
        assertEquals(0.5f, ExportPlanner.fadeGain(1 * SEC, 10 * SEC, 2 * SEC, 2 * SEC), 1e-6f)
        assertEquals(1f, ExportPlanner.fadeGain(5 * SEC, 10 * SEC, 2 * SEC, 2 * SEC), 1e-6f)
        assertEquals(0.25f, ExportPlanner.fadeGain(9_500_000, 10 * SEC, 2 * SEC, 2 * SEC), 1e-6f)
        assertEquals(1f, ExportPlanner.fadeGain(0, 10 * SEC, 0, 0), 1e-6f)
    }

    @Test
    fun `export bitrate is sized for the frame rate actually exported`() {
        val hfr = project(video("a", 10).copy(frameRate = 165f))
        assertEquals(165f, ExportPlanner.outputFrameRate(hfr), 0.01f)
        // Twice as fast is twice the frames per second, held to 240.
        assertEquals(240f, ExportPlanner.outputFrameRate(hfr.setClipSpeed(hfr.clips[0].id, 2f)), 0.01f)
        // Unknown rate (older drafts): assume 60.
        assertEquals(60f, ExportPlanner.outputFrameRate(project(video("b", 10))), 0.01f)
        val at165 = plan(hfr, res = ExportResolution.P720).videoBitrate
        val at60 = plan(project(video("b", 10)), res = ExportResolution.P720).videoBitrate
        assertEquals(165.0 / 60.0, at165.toDouble() / at60, 0.01)
    }

    @Test
    fun `a chosen frame rate is carried by video exports and sizes their bitrate`() {
        val p = project(video("a", 10).copy(frameRate = 165f))
        fun planAt(rate: TimelineRate?, mode: ExportMode = ExportMode.VIDEO, flow: Boolean = true) = (
            ExportPlanner.plan(p, ExportSettings(mode = mode, resolution = ExportResolution.P720, frameRate = rate, opticalFlow = flow))
                as PlanResult.Ok
            ).plan
        // Left alone, every source frame is kept and nothing is retimed.
        assertNull(planAt(null).frameRate)
        assertEquals(PlannedFrameRate(60, 1, opticalFlow = true), planAt(TimelineRate.FPS_60).frameRate)
        assertEquals(PlannedFrameRate(30_000, 1_001, opticalFlow = false), planAt(TimelineRate.FPS_2997, flow = false).frameRate)
        assertEquals(PlannedFrameRate(24, 1, opticalFlow = true), planAt(TimelineRate.FPS_24, ExportMode.VIDEO_ONLY).frameRate)
        // Fewer frames a second need fewer bits; more need more.
        assertEquals(60.0 / 165.0, planAt(TimelineRate.FPS_60).videoBitrate.toDouble() / planAt(null).videoBitrate, 0.01)
        val slow = project(video("b", 10).copy(frameRate = 30f))
        fun slowAt(rate: TimelineRate?) =
            (ExportPlanner.plan(slow, ExportSettings(resolution = ExportResolution.P480, frameRate = rate)) as PlanResult.Ok).plan.videoBitrate
        assertEquals(4.0, slowAt(TimelineRate.FPS_120).toDouble() / slowAt(null), 0.01)
        // A GIF has its own frame rate, and sound has none.
        assertNull(planAt(TimelineRate.FPS_60, ExportMode.GIF).frameRate)
        assertNull(planAt(TimelineRate.FPS_60, ExportMode.AUDIO_ONLY).frameRate)
    }

    @Test
    fun `exports keep the recorder's 320 kbps audio`() {
        assertEquals(320_000, plan(project(video("a", 10))).audioBitrate)
        assertEquals(320_000, plan(project(video("a", 10)), ExportMode.AUDIO_ONLY).audioBitrate)
    }

    private fun gif(p: Project, size: GifSize = GifSize.MEDIUM, fps: GifFrameRate = GifFrameRate.FPS_15, quality: ExportQuality = ExportQuality.STANDARD): ExportPlan =
        (ExportPlanner.plan(p, ExportSettings(mode = ExportMode.GIF, quality = quality, gifSize = size, gifFrameRate = fps)) as PlanResult.Ok).plan

    @Test
    fun `a gif is a silent picture at the gif's size and frame rate`() {
        val pl = gif(project(video("a", 10)).addAudio(music("song", 5), 0), fps = GifFrameRate.FPS_20)
        assertTrue(pl.primaryHasVideo)
        assertFalse(pl.hasAudio)
        assertTrue(pl.media.all { it.removeAudio })
        assertTrue(pl.lanes.isEmpty())
        assertEquals(480 to 1066, pl.visuals!!.width to pl.visuals!!.height)
        assertEquals(20, pl.gifFrameRate)
        assertEquals(10 * SEC, pl.durationUs)
    }

    @Test
    fun `a gif keeps the canvas edits`() {
        val p = project(video("a", 10)).copy(canvas = CanvasSettings(aspect = AspectPreset.SQUARE))
        val v = gif(p, GifSize.SMALL).visuals!!
        assertEquals(320 to 320, v.width to v.height)
    }

    @Test
    fun `a gif is never bigger than its source`() {
        val small = project(video("a", 10, w = 360, h = 640))
        val v = gif(small, GifSize.LARGE).visuals!!
        assertEquals(360 to 640, v.width to v.height)
    }

    @Test
    fun `a gif's source video is rendered at high quality whatever the setting`() {
        val p = project(video("a", 10).copy(frameRate = 60f))
        val pl = gif(p, quality = ExportQuality.LOW)
        val v = pl.visuals!!
        assertEquals(ExportPlanner.bitrate(v.width, v.height, ExportQuality.HIGH, 60f), pl.videoBitrate)
    }

    @Test
    fun `a video export carries its codec and is given that codec's share of the bits`() {
        val p = project(video("a", 10).copy(frameRate = 60f))
        fun planIn(codec: VideoCodec, mode: ExportMode = ExportMode.VIDEO) =
            (ExportPlanner.plan(p, ExportSettings(mode = mode, resolution = ExportResolution.P720, videoCodec = codec)) as PlanResult.Ok).plan
        assertEquals(VideoCodec.H264, plan(p).videoCodec)
        assertEquals(VideoCodec.H265, planIn(VideoCodec.H265).videoCodec)
        assertEquals(VideoCodec.AV1, planIn(VideoCodec.AV1, ExportMode.VIDEO_ONLY).videoCodec)
        val v = planIn(VideoCodec.AV1).visuals!!
        assertEquals(ExportPlanner.bitrate(v.width, v.height, ExportQuality.STANDARD, 60f, VideoCodec.AV1), planIn(VideoCodec.AV1).videoBitrate)
        assertEquals(0.75, planIn(VideoCodec.H265).videoBitrate.toDouble() / planIn(VideoCodec.H264).videoBitrate, 0.01)
        assertEquals(0.65, planIn(VideoCodec.AV1).videoBitrate.toDouble() / planIn(VideoCodec.H264).videoBitrate, 0.01)
    }

    @Test
    fun `a gif's source video is always H264, whatever codec is chosen`() {
        val p = project(video("a", 10).copy(frameRate = 60f))
        val pl = (ExportPlanner.plan(p, ExportSettings(mode = ExportMode.GIF, videoCodec = VideoCodec.AV1)) as PlanResult.Ok).plan
        assertEquals(VideoCodec.H264, pl.videoCodec)
        val v = pl.visuals!!
        assertEquals(ExportPlanner.bitrate(v.width, v.height, ExportQuality.HIGH, 60f), pl.videoBitrate)
    }

    @Test
    fun `an export queued before codecs could be chosen comes back as H264`() {
        val old = """{"mode":"VIDEO","resolution":"P720","quality":"HIGH"}"""
        assertEquals(VideoCodec.H264, ProjectStore.JSON.decodeFromString(ExportSettings.serializer(), old).videoCodec)
        val av1 = ExportSettings(videoCodec = VideoCodec.AV1)
        val json = ProjectStore.JSON.encodeToString(ExportSettings.serializer(), av1)
        assertEquals(av1, ProjectStore.JSON.decodeFromString(ExportSettings.serializer(), json))
    }

    private fun title(name: String, from: Long, to: Long) =
        PlannedText(name, from * SEC, to * SEC, TextPosition.BOTTOM, 1f, 0xFFFFFF, background = false)

    private fun names(slots: List<List<PlannedText>>) = slots.map { slot -> slot.map { it.text } }

    @Test
    fun `captions one after another share a single overlay, in time order`() {
        // Listed out of order, and each ending as the next begins.
        val captions = listOf(title("c", 4, 6), title("a", 0, 2), title("b", 2, 4), title("d", 9, 10))
        assertEquals(listOf(listOf("a", "b", "c", "d")), names(ExportPlanner.textSlots(captions)))
        // However many: Media3 takes 15 overlays, a subtitle file has hundreds of lines.
        val many = List(400) { title("line $it", it * 2L, it * 2L + 2) }
        assertEquals(1, ExportPlanner.textSlots(many).size)
        assertEquals(emptyList<List<PlannedText>>(), ExportPlanner.textSlots(emptyList()))
    }

    @Test
    fun `titles on screen together get an overlay each, the later-listed drawn over the earlier`() {
        val under = title("under", 0, 10)
        val over = title("over", 5, 15)
        assertEquals(listOf(listOf("under"), listOf("over")), names(ExportPlanner.textSlots(listOf(under, over))))
        // The order is the list's, not time's: listed first is drawn first.
        assertEquals(listOf(listOf("over"), listOf("under")), names(ExportPlanner.textSlots(listOf(over, under))))
        // A long title under a run of captions: the captions still share one overlay, above it.
        val mixed = listOf(title("banner", 0, 20), title("a", 0, 5), title("b", 5, 10), title("c", 12, 18))
        assertEquals(listOf(listOf("banner"), listOf("a", "b", "c")), names(ExportPlanner.textSlots(mixed)))
        // One listed after two that overlap goes above both, though the lower overlay is free by then.
        val stacked = listOf(title("a", 0, 10), title("b", 5, 12), title("c", 11, 14))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), names(ExportPlanner.textSlots(stacked)))
        // And no overlay ever holds two titles that share a moment.
        val random = java.util.Random(4)
        val crowd = List(120) { i -> val from = random.nextInt(60).toLong(); title("t$i", from, from + 1 + random.nextInt(8)) }
        val slots = ExportPlanner.textSlots(crowd)
        assertEquals(crowd.size, slots.sumOf { it.size })
        for (slot in slots) slot.zipWithNext { a, b -> assertTrue(a.endUs <= b.startUs) }
        for (i in crowd.indices) for (j in 0 until i) {
            if (crowd[j].startUs < crowd[i].endUs && crowd[i].startUs < crowd[j].endUs) {
                assertTrue(slots.indexOfFirst { crowd[j] in it } < slots.indexOfFirst { crowd[i] in it })
            }
        }
    }

    @Test
    fun `a clip is given only the titles that can show over it`() {
        val titles = listOf(title("intro", 0, 3), title("middle", 10, 12), title("end", 28, 30))
        assertEquals(listOf(listOf("middle")), names(ExportPlanner.textSlots(titles, fromUs = 8 * SEC, toUs = 20 * SEC)))
        // Still over it by a moment at either end; gone when it only touches.
        assertEquals(listOf(listOf("intro", "middle")), names(ExportPlanner.textSlots(titles, fromUs = 3 * SEC - 1, toUs = 10 * SEC + 1)))
        assertEquals(emptyList<List<String>>(), names(ExportPlanner.textSlots(titles, fromUs = 3 * SEC, toUs = 10 * SEC)))
        assertEquals(emptyList<List<String>>(), names(ExportPlanner.textSlots(titles, fromUs = 13 * SEC, toUs = 27 * SEC)))
    }

    @Test
    fun `an overlay holds the title that last began, and the first until one has`() {
        val starts = longArrayOf(2 * SEC, 6 * SEC, 6 * SEC + 1, 20 * SEC)
        assertEquals(0, ExportPlanner.slotIndexAt(starts, 0))
        assertEquals(0, ExportPlanner.slotIndexAt(starts, 2 * SEC))
        assertEquals(0, ExportPlanner.slotIndexAt(starts, 6 * SEC - 1))
        assertEquals(1, ExportPlanner.slotIndexAt(starts, 6 * SEC))
        assertEquals(2, ExportPlanner.slotIndexAt(starts, 6 * SEC + 1))
        assertEquals(2, ExportPlanner.slotIndexAt(starts, 19 * SEC))
        assertEquals(3, ExportPlanner.slotIndexAt(starts, 20 * SEC))
        assertEquals(3, ExportPlanner.slotIndexAt(starts, Long.MAX_VALUE))
        assertEquals(0, ExportPlanner.slotIndexAt(longArrayOf(5 * SEC), -1))
        // Against the plain rule, for every length.
        val random = java.util.Random(9)
        repeat(200) {
            val sorted = LongArray(1 + random.nextInt(12)) { random.nextInt(50).toLong() }.also { it.sort() }
            val at = random.nextInt(60).toLong() - 5
            assertEquals(sorted.indexOfLast { it <= at }.coerceAtLeast(0), ExportPlanner.slotIndexAt(sorted, at))
        }
    }

    @Test
    fun `only gif exports carry a gif frame rate`() {
        val p = project(video("a", 10))
        for (mode in ExportMode.entries.filter { it != ExportMode.GIF }) {
            assertNull("$mode", (ExportPlanner.plan(p, ExportSettings(mode = mode)) as PlanResult.Ok).plan.gifFrameRate)
        }
    }

    @Test
    fun `boosting saturates instead of wrapping`() {
        assertEquals(Short.MAX_VALUE, ExportPlanner.scaleSample(30_000, 2f))
        assertEquals(Short.MIN_VALUE, ExportPlanner.scaleSample(-30_000, 2f))
        assertEquals(500.toShort(), ExportPlanner.scaleSample(1_000, 0.5f))
    }
}
