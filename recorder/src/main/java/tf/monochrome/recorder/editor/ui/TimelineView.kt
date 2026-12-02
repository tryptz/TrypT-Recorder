package tf.monochrome.recorder.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tf.monochrome.recorder.R
import tf.monochrome.recorder.capture.formatDuration
import tf.monochrome.recorder.editor.model.AudioClip
import tf.monochrome.recorder.editor.model.AudioKind
import tf.monochrome.recorder.editor.model.EditMarker
import tf.monochrome.recorder.editor.model.OverlayClip
import tf.monochrome.recorder.editor.model.TextItem
import tf.monochrome.recorder.editor.model.VideoClip
import tf.monochrome.recorder.editor.model.assignLanes
import tf.monochrome.recorder.editor.export.ExportPlanner
import tf.monochrome.recorder.media.Thumbnails
import tf.monochrome.recorder.ui.DetachedTeal
import tf.monochrome.recorder.ui.MusicViolet
import tf.monochrome.recorder.ui.TextAmber
import tf.monochrome.recorder.ui.drawLabel
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest

private val VideoLaneHeight = 56.dp
private val TextLaneHeight = 26.dp
private val AudioLaneHeight = 34.dp

/**
 * The timeline: the playhead is fixed in the middle and the tracks scroll
 * under it, as in most phone editors. Scrolling by hand seeks; playback
 * scrolls the tracks along.
 *
 * Telling the two apart needs no flags: when the scroll position is where the
 * playhead says it should be, playback (or a seek) put it there. When it is
 * not, the user moved it.
 *
 * [playheadUs] is read only by the scroll-following effect, never while
 * composing, so playback scrolls the tracks without recomposing them.
 *
 * It takes the lists it draws, not the project: a drag of a look, grain or
 * mixer control makes a new project many times a second with these very
 * lists in it, and the timeline is then skipped instead of being rebuilt.
 */
