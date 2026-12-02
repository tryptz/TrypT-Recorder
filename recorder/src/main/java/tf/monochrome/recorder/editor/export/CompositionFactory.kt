@file:OptIn(UnstableApi::class)

package tf.monochrome.recorder.editor.export

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import tf.monochrome.recorder.editor.model.CubeLut
import tf.monochrome.recorder.editor.model.Filter
import tf.monochrome.recorder.editor.model.OverlayClip
import tf.monochrome.recorder.editor.model.PictureTransform
import tf.monochrome.recorder.editor.model.RecorderLinkTarget

/**
 * Maps an [ExportPlan] onto a Media3 [Composition]. The same Composition is
 * played by the editor's CompositionPlayer and rendered by Transformer, so
 * the preview is the export.
 *
 * Every per-item effect list is built fresh: overlays hold GL textures that
 * are released with the item's shader program, and must not be shared.
 */
object CompositionFactory {
    internal fun build(
        context: Context,
        plan: ExportPlan,
        preview: Boolean = false,
        music: MusicLinkTimeline? = null,
    ): Composition {
        val sequences = mutableListOf<EditedMediaItemSequence>()
        val visuals = plan.visuals
        val hasOverlay = visuals != null && plan.overlays.isNotEmpty()
        // The preview shows the source's own frames: making frames is far too slow to play back live.
        val frameRate = plan.frameRate.takeUnless { preview }
        val overlayLanes = plan.overlays.groupBy { it.layer }.toSortedMap(reverseOrder()).values.toList()
        // CompositionPlayer generates a silent audio input even for video-only
        // sequences. Normalize those to the same role format as decoded audio.
        val routePreviewSilence = preview && plan.mixer != null
        for (lane in overlayLanes) sequences += overlaySequence(context, lane, plan.durationUs, routePreviewSilence)
        if (plan.primary.isNotEmpty()) {
            val types = buildSet {
                if (plan.primaryHasVideo) add(C.TRACK_TYPE_VIDEO)
                if (plan.primaryHasAudio) add(C.TRACK_TYPE_AUDIO)
            }
            sequences += sequence(context, types, plan.primary, plan.primaryHasAudio || routePreviewSilence, preview) { media ->
                videoEffects(visuals, media, finish = !hasOverlay, music = music, frameRate = frameRate)
            }
        }
        for (lane in plan.lanes) {
            sequences += sequence(context, setOf(C.TRACK_TYPE_AUDIO), lane, routesAudio = true) { emptyList() }
        }
        return Composition.Builder(sequences).apply {
            val hasLut = plan.primary.any {
                val grade = (it as? Segment.Media)?.media?.picture?.grade
                grade != null && !grade.bypass && grade.lut != null && grade.lutMix > 0f
            }
            if (hasOverlay || hasLut) setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            if (hasOverlay) {
                setVideoCompositorSettings(PictureInPictureCompositor(visuals, overlayLanes))
            }
            if (plan.mixer != null || hasOverlay) {
                setEffects(Effects(
                    if (plan.mixer != null) listOf(UnpackMaster()) else emptyList(),
                    if (hasOverlay) {
                        // Layers are joined before this point, so the whole timeline is one stream of frames.
                        val slowest = plan.primary.minOfOrNull { (it as? Segment.Media)?.media?.timing?.lowestRate ?: 1f } ?: 1f
                        listOfNotNull(frameRate?.let { FrameInterpolation(it, 0, plan.durationUs, FrameRetimer.holdGapUs(slowest)) }) +
                            finishingEffects(visuals, music)
                    } else emptyList(),
                ))
            }
        }.build()
    }

    // The first video input supplies the compositor's timestamps and is drawn on top.
    private fun overlaySequence(
        context: Context,
        clips: List<OverlayClip>,
        durationUs: Long,
        routesAudio: Boolean,
    ): EditedMediaItemSequence {
        val builder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        var cursor = 0L
        for (clip in clips) {
            if (clip.startUs > cursor) addGap(builder, context, clip.startUs - cursor, routesAudio)
            val media = PlannedMedia(
                uri = clip.source.uri,
                sourceDurationUs = clip.source.durationUs,
                clipStartUs = clip.trimStartUs,
                clipEndUs = clip.trimEndUs,
                speed = 1f,
                removeAudio = true,
                removeVideo = false,
                gain = 1f,
                fadeInUs = 0,
                fadeOutUs = 0,
                timelineStartUs = clip.startUs,
                durationUs = clip.durationUs,
            )
            builder.addItem(item(media, emptyList(), routesAudio))
            cursor = clip.endUs
        }
        if (cursor < durationUs) addGap(builder, context, durationUs - cursor, routesAudio)
        return builder.build()
    }

