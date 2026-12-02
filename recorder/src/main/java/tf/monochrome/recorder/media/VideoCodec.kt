package tf.monochrome.recorder.media

/**
 * The codecs a recording or a video export can be written in, oldest and
 * most widely playable first. Pure, for the JVM tests.
 *
 * [bitrateFactor] is the share of H.264's bits each is given for the same
 * Quality setting. H.265 and AV1 need fewer bits for the same picture — that
 * is why anyone picks them — so the same setting looks the same and makes a
 * smaller file. The factors are deliberately modest: phone hardware encoders,
 * running in real time, get less out of each codec than the best encoders do.
 *
 * [mp4MinSdk] is the first Android release whose MP4 muxer (MediaMuxer, which
 * the recorder and Media3's default muxer both use) accepts the codec: H.265
 * from 7.0, AV1 from 14.
 */
enum class VideoCodec(val mime: String, val label: String, val bitrateFactor: Double, val mp4MinSdk: Int) {
    H264("video/avc", "H.264", 1.0, 1),
    H265("video/hevc", "H.265", 0.75, 24),
    AV1("video/av01", "AV1", 0.65, 34),
    ;

    /**
     * This codec, then the ones to use if the phone cannot write it, best
     * first: AV1 → H.265 → H.264. The next more efficient codec before the
     * one that plays everywhere, the order Media3 itself falls back in.
     */
    val fallbacks: List<VideoCodec> get() = entries.take(ordinal + 1).reversed()

    companion object {
        fun fromMime(mime: String?): VideoCodec? = entries.firstOrNull { it.mime.equals(mime, ignoreCase = true) }
    }
}