@Composable
fun Timeline(
    clips: List<VideoClip>,
    audio: List<AudioClip>,
    texts: List<TextItem>,
    overlays: List<OverlayClip>,
    markers: List<EditMarker>,
    playheadUs: () -> Long,
    selection: Selection,
    pixelsPerSecond: Dp,
    onScrub: (Long) -> Unit,
    onSelect: (Selection) -> Unit,
    onDragOverlay: (id: String, startUs: Long) -> Unit,
    onDragAudio: (id: String, startUs: Long) -> Unit,
    onDragText: (id: String, startUs: Long) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val totalUs = clips.sumOf { it.durationUs }
    // Compose cannot measure a layout wider than about 2^18 px; hold the zoom under that.
    val maxPxPerSec = 150_000f / max(totalUs / 1_000_000f, 1f)
    val pxPerSec = min(with(density) { pixelsPerSecond.toPx() }, maxPxPerSec)
    val dpPerUs = with(density) { pxPerSec.toDp().value } / 1_000_000f
    val pxPerUs = pxPerSec / 1_000_000f
    fun usToDp(us: Long): Dp = (us * dpPerUs).dp

    val scroll = rememberScrollState()
    val playhead by rememberUpdatedState(playheadUs)
    val scale by rememberUpdatedState(pxPerUs)
    val scrub by rememberUpdatedState(onScrub)

    // Until the first sync the scroll sits at 0 whatever the playhead says;
    // reading that as a scrub would throw the playhead back to the start.
    var synced by remember { mutableStateOf(false) }
    LaunchedEffect(pxPerUs) {
        // collectLatest: a newer position cancels a scroll still on its way,
        // as the restart of an effect keyed on the playhead used to.
        snapshotFlow { playhead() }.collectLatest { us ->
            if (!scroll.isScrollInProgress) {
                scroll.scrollTo((us * pxPerUs).roundToInt())
                synced = true
            }
        }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { scroll.value }.collect { v ->
            if (synced && abs(v - (playhead() * scale).roundToInt()) > 2) scrub((v / scale).toLong())
        }
    }

    val lanes = remember(audio) { assignLanes(audio) }
    val shownMarkers = remember(markers, totalUs) { markers.filter { it.timeUs in 0..totalUs } }
    val overlayLanes = remember(overlays, totalUs) {
        ExportPlanner.visibleOverlays(overlays, totalUs)
            .groupBy { it.layer }.toSortedMap(reverseOrder()).values.toList()
    }
    val noRipple = remember { MutableInteractionSource() }

    BoxWithConstraints(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        val half = maxWidth / 2
        val halfPx = constraints.maxWidth / 2f
        val viewportPx = constraints.maxWidth.toFloat()
        Row(
            Modifier
                .fillMaxSize()
                .horizontalScroll(scroll),
        ) {
            Spacer(Modifier.width(half))
            Column(
                Modifier
                    .width(usToDp(totalUs))
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .clickable(interactionSource = noRipple, indication = null) { onSelect(Selection.None) },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box {
                    // The ruler's left edge sits half a screen into the scroll,
                    // so what is on screen starts at scroll − half.
                    Ruler(totalUs, pxPerSec, visibleFromPx = { scroll.value - halfPx }, viewportPx = viewportPx)
                    shownMarkers.forEach { marker ->
                        Box(Modifier.offset(x = usToDp(marker.timeUs)).width(3.dp).height(15.dp).background(TextAmber))
                    }
                }
                overlayLanes.forEach { lane ->
                    Box(Modifier.fillMaxWidth().height(AudioLaneHeight)) {
                        lane.forEach { overlay ->
                            FreeBlock(
                                x = usToDp(overlay.startUs),
                                width = usToDp(overlay.durationUs),
                                startUs = overlay.startUs,
                                color = Color(0xFF558CF2),
                                label = overlay.source.displayName,
                                selected = selection == Selection.Overlay(overlay.id),
                                pxPerUs = pxPerUs,
                                onClick = { onSelect(Selection.Overlay(overlay.id)) },
                                onDrag = { start -> onDragOverlay(overlay.id, start) },
                                onDragEnd = onDragEnd,
                            )
                        }
                    }
                }
                Row(Modifier.height(VideoLaneHeight)) {
                    clips.forEach { clip ->
                        // Keyed: a split, delete or move keeps every other
                        // clip's block, and the thumbnails it has loaded.
                        key(clip.id) {
                            ClipBlock(
                                clip = clip,
                                width = usToDp(clip.durationUs),
                                selected = selection == Selection.Clip(clip.id),
                                onClick = { onSelect(Selection.Clip(clip.id)) },
                            )
                        }
                    }
                }
                if (texts.isNotEmpty()) {
                    Box(Modifier.fillMaxWidth().height(TextLaneHeight)) {
                        texts.forEach { t ->
                            TextBlock(
                                item = t,
                                x = usToDp(t.startUs),
                                width = usToDp(t.endUs - t.startUs),
                                selected = selection == Selection.Text(t.id),
                                pxPerUs = pxPerUs,
                                onClick = { onSelect(Selection.Text(t.id)) },
                                onDrag = { start -> onDragText(t.id, start) },
                                onDragEnd = onDragEnd,
                            )
                        }
                    }
                }
                lanes.forEach { lane ->
                    Box(Modifier.fillMaxWidth().height(AudioLaneHeight)) {
                        lane.forEach { a ->
                            AudioBlock(
                                clip = a,
                                x = usToDp(a.startUs),
                                width = usToDp(a.durationUs),
                                selected = selection == Selection.Audio(a.id),
                                pxPerUs = pxPerUs,
                                onClick = { onSelect(Selection.Audio(a.id)) },
                                onDrag = { start -> onDragAudio(a.id, start) },
                                onDragEnd = onDragEnd,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(half))
        }
        // The playhead.
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .width(2.dp)
                .fillMaxHeight()
                .background(Color.White),
        )
    }
}

/**
 * Time marks along the top of the tracks. The ruler is as wide as the whole
 * timeline (up to 150,000 px, ~850 marks), so it draws only the marks on
 * screen — [visibleFromPx] is read while drawing, so scrolling redraws it and
 * recomposes nothing — and measures every label against the same fixed width,
 * so the text measurer's cache serves each label after its first appearance.
 */
@Composable
private fun Ruler(totalUs: Long, pxPerSec: Float, visibleFromPx: () -> Float, viewportPx: Float) {
    val measurer = rememberTextMeasurer(cacheSize = 32)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val style = remember(labelColor) { TextStyle(color = labelColor, fontSize = 9.sp) }
    val minSpacingPx = with(LocalDensity.current) { 64.dp.toPx() }
    // Marks are at least minSpacingPx apart, so a label never needs more.
    val labelWidthPx = (minSpacingPx - 4f).toInt().coerceAtLeast(1)
    val step = remember(pxPerSec) {
        listOf(0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f, 600f).firstOrNull { it * pxPerSec >= minSpacingPx } ?: 600f
    }
    Canvas(Modifier.fillMaxWidth().height(18.dp)) {
        val ticks = rulerTicks(totalUs / 1_000_000f, step, pxPerSec, visibleFromPx(), viewportPx, labelWidthPx + 4f)
        for (k in ticks) {
            val seconds = k * step
            val x = seconds * pxPerSec
            drawLine(labelColor, Offset(x, size.height * 0.55f), Offset(x, size.height), strokeWidth = 1.5f)
            val label = measurer.measure(
                formatDuration((seconds * 1000).toLong()), style,
                overflow = TextOverflow.Clip, softWrap = false, maxLines = 1,
                constraints = Constraints(maxWidth = labelWidthPx),
            )
            drawLabel(label, Offset(x + 4f, 0f))
        }
    }
}

/**
 * The marks k × [stepSec] (k from 0, up to the end of a [totalSec] timeline)
 * that land between [fromPx] and [fromPx] + [widthPx] — and those up to
 * [labelPx] before it, whose labels run on screen.
 */
internal fun rulerTicks(totalSec: Float, stepSec: Float, pxPerSec: Float, fromPx: Float, widthPx: Float, labelPx: Float): IntRange {
    if (!(stepSec > 0f && pxPerSec > 0f && totalSec >= 0f && fromPx.isFinite() && widthPx >= 0f)) return IntRange.EMPTY
    val tickPx = stepSec * pxPerSec
    val last = floor(totalSec / stepSec).toInt()
    val first = ceil((fromPx - labelPx) / tickPx).toInt().coerceAtLeast(0)
    val end = floor((fromPx + widthPx) / tickPx).toInt().coerceAtMost(last)
    return first..end
}

/**
 * One thumbnail of a clip's strip, a composable of its own so that it is
 * left alone unless its own picture changes. Inside [ClipBlock] every tile
 * was redone whenever the clip was — each step of a volume, grade or motion
 * slider, and once for every other tile's thumbnail arriving. The load is
 * keyed by the quarter second [Thumbnails.frame] rounds to, so a trim that
 * moves a tile's time within it does not ask again for the same picture.
 */
@Composable
private fun ClipTile(uri: String, atUs: Long, heightPx: Int, modifier: Modifier) {
    val context = LocalContext.current
    val frame by produceState<android.graphics.Bitmap?>(null, uri, atUs / Thumbnails.BUCKET_US, heightPx) {
        value = Thumbnails.frame(context, uri, atUs, heightPx)
    }
    val image = remember(frame) { frame?.asImageBitmap() }
    Box(modifier) {
        image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun ClipBlock(clip: VideoClip, width: Dp, selected: Boolean, onClick: () -> Unit) {
    val density = LocalDensity.current
    val heightPx = with(density) { VideoLaneHeight.roundToPx() }
    // Tiles about as wide as the lane is tall; never more than 30 per clip.
    val tiles = ceil(width.value / VideoLaneHeight.value).toInt().coerceIn(1, 30)
    // The block is pictures only; give TalkBack the clip's name and length
    // and say what a double tap does.
    val description = stringResource(R.string.timeline_clip, clip.source.displayName, formatDuration(clip.durationUs / 1000))
    val selectLabel = stringResource(R.string.action_select)
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .padding(horizontal = 1.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF202020))
            .then(if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(6.dp)) else Modifier)
            .clickable(onClickLabel = selectLabel, onClick = onClick)
            .semantics {
                contentDescription = description
                this.selected = selected
            },
    ) {
        Row(Modifier.fillMaxSize()) {
            repeat(tiles) { i ->
                val atUs = clip.trimStartUs + ((i + 0.5f) / tiles * clip.sourceSpanUs).toLong()
                ClipTile(clip.source.uri, atUs, heightPx / 2, Modifier.weight(1f).fillMaxHeight())
            }
        }
        Row(
            Modifier
                .align(Alignment.TopStart)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (clip.speed != 1f) Badge("${clip.speed.toString().removeSuffix(".0")}×")
            if (clip.audioDetached) BadgeIcon { Icon(Icons.AutoMirrored.Filled.CallSplit, null, Modifier.width(12.dp), tint = DetachedTeal) }
            else if (clip.volume == 0f && clip.source.hasAudio) BadgeIcon { Icon(Icons.AutoMirrored.Filled.VolumeOff, null, Modifier.width(12.dp)) }
        }
    }
}

@Composable
private fun Badge(text: String) {
    Text(
        text,
        fontSize = 10.sp,
        color = Color.White,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xAA000000))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

@Composable
private fun BadgeIcon(content: @Composable () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xAA000000))
            .padding(2.dp),
    ) { content() }
}

