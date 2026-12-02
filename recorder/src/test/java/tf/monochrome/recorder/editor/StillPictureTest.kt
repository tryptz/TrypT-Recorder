package tf.monochrome.recorder.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.editor.export.ExportMode
import tf.monochrome.recorder.editor.export.ExportPlanner
import tf.monochrome.recorder.editor.export.ExportSettings
import tf.monochrome.recorder.editor.export.GifFrameRate
import tf.monochrome.recorder.editor.export.PlanResult
import tf.monochrome.recorder.editor.export.Segment
import tf.monochrome.recorder.editor.model.MediaRef
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.TimelineRate
import tf.monochrome.recorder.editor.model.addAudio
import tf.monochrome.recorder.editor.model.addClips
import tf.monochrome.recorder.editor.model.durationUs
import tf.monochrome.recorder.editor.store.ProjectStore

class StillPictureTest {
    private fun picture(name: String = "art.png", w: Int = 1920, h: Int = 1080) = MediaRef(
        uri = "content://test/$name", displayName = name, durationUs = MediaRef.STILL_MAX_US,
        width = w, height = h, hasVideo = true, hasAudio = false, frameRate = MediaRef.STILL_FPS, stillMime = "image/png",
    )

    private val empty = Project(id = "p", name = "Test", createdAt = 0, updatedAt = 0)

    private fun planOf(p: Project, settings: ExportSettings = ExportSettings()) = (ExportPlanner.plan(p, settings) as PlanResult.Ok).plan

    @Test
    fun `a picture on its own lasts ten seconds`() {
        val p = empty.addClips(listOf(picture()))
        assertEquals(MediaRef.STILL_DEFAULT_US, p.durationUs)
        assertTrue(p.clips.single().source.isStill)
    }

    @Test
    fun `a picture added to a song lasts the song`() {
        val p = empty.addAudio(music("song", 200), 0).addClips(listOf(picture()))
        assertEquals(200 * SEC, p.durationUs)
    }

    @Test
    fun `a song added to a picture stretches the picture to the end of the song`() {
        val p = empty.addClips(listOf(picture())).addAudio(music("song", 185), 0)
        assertEquals(185 * SEC, p.durationUs)
        // A song placed later runs the picture to where that song ends.
        val later = p.addAudio(music("outro", 30), 170 * SEC)
        assertEquals(200 * SEC, later.durationUs)
    }

    @Test
    fun `a picture is never shortened, nor stretched past an hour, nor is a video`() {
        val long = empty.addClips(listOf(picture()))
        val cut = long.copy(clips = listOf(long.clips.single().copy(trimEndUs = 300 * SEC)))
        assertEquals(300 * SEC, cut.addAudio(music("short", 60), 0).durationUs)
        assertEquals(MediaRef.STILL_MAX_US, long.addAudio(music("mix", 2 * 3600), 0).durationUs)
        val video = project(video("clip", 20)).addAudio(music("song", 120), 0)
        assertEquals(20 * SEC, video.durationUs)
    }

    @Test
    fun `a picture is planned as a still image for the clip's length`() {
        val p = empty.addAudio(music("song", 120), 0).addClips(listOf(picture()))
        val media = (planOf(p).primary.single() as Segment.Media).media
        assertEquals("image/png", media.stillMime)
        assertEquals(120 * SEC, media.durationUs)
        assertEquals(0L, media.clipStartUs)
        assertEquals(120 * SEC, media.clipEndUs)
        assertEquals(1f, media.speed)
        assertEquals(60, media.stillFps)
    }

    @Test
    fun `a picture is drawn at the export's own frame rate, or the gif's`() {
        val p = empty.addClips(listOf(picture()))
        fun fps(s: ExportSettings) = (planOf(p, s).primary.single() as Segment.Media).media.stillFps
        assertEquals(30, fps(ExportSettings(frameRate = TimelineRate.FPS_2997)))
        assertEquals(24, fps(ExportSettings(frameRate = TimelineRate.FPS_24)))
        assertEquals(15, fps(ExportSettings(mode = ExportMode.GIF, gifFrameRate = GifFrameRate.FPS_15)))
    }

    @Test
    fun `the video takes the picture's shape and a smooth frame rate`() {
        val portrait = empty.addClips(listOf(picture(w = 1080, h = 1920)))
        val visuals = planOf(portrait).visuals!!
        assertEquals(1080, visuals.width)
        assertEquals(1920, visuals.height)
        assertEquals(60f, ExportPlanner.outputFrameRate(portrait), 0f)
    }

    @Test
    fun `a song and a picture make a sound-only export of the song`() {
        val p = empty.addClips(listOf(picture())).addAudio(music("song", 90), 0)
        val plan = planOf(p, ExportSettings(mode = ExportMode.AUDIO_ONLY))
        assertTrue(plan.primary.isEmpty())
        assertEquals(1, plan.lanes.size)
        assertEquals(90 * SEC, plan.durationUs)
    }

    @Test
    fun `drafts from before pictures load their media as video`() {
        val json = """{"uri":"content://x","displayName":"a.mp4","durationUs":5000000}"""
        val ref = ProjectStore.JSON.decodeFromString(MediaRef.serializer(), json)
        assertNull(ref.stillMime)
        assertTrue(!ref.isStill)
    }
}
