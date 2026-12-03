@file:OptIn(UnstableApi::class, ExperimentalApi::class)

package tf.monochrome.recorder.editor.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.media3.common.util.Size
import java.lang.ref.WeakReference
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.effect.MultipleInputVideoGraph
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tf.monochrome.recorder.R
import tf.monochrome.recorder.RecorderApp
import tf.monochrome.recorder.editor.export.CompositionFactory
import tf.monochrome.recorder.editor.export.MusicLinkAnalysis
import tf.monochrome.recorder.editor.export.MusicLinkTimeline
import tf.monochrome.recorder.editor.ai.LyricsTranscriber
import tf.monochrome.recorder.editor.ai.WhisperModel
import tf.monochrome.recorder.editor.ai.WhisperModelStore
import tf.monochrome.recorder.editor.model.LyricAligner
import tf.monochrome.recorder.editor.model.LyricFormat
import tf.monochrome.recorder.editor.model.LyricFormats
import tf.monochrome.recorder.editor.model.VisualLink
import tf.monochrome.recorder.editor.export.RecorderAudioMixerFactory
import tf.monochrome.recorder.editor.export.ExportManager
import tf.monochrome.recorder.editor.export.ExportState
import tf.monochrome.recorder.editor.export.ExportPlan
import tf.monochrome.recorder.editor.export.ExportPlanner
import tf.monochrome.recorder.editor.export.ExportResolution
import tf.monochrome.recorder.editor.export.ExportSettings
import tf.monochrome.recorder.editor.export.PlanResult
import tf.monochrome.recorder.editor.analysis.TrackAnalysis
import tf.monochrome.recorder.editor.model.AspectPreset
import tf.monochrome.recorder.editor.model.CameraAngle
import tf.monochrome.recorder.editor.model.Captions
import tf.monochrome.recorder.editor.model.CropRect
import tf.monochrome.recorder.editor.model.CubeLut
import tf.monochrome.recorder.editor.model.VideoClip
import tf.monochrome.recorder.editor.model.OVERLAY_LAYERS
import tf.monochrome.recorder.editor.model.newId
import tf.monochrome.recorder.editor.model.updateAngles
import tf.monochrome.recorder.editor.model.updateClipPicture
import tf.monochrome.recorder.editor.model.cutToAngle
import tf.monochrome.recorder.editor.model.clipStartUs
import tf.monochrome.recorder.editor.store.ProjectBundle
import tf.monochrome.recorder.editor.model.CropInsets
import tf.monochrome.recorder.editor.model.History
import tf.monochrome.recorder.editor.model.MediaRef
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.addAudio
import tf.monochrome.recorder.editor.model.addClips
import tf.monochrome.recorder.editor.model.addOverlay
import tf.monochrome.recorder.editor.model.addText
import tf.monochrome.recorder.editor.model.durationUs
import tf.monochrome.recorder.media.MediaProbe
import tf.monochrome.recorder.media.CreativeAssets

/** What the tools act on. */
sealed interface Selection {
    data object None : Selection
    data class Clip(val id: String) : Selection
    data class Audio(val id: String) : Selection
    data class Text(val id: String) : Selection
    data class Overlay(val id: String) : Selection
}

/**
 * The editor's state: the project under undo, what is selected, where the
 * playhead is, and the preview player.
 *
 * The preview is a CompositionPlayer playing exactly the Composition an export
 * would render (at a lighter 720p canvas), rebuilt only when the export plan
 * actually changes — selecting things or renaming the project does not
 * re-prepare decoders, and slider drags are debounced.
 */
class EditorViewModel(app: Application, private val projectId: String) : AndroidViewModel(app) {
    private val store = RecorderApp.instance.projects

    private val _history = MutableStateFlow<History<Project>?>(null)
    val history: StateFlow<History<Project>?> = _history.asStateFlow()

    val selection = MutableStateFlow<Selection>(Selection.None)
    val bundleBusy = MutableStateFlow(false)

    private val _playheadUs = MutableStateFlow(0L)
    val playheadUs: StateFlow<Long> = _playheadUs.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    /** Width / height of the output frame, for sizing the preview. */
    private val _aspect = MutableStateFlow(9f / 16f)
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private val _previewError = MutableStateFlow<String?>(null)
    val previewError: StateFlow<String?> = _previewError.asStateFlow()

    /** Shown once, e.g. "that file could not be read". */
    val message = MutableStateFlow<String?>(null)

    /** While the crop tool is open the preview shows the whole picture, for the crop box to sit over. */
    private var cropEditing = false

    private val _grainSolo = MutableStateFlow(false)
    /** The preview shows the grain alone, on mid grey. Never exported. */
    val grainSolo: StateFlow<Boolean> = _grainSolo.asStateFlow()

    /**
     * The preview draws into a TextureView, not a SurfaceView. A SurfaceView
     * shows video through a hole cut in the window, and anything that copies
     * the screen behind it — the glass panes' blur — copies the hole: the
     * export sheet showed the video sharp through itself. A TextureView's
     * frames are ordinary content, which the glass frosts like the rest.
     */
    private var textureView: WeakReference<TextureView>? = null
    private var videoSurface: Surface? = null
    private var videoSize = Size(0, 0)

