package tf.monochrome.recorder.capture

import tf.monochrome.recorder.media.VideoCodec

/** One video encoder on the phone, as far as choosing one is concerned. */
data class VideoEncoderCandidate(
    val name: String,
    val codec: VideoCodec,
    /** Not one of Android's own software encoders. */
    val hardware: Boolean,
    /** Takes a typical capture (1280×720) — what MediaCodecList.findEncoderForFormat checks. */
    val formatOk: Boolean,
)

/**
 * Which encoder writes each codec, and what to fall back to. Pure, for the
 * JVM tests; [EncoderFit] lists the phone's encoders and applies the sizes.
 *
 * A codec is out if the MP4 muxer on this Android cannot carry it
 * ([VideoCodec.mp4MinSdk]: AV1 needs 14) or no encoder takes the format.
 * Among those that do, hardware first, then the phone's own order — which is
 * what findEncoderForFormat, used before codecs could be chosen, amounted to.
 *
 * A live capture ([realtime]) never uses a software H.265 or AV1 encoder:
 * those run several times slower than the screen sends frames, and a
 * recording that drops most of its frames is worse than one in the next
 * codec down. H.264 keeps today's rule — the platform's pick, software if
 * that is all there is — since it is the last resort. An export is not
 * live, so it may take a software encoder; it is only slower.
 */
object VideoCodecPicker {
    /** The encoder [codec] would be written with, or null if this phone cannot write it. */
    fun encoderFor(
        codec: VideoCodec,
        candidates: List<VideoEncoderCandidate>,
        sdk: Int,
        realtime: Boolean,
    ): VideoEncoderCandidate? {
        if (sdk < codec.mp4MinSdk) return null
        val usable = candidates.filter { it.codec == codec && it.formatOk }
        usable.firstOrNull { it.hardware }?.let { return it }
        val softwareOk = !realtime || codec == VideoCodec.H264
        return if (softwareOk) usable.firstOrNull() else null
    }

    /**
     * [requested], then its [VideoCodec.fallbacks], each this phone can write
     * with the encoder to write it with, best first. Empty only if not even
     * H.264 has an encoder (an emulator, or a failed query): the caller then
     * leaves the choice to the platform.
     */
    fun order(
        requested: VideoCodec,
        candidates: List<VideoEncoderCandidate>,
        sdk: Int,
        realtime: Boolean,
    ): List<VideoEncoderCandidate> =
        requested.fallbacks.mapNotNull { encoderFor(it, candidates, sdk, realtime) }

    /** The codecs this phone can write, in [VideoCodec] order. H.264 is always offered: it is the last resort. */
    fun available(candidates: List<VideoEncoderCandidate>, sdk: Int, realtime: Boolean): List<VideoCodec> =
        VideoCodec.entries.filter { it == VideoCodec.H264 || encoderFor(it, candidates, sdk, realtime) != null }
}
