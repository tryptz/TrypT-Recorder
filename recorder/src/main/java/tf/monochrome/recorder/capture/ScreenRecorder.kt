package tf.monochrome.recorder.capture

import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import tf.monochrome.recorder.settings.AudioSource
import tf.monochrome.recorder.editor.model.AudioRole
import tf.monochrome.recorder.media.VideoCodec
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Everything a capture is configured with, decided before it starts. */
data class CaptureSpec(
    /** What to try, best first ([EncoderFit.fit]); never empty. */
    val video: List<VideoEncoderChoice>,
    val densityDpi: Int,
    val audio: AudioSource,
    /** The codec the settings asked for; [video] may start further down ([VideoCodec.fallbacks]). */
    val codec: VideoCodec = VideoCodec.H264,
)

/**
 * Screen + audio capture into an MP4, grown out of Tryptify's
 * DebugScreenRecorder.
 *
 * Video: a VirtualDisplay mirrors the default display into an H.264, H.265
 * or AV1 surface encoder. Audio: 48 kHz stereo PCM16 → 320 kbps AAC, from
 * the device's playback (AudioPlaybackCapture: media, game and unknown
 * usages — no microphone, no room, no AGC), the microphone, or both mixed. Both tracks are stamped on the
 * monotonic clock, as in the original, so MediaMuxer keeps them in sync.
 *
 * What changed from the debug tool, and why:
 *  - Pause/resume: the display's surface is detached while paused and the gap
 *    is cut out of every timestamp by [PauseClock].
 *  - The muxer gate no longer blocks a drain thread waiting for the other
 *    track's format. Samples that arrive before the muxer can start are
 *    queued, and if audio never produces a format (a capture that failed to
 *    start) the file is written without it instead of not at all.
 *  - Size, frame rate and bitrate come from settings ([CapturePlanner] and
 *    [EncoderFit]) rather than always being the panel's native mode.
 *  - Audio is stamped by sample count but kept on the monotonic clock
 *    ([AudioTimeline]): lost samples come back as silence, drift is trimmed.
 *
 * Caveat inherited from the original: apps can opt out of playback capture,
 * and audio that bypasses AudioFlinger cannot be captured at all.
 */
