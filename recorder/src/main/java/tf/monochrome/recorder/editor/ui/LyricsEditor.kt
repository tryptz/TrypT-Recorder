package tf.monochrome.recorder.editor.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import tf.monochrome.recorder.R
import tf.monochrome.recorder.editor.ai.LyricsTranscriber
import tf.monochrome.recorder.editor.ai.WhisperModel
import tf.monochrome.recorder.editor.ai.WhisperRules
import tf.monochrome.recorder.editor.model.LyricAnimation
import tf.monochrome.recorder.editor.model.LyricEdge
import tf.monochrome.recorder.editor.model.LyricFormat
import tf.monochrome.recorder.editor.model.LyricLine
import tf.monochrome.recorder.editor.model.LyricOutline
import tf.monochrome.recorder.editor.model.LyricStyle
import tf.monochrome.recorder.editor.model.LyricSyncSession
import tf.monochrome.recorder.editor.model.Lyrics
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.delete
import tf.monochrome.recorder.editor.model.durationUs
import tf.monochrome.recorder.editor.model.filledEnds
import tf.monochrome.recorder.editor.model.insertAfter
import tf.monochrome.recorder.editor.model.lyricLinesOf
import tf.monochrome.recorder.editor.model.mergeWithNext
import tf.monochrome.recorder.editor.model.newId
import tf.monochrome.recorder.editor.model.nudge
import tf.monochrome.recorder.editor.model.retimed
import tf.monochrome.recorder.editor.model.setEnd
import tf.monochrome.recorder.editor.model.setStart
import tf.monochrome.recorder.editor.model.setText
import tf.monochrome.recorder.editor.model.shifted
import tf.monochrome.recorder.editor.model.split
import tf.monochrome.recorder.editor.model.unsync
import tf.monochrome.recorder.editor.model.unsyncAll

private enum class LyricsTab(val label: Int) {
    LINES(R.string.lyrics_tab_lines),
    SYNC(R.string.lyrics_tab_sync),
    STYLE(R.string.lyrics_tab_style),
}

/** One step of a nudge: a tenth of a second. */
private const val NUDGE_US = 100_000L

/** After undoing a tap, the song plays again from this long before it. */
private const val REPLAY_US = 2_000_000L

/**
 * The lyrics editor: the lower part of the editor while the Lyrics tool is
 * open, with the picture above it, so every change shows on the video.
 *
 *  - **Lines**: every line with its times; tap one to play from it, edit
 *    its words, set its start and end from the playhead, nudge them, split,
 *    join, add and delete; whole-song tools (import, paste, export, shift,
 *    match a sped-up song, close gaps).
 *  - **Sync**: time lines by tapping (or holding) along with the song.
 *  - **Style**: how the lyrics look on the video.
 */
@Composable
fun LyricsWorkspace(
    vm: EditorViewModel,
    project: Project,
    playing: Boolean,
    onImport: (replace: Boolean) -> Unit,
    onExport: (LyricFormat) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableStateOf(LyricsTab.LINES) }
    // Sync's "Sync with AI": over to Lines (the Sync tab saves its taps as it goes), the AI dialog open there.
    var aiSyncAsked by remember { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomStart = 20.dp, bottomEnd = 20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LyricsTab.entries.forEach { t ->
                    FilterChip(selected = tab == t, onClick = { tab = t }, label = { Text(stringResource(t.label)) })
                }
            }
            TextButton(onClick = onDone) { Text(stringResource(R.string.action_done)) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                LyricsTab.LINES -> LinesTab(vm, project, playing, onImport, onExport, aiSyncAsked) { aiSyncAsked = false }
                LyricsTab.SYNC -> SyncTab(vm, project, playing) {
                    tab = LyricsTab.LINES
                    aiSyncAsked = true
                }
                LyricsTab.STYLE -> StyleTab(vm, project.lyrics.style, project.lyrics.visible)
            }
        }
    }
}

private fun editLyrics(vm: EditorViewModel, change: (Lyrics) -> Lyrics) = vm.edit { it.copy(lyrics = change(it.lyrics)) }

private fun previewLyrics(vm: EditorViewModel, change: (Lyrics) -> Lyrics) = vm.preview { it.copy(lyrics = change(it.lyrics)) }

/** m:ss.cc, or a dash for a line not yet timed. */
internal fun lyricTime(us: Long): String {
    if (us < 0) return "—"
    val cs = (us + 5_000) / 10_000
    return String.format(Locale.ROOT, "%d:%02d.%02d", cs / 6000, cs / 100 % 60, cs % 100)
}

