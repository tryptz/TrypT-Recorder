package tf.monochrome.recorder.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlin.math.roundToInt
import tf.monochrome.recorder.R
import tf.monochrome.recorder.editor.export.Visualizers
import tf.monochrome.recorder.editor.model.Project
import tf.monochrome.recorder.editor.model.SpectrumShape
import tf.monochrome.recorder.editor.model.Visualizer
import tf.monochrome.recorder.editor.model.VisualizerPreset
import tf.monochrome.recorder.editor.model.movedBy
import tf.monochrome.recorder.editor.model.scaledBy

/** Colours offered for the visualizer and the lyrics: white and soft pastels that sit on anime art. */
internal val COLOUR_SWATCHES = listOf(
    0xFFFFFFFF to R.string.vis_colour_white,
    0xFFFFB7D5 to R.string.vis_colour_sakura,
    0xFFC9B6FF to R.string.vis_colour_lavender,
    0xFF9FE3FF to R.string.vis_colour_sky,
    0xFFA8F0D1 to R.string.vis_colour_mint,
    0xFFFFD58A to R.string.vis_colour_gold,
)

/**
 * The music visualizer's controls. Sliders preview as they move and are one
 * undo step each; on the preview itself one finger moves the spectrum and two
 * pinch it larger or smaller ([VisualizerOverlay]).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VisualizerPanel(vm: EditorViewModel, project: Project) {
    val v = project.visualizer
    fun live(change: (Visualizer) -> Visualizer) = vm.preview { it.copy(visualizer = change(it.visualizer)) }
    fun set(change: (Visualizer) -> Visualizer) = vm.edit { it.copy(visualizer = change(it.visualizer)) }
    fun pct(x: Float) = "${(x * 100).roundToInt()}%"

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.vis_switch), style = MaterialTheme.typography.labelLarge)
            Text(stringResource(R.string.vis_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = v.enabled, onCheckedChange = { on -> set { it.copy(enabled = on) } })
    }
    if (project.audio.isEmpty() && project.clips.none { it.contributesAudio }) {
        Text(stringResource(R.string.vis_no_sound), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        VisualizerPreset.entries.forEach { p ->
            FilterChip(
                selected = v == Visualizer.preset(p),
                onClick = { set { Visualizer.preset(p) } },
                label = { Text(stringResource(presetLabel(p))) },
            )
        }
    }
    if (!v.enabled) return

    Section(R.string.vis_section_spectrum)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpectrumShape.entries.forEach { s ->
            FilterChip(selected = v.shape == s, onClick = { set { it.copy(shape = s) } }, label = { Text(stringResource(shapeLabel(s))) })
        }
    }
    if (v.shape != SpectrumShape.NONE) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = v.filled, onClick = { set { it.copy(filled = !it.filled) } }, label = { Text(stringResource(R.string.vis_filled)) })
            FilterChip(selected = v.mirror, onClick = { set { it.copy(mirror = !it.mirror) } }, label = { Text(stringResource(R.string.vis_mirror)) })
        }
        Text(stringResource(R.string.vis_drag_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        VisSlider(stringResource(R.string.vis_size), v.size, pct(v.size), vm::commit, 0.05f..1f) { x -> live { it.copy(size = x) } }
        VisSlider(stringResource(R.string.vis_height), v.height, pct(v.height), vm::commit, 0.01f..0.5f) { x -> live { it.copy(height = x) } }
        VisSlider(stringResource(R.string.vis_thickness), v.thickness, pct(v.thickness), vm::commit) { x -> live { it.copy(thickness = x) } }
        VisSlider(stringResource(R.string.vis_glow), v.glow, pct(v.glow), vm::commit) { x -> live { it.copy(glow = x) } }
        VisSlider(stringResource(R.string.vis_across), v.x, pct(v.x), vm::commit) { x -> live { it.copy(x = x) } }
        VisSlider(stringResource(R.string.vis_down), v.y, pct(v.y), vm::commit) { x -> live { it.copy(y = x) } }
    }
    VisSlider(stringResource(R.string.vis_fringe), v.fringe, pct(v.fringe), vm::commit) { x -> live { it.copy(fringe = x) } }
    Text(stringResource(R.string.vis_colour), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        COLOUR_SWATCHES.forEach { (argb, name) ->
            val chosen = v.color == argb
            val label = stringResource(name)
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color(argb.toInt()))
                    .border(if (chosen) 3.dp else 1.dp, if (chosen) MaterialTheme.colorScheme.primary else Color(0x66000000), CircleShape)
                    .clickable(role = Role.RadioButton) { set { it.copy(color = argb) } }
                    .semantics {
                        contentDescription = label
                        selected = chosen
                    },
            )
        }
    }

    Section(R.string.vis_section_music)
    VisSlider(stringResource(R.string.vis_sensitivity), v.sensitivity, pct(v.sensitivity), vm::commit) { x -> live { it.copy(sensitivity = x) } }
    VisSlider(
        stringResource(R.string.vis_smoothing), v.smoothing,
        "${Visualizers.releaseUs(v.smoothing) / 1000} ms", vm::commit,
    ) { x -> live { it.copy(smoothing = x) } }
    if (v.shape != SpectrumShape.NONE) {
        val low = Visualizers.positionOf(v.lowHz)
        val high = Visualizers.positionOf(v.highHz)
        Labeled(stringResource(R.string.vis_range), "${hz(v.lowHz)} – ${hz(v.highHz)}") {
            RangeSlider(
                value = low..high,
                onValueChange = { r -> live { it.copy(lowHz = Visualizers.hzAt(r.start), highHz = Visualizers.hzAt(r.endInclusive)) } },
                onValueChangeFinished = vm::commit,
            )
        }
    }

    Section(R.string.vis_section_picture)
    VisSlider(stringResource(R.string.vis_bounce), v.bounce, pct(v.bounce), vm::commit) { x -> live { it.copy(bounce = x) } }
    VisSlider(stringResource(R.string.vis_shake), v.shake, pct(v.shake), vm::commit) { x -> live { it.copy(shake = x) } }
    VisSlider(stringResource(R.string.vis_dream), v.dream, pct(v.dream), vm::commit) { x -> live { it.copy(dream = x) } }
    VisSlider(stringResource(R.string.vis_vignette), v.vignette, pct(v.vignette), vm::commit) { x -> live { it.copy(vignette = x) } }

    Section(R.string.vis_section_light)
    VisSlider(stringResource(R.string.vis_particles), v.particles, pct(v.particles), vm::commit) { x -> live { it.copy(particles = x) } }
    VisSlider(stringResource(R.string.vis_comets), v.comets, pct(v.comets), vm::commit) { x -> live { it.copy(comets = x) } }

    TextButton(onClick = { set { it.copy(enabled = false) } }) { Text(stringResource(R.string.vis_off)) }
}

private fun hz(v: Float) = if (v >= 1000f) "%.1f kHz".format(v / 1000f) else "${v.roundToInt()} Hz"

@Composable
private fun Section(title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun Labeled(label: String, value: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        content()
    }
}

@Composable
private fun VisSlider(
    label: String,
    value: Float,
    shown: String,
    onDone: () -> Unit,
    range: ClosedFloatingPointRange<Float> = 0f..1f,
    onChange: (Float) -> Unit,
) {
    Labeled(label, shown) {
        Slider(value = value.coerceIn(range), onValueChange = onChange, onValueChangeFinished = onDone, valueRange = range)
    }
}

private fun presetLabel(p: VisualizerPreset) = when (p) {
    VisualizerPreset.NIGHTCORE -> R.string.vis_preset_nightcore
    VisualizerPreset.HALO -> R.string.vis_preset_halo
    VisualizerPreset.BARS -> R.string.vis_preset_bars
    VisualizerPreset.PULSE -> R.string.vis_preset_pulse
}

private fun shapeLabel(s: SpectrumShape) = when (s) {
    SpectrumShape.LINE -> R.string.vis_shape_line
    SpectrumShape.BARS -> R.string.vis_shape_bars
    SpectrumShape.CIRCLE -> R.string.vis_shape_ring
    SpectrumShape.NONE -> R.string.vis_shape_none
}

/**
 * Over the preview while the Visualizer tool is open: a dashed guide where
 * the spectrum is drawn, one finger to move it and two to pinch it larger or
 * smaller. A gesture is one undo step ([onGestureEnd]).
 */