    private class PictureInPictureCompositor(
        private val canvas: PlannedVisuals,
        lanes: List<List<OverlayClip>>,
    ) : VideoCompositorSettings {
        private val normal = StaticOverlaySettings.Builder().build()
        private val hidden = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
        private val positions = lanes.map { lane -> lane.map { clip ->
            val fit = minOf(
                canvas.width.toFloat() / clip.source.width.coerceAtLeast(1),
                canvas.height.toFloat() / clip.source.height.coerceAtLeast(1),
            ) * clip.scale
            clip to StaticOverlaySettings.Builder()
                .setScale(fit, fit)
                .setBackgroundFrameAnchor(clip.x, clip.y)
                .setAlphaScale(clip.opacity)
                .build()
        } }

        override fun getOutputSize(inputSizes: List<Size>): Size = Size(canvas.width, canvas.height)

        override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
            val lane = positions.getOrNull(inputId) ?: return normal
            return lane.firstOrNull { (clip, _) ->
                presentationTimeUs in clip.startUs until clip.endUs
            }?.second ?: hidden
        }
    }

    private fun sequence(
        context: Context,
        types: Set<Int>,
        segments: List<Segment>,
        routesAudio: Boolean,
        preview: Boolean = false,
        effects: (PlannedMedia) -> List<Effect>,
    ): EditedMediaItemSequence {
        val b = EditedMediaItemSequence.Builder(types)
        for (s in segments) {
            when (s) {
                is Segment.Gap -> addGap(b, context, s.durationUs, routesAudio)
                is Segment.Media -> b.addItem(item(
                    s.media,
                    if (s.media.removeVideo) emptyList() else effects(s.media),
                    routesAudio,
                    stillFps = if (preview) PREVIEW_STILL_FPS else s.media.stillFps,
                ))
            }
        }
        return b.build()
    }

    /**
     * A picture in the preview is drawn this often: smooth enough to judge a
     * visualizer by, at half the work of an export's default.
     */
    private const val PREVIEW_STILL_FPS = 30

    private fun addGap(
        builder: EditedMediaItemSequence.Builder,
        context: Context,
        durationUs: Long,
        routesAudio: Boolean,
    ) {
        if (!routesAudio) {
            builder.addGap(durationUs)
            return
        }
        var remaining = durationUs
        while (remaining > 0) {
            val part = minOf(remaining, MixerSilence.MAX_DURATION_US)
            builder.addItem(silentAudio(context, part))
            remaining -= part
        }
    }

    private fun silentAudio(context: Context, durationUs: Long): EditedMediaItem {
        val file = MixerSilence.asset(context, durationUs)
        val assetDuration = (file.length() - 44) * 1_000_000 / (MIX_SAMPLE_RATE * 2)
        return item(
            PlannedMedia(
                uri = file.toURI().toString(),
                sourceDurationUs = assetDuration,
                clipStartUs = 0,
                clipEndUs = durationUs,
                speed = 1f,
                removeAudio = false,
                removeVideo = false,
                gain = 1f,
                fadeInUs = 0,
                fadeOutUs = 0,
                timelineStartUs = 0,
                durationUs = durationUs,
            ),
            emptyList(),
            routesAudio = true,
            silent = true,
        )
    }

    private fun item(
        m: PlannedMedia,
        videoEffects: List<Effect>,
        routesAudio: Boolean = false,
        silent: Boolean = false,
        stillFps: Int = m.stillFps,
    ): EditedMediaItem {
        m.stillMime?.let { mime -> return still(m, mime, videoEffects, routesAudio, stillFps) }
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionUs(m.clipStartUs)
            // Up to the end of the file: let the file say where that is, rather
            // than trusting a millisecond-rounded duration from its metadata.
            .setEndPositionUs(if (m.clipEndUs >= m.sourceDurationUs) C.TIME_END_OF_SOURCE else m.clipEndUs)
            .build()
        val mediaItem = MediaItem.Builder().setUri(m.uri).setClippingConfiguration(clipping).build()
        val audio = buildList<AudioProcessor> {
            if (routesAudio) {
                if (!m.removeAudio && (m.gain != 1f || m.fadeInUs > 0 || m.fadeOutUs > 0)) {
                    add(VolumeEnvelope(m.gain, m.fadeInUs, m.fadeOutUs, m.durationUs))
                }
                add(SonicAudioProcessor().apply { setOutputSampleRateHz(MIX_SAMPLE_RATE) })
                // A gap's silence file, or an item whose sound is removed (Media3 feeds it
                // silence): nothing to route, so the router only writes zeros.
                add(RouteAudio(m.role, silent = silent || m.removeAudio))
            }
        }
        return EditedMediaItem.Builder(mediaItem)
            // CompositionPlayer needs every item's length up front.
            .setDurationUs(m.sourceDurationUs)
            .setRemoveAudio(m.removeAudio)
            .setRemoveVideo(m.removeVideo)
            .setEffects(Effects(audio, videoEffects))
            .apply {
                if (m.speedKeys.isNotEmpty()) setSpeed(RampSpeed(m.timing, m.pictureSourceStartUs))
                else if (m.speed != 1f) setSpeed(ConstantSpeed(m.speed))
            }
            .build()
    }

    /**
     * A still picture as Media3 takes one: its type given rather than
     * guessed, shown for the clip's length, at [fps] frames a second. Media3
     * turns it upright by its EXIF orientation, as MediaProbe measured it.
     * It has no sound; with the mixer on, its place on the main track is
     * routed as silence like any other item whose sound is removed.
     */
    private fun still(m: PlannedMedia, mime: String, videoEffects: List<Effect>, routesAudio: Boolean, fps: Int): EditedMediaItem {
        val ms = ((m.durationUs + 500) / 1000).coerceAtLeast(1)
        val mediaItem = MediaItem.Builder().setUri(m.uri).setMimeType(mime).setImageDurationMs(ms).build()
        val audio = if (routesAudio) {
            listOf(SonicAudioProcessor().apply { setOutputSampleRateHz(MIX_SAMPLE_RATE) }, RouteAudio(m.role, silent = true))
        } else {
            emptyList()
        }
        return EditedMediaItem.Builder(mediaItem)
            .setDurationUs(ms * 1000)
            .setFrameRate(fps.coerceAtLeast(1))
            .setEffects(Effects(audio, videoEffects))
            .build()
    }

    /**
     * Geometry first (crop, rotate/flip, fit to the canvas), then colour at
     * output size where it is cheapest, then the music visualizer, then
     * grain, then fades and titles on top — so a fade ends on clean black and
     * titles stay crisp, and the visualizer's bounce never moves a title.
     *
     * A chosen frame rate is applied after the clip's own picture is finished
     * and before anything laid over the whole timeline: frames are made from
     * the graded picture, and grain, fades and titles are then drawn fresh on
     * every one of them rather than being moved about with the motion.
     */
    private fun videoEffects(
        v: PlannedVisuals?, media: PlannedMedia, finish: Boolean, music: MusicLinkTimeline?,
        frameRate: PlannedFrameRate? = null,
    ): List<Effect> {
        if (v == null) return emptyList()
        val out = mutableListOf<Effect>()
        media.picture.trackedCover?.let { track ->
            out += OverlayEffect(listOf(SolidCover { presentationTimeUs ->
                track.at(media.timing.sourceAt(presentationTimeUs - media.timelineStartUs))
            }))
        }
        val crop = v.canvas.crop
        if (!crop.isNone) {
            // Normalised device coordinates: -1..1 on each axis, y up.
            out += Crop(
                -1f + 2f * crop.left,
                1f - 2f * crop.right,
                -1f + 2f * crop.bottom,
                1f - 2f * crop.top,
            )
        }
        val rotation = ((v.canvas.rotation % 360) + 360) % 360
        if (rotation != 0 || v.canvas.flipHorizontal || v.canvas.flipVertical) {
            out += ScaleAndRotateTransformation.Builder()
                .setScale(if (v.canvas.flipHorizontal) -1f else 1f, if (v.canvas.flipVertical) -1f else 1f)
                // Media3 rotates counter-clockwise; the editor's rotation is clockwise.
                .setRotationDegrees(((360 - rotation) % 360).toFloat())
                .build()
        }
        out += Presentation.createForWidthAndHeight(
            v.width,
            v.height,
            if (v.fill) Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP else Presentation.LAYOUT_SCALE_TO_FIT,
        )
        val picture = media.picture
        if (picture.transform != PictureTransform() || picture.keys.isNotEmpty()) out += ClipMotion(media)
        val grade = picture.grade
        if (!grade.bypass) {
            if (grade.temperature != 0f || grade.exposure != 0f || grade.tint != 0f) {
                out += ColorMatrix.whiteBalance(grade.temperature, grade.exposure, grade.tint)
            }
            out += adjustments(grade.brightness, grade.contrast, grade.saturation)
            // A SingleColorLut owns a GL texture and must be new for every item; the cube it is made from is not.
            if (grade.lutMix > 0f) grade.lut?.let { out += SingleColorLut.createFromCube(lutCube(it, grade.lutMix)) }
        }
        when (v.filter) {
            Filter.NONE -> Unit
            Filter.MONO -> out += RgbFilter.createGrayscaleFilter()
            Filter.INVERT -> out += RgbFilter.createInvertedFilter()
            Filter.SEPIA -> out += ColorMatrix.SEPIA
            Filter.WARM -> out += ColorMatrix.WARM
            Filter.COOL -> out += ColorMatrix.COOL
            Filter.VIVID -> {
                out += HslAdjustment.Builder().adjustSaturation(35f).build()
                out += Contrast(0.12f)
            }
        }
        // A control a music link follows is drawn by MusicGrade instead, with this value as its base.
        out += adjustments(
            if (music?.contains(RecorderLinkTarget.BRIGHTNESS) == true) 0f else v.brightness,
            if (music?.contains(RecorderLinkTarget.CONTRAST) == true) 0f else v.contrast,
            if (music?.contains(RecorderLinkTarget.SATURATION) == true) 0f else v.saturation,
        )
        picture.cover?.let { out += OverlayEffect(listOf(SolidCover { _ -> it })) }
        if (finish) {
            frameRate?.let {
                out += FrameInterpolation(
                    it, media.timelineStartUs, media.timelineStartUs + media.durationUs,
                    FrameRetimer.holdGapUs(media.timing.lowestRate),
                )
            }
            out += finishingEffects(
                v, music,
                fromUs = media.timelineStartUs - TITLE_MARGIN_US,
                toUs = media.timelineStartUs + media.durationUs + TITLE_MARGIN_US,
            )
        }
        return out
    }

    /**
     * The blended cube for a look at a mix, kept for the next rebuild: every
     * preview rebuild, and every clip of a graded project, asked for the same
     * one again. Media3 only reads the cube.
     */
    private val lutCubes = object : LinkedHashMap<Pair<CubeLut, Float>, Array<Array<IntArray>>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<CubeLut, Float>, Array<Array<IntArray>>>) = size > 8
    }

    private fun lutCube(lut: CubeLut, mix: Float): Array<Array<IntArray>> = synchronized(lutCubes) {
        lutCubes.getOrPut(lut to mix) { lut.toRgbCube(mix) }
    }

    private fun adjustments(brightness: Float, contrast: Float, saturation: Float): List<Effect> = buildList {
        if (brightness != 0f) add(Brightness((brightness * 0.5f).coerceIn(-1f, 1f)))
        if (contrast != 0f) add(Contrast((contrast * 0.6f).coerceIn(-1f, 1f)))
        if (saturation != 0f) add(HslAdjustment.Builder().adjustSaturation((saturation * 100f).coerceIn(-100f, 100f)).build())
    }

    /**
     * What is drawn over the finished picture between [fromUs] and [toUs] of
     * the timeline — the stretch these effects will be handed frames from.
     */
    private fun finishingEffects(
        v: PlannedVisuals, music: MusicLinkTimeline?,
        fromUs: Long = Long.MIN_VALUE, toUs: Long = Long.MAX_VALUE,
    ): List<Effect> = buildList {
        music?.takeIf { it.hasLinks }?.let { add(MusicGrade(it, v.brightness, v.contrast, v.saturation)) }
        // Over the graded picture and under the grain, so grain lies over the spectrum as over the rest.
        v.visualizer?.let { add(MusicVisualizer(it, music?.spectrum)) }
        v.grain?.let { add(FilmGrain(it)) }
        if (v.fadeInUs > 0 || v.fadeOutUs > 0) add(FadeToBlack(v.fadeInUs, v.fadeOutUs, v.totalUs))
        // Over the fade, as titles are, so a lyric stays crisp while the picture goes to black; under the titles.
        v.lyrics?.let { lyrics ->
            val overlays = LyricsOverlay.forRange(lyrics, fromUs, toUs)
            if (overlays.isNotEmpty()) add(OverlayEffect(overlays))
        }
        // One overlay per set of titles that never share a moment, and only
        // the titles that can show in this stretch; no more than Media3
        // takes in one effect, the rest in another drawn over it.
        ExportPlanner.textSlots(v.texts, fromUs, toUs).chunked(MAX_OVERLAYS).forEach { slots ->
            add(OverlayEffect(slots.map { TimedTexts(it) }))
        }
    }

    /** OverlayShaderProgram refuses more (checked in the 1.10.1 sources: MAX_OVERLAY_SAMPLERS). */
    private const val MAX_OVERLAYS = 15

    /**
     * How far outside a clip's own stretch of the timeline its titles are
     * still taken: its frames carry timeline times, and none falls outside
     * by anything like this.
     */
    private const val TITLE_MARGIN_US = 1_000_000L
}