internal fun lyricFormatName(context: Context, f: LyricFormat): String = context.getString(lyricFormatLabel(f))

private fun lyricFormatLabel(f: LyricFormat) = when (f) {
    LyricFormat.LRC -> R.string.lyrics_format_lrc
    LyricFormat.ENHANCED_LRC -> R.string.lyrics_format_elrc
    LyricFormat.SRT -> R.string.lyrics_format_srt
    LyricFormat.VTT -> R.string.lyrics_format_vtt
    LyricFormat.TTML -> R.string.lyrics_format_ttml
    LyricFormat.ASS -> R.string.lyrics_format_ass
    LyricFormat.JSON -> R.string.lyrics_format_json
    LyricFormat.TEXT -> R.string.lyrics_format_text
}

// ── Lines ───────────────────────────────────────────────────────────────

private enum class LinesDialog { NONE, PASTE, IMPORT, EXPORT, SHIFT, SPEED, AI, AI_SYNC }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinesTab(
    vm: EditorViewModel,
    project: Project,
    playing: Boolean,
    onImport: (replace: Boolean) -> Unit,
    onExport: (LyricFormat) -> Unit,
    aiSyncAsked: Boolean,
    onAiSyncOpened: () -> Unit,
) {
    val lyrics = project.lyrics
    var dialog by remember { mutableStateOf(LinesDialog.NONE) }
    LaunchedEffect(aiSyncAsked) {
        if (aiSyncAsked) {
            dialog = LinesDialog.AI_SYNC
            onAiSyncOpened()
        }
    }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var follow by rememberSaveable { mutableStateOf(true) }
    val playhead = vm.playheadUs.collectAsStateWithLifecycle()
    // Recomposes when the line being sung changes, not 30 times a second.
    val current by remember(lyrics) {
        derivedStateOf { lyrics.lineAt(playhead.value)?.let { line -> lyrics.lines.indexOfFirst { it.id == line.id } } ?: -1 }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(current, follow, playing) {
        if (follow && playing && current >= 0) listState.animateScrollToItem((current - 1).coerceAtLeast(0))
    }

    Column(Modifier.fillMaxSize()) {
        AiProgress(vm)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ToolChip(Icons.Filled.FileOpen, R.string.lyrics_import) {
                if (lyrics.lines.isEmpty()) onImport(true) else dialog = LinesDialog.IMPORT
            }
            ToolChip(Icons.Filled.AutoAwesome, R.string.ai_chip) { dialog = LinesDialog.AI }
            ToolChip(Icons.Filled.ContentPaste, R.string.lyrics_paste) { dialog = LinesDialog.PASTE }
            ToolChip(Icons.Filled.SaveAlt, R.string.lyrics_export, enabled = lyrics.lines.isNotEmpty()) { dialog = LinesDialog.EXPORT }
            ToolChip(Icons.Filled.Timer, R.string.lyrics_shift, enabled = lyrics.syncedCount > 0) { dialog = LinesDialog.SHIFT }
            ToolChip(Icons.Filled.Speed, R.string.lyrics_speed, enabled = lyrics.syncedCount > 0) { dialog = LinesDialog.SPEED }
            AssistChip(
                onClick = { editLyrics(vm) { it.filledEnds(project.durationUs) } },
                enabled = lyrics.syncedCount > 0,
                label = { Text(stringResource(R.string.lyrics_fill)) },
            )
            AssistChip(
                onClick = { editLyrics(vm) { it.unsyncAll() } },
                enabled = lyrics.syncedCount > 0,
                label = { Text(stringResource(R.string.lyrics_unsync_all)) },
            )
            AssistChip(
                onClick = { editLyrics(vm) { it.copy(lines = emptyList()) } },
                enabled = lyrics.lines.isNotEmpty(),
                label = { Text(stringResource(R.string.lyrics_remove_all)) },
            )
        }

        if (lyrics.lines.isEmpty()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.lyrics_empty), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilledTonalButton(onClick = { onImport(true) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.FileOpen, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.lyrics_import))
                }
                Text(stringResource(R.string.lyrics_import_hint), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                OutlinedButton(onClick = { dialog = LinesDialog.AI }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.AutoAwesome, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.ai_title))
                }
                OutlinedButton(onClick = { dialog = LinesDialog.PASTE }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.ContentPaste, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.lyrics_paste))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(
                        R.string.lyrics_count,
                        pluralStringResource(R.plurals.lyrics_lines, lyrics.lines.size, lyrics.lines.size),
                        pluralStringResource(R.plurals.lyrics_timed, lyrics.syncedCount, lyrics.syncedCount),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(stringResource(R.string.lyrics_follow), style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(6.dp))
                Switch(checked = follow, onCheckedChange = { follow = it })
            }
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(lyrics.lines, key = { _, line -> line.id }) { index, line ->
                    LineRow(
                        vm = vm,
                        line = line,
                        number = index + 1,
                        isCurrent = index == current,
                        selected = selectedId == line.id,
                        hasNext = index < lyrics.lines.lastIndex,
                        onSelect = {
                            selectedId = if (selectedId == line.id) null else line.id
                            // Plays on from there if it was playing; a tap is not a pause.
                            if (line.startUs >= 0) vm.seekTo(line.startUs)
                        },
                        onInsert = {
                            val id = newId()
                            editLyrics(vm) { it.insertAfter(line.id, LyricLine(id, "")) }
                            selectedId = id
                        },
                        onDelete = {
                            editLyrics(vm) { it.delete(line.id) }
                            selectedId = null
                        },
                    )
                }
                item {
                    TextButton(
                        onClick = {
                            val id = newId()
                            editLyrics(vm) { it.insertAfter(it.lines.lastOrNull()?.id, LyricLine(id, "")) }
                            selectedId = id
                        },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) {
                        Icon(Icons.Filled.Add, null)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.lyrics_add_line))
                    }
                }
            }
        }
    }

    when (dialog) {
        LinesDialog.NONE -> Unit
        LinesDialog.PASTE -> PasteDialog(
            hasLines = lyrics.lines.isNotEmpty(),
            close = { dialog = LinesDialog.NONE },
            apply = { text, replace ->
                val lines = lyricLinesOf(text)
                if (lines.isNotEmpty()) editLyrics(vm) { l -> if (replace) l.copy(lines = lines) else l.copy(lines = l.lines + lines) }
                dialog = LinesDialog.NONE
            },
        )
        LinesDialog.IMPORT -> AlertDialog(
            onDismissRequest = { dialog = LinesDialog.NONE },
            title = { Text(stringResource(R.string.lyrics_import)) },
            text = { Text(stringResource(R.string.lyrics_import_mode_text)) },
            confirmButton = {
                TextButton(onClick = { dialog = LinesDialog.NONE; onImport(true) }) { Text(stringResource(R.string.lyrics_replace)) }
            },
            dismissButton = {
                TextButton(onClick = { dialog = LinesDialog.NONE; onImport(false) }) { Text(stringResource(R.string.lyrics_add)) }
            },
        )
        LinesDialog.EXPORT -> AlertDialog(
            onDismissRequest = { dialog = LinesDialog.NONE },
            title = { Text(stringResource(R.string.lyrics_export_title)) },
            text = {
                Column {
                    val worded = lyrics.lines.any { it.wordsFit }
                    LyricFormat.entries.filter { it.writable && (it != LyricFormat.ENHANCED_LRC || worded) }.forEach { f ->
                        TextButton(onClick = { dialog = LinesDialog.NONE; onExport(f) }, modifier = Modifier.fillMaxWidth()) {
                            Text("${stringResource(lyricFormatLabel(f))}  ·  .${f.extension}", modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dialog = LinesDialog.NONE }) { Text(stringResource(R.string.action_cancel)) } },
        )
        LinesDialog.SHIFT -> ShiftDialog(close = { dialog = LinesDialog.NONE }) { delta ->
            editLyrics(vm) { it.shifted(delta) }
            dialog = LinesDialog.NONE
        }
        LinesDialog.AI, LinesDialog.AI_SYNC -> AiDialog(
            vm,
            hasLines = lyrics.lines.any { it.text.isNotBlank() },
            startInSync = dialog == LinesDialog.AI_SYNC,
            close = { dialog = LinesDialog.NONE },
        )
        LinesDialog.SPEED -> SpeedDialog(close = { dialog = LinesDialog.NONE }) { speed ->
            editLyrics(vm) { it.retimed(speed) }
            dialog = LinesDialog.NONE
        }
    }
}

@Composable
private fun ToolChip(icon: ImageVector, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        enabled = enabled,
        label = { Text(stringResource(label)) },
        leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LineRow(
    vm: EditorViewModel,
    line: LyricLine,
    number: Int,
    isCurrent: Boolean,
    selected: Boolean,
    hasNext: Boolean,
    onSelect: () -> Unit,
    onInsert: () -> Unit,
    onDelete: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
            .then(if (isCurrent) Modifier.border(2.dp, accent, RoundedCornerShape(14.dp)) else Modifier),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onSelect)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                lyricTime(line.startUs),
                style = MaterialTheme.typography.labelMedium,
                color = if (line.synced) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(64.dp),
            )
            Text(
                line.text.ifBlank { stringResource(R.string.lyrics_line_hint) },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                color = if (line.text.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = if (selected) 4 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).semantics { contentDescription = "${number}. ${line.text}" },
            )
        }
        if (selected) LineEditor(vm, line, hasNext, onInsert, onDelete)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LineEditor(vm: EditorViewModel, line: LyricLine, hasNext: Boolean, onInsert: () -> Unit, onDelete: () -> Unit) {
    val focus = LocalFocusManager.current
    var field by remember(line.id) { mutableStateOf(TextFieldValue(line.text, TextRange(line.text.length))) }
    // An undo, or a split, changes the text from outside: show it.
    LaunchedEffect(line.text) { if (field.text != line.text) field = TextFieldValue(line.text, TextRange(line.text.length)) }
    Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = field,
            onValueChange = { v ->
                field = v
                if (v.text != line.text) previewLyrics(vm) { it.setText(line.id, v.text) }
            },
            label = { Text(stringResource(R.string.lyrics_line_hint)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { vm.commit(); focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) vm.commit() },
        )
        TimeRow(R.string.lyrics_start, line.startUs, enabled = true,
            set = { editLyrics(vm) { it.setStart(line.id, vm.playbackTimeUs()) } },
            nudge = { d -> editLyrics(vm) { it.nudge(line.id, LyricEdge.START, d) } },
        )
        TimeRow(R.string.lyrics_end, if (line.synced) line.endUs else -1L, enabled = line.startUs >= 0,
            set = { editLyrics(vm) { it.setEnd(line.id, vm.playbackTimeUs()) } },
            nudge = { d -> editLyrics(vm) { it.nudge(line.id, LyricEdge.END, d) } },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            ActionButton(Icons.AutoMirrored.Filled.CallSplit, R.string.lyrics_split, enabled = field.selection.start in 1 until field.text.length) {
                vm.commit()
                editLyrics(vm) { it.split(line.id, field.selection.start) }
            }
            ActionButton(Icons.AutoMirrored.Filled.CallMerge, R.string.lyrics_merge, enabled = hasNext) {
                vm.commit()
                editLyrics(vm) { it.mergeWithNext(line.id) }
            }
            ActionButton(Icons.AutoMirrored.Filled.PlaylistAdd, R.string.lyrics_insert, onClick = onInsert)
            ActionButton(Icons.Filled.Timer, R.string.lyrics_unsync, enabled = line.startUs >= 0) { editLyrics(vm) { it.unsync(line.id) } }
            ActionButton(Icons.Filled.DeleteOutline, R.string.lyrics_delete, onClick = onDelete)
        }
    }
}