@Composable
private fun AudioBlock(
    clip: AudioClip,
    x: Dp,
    width: Dp,
    selected: Boolean,
    pxPerUs: Float,
    onClick: () -> Unit,
    onDrag: (Long) -> Unit,
    onDragEnd: () -> Unit,
) {
    val color = if (clip.kind == AudioKind.DETACHED) DetachedTeal else MusicViolet
    FreeBlock(
        x = x,
        width = width,
        startUs = clip.startUs,
        color = color,
        label = clip.source.displayName,
        selected = selected,
        pxPerUs = pxPerUs,
        onClick = onClick,
        onDrag = onDrag,
        onDragEnd = onDragEnd,
    )
}

@Composable
private fun TextBlock(
    item: TextItem,
    x: Dp,
    width: Dp,
    selected: Boolean,
    pxPerUs: Float,
    onClick: () -> Unit,
    onDrag: (Long) -> Unit,
    onDragEnd: () -> Unit,
) = FreeBlock(
    x = x,
    width = width,
    startUs = item.startUs,
    color = TextAmber,
    label = item.text,
    selected = selected,
    pxPerUs = pxPerUs,
    onClick = onClick,
    onDrag = onDrag,
    onDragEnd = onDragEnd,
)

/** A block placed freely on its lane; once selected, it can be dragged along it. */
@Composable
private fun FreeBlock(
    x: Dp,
    width: Dp,
    startUs: Long,
    color: Color,
    label: String,
    selected: Boolean,
    pxPerUs: Float,
    onClick: () -> Unit,
    onDrag: (Long) -> Unit,
    onDragEnd: () -> Unit,
) {
    val start by rememberUpdatedState(startUs)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onDragEnd)
    val dragModifier = if (selected) {
        Modifier.pointerInput(pxPerUs) {
            var from = 0L
            var moved = 0f
            detectHorizontalDragGestures(
                onDragStart = { from = start; moved = 0f },
                onDragEnd = { end() },
                onDragCancel = { end() },
            ) { change, dx ->
                change.consume()
                moved += dx
                drag((from + moved / pxPerUs).toLong().coerceAtLeast(0))
            }
        }
    } else {
        Modifier
    }
    Box(
        Modifier
            .offset(x = x)
            .width(width)
            .fillMaxHeight()
            .padding(horizontal = 1.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = if (selected) 0.85f else 0.45f))
            .then(if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(5.dp)) else Modifier)
            .then(dragModifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, fontSize = 11.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