class ScreenRecorder(
    private val projection: MediaProjection,
    private val spec: CaptureSpec,
    private val session: EditReadySession? = null,
) {
    /**
     * Called at most once, from a worker thread, if the capture fails while
     * running. Cleared by [stop], so teardown never reports itself as a failure.
     */
    @Volatile var onFatalError: ((Throwable) -> Unit)? = null

    private val running = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val clock = PauseClock()

    private var muxer: MediaMuxer? = null
    private var gate: MuxerGate? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var deviceRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null

    private var videoThread: Thread? = null
    private var audioPumpThread: Thread? = null
    private var audioDrainThread: Thread? = null
    /** Blocks the audio clock looks back over; set from the capture buffers' real size. */
    private var timelineWindowBlocks = 48

    /** The audio actually being recorded — less than asked for if a source failed to open. */
    var effectiveAudio: AudioSource = AudioSource.NONE
        private set

    /** AAC bitrate the encoder was configured with, in bits/s; 0 when recording without sound. */
    var audioBitrate: Int = 0
        private set

    /** The codec the picture is being written in — the next one down if the one asked for could not be had. */
    var recordedCodec: VideoCodec = VideoCodec.H264
        private set

    /** The codec the settings asked for. */
    val wantedCodec: VideoCodec get() = spec.codec

    val isPaused: Boolean get() = clock.isPaused

    /** A worker thread has failed; [onFatalError] was (or, if set late, would have been) called. */
    val hasFailed: Boolean get() = failed.get()

    /**
     * Starts capturing into [fd]. [audioPermitted] is whether RECORD_AUDIO is
     * granted; without it every audio source degrades to none.
     */
    fun start(fd: FileDescriptor, audioPermitted: Boolean) {
        check(running.compareAndSet(false, true)) { "already recording" }
        openAudio(if (audioPermitted) spec.audio else AudioSource.NONE)
        session?.expect(effectiveAudio.usesDevice, effectiveAudio.usesMic)

        val mux = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = mux
        val g = MuxerGate(mux, expectAudio = effectiveAudio != AudioSource.NONE, clock)
        gate = g

        // ── Video ───────────────────────────────────────────────────────
        // Every codec is in a field from the moment it exists, so a start
        // that fails part-way is fully released by stop().
        val v = openVideoEncoder()
        val vCodec = checkNotNull(videoCodec)
        Log.i(TAG, "capture ${recordedCodec.label} ${v.width}x${v.height}@${v.fps} ${v.bitrate / 1000} kbps audio=${spec.audio}")
        val surface = vCodec.createInputSurface()
        inputSurface = surface
        vCodec.start()

        virtualDisplay = projection.createVirtualDisplay(
            "tryptify-recorder", v.width, v.height, spec.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null,
        )
        videoThread = Thread({ drainLoop(vCodec, isVideo = true, g) }, "rec-video").also { it.start() }

        // ── Audio ───────────────────────────────────────────────────────
        if (effectiveAudio != AudioSource.NONE) {
            val aac = EncoderFit.aacEncoder(AUDIO_BITRATE, SAMPLE_RATE, 2)
            val aCodec = aac.name?.let { MediaCodec.createByCodecName(it) }
                ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            audioCodec = aCodec
            val inputSize = BLOCK_FRAMES * 4 * 2
            try {
                aCodec.configure(
                    EncoderFit.aacFormat(aac, SAMPLE_RATE, 2).apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputSize) },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
            } catch (e: Exception) {
                // An encoder that lists CBR but refuses it here: same bitrate, its own mode.
                Log.w(TAG, "AAC encoder refused CBR; configuring without it", e)
                aCodec.reset()
                aCodec.configure(
                    EncoderFit.aacFormat(aac, SAMPLE_RATE, 2, cbr = false).apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputSize) },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
            }
            audioBitrate = aac.bitrate
            aCodec.start()
            // The "consistently behind" window must outlast the largest capture buffer.
            val bufferFrames = listOfNotNull(deviceRecord, micRecord).maxOf { it.bufferSizeInFrames }
            timelineWindowBlocks = ((bufferFrames + SAMPLE_RATE / 2) / BLOCK_FRAMES + 1).coerceAtLeast(24)
            deviceRecord?.startRecording()
            micRecord?.startRecording()
            audioPumpThread = Thread({ audioPumpLoop(aCodec) }, "rec-apump").also { it.start() }
            audioDrainThread = Thread({ drainLoop(aCodec, isVideo = false, g) }, "rec-adrain").also { it.start() }
        }
    }

    /**
     * Creates and configures the first encoder choice that accepts its
     * format, by name ([EncoderFit.fit]). Leaves it in [videoCodec]. Up to
     * [MAX_ENCODER_ATTEMPTS] sizes per codec, so a codec that refuses them
     * all still leaves the next codec its turn.
     */
    private fun openVideoEncoder(): VideoPlan {
        var last: Exception? = null
        val attempts = spec.video.groupBy { it.codec }.values.flatMap { it.take(MAX_ENCODER_ATTEMPTS) }
        for (choice in attempts) {
            val codec = try {
                choice.codecName?.let { MediaCodec.createByCodecName(it) }
                    ?: MediaCodec.createEncoderByType(choice.codec.mime)
            } catch (e: Exception) {
                Log.w(TAG, "cannot create ${choice.codecName ?: "the ${choice.codec.label} encoder"}", e)
                last = e
                continue
            }
            videoCodec = codec
            try {
                configureVideo(codec, choice.plan, choice.codec)
                recordedCodec = choice.codec
                return choice.plan
            } catch (e: Exception) {
                val p = choice.plan
                Log.w(TAG, "${choice.codecName} refused ${p.width}x${p.height}@${p.fps}; trying the next size", e)
                last = e
                videoCodec = null
                runCatching { codec.release() }
            }
        }
        throw last ?: IllegalStateException("no video encoder")
    }

    private fun configureVideo(codec: MediaCodec, plan: VideoPlan, kind: VideoCodec) {
        try {
            codec.configure(EncoderFit.videoFormat(plan, kind, realtime = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Some encoders refuse the real-time/operating-rate hints at high
            // frame rates while accepting the format itself.
            Log.w(TAG, "encoder refused real-time hints; configuring without them", e)
            codec.reset()
            codec.configure(EncoderFit.videoFormat(plan, kind, realtime = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    fun mark(): Boolean {
        if (!running.get() || session == null) return false
        session.mark(clock.adjust(nowUs()))
        return true
    }

    /**
     * Finishes the edit-ready extras once the file's fate is known. If the
     * audio pump or the stem writer outlived stop()'s wait, the stems are
     * dropped (deleted as soon as the writer lets go) rather than left behind.
     */
    fun finishSession(published: Boolean) {
        val current = session ?: return
        val pumpDone = audioPumpThread?.isAlive != true
        val audioDone = pumpDone && current.awaitWriter(JOIN_MS)
        val origin = gate?.originUs()
        if (published && origin != null) {
            runCatching { current.publish(origin, audioDone) }
                .onFailure {
                    Log.w(TAG, "save edit-ready session", it)
                    current.discard()
                }
        } else {
            current.discard()
        }
    }

    fun pause() {
        if (!running.get() || clock.isPaused) return
        // Detach first, then stamp: every frame rendered before this point has
        // an earlier timestamp than the pause.
        virtualDisplay?.surface = null
        clock.pause(nowUs())
    }

    fun resume() {
        if (!running.get() || !clock.isPaused) return
        clock.resume(nowUs())
        virtualDisplay?.surface = inputSurface
        // A key frame at the resume point keeps the cut clean for the editor.
        runCatching {
            videoCodec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    /**
     * Stops and finalises the file. Returns whether it is worth keeping: it
     * holds video and the muxer closed cleanly — which a capture that failed
     * part-way (storage filled up, say) can still manage.
     */
    fun stop(): Boolean {
        if (!running.compareAndSet(true, false)) return false
        // From here on a worker thread failing is teardown, not a failed recording.
        onFatalError = null
        // Video EOS via the surface; audio EOS via the pump thread.
        runCatching { virtualDisplay?.release() }
        runCatching { videoCodec?.signalEndOfInputStream() }
        runCatching { deviceRecord?.stop() }
        runCatching { micRecord?.stop() }
        videoThread?.join(JOIN_MS)
        audioPumpThread?.join(JOIN_MS)
        audioDrainThread?.join(JOIN_MS)

        // Closes the gate under its lock: a drain thread that outlived the
        // joins has its late samples dropped, not written to a released muxer.
        val wroteVideo = gate?.finish() ?: false
        runCatching { muxer?.release() }
        muxer = null
        runCatching { videoCodec?.stop() }; runCatching { videoCodec?.release() }
        runCatching { audioCodec?.stop() }; runCatching { audioCodec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { deviceRecord?.release() }
        runCatching { micRecord?.release() }
        Log.i(TAG, "capture stopped, video=$wroteVideo")
        return wroteVideo
    }

    // ── Audio sources ──────────────────────────────────────────────────

    @SuppressLint("MissingPermission") // start() is only given audio when RECORD_AUDIO is granted
    private fun openAudio(requested: AudioSource) {
        val device = if (requested.usesDevice) openDeviceCapture() else null
        val mic = if (requested.usesMic) openMic() else null
        deviceRecord = device
        micRecord = mic
        effectiveAudio = when {
            device != null && mic != null -> AudioSource.DEVICE_AND_MIC
            device != null -> AudioSource.DEVICE
            mic != null -> AudioSource.MICROPHONE
            else -> AudioSource.NONE
        }
        if (effectiveAudio != requested) Log.w(TAG, "audio $requested degraded to $effectiveAudio")
    }

    @SuppressLint("MissingPermission")
    private fun openDeviceCapture(): AudioRecord? = runCatching {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        bufferSizes(AudioFormat.CHANNEL_IN_STEREO).firstNotNullOfOrNull { size ->
            runCatching {
                AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_STEREO))
                    .setBufferSizeInBytes(size)
                    .build()
                    .initializedOrNull()
            }.getOrNull()
        }
    }.onFailure { Log.w(TAG, "device audio unavailable", it) }.getOrNull()

    /**
     * Stereo first: most phones with two or more microphones record a real
     * stereo image. Where the hardware cannot, it is opened mono and the one
     * channel goes to both sides.
     */
    private fun openMic(): AudioRecord? =
        openMic(AudioFormat.CHANNEL_IN_STEREO) ?: openMic(AudioFormat.CHANNEL_IN_MONO)

    @SuppressLint("MissingPermission")
    private fun openMic(mask: Int): AudioRecord? = bufferSizes(mask).firstNotNullOfOrNull { size ->
        runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(pcmFormat(mask))
                .setBufferSizeInBytes(size)
                .build()
                .initializedOrNull()
        }.onFailure { Log.w(TAG, "microphone unavailable with channel mask $mask, buffer $size", it) }.getOrNull()
    }

    private fun AudioRecord.initializedOrNull(): AudioRecord? =
        if (state == AudioRecord.STATE_INITIALIZED) this else { release(); null }

    private fun pcmFormat(mask: Int) = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(mask)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()

    private fun minBuffer(mask: Int) =
        AudioRecord.getMinBufferSize(SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(BLOCK_FRAMES * 4)

    /**
     * Half a second of capture buffer first, so the pump being held up for a
     * moment (a GC, a busy CPU) loses nothing; the old 4x minimum (about
     * 80 ms) if a device will not take that.
     */
    private fun bufferSizes(mask: Int): List<Int> {
        val frameBytes = if (mask == AudioFormat.CHANNEL_IN_STEREO) 4 else 2
        val small = minBuffer(mask) * 4
        return listOf(maxOf(small, SAMPLE_RATE * frameBytes * BUFFER_MS / 1000), small).distinct()
    }

    /**
     * Reads one block of interleaved stereo into [out]; returns frames read,
     * 0 for "nothing this time" and a negative AudioRecord error when the
     * source is gone.
     */
    private fun interface BlockReader {
        fun read(out: ShortArray): Int
    }

    private fun blockReader(deviceBlock: ShortArray): BlockReader {
        val device = deviceRecord
        val mic = micRecord
        val mono = ShortArray(BLOCK_FRAMES)
        // One block of microphone audio as interleaved stereo, whichever way it was opened.
        val readMic: (AudioRecord, ShortArray) -> Int = if (mic?.channelCount == 2) {
            { m, out ->
                val n = m.read(out, 0, BLOCK_FRAMES * 2, AudioRecord.READ_BLOCKING)
                if (n <= 0) n else n / 2
            }
        } else {
            { m, out ->
                val n = m.read(mono, 0, BLOCK_FRAMES, AudioRecord.READ_BLOCKING)
                if (n > 0) Pcm.monoToStereo(mono, n, out)
                n
            }
        }
        return when {
            device != null && mic != null -> {
                // The microphone is the master clock; device audio is drained
                // without waiting into a FIFO and taken back out in step with it.
                val fifo = ShortFifo(SAMPLE_RATE) // half a second of stereo
                val scratch = ShortArray(BLOCK_FRAMES * 2)
                var deviceAlive = true
                BlockReader { out ->
                    val n = readMic(mic, out)
                    if (n <= 0) return@BlockReader n
                    while (deviceAlive) {
                        val d = device.read(scratch, 0, scratch.size, AudioRecord.READ_NON_BLOCKING)
                        if (d > 0) fifo.write(scratch, d) else {
                            if (d < 0) deviceAlive = false
                            break
                        }
                    }
                    fifo.readPadded(deviceBlock, n * 2)
                    n
                }
            }
            device != null -> BlockReader { out ->
                val n = device.read(out, 0, BLOCK_FRAMES * 2, AudioRecord.READ_BLOCKING)
                if (n <= 0) n else n / 2
            }
            mic != null -> BlockReader { out -> readMic(mic, out) }
            else -> BlockReader { 0 }
        }
    }

    /** PCM blocks into the AAC encoder, stamped on the monotonic clock ([AudioTimeline]). */
    private fun audioPumpLoop(codec: MediaCodec) {
        val deviceBlock = ShortArray(BLOCK_FRAMES * 2)
        val reader = blockReader(deviceBlock)
        val block = ShortArray(BLOCK_FRAMES * 2)
        val timeline = AudioTimeline(SAMPLE_RATE, windowBlocks = timelineWindowBlocks)
        try {
            while (running.get()) {
                var frames = reader.read(block)
                if (frames < 0) {
                    Log.w(TAG, "audio source ended ($frames)")
                    break
                }
                if (frames == 0) continue
                if (clock.isPaused) {
                    // Keep draining the capture so it does not overflow, but
                    // nothing recorded while paused reaches the file. The next
                    // block re-anchors, never before the resume that ended the pause.
                    timeline.reset()
                    continue
                }
                val step = timeline.onBlock(nowUs(), frames, clock.lastResumeUs())
                if (step > 0) {
                    // Samples were lost (the capture buffer overflowed): silence
                    // in their place keeps everything after in step with the picture.
                    Log.w(TAG, "audio behind the clock; ${step * 1000L / SAMPLE_RATE} ms of silence")
                    queuePcm(codec, null, step * 2, timeline)
                } else if (step < 0) {
                    val drop = minOf(-step, frames)
                    frames -= drop
                    if (frames == 0) continue
                    System.arraycopy(block, drop * 2, block, 0, frames * 2)
                    System.arraycopy(deviceBlock, drop * 2, deviceBlock, 0, frames * 2)
                }
                val alignedUs = clock.adjust(timeline.nextUs())
                if (effectiveAudio.usesMic) session?.append(AudioRole.DIALOGUE, alignedUs, block, frames)
                if (effectiveAudio.usesDevice) {
                    val pcm = if (effectiveAudio.usesMic) deviceBlock else block
                    session?.append(AudioRole.DEVICE, alignedUs, pcm, frames)
                }
                if (effectiveAudio == AudioSource.DEVICE_AND_MIC) Pcm.mixInto(block, deviceBlock, frames * 2)
                queuePcm(codec, block, frames * 2, timeline)
            }
        } catch (e: IllegalStateException) {
            // Codec torn down underneath us during stop.
            return
        } finally {
            session?.finishAudio()
        }
        // End of stream.
        runCatching {
            while (true) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
            }
        }
    }

    private val zeros = ByteArray(8192)

    /** Queues [samples] interleaved stereo samples of [pcm], or of silence when null, at the timeline's clock. */
    private fun queuePcm(codec: MediaCodec, pcm: ShortArray?, samples: Int, timeline: AudioTimeline) {
        var offset = 0
        while (offset < samples && running.get()) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) continue
            val buf = codec.getInputBuffer(idx) ?: continue
            buf.clear()
            buf.order(ByteOrder.nativeOrder())
            // Whole stereo frames only.
            val fit = minOf(samples - offset, buf.remaining() / 2) and 1.inv()
            val pts = timeline.nextUs()
            if (fit <= 0) {
                // An input buffer smaller than one frame; hand it back
                // rather than spin on it.
                codec.queueInputBuffer(idx, 0, 0, pts, 0)
                break
            }
            if (pcm != null) {
                buf.asShortBuffer().put(pcm, offset, fit)
            } else {
                var left = fit * 2
                while (left > 0) {
                    val n = minOf(left, zeros.size)
                    buf.put(zeros, 0, n)
                    left -= n
                }
            }
            codec.queueInputBuffer(idx, 0, fit * 2, pts, 0)
            timeline.advance(fit / 2)
            offset += fit
        }
    }

    /**
     * Shared encoder→muxer drain; exits on EOS or codec teardown. Anything
     * thrown while recording (a codec error, a muxer that refuses a track)
     * stops the capture; after stop() it is the teardown and is ignored.
     *
     * The wait is long because nothing is done between waits: the call
     * returns the moment the encoder has output, a format or EOS. At 10 ms
     * both drain threads woke a hundred times a second for nothing whenever
     * the screen was still or the recording paused — each a round trip
     * through the codec's own thread.
     */
    private fun drainLoop(codec: MediaCodec, isVideo: Boolean, gate: MuxerGate) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, DRAIN_WAIT_US)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> gate.addTrack(isVideo, codec.outputFormat)
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            try {
                                gate.write(isVideo, buf, info)
                            } catch (e: Exception) {
                                fail(e)
                            }
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) fail(e)
        }
    }

    private fun fail(e: Throwable) {
        if (failed.compareAndSet(false, true)) {
            Log.e(TAG, "capture failed", e)
            val report = onFatalError
            if (running.get()) report?.invoke(e)
        }
    }

    /**
     * Starts the muxer once every expected track has a format, holding
     * samples that arrive before that, and writes pause-adjusted timestamps.
     */
    private class MuxerGate(
        private val muxer: MediaMuxer,
        private var expectAudio: Boolean,
        private val clock: PauseClock,
    ) {
        private class Pending(val isVideo: Boolean, val data: ByteBuffer, val ptsUs: Long, val flags: Int)

        private val lock = Any()
        private var started = false
        /** Set by [finish]: the muxer is stopped (or about to be released); later samples are dropped. */
        private var closed = false
        private var videoTrack = -1
        private var audioTrack = -1
        private var videoFormatAtMs = 0L
        private val pending = ArrayDeque<Pending>()
        private var pendingBytes = 0
        private val lastPts = longArrayOf(Long.MIN_VALUE, Long.MIN_VALUE)
        private var firstPts = Long.MAX_VALUE

        fun originUs(): Long? = synchronized(lock) { firstPts.takeUnless { it == Long.MAX_VALUE } }
        private val info = MediaCodec.BufferInfo()
        private var videoSamples = 0

        fun addTrack(isVideo: Boolean, format: MediaFormat) = synchronized(lock) {
            // A track whose format turns up after the muxer started is left out.
            if (started || closed) return@synchronized
            if (isVideo) {
                videoTrack = muxer.addTrack(format)
                videoFormatAtMs = SystemClock.elapsedRealtime()
            } else {
                audioTrack = muxer.addTrack(format)
            }
            maybeStart()
        }

        fun write(isVideo: Boolean, buf: ByteBuffer, src: MediaCodec.BufferInfo) = synchronized(lock) {
            if (closed) return@synchronized
            if (!started && expectAudio && audioTrack < 0 && videoTrack >= 0 &&
                SystemClock.elapsedRealtime() - videoFormatAtMs > AUDIO_FORMAT_WAIT_MS
            ) {
                Log.w(TAG, "no audio format after ${AUDIO_FORMAT_WAIT_MS} ms; writing video only")
                expectAudio = false
                maybeStart()
            }
            val pts = clock.adjust(src.presentationTimeUs)
            if (started) {
                writeNow(isVideo, buf, src.offset, src.size, pts, src.flags)
            } else if (pendingBytes + src.size <= MAX_PENDING_BYTES) {
                val copy = ByteBuffer.allocateDirect(src.size)
                buf.position(src.offset)
                buf.limit(src.offset + src.size)
                copy.put(buf)
                copy.flip()
                pending.addLast(Pending(isVideo, copy, pts, src.flags))
                pendingBytes += src.size
            }
        }

        /** Flushes and stops the muxer. Returns whether a playable file with video came out. */
        fun finish(): Boolean = synchronized(lock) {
            if (closed) return@synchronized false
            if (!started && videoTrack >= 0) {
                expectAudio = false
                runCatching { maybeStart() }.onFailure { Log.w(TAG, "muxer start", it) }
            }
            closed = true
            if (!started) return@synchronized false
            val stopped = runCatching { muxer.stop() }.onFailure { Log.w(TAG, "muxer stop", it) }.isSuccess
            stopped && videoSamples > 0
        }

        private fun maybeStart() {
            if (started || videoTrack < 0 || (expectAudio && audioTrack < 0)) return
            muxer.start()
            started = true
            while (pending.isNotEmpty()) {
                val p = pending.removeFirst()
                writeNow(p.isVideo, p.data, 0, p.data.remaining(), p.ptsUs, p.flags)
            }
            pendingBytes = 0
        }

        private fun writeNow(isVideo: Boolean, buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, flags: Int) {
            val track = if (isVideo) videoTrack else audioTrack
            if (track < 0) return
            val slot = if (isVideo) 0 else 1
            // The muxer rejects time going backwards; a frame clamped into a
            // pause can tie with the one before it.
            val pts = if (ptsUs <= lastPts[slot]) lastPts[slot] + 1 else ptsUs
            lastPts[slot] = pts
            info.set(offset, size, pts, flags)
            muxer.writeSampleData(track, buf, info)
            firstPts = minOf(firstPts, pts)
            if (isVideo) videoSamples++
        }
    }

    companion object {
        private const val TAG = "ScreenRecorder"
        const val SAMPLE_RATE = 48_000
        /** AAC-LC, 48 kHz stereo. The debug recorder used 256 kbps. */
        const val AUDIO_BITRATE = 320_000
        /** ~21 ms at 48 kHz — the AAC frame size, and small enough to keep the mix tight. */
        private const val BLOCK_FRAMES = 1024
        private const val AUDIO_FORMAT_WAIT_MS = 3_000L
        private const val MAX_PENDING_BYTES = 32 * 1024 * 1024
        /** How long stop() waits for each worker thread. */
        private const val JOIN_MS = 3_000L
        /**
         * How long a drain thread waits for encoder output. Only bounds how
         * soon a thread that never got its EOS notices the codec is gone;
         * not endless, so that it always comes back to find out.
         */
        private const val DRAIN_WAIT_US = 250_000L
        /** AudioRecord buffer asked for, in milliseconds. */
        private const val BUFFER_MS = 500
        /** Encoder sizes/rates tried before a start is given up. */
        private const val MAX_ENCODER_ATTEMPTS = 6

        private fun nowUs() = System.nanoTime() / 1000
    }
}