    /**
     * The size the preview renders at: the plan's canvas (720p). The texture's
     * buffer is held at exactly this, and Media3 told exactly this, whatever
     * size the view is; the view scales the buffer to fit, and its shape is
     * the canvas's, so it scales evenly. Following the view's own size instead
     * let the two drift apart while the layout settled — the picture was drawn
     * at an old size into a corner of a resized buffer, small and cut off.
     */
    private var renderSize = Size(0, 0)
    private var playerUsesOverlayGraph = false
    /** The player reported an error; it is replaced on the next rebuild rather than reused. */
    private var playerFailed = false
    private var errorRebuilds = 0
    private var player: CompositionPlayer? = null
    private var lastPlan: ExportPlan? = null
    private var rebuildJob: Job? = null
    private var saveJob: Job? = null
    private var tickJob: Job? = null
    private var trackingJob: Job? = null

    val project: Project? get() = _history.value?.present

    init {
        viewModelScope.launch {
            val p = store.load(projectId)
            if (p == null) {
                message.value = app.getString(R.string.editor_draft_missing)
                return@launch
            }
            _history.value = History(p)
            schedulePreview(immediate = true)
        }
    }

    // ── Editing ────────────────────────────────────────────────────────

    /** A discrete edit: one undo step. */
    fun edit(transform: (Project) -> Project) {
        val h = _history.value ?: return
        val next = transform(h.present)
        if (next == h.present) return
        _history.value = h.push(next)
        afterChange()
    }

    /** A continuous edit (slider mid-drag): previewed, not yet a step. */
    fun preview(transform: (Project) -> Project) {
        val h = _history.value ?: return
        _history.value = h.replace(transform(h.present))
        afterChange(continuous = true)
    }

    /** Ends a continuous edit as one step. */
    fun commit() {
        _history.value = _history.value?.commit()
        // The drag is over: show where it ended without waiting for the debounce.
        schedulePreview(immediate = true)
    }

    fun undo() {
        _history.value = _history.value?.undo()
        afterChange()
    }

    fun redo() {
        _history.value = _history.value?.redo()
        afterChange()
    }

    fun rename(name: String) = edit { it.copy(name = name.trim().ifEmpty { it.name }) }

    /** Adds a title at the playhead and selects it for editing. */
    fun addText(label: String, caption: Boolean = false) {
        edit { it.addText(label, _playheadUs.value, caption = caption) }
        project?.texts?.lastOrNull()?.let { selection.value = Selection.Text(it.id) }
    }

