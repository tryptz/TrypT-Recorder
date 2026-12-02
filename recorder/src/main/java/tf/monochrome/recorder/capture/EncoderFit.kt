package tf.monochrome.recorder.capture

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import tf.monochrome.recorder.media.VideoCodec
import tf.monochrome.recorder.settings.QualityPreset

/**
 * Bends a [VideoPlan] to what this device's video encoder accepts, in the
 * codec asked for or the next one down ([VideoCodecPicker]).
 *
 * The debug recorder could assume the panel's native mode because it only
 * ever ran on the developer's phone. A screen recorder runs on everyone's:
 * plenty of encoders refuse 1440p, or 120 fps at any size worth having, and
 * MediaCodec.configure() fails outright when asked.
 */
object EncoderFit {
    private const val TAG = "EncoderFit"

    /** An encoder from the phone's list and its size/rate limits. */
    private class Listed(val candidate: VideoEncoderCandidate, val caps: MediaCodecInfo.VideoCapabilities)

    /** Read once: the codec list cannot change while the app runs. Null until a query has succeeded. */
    @Volatile private var encoderList: List<Listed>? = null

    /**
     * [realtime] asks the encoder to clock itself for live input at the full
     * frame rate. Above 60 fps that is what keeps a 120–165 fps capture from
     * dropping frames on encoders that otherwise budget for 30 or 60. Some
     * encoders refuse the hints; the caller then retries without them.
     */
    fun videoFormat(plan: VideoPlan, codec: VideoCodec, realtime: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(codec.mime, plan.width, plan.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
            if (realtime) {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // 0 = real-time
                if (plan.fps > 60) setInteger(MediaFormat.KEY_OPERATING_RATE, plan.fps)
            }
            // One key frame a second keeps trimming in the editor precise.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Deliberately no KEY_REPEAT_PREVIOUS_FRAME_AFTER: while paused the
            // display is detached from this surface, and a repeating encoder
            // would keep inventing frames stamped inside the pause.
        }

    /**
     * The sizes/rates to try, best first, each with the encoder that said it
     * supports them: every size [codec]'s encoder takes, then the same for
     * each codec it falls back to. The recorder creates that encoder *by
     * name*: creating "the" encoder by type can pick a different codec from
     * the one whose limits were checked here. If configure() still refuses
     * one, the recorder moves on to the next.
     *
     * A codec keeps its own step-downs before the next codec is tried: the
     * codec was chosen, and size and rate already give way for an encoder
     * that cannot keep up ([CapturePlanner.fallbacks]). Only the last codec
     * is tried as asked when its encoder lists no size at all; any other is
     * passed over for the next.
     */
    fun fit(plan: VideoPlan, quality: QualityPreset, codec: VideoCodec): List<VideoEncoderChoice> {
        val all = listed()
        val encoders = VideoCodecPicker.order(codec, all.map { it.candidate }, Build.VERSION.SDK_INT, realtime = true)
        if (encoders.isEmpty()) {
            Log.w(TAG, "no video encoder listed; leaving the choice to the platform")
            return listOf(VideoEncoderChoice(withBitrate(plan, quality, VideoCodec.H264), null, VideoCodec.H264))
        }
        if (encoders.first().codec != codec) {
            Log.i(TAG, "${codec.label} cannot be recorded on this phone; ${encoders.first().codec.label} instead")
        }
        return encoders.flatMap { enc ->
            fitTo(plan, quality, enc, all.first { it.candidate == enc }.caps, tryAsIs = enc == encoders.last())
        }
    }

    private fun fitTo(
        plan: VideoPlan,
        quality: QualityPreset,
        enc: VideoEncoderCandidate,
        caps: MediaCodecInfo.VideoCapabilities,
        tryAsIs: Boolean,
    ): List<VideoEncoderChoice> {
        val wanted = withBitrate(plan, quality, enc.codec)
        val choices = (listOf(wanted) + CapturePlanner.fallbacks(wanted, quality, enc.codec))
            .map { align(it, caps) }
            .filter { supports(caps, it) }
            .map { it.copy(bitrate = it.bitrate.coerceIn(caps.bitrateRange.lower, caps.bitrateRange.upper)) }
            .distinct()
            .map { VideoEncoderChoice(it, enc.name, enc.codec) }
        if (choices.isEmpty()) {
            if (!tryAsIs) {
                Log.w(TAG, "no candidate reported supported by ${enc.name}; trying the next codec")
                return emptyList()
            }
            Log.w(TAG, "no candidate reported supported by ${enc.name}; trying the request as-is")
            return listOf(VideoEncoderChoice(wanted, enc.name, enc.codec))
        }
        val first = choices.first().plan
        if (first.width != plan.width || first.height != plan.height || first.fps != plan.fps) {
            Log.i(TAG, "encoder fit (${enc.name}): ${plan.width}x${plan.height}@${plan.fps} -> ${first.width}x${first.height}@${first.fps}")
        }
        return choices
    }

    /** [plan] with the bitrate its quality gets in [codec]. */
    private fun withBitrate(plan: VideoPlan, quality: QualityPreset, codec: VideoCodec) =
        plan.copy(bitrate = CapturePlanner.bitrate(plan.width, plan.height, plan.fps, quality, codec))

    /**
     * The codecs this phone can write: for a recording ([realtime]), or an
     * export, which may use a software encoder. Lists the phone's encoders
     * the first time, so call it off the main thread.
     */
    fun availableCodecs(realtime: Boolean): List<VideoCodec> =
        VideoCodecPicker.available(listed().map { it.candidate }, Build.VERSION.SDK_INT, realtime)

    /** [availableCodecs] if the encoders have been listed already, else null: safe on the main thread. */
    fun availableCodecsIfListed(realtime: Boolean): List<VideoCodec>? =
        encoderList?.let { l -> VideoCodecPicker.available(l.map { it.candidate }, Build.VERSION.SDK_INT, realtime) }

    private fun align(plan: VideoPlan, caps: MediaCodecInfo.VideoCapabilities) = plan.copy(
        width = CapturePlanner.align(plan.width, caps.widthAlignment),
        height = CapturePlanner.align(plan.height, caps.heightAlignment),
    )

    /**
     * The size/rate table is conservative: plenty of encoders that record
     * 1080p at 240 fps for slow motion still report 60 there. Performance
     * points are what the vendor actually declares the hardware sustains, so
     * either one saying yes is enough.
     */
    private fun supports(caps: MediaCodecInfo.VideoCapabilities, plan: VideoPlan): Boolean {
        val byTable = runCatching { caps.areSizeAndRateSupported(plan.width, plan.height, plan.fps.toDouble()) }
            .getOrDefault(false)
        if (byTable) return true
        val wanted = MediaCodecInfo.VideoCapabilities.PerformancePoint(plan.width, plan.height, plan.fps)
        return caps.supportedPerformancePoints.orEmpty().any { it.covers(wanted) }
    }

    /**
     * The AAC encoder to use for [bitrate] at this format — see [AacPicker]
     * for the rule. Shared by the recorder and the exporter, so a recording
     * and its edit get the same encoder and the same 320 kbps.
     */
    fun aacEncoder(bitrate: Int, sampleRate: Int, channels: Int): AacChoice = runCatching {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) } }
            .mapNotNull { info ->
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_AAC) }.getOrNull()
                val audio = caps?.audioCapabilities ?: return@mapNotNull null
                AacCandidate(
                    name = info.name,
                    formatOk = audio.isSampleRateSupported(sampleRate) && audio.maxInputChannelCount >= channels,
                    minBitrate = audio.bitrateRange.lower,
                    maxBitrate = audio.bitrateRange.upper,
                    cbr = caps.encoderCapabilities?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    ) == true,
                )
            }
        AacPicker.pick(candidates, bitrate).also {
            Log.i(TAG, "AAC: ${it.name ?: "platform default"} at ${it.bitrate} bps, cbr=${it.cbr} (from ${candidates.map { c -> c.name }})")
        }
    }.getOrElse {
        Log.w(TAG, "AAC encoder query failed", it)
        AacChoice(null, bitrate, cbr = false)
    }

    /** The AAC MediaFormat for [choice]. [cbr] false leaves the mode to the encoder. */
    fun aacFormat(choice: AacChoice, sampleRate: Int, channels: Int, cbr: Boolean = choice.cbr): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, choice.bitrate)
            // Constant bitrate: 320 kbps stays 320 through quiet passages too.
            if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }

    /**
     * Every H.264, H.265 and AV1 encoder on the phone, in the phone's order,
     * with its limits. Aliases are left out: they are another name for an
     * encoder already listed. A failed query is not remembered, so the next
     * recording asks again.
     */
    private fun listed(): List<Listed> = encoderList ?: runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && !it.isAlias }
            .flatMap { info ->
                info.supportedTypes.mapNotNull { type ->
                    val codec = VideoCodec.fromMime(type) ?: return@mapNotNull null
                    val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: return@mapNotNull null
                    val video = caps.videoCapabilities ?: return@mapNotNull null
                    val typical = MediaFormat.createVideoFormat(codec.mime, 1280, 720)
                    val formatOk = runCatching { caps.isFormatSupported(typical) }.getOrDefault(false)
                    Listed(VideoEncoderCandidate(info.name, codec, info.isHardwareAccelerated, formatOk), video)
                }
            }
    }.onSuccess { l ->
        encoderList = l
        Log.i(TAG, "video encoders: ${l.joinToString { "${it.candidate.name} (${it.candidate.codec.label}${if (it.candidate.hardware) "" else ", software"})" }}")
    }.onFailure { Log.w(TAG, "video encoder query failed", it) }.getOrDefault(emptyList())
}

/**
 * A size/rate, the encoder (by name) that reported supporting it — null: let
 * the platform choose — and the codec it writes.
 */
data class VideoEncoderChoice(val plan: VideoPlan, val codecName: String?, val codec: VideoCodec)
