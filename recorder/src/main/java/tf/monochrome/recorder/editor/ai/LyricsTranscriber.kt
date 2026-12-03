package tf.monochrome.recorder.editor.ai

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tf.monochrome.recorder.editor.export.ExportMode
import tf.monochrome.recorder.editor.export.ExportPlanner
import tf.monochrome.recorder.editor.export.ExportSettings
import tf.monochrome.recorder.editor.export.MIX_SAMPLE_RATE
import tf.monochrome.recorder.editor.export.MusicLinkAnalysis
import tf.monochrome.recorder.editor.export.PlanResult
import tf.monochrome.recorder.editor.model.Downsampler48to16
import tf.monochrome.recorder.editor.model.LyricAligner
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.TranscriptLyrics
import tf.monochrome.recorder.editor.model.TranscriptSegment
import tf.monochrome.recorder.editor.model.WordTiming
import tf.monochrome.recorder.editor.model.durationUs

/**
 * Writes a song's lyrics by listening to it, on the phone, in one pass: the
 * project's mixed soundtrack — what the export would sound like — made
 * 16 kHz mono ([Downsampler48to16]), heard by a Whisper model through
 * whisper.cpp ([WhisperNative]) that writes the words and times each one by
 * where it listened ([WhisperRules.alignmentHeads], [WordTiming]), and turned
 * into timed lines with word times ([TranscriptLyrics]). Nothing leaves the
 * phone.
 */
class LyricsTranscriber(context: Context) {
    private val app = context.applicationContext

    enum class Stage { HEARING, LISTENING }

    class TranscribeError(val reason: Reason) : Exception(reason.name)

    enum class Reason { NO_SOUND, TOO_LONG, BAD_MODEL, NO_ENGINE, FAILED }

    /** The song's lyrics as the model hears them: lines with their words' times. */
    suspend fun transcribe(project: Project, model: File, language: String, onProgress: (Stage, Float) -> Unit): List<LyricLine> {
        val segments = hear(project, model, language, onProgress)
        return withContext(Dispatchers.Default) { TranscriptLyrics.lines(segments) }
    }

    /**
     * The project's own lyrics, word for word as they are, timed — lines and
     * words — by where the model heard them ([LyricAligner]).
     */
    suspend fun sync(project: Project, model: File, language: String, onProgress: (Stage, Float) -> Unit): LyricAligner.Result {
        val segments = hear(project, model, language, onProgress)
        return withContext(Dispatchers.Default) { LyricAligner.align(project.lyrics, segments, project.durationUs) }
    }

    /**
     * What the model hears in the song. Reports each stage's progress (0..1)
     * to [onProgress]; throws [TranscribeError], or cancels — the model then
     * stops within moments.
     */
    private suspend fun hear(project: Project, model: File, language: String, onProgress: (Stage, Float) -> Unit): List<TranscriptSegment> {
        val plan = (ExportPlanner.plan(project, ExportSettings(mode = ExportMode.AUDIO_ONLY)) as? PlanResult.Ok)?.plan
            ?: throw TranscribeError(Reason.NO_SOUND)
        if (plan.mixer == null) throw TranscribeError(Reason.NO_SOUND)
        if (plan.durationUs > WhisperRules.MAX_SONG_US) throw TranscribeError(Reason.TOO_LONG)

        // 1. The song, as the model hears sound.
        val totalFrames = (plan.durationUs * MIX_SAMPLE_RATE / 1_000_000).coerceAtLeast(1)
        val downsampler = Downsampler48to16(totalFrames.toInt())
        var frames = 0L
        var reported = 0f
        MusicLinkAnalysis.renderMix(app, plan, "lyrics-transcription.m4a") { data, count, stride ->
            var offset = 0
            repeat(count) {
                downsampler.feed(data.getShort(offset) / 32768f, data.getShort(offset + 2) / 32768f)
                offset += stride
            }
            frames += count
            val share = (frames.toFloat() / totalFrames).coerceAtMost(1f)
            if (share - reported >= 0.01f) {
                reported = share
                onProgress(Stage.HEARING, share)
            }
        }
        val pcm = downsampler.finish()
        onProgress(Stage.HEARING, 1f)

        // 2. Heard by the model, off the main thread.
        val native = try {
            WhisperNative
        } catch (e: UnsatisfiedLinkError) {
            throw TranscribeError(Reason.NO_ENGINE)
        }
        val handle = withContext(Dispatchers.IO) {
            // Which heads time its words: told from the file's first bytes. A
            // file that cannot be read fails to load below, as a bad model.
            val header = runCatching {
                RandomAccessFile(model, "r").use { f ->
                    ByteArray(minOf(f.length(), WhisperRules.HEADER_BYTES.toLong()).toInt()).also { f.readFully(it) }
                }
            }.getOrDefault(ByteArray(0))
            native.load(model.absolutePath, WhisperRules.alignmentHeads(header).code)
        }
        if (handle == 0L) throw TranscribeError(Reason.BAD_MODEL)
        val job = native.newJob()
        try {
            val bytes = coroutineScope {
                // Reads the model's progress; on cancellation, tells it to stop.
                val watcher = launch {
                    try {
                        while (true) {
                            delay(PROGRESS_MS)
                            onProgress(Stage.LISTENING, native.progress(job) / 100f)
                        }
                    } finally {
                        native.cancel(job)
                    }
                }
                val threads = WhisperRules.threads(Runtime.getRuntime().availableProcessors())
                val heard = withContext(Dispatchers.Default) { native.transcribe(handle, job, pcm, language, threads) }
                watcher.cancel()
                heard
            }
            when (native.status(job)) {
                0 -> Unit
                1 -> throw CancellationException("transcription cancelled")
                else -> throw TranscribeError(Reason.FAILED)
            }
            onProgress(Stage.LISTENING, 1f)
            return WordTiming.settle(WhisperTranscript.parse(bytes))
        } finally {
            native.freeJob(job)
            withContext(Dispatchers.IO + NonCancellable) { native.free(handle) }
        }
    }

    private companion object {
        const val PROGRESS_MS = 250L
    }
}