    private fun afterChange(continuous: Boolean = false) {
        val p = project ?: return
        errorRebuilds = 0
        // Drop a selection whose target no longer exists (deleted, undone).
        when (val s = selection.value) {
            is Selection.Clip -> if (p.clips.none { it.id == s.id }) selection.value = Selection.None
            is Selection.Audio -> if (p.audio.none { it.id == s.id }) selection.value = Selection.None
            is Selection.Overlay -> if (p.overlays.none { it.id == s.id }) selection.value = Selection.None
            is Selection.Text -> if (p.texts.none { it.id == s.id }) selection.value = Selection.None
            Selection.None -> Unit
        }
        _playheadUs.value = _playheadUs.value.coerceIn(0, p.durationUs)
        schedulePreview(immediate = false, continuous = continuous)
        scheduleSave()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(500)
            saveNow()
        }
    }

    private suspend fun saveNow() {
        val p = project ?: return
        store.save(p.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun addClips(uris: List<Uri>) {
        val refs = probeAll(uris).filter { it.hasVideo }
        if (refs.size < uris.size) message.value = getApplication<Application>().getString(R.string.editor_some_files_skipped)
        if (refs.isNotEmpty()) edit { it.addClips(refs) }
    }

    suspend fun addPictureInPicture(uri: Uri) {
        // A picture-in-picture layer is a video; a still picture belongs on the main track.
        val ref = probeAll(listOf(uri)).firstOrNull { it.hasVideo && !it.isStill }
        val current = project ?: return
        val next = ref?.let { media ->
            (0 until OVERLAY_LAYERS).asSequence().map { current.addOverlay(media, _playheadUs.value, it) }
                .firstOrNull { it != current }
        }
        if (next == null || next == current) {
            message.value = getApplication<Application>().getString(R.string.editor_overlay_unavailable)
            return
        }
        edit { next }
        val added = next.overlays.first { item -> current.overlays.none { it.id == item.id } }
        selection.value = Selection.Overlay(added.id)
        scrubTo(added.startUs)
    }

    suspend fun addAudio(uri: Uri, title: String? = null) {
        val ref = probeAll(listOf(uri)).firstOrNull { it.hasAudio }
        if (ref == null) {
            message.value = getApplication<Application>().getString(R.string.editor_no_audio_in_file)
            return
        }
        edit { it.addAudio(if (title == null) ref else ref.copy(displayName = title), _playheadUs.value) }
    }

    internal suspend fun addLibraryMusic(track: CreativeAssets.Track) {
        try {
            addAudio(CreativeAssets.fileFor(getApplication(), track), track.title)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = getApplication<Application>().getString(R.string.editor_no_audio_in_file)
        }
    }

    internal suspend fun applyLibraryLut(clipId: String, preset: CreativeAssets.Lut) {
        try {
            val lut = CreativeAssets.readLut(getApplication(), preset)
            applyLut(clipId, lut)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = getApplication<Application>().getString(R.string.pro_lut_error)
        }
    }

    private fun applyLut(clipId: String, lut: CubeLut) {
        edit { p -> p.updateClipPicture(clipId) { it.copy(grade = it.grade.copy(lut = lut, bypass = false)) } }
    }

    suspend fun addAngle(clipId: String, uri: Uri) {
        val ref = probeAll(listOf(uri)).firstOrNull { it.hasVideo }
        if (ref == null) {
            message.value = getApplication<Application>().getString(R.string.editor_some_files_skipped)
            return
        }
        edit { draft -> draft.updateAngles(clipId) { it.copy(angles = it.angles + CameraAngle(newId(), ref)) } }
    }

    fun switchAngle(clipId: String, angleId: String?) {
        val current = project ?: return
        val time = _playheadUs.value
        val next = current.cutToAngle(clipId, angleId, time)
        applyPrecision(next)
        if (next != null && next !== current) {
            val originalIndex = current.clips.indexOfFirst { it.id == clipId }
            val newIndex = originalIndex + if (time > current.clipStartUs(originalIndex)) 1 else 0
            next.clips.getOrNull(newIndex)?.let { selection.value = Selection.Clip(it.id) }
        }
    }

    fun applyPrecision(next: Project?) {
        if (next == null) message.value = getApplication<Application>().getString(R.string.pro_edit_unavailable)
        else edit { next }
    }

    private suspend fun readDocument(uri: Uri, limit: Int): String = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        requireNotNull(resolver.openInputStream(uri)).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                require(out.size() + n <= limit)
                out.write(buffer, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private suspend fun readBytes(uri: Uri, limit: Int): ByteArray = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        requireNotNull(resolver.openInputStream(uri)).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                require(out.size() + n <= limit)
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }

    /**
     * Reads a lyrics file of any of the formats [LyricFormats] knows, by its
     * name or its contents, in whatever encoding it came. With [replace] the
     * lines and tags take the place of those there (the look is kept); else
     * the lines are added after them.
     */
    suspend fun importLyrics(uri: Uri, replace: Boolean) {
        val context = getApplication<Application>()
        try {
            val bytes = readBytes(uri, LyricFormats.MAX_BYTES)
            val name = withContext(Dispatchers.IO) { MediaProbe.displayName(context, uri) }
            val (read, format) = withContext(Dispatchers.Default) {
                val text = LyricFormats.decode(bytes)
                LyricFormats.read(text, name) to LyricFormats.detect(name, text)
            }
            edit { p ->
                val l = p.lyrics
                p.copy(lyrics = if (replace || l.lines.isEmpty()) {
                    read.copy(style = l.style, visible = l.visible)
                } else {
                    l.copy(lines = l.lines + read.lines)
                })
            }
            message.value = context.resources.getQuantityString(R.plurals.lyrics_imported, read.lines.size, read.lines.size, lyricFormatName(context, format))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = context.getString(R.string.lyrics_import_error)
        }
    }

    // ── Lyrics by AI ───────────────────────────────────────────────────

    /** What the on-device lyrics transcriber is doing. */
    sealed interface AiState {
        data object Idle : AiState
        data class Downloading(val model: WhisperModel, val progress: Float) : AiState
        data class Working(val stage: LyricsTranscriber.Stage, val progress: Float) : AiState
    }

    private val modelStore by lazy { WhisperModelStore(getApplication()) }
    private val _ai = MutableStateFlow<AiState>(AiState.Idle)
    val ai: StateFlow<AiState> = _ai.asStateFlow()
    private val _installedModels = MutableStateFlow<Set<WhisperModel>>(emptySet())
    val installedModels: StateFlow<Set<WhisperModel>> = _installedModels.asStateFlow()
    private val _hasCustomModel = MutableStateFlow(false)
    val hasCustomModel: StateFlow<Boolean> = _hasCustomModel.asStateFlow()
    private var aiJob: Job? = null

    fun refreshModels() {
        viewModelScope.launch(Dispatchers.IO) {
            _installedModels.value = WhisperModel.entries.filter { modelStore.installed(it) }.toSet()
            _hasCustomModel.value = modelStore.hasCustom()
        }
    }

    /** Whether this phone has the memory [model] is likely to need. */
    fun modelFits(model: WhisperModel): Boolean {
        val memory = android.app.ActivityManager.MemoryInfo()
        getApplication<Application>().getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
        return memory.totalMem >= model.minRamBytes
    }

    fun downloadModel(model: WhisperModel) {
        if (aiJob?.isActive == true) return
        val context = getApplication<Application>()
        aiJob = viewModelScope.launch {
            _ai.value = AiState.Downloading(model, 0f)
            try {
                modelStore.download(model) { p -> _ai.value = AiState.Downloading(model, p) }
                message.value = context.getString(R.string.ai_model_ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: WhisperModelStore.ModelError) {
                message.value = context.getString(modelErrorText(e.reason))
            } catch (_: Exception) {
                message.value = context.getString(R.string.ai_error_network)
            } finally {
                _ai.value = AiState.Idle
                refreshModels()
            }
        }
    }

    fun deleteModel(model: WhisperModel?) {
        viewModelScope.launch(Dispatchers.IO) {
            if (model == null) modelStore.deleteCustom() else modelStore.delete(model)
            refreshModels()
        }
    }

    suspend fun importModel(uri: Uri) {
        val context = getApplication<Application>()
        try {
            modelStore.import(uri)
            message.value = context.getString(R.string.ai_model_ready)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WhisperModelStore.ModelError) {
            message.value = context.getString(modelErrorText(e.reason))
        } catch (_: Exception) {
            message.value = context.getString(R.string.ai_error_not_model)
        } finally {
            refreshModels()
        }
    }

    private fun modelErrorText(reason: WhisperModelStore.Reason) = when (reason) {
        WhisperModelStore.Reason.NETWORK -> R.string.ai_error_network
        WhisperModelStore.Reason.CHECKSUM -> R.string.ai_error_checksum
        WhisperModelStore.Reason.SPACE -> R.string.ai_error_space
        WhisperModelStore.Reason.NOT_A_MODEL -> R.string.ai_error_not_model
    }

    /**
     * Listens to the song with [model] (null: the model picked from the
     * phone) and puts the lines it hears in the lyrics — in place of those
     * there with [replace], else after them. One undo step.
     */
    fun transcribeLyrics(model: WhisperModel?, language: String, replace: Boolean) {
        val draft = project ?: return
        if (aiJob?.isActive == true) return
        val context = getApplication<Application>()
        val file = if (model == null) modelStore.custom else modelStore.file(model)
        aiJob = viewModelScope.launch {
            _ai.value = AiState.Working(LyricsTranscriber.Stage.HEARING, 0f)
            try {
                val lines = LyricsTranscriber(context).transcribe(draft, file, language) { stage, p ->
                    _ai.value = AiState.Working(stage, p)
                }
                if (lines.isEmpty()) {
                    message.value = context.getString(R.string.ai_heard_nothing)
                } else {
                    edit { p ->
                        val l = p.lyrics
                        val written = if (replace || l.lines.isEmpty()) l.copy(lines = lines) else l.copy(lines = l.lines + lines)
                        // Every word was timed: show it, word by word.
                        val timed = lines.any { it.words.isNotEmpty() }
                        p.copy(lyrics = if (timed) written.copy(style = written.style.copy(karaoke = true)) else written)
                    }
                    message.value = context.resources.getQuantityString(R.plurals.ai_heard, lines.size, lines.size)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LyricsTranscriber.TranscribeError) {
                message.value = context.getString(
                    when (e.reason) {
                        LyricsTranscriber.Reason.NO_SOUND -> R.string.ai_error_no_sound
                        LyricsTranscriber.Reason.TOO_LONG -> R.string.ai_error_too_long
                        LyricsTranscriber.Reason.BAD_MODEL -> R.string.ai_error_not_model
                        LyricsTranscriber.Reason.NO_ENGINE -> R.string.ai_error_engine
                        LyricsTranscriber.Reason.FAILED -> R.string.ai_error_failed
                    },
                )
            } catch (e: Exception) {
                Log.w(TAG, "lyrics transcription", e)
                message.value = context.getString(R.string.ai_error_failed)
            } finally {
                _ai.value = AiState.Idle
            }
        }
    }

    /**
     * Times the lyrics already in the project — their words kept exactly —
     * by where [model] hears them in the song: every line and every word.
     * One undo step. Says so when too little of them was heard to trust.
     */
    fun syncLyricsWithAi(model: WhisperModel?, language: String) {
        val draft = project ?: return
        if (aiJob?.isActive == true || draft.lyrics.lines.none { it.text.isNotBlank() }) return
        val context = getApplication<Application>()
        val file = if (model == null) modelStore.custom else modelStore.file(model)
        aiJob = viewModelScope.launch {
            _ai.value = AiState.Working(LyricsTranscriber.Stage.HEARING, 0f)
            try {
                val result = LyricsTranscriber(context).sync(draft, file, language) { stage, p ->
                    _ai.value = AiState.Working(stage, p)
                }
                if (result.matched <= 0f) {
                    message.value = context.getString(R.string.ai_sync_nothing)
                } else {
                    // Only onto lines still as they were heard: one edited while the
                    // model listened keeps the edit, and its own times.
                    val timed = result.lyrics.lines.associateBy { it.id }
                    edit { p ->
                        p.copy(lyrics = p.lyrics.copy(lines = p.lyrics.lines.map { line ->
                            timed[line.id]?.takeIf { it.text == line.text } ?: line
                        }))
                    }
                    val percent = (result.matched * 100).roundToInt()
                    message.value = if (result.matched < LyricAligner.TRUSTED_SHARE) {
                        context.getString(R.string.ai_sync_doubtful, percent)
                    } else {
                        context.resources.getQuantityString(R.plurals.ai_synced, result.lyrics.syncedCount, result.lyrics.syncedCount, percent)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LyricsTranscriber.TranscribeError) {
                message.value = context.getString(
                    when (e.reason) {
                        LyricsTranscriber.Reason.NO_SOUND -> R.string.ai_error_no_sound
                        LyricsTranscriber.Reason.TOO_LONG -> R.string.ai_error_too_long
                        LyricsTranscriber.Reason.BAD_MODEL -> R.string.ai_error_not_model
                        LyricsTranscriber.Reason.NO_ENGINE -> R.string.ai_error_engine
                        LyricsTranscriber.Reason.FAILED -> R.string.ai_error_failed
                    },
                )
            } catch (e: Exception) {
                Log.w(TAG, "lyrics sync", e)
                message.value = context.getString(R.string.ai_error_failed)
            } finally {
                _ai.value = AiState.Idle
            }
        }
    }

    fun cancelAi() {
        aiJob?.cancel()
    }

    suspend fun exportLyrics(uri: Uri, format: LyricFormat) {
        val draft = project ?: return
        val context = getApplication<Application>()
        try {
            val text = withContext(Dispatchers.Default) { LyricFormats.write(draft.lyrics, format) }
            withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }
            message.value = context.getString(R.string.lyrics_saved)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = context.getString(R.string.lyrics_export_error)
        }
    }

    suspend fun importLut(clipId: String, uri: Uri) {
        val context = getApplication<Application>()
        try {
            val text = readDocument(uri, 4 * 1024 * 1024)
            val lut = withContext(Dispatchers.Default) {
                CubeLut.parse(text, context.getString(R.string.pro_lut_default))
            }
            applyLut(clipId, lut)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = context.getString(R.string.pro_lut_error)
        }
    }

    suspend fun importCaptions(uri: Uri) {
        val context = getApplication<Application>()
        try {
            val text = readDocument(uri, 1_048_576)
            val captions = withContext(Dispatchers.Default) { Captions.parse(text) }
            require(captions.isNotEmpty())
            edit { it.copy(texts = it.texts + captions) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = context.getString(R.string.pro_caption_import_error)
        }
    }

    suspend fun exportCaptions(uri: Uri) {
        val draft = project ?: return
        val context = getApplication<Application>()
        val srt = Captions.write(draft.texts, draft.durationUs)
        try {
            withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                    it.write(srt.toByteArray(Charsets.UTF_8))
                }
            }
            message.value = context.getString(R.string.pro_caption_saved)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message.value = context.getString(R.string.pro_caption_export_error)
        }
    }

    suspend fun saveBundle(uri: Uri) {
        val draft = project ?: return
        if (bundleBusy.value) return
        val context = getApplication<Application>()
        bundleBusy.value = true
        try {
            ProjectBundle.export(context, draft, uri)
            message.value = context.getString(R.string.pro_bundle_saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "save project bundle", e)
            message.value = context.getString(R.string.pro_bundle_error)
        } finally {
            bundleBusy.value = false
        }
    }

    suspend fun trackingFrame(clip: VideoClip, sourceUs: Long): Bitmap? =
        TrackAnalysis.sourceFrame(getApplication(), clip.source, sourceUs)

    private val _trackProgress = MutableStateFlow<Float?>(null)

    /** How far cover tracking is, 0..1, or null when none is running. */
    val trackProgress: StateFlow<Float?> = _trackProgress.asStateFlow()

    fun trackCover(clip: VideoClip, sourceUs: Long, box: CropRect) {
        trackingJob?.cancel()
        val context = getApplication<Application>()
        message.value = context.getString(R.string.pro_track_running)
        _trackProgress.value = 0f
        val job = viewModelScope.launch {
            try {
                val track = TrackAnalysis.analyze(context, clip.source, clip.trimStartUs, clip.trimEndUs, sourceUs, box) {
                    // Whole percents only: the flow is not woken for every frame.
                    val step = (it * 100).toInt() / 100f
                    if (_trackProgress.value != step) _trackProgress.value = step
                }
                val latest = project?.clips?.firstOrNull { it.id == clip.id && it.source == clip.source && it.angleId == null }
                if (latest != null) {
                    edit { p -> p.updateClipPicture(clip.id) { it.copy(trackedCover = track) } }
                    val misses = track.samples.count { !it.matched }
                    message.value = context.resources.getQuantityString(R.plurals.pro_track_done, misses, misses)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cover tracking", e)
                message.value = context.getString(R.string.pro_track_failed)
            }
        }
        trackingJob = job
        job.invokeOnCompletion { if (trackingJob === job) _trackProgress.value = null }
    }

    fun correctCover(id: String, sourceUs: Long, box: CropRect) = edit { p ->
        p.updateClipPicture(id) { it.copy(trackedCover = it.trackedCover?.correct(sourceUs, box)) }
    }

    private suspend fun probeAll(uris: List<Uri>): List<MediaRef> {
        val resolver = getApplication<Application>().contentResolver
        return uris.mapNotNull { uri ->
            // Keep access across restarts; the draft refers to these files.
            runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            MediaProbe.probe(getApplication(), uri)
        }
    }

    // ── Preview ────────────────────────────────────────────────────────

    fun attachSurface(view: TextureView) {
        textureView = WeakReference(view)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                useTexture(texture, width, height)
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                // TextureView has just reset the buffer to its own new size; put ours back.
                applyRenderSize(texture, width, height)
            }

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                dropTexture()
                return true
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
        // Usually not there yet: the view brings its surface once it is laid
        // out, and useTexture builds the preview then — once, with somewhere to
        // draw, rather than once without a surface and again when it arrives.
        view.surfaceTexture?.let { useTexture(it, view.width, view.height) }
    }

    private fun useTexture(texture: SurfaceTexture, width: Int, height: Int) {
        videoSurface?.release()
        videoSurface = Surface(texture)
        // A player that already exists only needs the new surface (applyRenderSize
        // hands it over); rebuilding it would prepare everything a second time.
        applyRenderSize(texture, width, height)
        if (player == null) {
            lastPlan = null
            schedulePreview(immediate = true)
        }
    }

    /**
     * Holds the texture's buffer at [renderSize] (the view's size until a plan
     * gives one) and tells the player the same size, so the two cannot differ.
     */
    private fun applyRenderSize(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        val size = if (renderSize.width > 0 && renderSize.height > 0) renderSize else Size(viewWidth, viewHeight)
        if (size.width <= 0 || size.height <= 0) return
        texture.setDefaultBufferSize(size.width, size.height)
        videoSize = size
        videoSurface?.let { surface -> player?.let { runCatching { it.setVideoSurface(surface, size) } } }
    }

    private fun dropTexture() {
        // The Surface itself, not the no-argument clear: CompositionPlayer only
        // clears the output it was given, and the bare call quietly does nothing,
        // leaving the player drawing into a texture that is about to be freed.
        // This form waits until the player has let go of it.
        val surface = videoSurface
        if (surface != null) player?.let { runCatching { it.clearVideoSurface(surface) } }
        videoSurface?.release()
        videoSurface = null
    }

    fun detachSurface(view: TextureView) {
        if (textureView?.get() !== view) return
        textureView = null
        rebuildJob?.cancel()
        analysisJob?.cancel()
        player?.let { p -> runCatching { p.pause() } }
        dropTexture()
        releasePlayer()
        viewModelScope.launch { saveNow() }
    }

    private val _mixerPeaks = MutableStateFlow(FloatArray(0))
    val mixerPeaks = _mixerPeaks.asStateFlow()
    private val previewMixer = RecorderAudioMixerFactory(publishPeaks = { _mixerPeaks.value = it })

    private fun createPlayer(useOverlayGraph: Boolean): CompositionPlayer {
        releasePlayer()
        val p = CompositionPlayer.Builder(getApplication()).apply {
            setAudioMixerFactory(previewMixer)
            if (useOverlayGraph) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
        }.build()
        videoSurface?.let { p.setVideoSurface(it, videoSize) }
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _playing.value = isPlaying
                if (isPlaying) startTicking() else tickJob?.cancel()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    _playheadUs.value = project?.durationUs ?: 0
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "preview error", error)
                _previewError.value = error.errorCodeName
                lastPlan = null
                playerFailed = true
                // A failed player holds its decoders and plays nothing: replace it,
                // a couple of times at most, so a project that always fails does
                // not rebuild forever. Any edit resets the count.
                if (errorRebuilds < MAX_ERROR_REBUILDS) {
                    errorRebuilds++
                    viewModelScope.launch {
                        releasePlayer()
                        schedulePreview(immediate = true)
                    }
                }
            }
        })
        player = p
        playerUsesOverlayGraph = useOverlayGraph
        playerFailed = false
        return p
    }

    private fun releasePlayer() {
        tickJob?.cancel()
        player?.let { runCatching { it.release() }.onFailure { e -> Log.w(TAG, "release", e) } }
        player = null
        lastPlan = null
        playerMusicKey = null
        _playing.value = false
        _mixerPeaks.value = FloatArray(0)
    }

    /**
     * Rebuilding the preview replaces the whole player pipeline: decoders,
     * video graph and audio mixer. A slider drag (trimming, say) changes the
     * project many times a second, and rebuilding for each step churned the
     * player hard enough to fail. So a drag rebuilds only once the finger
     * pauses, and [commit] rebuilds as it ends; discrete edits still show at once.
     */
    private fun schedulePreview(immediate: Boolean, continuous: Boolean = false) {
        rebuildJob?.cancel()
        rebuildJob = viewModelScope.launch {
            if (!immediate) delay(if (continuous) CONTINUOUS_EDIT_DELAY_MS else EDIT_DELAY_MS)
            rebuildPreview()
        }
    }

    /**
     * Shows the picture uncropped, in its own shape, while the crop tool is
     * open. The plan then ignores the crop, so dragging the box does not
     * rebuild the player; leaving the tool does, once.
     */
    fun setCropEditing(on: Boolean) {
        if (cropEditing == on) return
        cropEditing = on
        schedulePreview(immediate = true)
    }

    private var lyricsHidden = false

    /**
     * Leaves the lyrics out of the preview while they are being synced: the
     * taps are kept aside until playback pauses (see LyricsEditor), and the
     * old times would show meanwhile.
     */
    fun setLyricsHidden(on: Boolean) {
        if (lyricsHidden == on) return
        lyricsHidden = on
        schedulePreview(immediate = true)
    }

    fun setGrainSolo(on: Boolean) {
        if (_grainSolo.value == on) return
        _grainSolo.value = on
        schedulePreview(immediate = true)
    }

    private var lastPreviewLinks: List<VisualLink> = emptyList()

    /** The music-link analysis the preview is waiting for, and what it is of. */
    private var analysisJob: Job? = null
    private var analysisKey: MusicLinkAnalysis.Key? = null

    /**
     * Music links need the whole soundtrack rendered and measured, which on a
     * long recording takes a good while. The preview never waits for that: it
     * plays at once without the links' effect, and is rebuilt with it when the
     * analysis is done.
     */
    private fun analyseInBackground(key: MusicLinkAnalysis.Key) {
        if (analysisKey == key && analysisJob?.isActive == true) return
        analysisJob?.cancel()
        analysisKey = key
        analysisJob = viewModelScope.launch {
            try {
                // Shared with an export of the same sound, if one asks while this runs.
                MusicLinkAnalysis.analyse(getApplication(), key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Remembered as failed: later rebuilds play without it instead of starting it again.
                Log.w(TAG, "music link analysis", e)
                return@launch
            }
            // Same plan, but there is now something to show for the links.
            lastPlan = null
            schedulePreview(immediate = true)
        }
    }

    /** Starts the analysis [key] needs unless it is done, running, or has failed; with no key, stops any. */
    private fun keepAnalysisFor(key: MusicLinkAnalysis.Key?, music: MusicLinkTimeline?) {
        if (key != null && music == null) {
            if (!MusicLinkAnalysis.failed(key)) analyseInBackground(key)
        } else {
            analysisJob?.cancel()
            analysisKey = null
        }
    }

    /** The analysis the current player was built with, or null for none. */
    private var playerMusicKey: MusicLinkAnalysis.Key? = null

    private suspend fun rebuildPreview() {
        val p = project?.let {
            if (cropEditing) it.copy(canvas = it.canvas.copy(crop = CropInsets(), aspect = AspectPreset.ORIGINAL, fill = false)) else it
        } ?: return
        val result = ExportPlanner.plan(p, PREVIEW_SETTINGS, retainMutedInputs = true)
        val plan = (result as? PlanResult.Ok)?.plan?.let { pl ->
            if (!_grainSolo.value) pl else pl.copy(visuals = pl.visuals?.let { v -> v.copy(grain = v.grain?.copy(solo = true)) })
        }?.let { pl -> if (!lyricsHidden) pl else pl.copy(visuals = pl.visuals?.copy(lyrics = null)) }
        plan?.visuals?.let { _aspect.value = it.width.toFloat() / it.height }
        plan?.visuals?.let { v ->
            val size = Size(v.width, v.height)
            if (size != renderSize) {
                renderSize = size
                textureView?.get()?.let { view -> view.surfaceTexture?.let { applyRenderSize(it, view.width, view.height) } }
            }
        }
        // Nothing to draw into yet: the view brings its surface, then rebuilds.
        textureView?.get() ?: return
        videoSurface ?: return
        // An export has the codecs; a second player would compete for them.
        // restorePreview() brings the preview back when it ends.
        if (ExportManager.state.value is ExportState.Running) return
        if (plan == lastPlan && p.musicLinks == lastPreviewLinks) return
        val previousPlan = lastPlan
        plan?.mixer?.let { previewMixer.settings = it }
        val musicKey = runCatching { MusicLinkAnalysis.key(p) }.getOrNull()
        val music = musicKey?.let(MusicLinkAnalysis::cached)
        if (p.musicLinks == lastPreviewLinks && player != null &&
            plan?.mixer != null && previousPlan?.mixer != null && plan == previousPlan.copy(mixer = plan.mixer) &&
            (music == null || musicKey == playerMusicKey)
        ) {
            // Only the mix changed, and the live mixer already plays it. Links
            // follow the mixed sound, so they need it measured again; the player
            // keeps the analysis it has until that is done, then is rebuilt once.
            lastPlan = plan
            keepAnalysisFor(musicKey, music)
            return
        }
        _previewError.value = null
        if (plan == null) {
            releasePlayer()
            return
        }
        try {
            keepAnalysisFor(musicKey, music)
            // Off the main thread: the gaps' silence files are disk work, the LUTs arithmetic.
            val composition = withContext(Dispatchers.IO) {
                CompositionFactory.build(getApplication(), plan, preview = true, music = music)
            }
            val wasPlaying = player?.isPlaying == true
            val usesOverlay = plan.overlays.isNotEmpty()
            val pl = player?.takeIf { playerUsesOverlayGraph == usesOverlay && !playerFailed } ?: createPlayer(usesOverlay)
            pl.setComposition(composition, _playheadUs.value / 1000)
            pl.prepare()
            lastPlan = plan
            lastPreviewLinks = p.musicLinks
            playerMusicKey = musicKey.takeIf { music != null }
            if (wasPlaying) pl.play()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "preview rebuild", e)
            _previewError.value = e.message ?: e.javaClass.simpleName
            // setComposition can fail part-way, leaving the player half set up;
            // any later call on it can then throw on the main thread and close
            // the app. Drop it: the next rebuild starts from a fresh player.
            runCatching { releasePlayer() }
        }
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (isActive) {
                player?.let { p -> runCatching { p.currentPosition }.onSuccess { _playheadUs.value = it * 1000 } }
                delay(33)
            }
        }
    }

    fun togglePlay() {
        val p = player ?: return
        runCatching {
            if (p.isPlaying) {
                p.pause()
                return
            }
            val total = project?.durationUs ?: 0
            // From the end, play from the start again.
            if (_playheadUs.value >= total - 50_000) seekTo(0)
            p.play()
        }.onFailure { Log.w(TAG, "play", it) }
    }

    /**
     * Where playback is now, to the millisecond: the player's own position,
     * where [playheadUs] is only updated 30 times a second. For timing a tap
     * to the song; called on the main thread, as the player is.
     */
    fun playbackTimeUs(): Long =
        player?.let { p -> runCatching { p.currentPosition * 1000 }.getOrNull() } ?: _playheadUs.value

    /** The user moved the playhead (scrubbing the timeline). */
    fun scrubTo(timeUs: Long) {
        runCatching { player?.takeIf { it.isPlaying }?.pause() }
        seekTo(timeUs)
    }

    fun seekTo(timeUs: Long) {
        val t = timeUs.coerceIn(0, project?.durationUs ?: 0)
        _playheadUs.value = t
        player?.let { p -> runCatching { p.seekTo(t / 1000) }.onFailure { Log.w(TAG, "seek", it) } }
    }

    // ── Export ─────────────────────────────────────────────────────────

    fun refreshExportQueue() = ExportManager.refreshQueue(getApplication())

    fun resumeExport() {
        stopPreviewWork()
        releasePlayer()
        ExportManager.resume(getApplication())
    }

    fun discardQueuedExport() = ExportManager.discardNext(getApplication())

    /** Returns null if the export was queued, or why it could not be queued. */
    fun export(settings: ExportSettings, bothAspects: Boolean = false): PlanResult.Reason? {
        val draft = project ?: return PlanResult.Reason.NO_CLIPS
        val result = ExportPlanner.plan(draft, settings)
        if (result is PlanResult.Nothing) return result.reason
        val variants = if (bothAspects) listOf(
            settings.copy(aspectOverride = AspectPreset.WIDE),
            settings.copy(aspectOverride = AspectPreset.TALL),
        ) else listOf(settings)
        stopPreviewWork()
        releasePlayer()
        ExportManager.enqueue(getApplication(), draft, variants)
        return null
    }

    /** After an export the preview needs preparing again. */
    fun restorePreview() = schedulePreview(immediate = true)

    /** A pending rebuild or analysis must not start a player while an export runs. */
    private fun stopPreviewWork() {
        rebuildJob?.cancel()
        analysisJob?.cancel()
        analysisKey = null
    }

    /** The app went to the background: a preview has no business playing there. */
    fun onBackground() {
        player?.let { runCatching { it.pause() } }
    }

    override fun onCleared() {
        rebuildJob?.cancel()
        releasePlayer()
        super.onCleared()
    }

    companion object {
        private const val TAG = "EditorViewModel"
        private const val MAX_ERROR_REBUILDS = 2

        /** Same plan as an export, on a lighter canvas. */
        private val PREVIEW_SETTINGS = ExportSettings(resolution = ExportResolution.P720)
        private const val EDIT_DELAY_MS = 180L
        /** How long a drag must pause before the preview catches up with it. */
        private const val CONTINUOUS_EDIT_DELAY_MS = 450L

        fun factory(projectId: String): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
                EditorViewModel(app, projectId)
            }
        }
    }
}