/** A start or an end: its time, set from the playhead, a tenth of a second earlier or later. */
@Composable
private fun TimeRow(label: Int, us: Long, enabled: Boolean, set: () -> Unit, nudge: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(48.dp))
        Text(lyricTime(us), style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(84.dp))
        IconButton(onClick = set, enabled = enabled) {
            Icon(Icons.Filled.MyLocation, stringResource(R.string.lyrics_set_here))
        }
        IconButton(onClick = { nudge(-NUDGE_US) }, enabled = enabled && us >= 0) {
            Icon(Icons.Filled.Remove, stringResource(R.string.lyrics_earlier))
        }
        IconButton(onClick = { nudge(NUDGE_US) }, enabled = enabled && us >= 0) {
            Icon(Icons.Filled.Add, stringResource(R.string.lyrics_later))
        }
    }
}

@Composable
private fun ActionButton(icon: ImageVector, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(stringResource(label))
    }
}

@Composable
private fun PasteDialog(hasLines: Boolean, close: () -> Unit, apply: (String, Boolean) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.lyrics_paste)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.lyrics_paste_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 6, maxLines = 12, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = { apply(text, !hasLines) }, enabled = text.isNotBlank()) {
                Text(stringResource(if (hasLines) R.string.lyrics_add else R.string.lyrics_apply))
            }
        },
        dismissButton = {
            if (hasLines) {
                TextButton(onClick = { apply(text, true) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.lyrics_replace)) }
            } else {
                TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShiftDialog(close: () -> Unit, apply: (Long) -> Unit) {
    var delta by rememberSaveable { mutableLongStateOf(0L) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.lyrics_shift_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(String.format(Locale.ROOT, "%+.2f s", delta / 1_000_000.0), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.lyrics_shift_hint), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(-1_000_000L, -100_000L, -10_000L, 10_000L, 100_000L, 1_000_000L).forEach { step ->
                        OutlinedButton(onClick = { delta += step }) {
                            Text(String.format(Locale.ROOT, "%+g", step / 1_000_000.0))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { apply(delta) }, enabled = delta != 0L) { Text(stringResource(R.string.lyrics_apply)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedDialog(close: () -> Unit, apply: (Float) -> Unit) {
    var speed by rememberSaveable { mutableFloatStateOf(1.25f) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.lyrics_speed_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.lyrics_speed_text), style = MaterialTheme.typography.bodySmall)
                Text(String.format(Locale.ROOT, "%.2f×", speed), style = MaterialTheme.typography.headlineSmall)
                Slider(value = speed, onValueChange = { speed = (it * 20).roundToInt() / 20f }, valueRange = 0.5f..2f)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1.1f, 1.15f, 1.2f, 1.25f, 1.3f, 1.5f).forEach { s ->
                        FilterChip(selected = abs(speed - s) < 0.001f, onClick = { speed = s }, label = { Text(String.format(Locale.ROOT, "%.2f×", s)) })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { apply(speed) }, enabled = speed != 1f) { Text(stringResource(R.string.lyrics_apply)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) } },
    )
}

// ── Sync ────────────────────────────────────────────────────────────────

/**
 * Timing lines by tapping along. The taps are kept in a [LyricSyncSession]
 * and written to the project when playback pauses and when the tab is left —
 * not on every tap, which would rebuild the player mid-song. The preview
 * leaves the lyrics out meanwhile, since it would show the old times.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncTab(vm: EditorViewModel, project: Project, playing: Boolean, onAiSync: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val session = remember { LyricSyncSession(project.lyrics) }
    var version by remember { mutableIntStateOf(0) }
    var hold by rememberSaveable { mutableStateOf(false) }
    var reactionMs by rememberSaveable { mutableIntStateOf(100) }
    session.reactionUs = reactionMs * 1000L

    val saved by rememberUpdatedState(project.lyrics)
    fun save() {
        if (session.lyrics != saved) vm.edit { it.copy(lyrics = session.lyrics) }
    }
    val saveNow by rememberUpdatedState(::save)
    DisposableEffect(Unit) {
        vm.setLyricsHidden(true)
        onDispose {
            saveNow()
            vm.setLyricsHidden(false)
        }
    }
    LaunchedEffect(playing) { if (!playing) save() }

    // The session as it is after its last step; [version] moves on with every step.
    val view = remember(version) { SyncView(session.lyrics.lines, session.open, session.next, session.done, session.changed) }
    val lines = view.lines
    val current = view.open?.let { lines.getOrNull(it) }
    val upcoming = lines.getOrNull(view.next)
    val before = lines.getOrNull((view.open ?: view.next) - 1)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (lines.isEmpty()) {
            Text(stringResource(R.string.lyrics_sync_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.ai_sync_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(onClick = { save(); onAiSync() }, enabled = !playing) {
                Icon(Icons.Filled.AutoAwesome, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.ai_sync_button))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = !hold, onClick = { hold = false }, label = { Text(stringResource(R.string.lyrics_sync_tap)) })
            FilterChip(selected = hold, onClick = { hold = true }, label = { Text(stringResource(R.string.lyrics_sync_hold)) })
        }
        Text(
            stringResource(if (hold) R.string.lyrics_sync_hint_hold else R.string.lyrics_sync_hint_tap),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // What was sung, what is being sung, what comes next.
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(before?.text.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Text(
                (current ?: upcoming)?.text.orEmpty(),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                fontStyle = if (current == null) FontStyle.Italic else FontStyle.Normal,
                color = if (current != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (current != null) {
                Text(upcoming?.text.orEmpty(), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
        }

        // The pad: as wide as the screen, easy to hit without looking.
        val padLabel = stringResource(
            when {
                view.done -> R.string.lyrics_pad_done
                hold -> R.string.lyrics_pad_hold
                else -> R.string.lyrics_pad_tap
            },
        )
        val padActive = current != null
        Box(
            Modifier
                .fillMaxWidth()
                .height(120.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(if (padActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer)
                .semantics {
                    contentDescription = padLabel
                    role = Role.Button
                }
                .pointerInput(hold) {
                    detectTapGestures(onPress = {
                        if (session.done) return@detectTapGestures
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (hold) {
                            session.press(vm.playbackTimeUs())
                            version++
                            tryAwaitRelease()
                            session.release(vm.playbackTimeUs())
                        } else {
                            session.tap(vm.playbackTimeUs())
                        }
                        version++
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                padLabel,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = if (padActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                session.undo()?.let { t -> vm.seekTo((t - REPLAY_US).coerceAtLeast(0)) }
                version++
            }, enabled = view.changed) {
                Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.lyrics_sync_undo))
            }
            FilledTonalButton(onClick = vm::togglePlay, modifier = Modifier.size(width = 120.dp, height = 48.dp)) {
                Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(if (playing) R.string.action_pause else R.string.action_play))
            }
            OutlinedButton(onClick = { session.rest(vm.playbackTimeUs()); version++ }, enabled = view.open != null) {
                Text(stringResource(R.string.lyrics_sync_break))
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.lyrics_sync_from, (view.next + 1).coerceAtMost(lines.size), lines.size),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { session.startFrom(view.next - 1); version++ }, enabled = view.next > 0 && !playing) {
                Icon(Icons.Filled.Remove, stringResource(R.string.lyrics_sync_earlier_line))
            }
            IconButton(onClick = { session.startFrom(view.next + 1); version++ }, enabled = view.next < lines.size && !playing) {
                Icon(Icons.Filled.Add, stringResource(R.string.lyrics_sync_later_line))
            }
        }
        Text(stringResource(R.string.lyrics_reaction), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0, 50, 100, 150, 200).forEach { ms ->
                FilterChip(selected = reactionMs == ms, onClick = { reactionMs = ms }, label = { Text(String.format(Locale.ROOT, "%.2f s", ms / 1000.0)) })
            }
        }
        Text(stringResource(R.string.lyrics_sync_saved_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** What the Sync tab shows of its session, taken after each step. */
private data class SyncView(val lines: List<LyricLine>, val open: Int?, val next: Int, val done: Boolean, val changed: Boolean)

// ── Style ───────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StyleTab(vm: EditorViewModel, style: LyricStyle, visible: Boolean) {
    fun set(change: (LyricStyle) -> LyricStyle) = editLyrics(vm) { it.copy(style = change(it.style)) }
    fun live(change: (LyricStyle) -> LyricStyle) = previewLyrics(vm) { it.copy(style = change(it.style)) }
    fun pct(v: Float) = "${(v * 100).roundToInt()}%"

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.lyrics_visible), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Switch(checked = visible, onCheckedChange = { on -> editLyrics(vm) { it.copy(visible = on) } })
        }

        Text(stringResource(R.string.lyrics_position), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(R.string.lyrics_top to 0.12f, R.string.lyrics_middle to 0.5f, R.string.lyrics_bottom to 0.82f).forEach { (label, y) ->
                FilterChip(selected = abs(style.y - y) < 0.005f, onClick = { set { it.copy(y = y) } }, label = { Text(stringResource(label)) })
            }
        }
        StyleSlider(stringResource(R.string.lyrics_height), style.y, pct(style.y), vm::commit) { v -> live { it.copy(y = v) } }
        StyleSlider(stringResource(R.string.lyrics_size), style.size, String.format(Locale.ROOT, "%.2f", style.size), vm::commit, LyricStyle.MIN_SIZE..LyricStyle.MAX_SIZE) { v ->
            live { it.copy(size = v) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = style.bold, onClick = { set { it.copy(bold = !it.bold) } }, label = { Text(stringResource(R.string.lyrics_bold)) })
            FilterChip(selected = style.italic, onClick = { set { it.copy(italic = !it.italic) } }, label = { Text(stringResource(R.string.lyrics_italic)) })
            FilterChip(selected = style.caps, onClick = { set { it.copy(caps = !it.caps) } }, label = { Text(stringResource(R.string.lyrics_caps)) })
        }

        Text(stringResource(R.string.lyrics_colour), style = MaterialTheme.typography.titleSmall)
        Swatches(style.color) { c -> set { it.copy(color = c) } }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.lyrics_karaoke), style = MaterialTheme.typography.labelLarge)
                Text(stringResource(R.string.lyrics_karaoke_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = style.karaoke, onCheckedChange = { on -> set { it.copy(karaoke = on) } })
        }
        if (style.karaoke) {
            Text(stringResource(R.string.lyrics_highlight), style = MaterialTheme.typography.labelLarge)
            Swatches(style.highlight) { c -> set { it.copy(highlight = c) } }
        }

        Text(stringResource(R.string.lyrics_outline), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LyricOutline.entries.forEach { o ->
                FilterChip(selected = style.outline == o, onClick = { set { it.copy(outline = o) } }, label = { Text(stringResource(outlineLabel(o))) })
            }
        }
        if (style.outline == LyricOutline.GLOW || style.outline == LyricOutline.SHADOW) {
            StyleSlider(stringResource(R.string.lyrics_glow_amount), style.glow, pct(style.glow), vm::commit) { v -> live { it.copy(glow = v) } }
        }

        Text(stringResource(R.string.lyrics_animation), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LyricAnimation.entries.forEach { a ->
                FilterChip(selected = style.animation == a, onClick = { set { it.copy(animation = a) } }, label = { Text(stringResource(animationLabel(a))) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.lyrics_show_next), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Switch(checked = style.showNext, onCheckedChange = { on -> set { it.copy(showNext = on) } })
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Swatches(chosen: Long, onPick: (Long) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        COLOUR_SWATCHES.forEach { (argb, name) ->
            val on = chosen == argb
            val label = stringResource(name)
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color(argb.toInt()))
                    .border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else Color(0x66000000), CircleShape)
                    .clickable(role = Role.RadioButton) { onPick(argb) }
                    .semantics {
                        contentDescription = label
                        selected = on
                    },
            )
        }
    }
}