@Composable
fun VisualizerOverlay(
    visualizer: Visualizer,
    onChange: (Visualizer) -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val current by rememberUpdatedState(visualizer)
    val change by rememberUpdatedState(onChange)
    val end by rememberUpdatedState(onGestureEnd)
    val guide = MaterialTheme.colorScheme.primary
    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                var moved = false
                do {
                    val event = awaitPointerEvent()
                    val pan = event.calculatePan()
                    val zoom = event.calculateZoom()
                    if (pan != Offset.Zero || zoom != 1f) {
                        change(current.movedBy(pan.x / size.width, pan.y / size.height).scaledBy(zoom))
                        event.changes.forEach { it.consume() }
                        moved = true
                    }
                } while (event.changes.any { it.pressed })
                if (moved) end()
            }
        },
    ) {
        val v = current
        if (v.shape == SpectrumShape.NONE) return@Canvas
        val w = size.width
        val h = size.height
        val short = min(w, h)
        val dash = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
        val colour = guide.copy(alpha = 0.8f)
        val cx = v.x * w
        val cy = v.y * h
        if (v.shape == SpectrumShape.CIRCLE) {
            drawCircle(colour, radius = v.size * short / 2f, center = Offset(cx, cy), style = dash)
            drawCircle(colour.copy(alpha = 0.4f), radius = v.size * short / 2f + v.height * short, center = Offset(cx, cy), style = dash)
        } else {
            val width = v.size * w
            val reach = v.height * short
            drawRect(colour, topLeft = Offset(cx - width / 2f, cy - reach), size = Size(width, reach), style = dash)
        }
    }
}
