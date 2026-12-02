package tf.monochrome.recorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tf.monochrome.recorder.media.VideoCodec
import tf.monochrome.recorder.media.VideoCodec.AV1
import tf.monochrome.recorder.media.VideoCodec.H264
import tf.monochrome.recorder.media.VideoCodec.H265

class VideoCodecPickerTest {
    private fun hw(name: String, codec: VideoCodec, formatOk: Boolean = true) = VideoEncoderCandidate(name, codec, hardware = true, formatOk = formatOk)
    private fun sw(name: String, codec: VideoCodec) = VideoEncoderCandidate(name, codec, hardware = false, formatOk = true)

    /** A recent phone: hardware for all three, Android's software encoders listed after them. */
    private val flagship = listOf(
        hw("c2.vendor.avc.encoder", H264),
        hw("c2.vendor.hevc.encoder", H265),
        hw("c2.vendor.av1.encoder", AV1),
        sw("c2.android.avc.encoder", H264),
        sw("c2.android.hevc.encoder", H265),
        sw("c2.android.av1.encoder", AV1),
    )

    /** A typical phone: hardware H.264 and H.265, AV1 only in software. */
    private val midrange = listOf(
        hw("c2.vendor.avc.encoder", H264),
        hw("c2.vendor.hevc.encoder", H265),
        sw("c2.android.avc.encoder", H264),
        sw("c2.android.hevc.encoder", H265),
        sw("c2.android.av1.encoder", AV1),
    )

    @Test
    fun `codecs fall back to the next more playable one, ending at H264`() {
        assertEquals(listOf(AV1, H265, H264), AV1.fallbacks)
        assertEquals(listOf(H265, H264), H265.fallbacks)
        assertEquals(listOf(H264), H264.fallbacks)
    }

    @Test
    fun `codecs are found by their MIME type, in any case`() {
        assertEquals(H265, VideoCodec.fromMime("video/hevc"))
        assertEquals(AV1, VideoCodec.fromMime("VIDEO/AV01"))
        assertEquals(H264, VideoCodec.fromMime("video/avc"))
        assertNull(VideoCodec.fromMime("video/x-vnd.on2.vp9"))
        assertNull(VideoCodec.fromMime(null))
    }

    @Test
    fun `the codec asked for comes first when the phone has it in hardware`() {
        val order = VideoCodecPicker.order(AV1, flagship, sdk = 34, realtime = true)
        assertEquals(listOf("c2.vendor.av1.encoder", "c2.vendor.hevc.encoder", "c2.vendor.avc.encoder"), order.map { it.name })
        assertEquals(listOf(AV1, H265, H264), order.map { it.codec })
    }

    @Test
    fun `AV1 is never recorded or exported before Android 14, whose MP4 muxer first takes it`() {
        assertNull(VideoCodecPicker.encoderFor(AV1, flagship, sdk = 33, realtime = true))
        assertNull(VideoCodecPicker.encoderFor(AV1, flagship, sdk = 33, realtime = false))
        assertEquals(listOf(H265, H264), VideoCodecPicker.order(AV1, flagship, sdk = 33, realtime = true).map { it.codec })
        assertEquals(listOf(H264, H265), VideoCodecPicker.available(flagship, sdk = 33, realtime = false))
    }

    @Test
    fun `a live recording never uses a software H265 or AV1 encoder`() {
        // AV1 only in software: a recording goes to hardware H.265 instead.
        assertEquals(listOf(H265, H264), VideoCodecPicker.order(AV1, midrange, sdk = 34, realtime = true).map { it.codec })
        assertEquals(listOf(H264, H265), VideoCodecPicker.available(midrange, sdk = 34, realtime = true))
        val noHevcHardware = listOf(hw("c2.vendor.avc.encoder", H264), sw("c2.android.hevc.encoder", H265))
        assertNull(VideoCodecPicker.encoderFor(H265, noHevcHardware, sdk = 34, realtime = true))
    }

    @Test
    fun `an export may use a software encoder, since it is not live`() {
        assertEquals("c2.android.av1.encoder", VideoCodecPicker.encoderFor(AV1, midrange, sdk = 34, realtime = false)?.name)
        assertEquals(listOf(H264, H265, AV1), VideoCodecPicker.available(midrange, sdk = 34, realtime = false))
    }

    @Test
    fun `hardware before software, and otherwise the phone's own order`() {
        val softwareListedFirst = listOf(sw("c2.android.hevc.encoder", H265), hw("c2.a.hevc", H265), hw("c2.b.hevc", H265))
        assertEquals("c2.a.hevc", VideoCodecPicker.encoderFor(H265, softwareListedFirst, sdk = 34, realtime = false)?.name)
    }

    @Test
    fun `an encoder that refuses a typical capture size is passed over`() {
        val list = listOf(hw("c2.tiny.hevc", H265, formatOk = false), hw("c2.vendor.hevc", H265), hw("c2.vendor.avc", H264))
        assertEquals("c2.vendor.hevc", VideoCodecPicker.encoderFor(H265, list, sdk = 34, realtime = true)?.name)
        val onlyTiny = listOf(hw("c2.tiny.hevc", H265, formatOk = false), hw("c2.vendor.avc", H264))
        assertEquals(listOf(H264), VideoCodecPicker.order(H265, onlyTiny, sdk = 34, realtime = true).map { it.codec })
    }

    @Test
    fun `H264 keeps the platform's pick even in software, as the last resort`() {
        val emulator = listOf(sw("c2.android.avc.encoder", H264), sw("c2.android.hevc.encoder", H265))
        assertEquals(listOf("c2.android.avc.encoder"), VideoCodecPicker.order(H265, emulator, sdk = 34, realtime = true).map { it.name })
    }

    @Test
    fun `no encoders listed leaves the choice to the platform, and H264 is still offered`() {
        assertEquals(emptyList<VideoEncoderCandidate>(), VideoCodecPicker.order(AV1, emptyList(), sdk = 34, realtime = true))
        assertEquals(listOf(H264), VideoCodecPicker.available(emptyList(), sdk = 34, realtime = true))
    }

    @Test
    fun `H265 and AV1 are given a smaller share of the bits for the same quality`() {
        assertEquals(1.0, H264.bitrateFactor, 0.0)
        assertTrue(H265.bitrateFactor < H264.bitrateFactor)
        assertTrue(AV1.bitrateFactor < H265.bitrateFactor)
    }
}