@Composable
private fun StyleSlider(
    label: String,
    value: Float,
    shown: String,
    onDone: () -> Unit,
    range: ClosedFloatingPointRange<Float> = 0f..1f,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(shown, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(value = value.coerceIn(range), onValueChange = onChange, onValueChangeFinished = onDone, valueRange = range)
    }
}

private fun outlineLabel(o: LyricOutline) = when (o) {
    LyricOutline.NONE -> R.string.lyrics_outline_none
    LyricOutline.SHADOW -> R.string.lyrics_outline_shadow
    LyricOutline.GLOW -> R.string.lyrics_outline_glow
    LyricOutline.BOX -> R.string.lyrics_outline_box
}

private fun animationLabel(a: LyricAnimation) = when (a) {
    LyricAnimation.NONE -> R.string.lyrics_anim_none
    LyricAnimation.FADE -> R.string.lyrics_anim_fade
    LyricAnimation.SLIDE -> R.string.lyrics_anim_slide
    LyricAnimation.POP -> R.string.lyrics_anim_pop
    LyricAnimation.TYPEWRITER -> R.string.lyrics_anim_typewriter
}

// ── Lyrics by AI ────────────────────────────────────────────────────────

/** While a model downloads or listens: what it is doing, how far, and a way to stop it. */
@Composable
private fun AiProgress(vm: EditorViewModel) {
    val state by vm.ai.collectAsStateWithLifecycle()
    val (label, progress) = when (val s = state) {
        EditorViewModel.AiState.Idle -> return
        is EditorViewModel.AiState.Downloading -> stringResource(R.string.ai_downloading, stringResource(modelLabel(s.model))) to s.progress
        is EditorViewModel.AiState.Working -> stringResource(
            if (s.stage == LyricsTranscriber.Stage.HEARING) R.string.ai_stage_hearing else R.string.ai_stage_listening,
        ) to s.progress
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("$label  ${(progress * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
        TextButton(onClick = vm::cancelAi) { Text(stringResource(R.string.action_cancel)) }
    }
}

private fun modelLabel(m: WhisperModel) = when (m) {
    WhisperModel.TINY -> R.string.ai_model_tiny
    WhisperModel.BASE -> R.string.ai_model_base
    WhisperModel.SMALL -> R.string.ai_model_small
    WhisperModel.LARGE_TURBO -> R.string.ai_model_large
}

private fun modelHint(m: WhisperModel) = when (m) {
    WhisperModel.TINY -> R.string.ai_model_tiny_hint
    WhisperModel.BASE -> R.string.ai_model_base_hint
    WhisperModel.SMALL -> R.string.ai_model_small_hint
    WhisperModel.LARGE_TURBO -> R.string.ai_model_large_hint
}

/**
 * Choosing a model and a language, and starting. A model not on the phone
 * is downloaded from here first; one already there can be deleted; any
 * whisper.cpp model file on the phone can be used instead.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiDialog(vm: EditorViewModel, hasLines: Boolean, startInSync: Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val installed by vm.installedModels.collectAsStateWithLifecycle()
    val hasCustom by vm.hasCustomModel.collectAsStateWithLifecycle()
    val state by vm.ai.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshModels() }
    // null: the model picked from the phone.
    var chosen by rememberSaveable { mutableStateOf<WhisperModel?>(WhisperModel.DEFAULT) }
    var useCustom by rememberSaveable { mutableStateOf(false) }
    var language by rememberSaveable { mutableStateOf("auto") }
    var replace by rememberSaveable { mutableStateOf(true) }
    // Write: hear the words and time each one, in one pass (the usual way).
    // Sync: keep the lyrics there, word for word, and time them instead.
    var sync by rememberSaveable { mutableStateOf(startInSync && hasLines) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            vm.importModel(uri)
            useCustom = true
        }
    }
    val busy = state != EditorViewModel.AiState.Idle
    val ready = if (useCustom) hasCustom else chosen?.let { it in installed } == true

    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.ai_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasLines) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = !sync, onClick = { sync = false }, label = { Text(stringResource(R.string.ai_mode_write)) })
                        FilterChip(selected = sync, onClick = { sync = true }, label = { Text(stringResource(R.string.ai_mode_sync)) })
                    }
                }
                Text(stringResource(if (sync) R.string.ai_sync_intro else R.string.ai_intro), style = MaterialTheme.typography.bodySmall)
                WhisperModel.entries.forEach { m ->
                    val on = !useCustom && chosen == m
                    val downloading = (state as? EditorViewModel.AiState.Downloading)?.takeIf { it.model == m }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .clickable(role = Role.RadioButton) { chosen = m; useCustom = false }
                            .semantics { selected = on }
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${stringResource(modelLabel(m))} · ${m.bytes / 1_000_000} MB",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(stringResource(modelHint(m)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!vm.modelFits(m)) {
                                Text(stringResource(R.string.ai_model_memory), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            if (downloading != null) {
                                LinearProgressIndicator(progress = { downloading.progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            }
                        }
                        when {
                            m in installed -> IconButton(onClick = { vm.deleteModel(m) }, enabled = !busy) {
                                Icon(Icons.Filled.DeleteOutline, stringResource(R.string.ai_model_delete))
                            }
                            downloading != null -> TextButton(onClick = vm::cancelAi) { Text(stringResource(R.string.action_cancel)) }
                            else -> TextButton(onClick = { chosen = m; useCustom = false; vm.downloadModel(m) }, enabled = !busy) {
                                Text(stringResource(R.string.ai_model_download))
                            }
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (useCustom) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .clickable(role = Role.RadioButton, enabled = hasCustom) { useCustom = true }
                        .semantics { selected = useCustom }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ai_model_custom), style = MaterialTheme.typography.labelLarge)
                        Text(
                            stringResource(if (hasCustom) R.string.ai_model_custom_ready else R.string.ai_model_custom_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (hasCustom) {
                        IconButton(onClick = { vm.deleteModel(null); useCustom = false }, enabled = !busy) {
                            Icon(Icons.Filled.DeleteOutline, stringResource(R.string.ai_model_delete))
                        }
                    }
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text(stringResource(R.string.ai_model_choose)) }
                }

                Text(stringResource(R.string.ai_language), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WhisperRules.LANGUAGES.forEach { code ->
                        val name = if (code == "auto") stringResource(R.string.ai_language_auto) else Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)
                        FilterChip(selected = language == code, onClick = { language = code }, label = { Text(name) })
                    }
                }
                if (hasLines && !sync) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = replace, onClick = { replace = true }, label = { Text(stringResource(R.string.lyrics_replace)) })
                        FilterChip(selected = !replace, onClick = { replace = false }, label = { Text(stringResource(R.string.lyrics_add)) })
                    }
                }
                Text(stringResource(R.string.ai_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val model = if (useCustom) null else chosen
                    if (sync) vm.syncLyricsWithAi(model, language) else vm.transcribeLyrics(model, language, replace || !hasLines)
                    close()
                },
                enabled = ready && !busy,
            ) { Text(stringResource(if (sync) R.string.ai_sync_start else R.string.ai_start)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_done)) } },
    )
}
