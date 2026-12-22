package com.auri.camera.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocalFlorist
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.res.vectorResource
import com.auri.camera.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.camera.CameraStatus
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.UiFeedback
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.sin

internal val CameraStatus.zoomRange: ClosedFloatingPointRange<Double>
    get() = if (macro) 0.5..3.0 else minZoom..max(minZoom, maxZoom)

/** Zooms while a finger moves sideways, with a tick at every mark. */
private class Scrub(private val vm: CameraViewModel, private val feedback: UiFeedback) {
    private var start = 1.0
    private var mark = 0

    fun begin() {
        start = vm.engine.zoom.value.zoom
        mark = ScreenRules.zoomMark(start)
        vm.holdDial()
    }

    fun move(dx: Float) {
        val s = vm.engine.status.value
        val z = ScreenRules.scrubbed(start, dx, s.zoomRange, s.lensStops)
        if (ScreenRules.zoomMark(z) != mark) feedback.selection()
        mark = ScreenRules.zoomMark(z)
        vm.zoomTo(z)
    }
}

/** Macro, the lenses and the flip button. Swiping up or sideways on them opens the dial and zooms in one movement. */
@Composable
internal fun LensBar(vm: CameraViewModel, room: Dp, modifier: Modifier = Modifier) {
    val status by vm.engine.status.collectAsStateWithLifecycle()
    val feedback = LocalUiFeedback.current
    val scrub = remember(vm, feedback) { Scrub(vm, feedback) }
    val macro = status.hasMacro && !status.isFront
    val count = status.lensStops.size + (if (macro) 1 else 0) + 1
    // Shrinks on narrow phones; the touch areas stay larger than the buttons
    val gap = if (room < 270.dp) 4.dp else 6.dp
    val size = ((room - 20.dp - gap * (count - 1)) / count).coerceIn(24.dp, 34.dp)
    Column(
        modifier.graphicsLayer { alpha = if (vm.dialOpen) 0.01f else 1f }.pointerInput(vm) { swipes(vm, scrub, feedback) },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Filled.KeyboardArrowUp, "Open zoom dial", Modifier.size(50.dp, 10.dp).tap {
                feedback.light()
                vm.openDial()
                vm.closeDialLater()
            }, white(0.45f)
        )
        Row(
            Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 8.dp, vertical = 4.dp),
            Arrangement.spacedBy(gap), Alignment.CenterVertically
        ) {
            if (macro) IconDisc(Icons.Filled.LocalFlorist, "Macro", status.macro, XPanTheme.amber, size, vm::toggleMacro)
            status.lensStops.forEachIndexed { i, stop ->
                val on = i == status.activeLensIndex && !status.isFront && !status.macro
                Box(
                    Modifier.semantics(mergeDescendants = true) {
                        contentDescription = "${stop.label} times, ${stop.focalMM} millimetres"
                        selected = on
                    }.size(size).background(dark, CircleShape).border(if (on) 1.6.dp else 1.dp, if (on) XPanTheme.orange else white(0.16f), CircleShape)
                        .tap { vm.selectLens(i) },
                    Alignment.Center
                ) {
                    Text(
                        if (on) "${stop.label}×" else stop.label, color = if (on) XPanTheme.amber else white(0.86f), maxLines = 1, softWrap = false,
                        fontSize = if (size < 30.dp) 9.5.sp else 11.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
            IconDisc(ImageVector.vectorResource(R.drawable.ic_flip_camera), if (status.isFront) "Switch to the back camera" else "Switch to the front camera", status.isFront, null, size, vm::flip)
        }
    }
}

@Composable
private fun IconDisc(icon: ImageVector, label: String, on: Boolean, fill: Color?, size: Dp, onClick: () -> Unit) = Icon(
    icon, null,
    Modifier.semantics {
        contentDescription = label
        selected = on
    }.size(size).background(if (on && fill != null) fill else dark, CircleShape)
        .border(1.2.dp, if (on) fill ?: XPanTheme.orange else white(0.16f), CircleShape).tap(onClick = onClick).padding(size * 0.25f),
    if (on && fill != null) Color.Black else if (on) XPanTheme.orange else white(0.85f)
)

/** Sees the finger before the buttons do and takes it over once it moves 10 dp. */
private suspend fun PointerInputScope.swipes(vm: CameraViewModel, scrub: Scrub, feedback: UiFeedback) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    var anchor: Float? = null
    while (true) {
        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
        val d = (change.position - down.position) / density
        if (anchor == null && (d.y < -12 || abs(d.x) > 10)) {
            anchor = if (d.y < -12) change.position.x else down.position.x
            scrub.begin()
            vm.openDial()
            feedback.light()
        }
        anchor?.let {
            change.consume()
            if (change.pressed && change.position != change.previousPosition) scrub.move((change.position.x - it) / density)
        }
        if (!change.pressed) break
    }
    if (anchor != null) vm.closeDialLater()
}

/** The half round dial over the dock (`SemicircleArcZoomWheel`), 132 dp high. */
@Composable
internal fun ZoomDial(vm: CameraViewModel, modifier: Modifier = Modifier) {
    val status by vm.engine.status.collectAsStateWithLifecycle()
    val z by vm.engine.zoom.collectAsStateWithLifecycle()
    val feedback = LocalUiFeedback.current
    val scrub = remember(vm, feedback) { Scrub(vm, feedback) }
    val measurer = rememberTextMeasurer()
    val range = status.zoomRange
    val marks = remember(status.lensStops, range) { ScreenRules.dialMarks(status.lensStops, range) }
    Column(modifier.widthIn(max = 480.dp).fillMaxWidth().height(132.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.background(Color.Black.copy(alpha = 0.84f), CircleShape).border(1.dp, white(0.18f), CircleShape).padding(horizontal = 13.dp, vertical = 5.dp),
            Arrangement.spacedBy(6.dp), Alignment.CenterVertically
        ) {
            Text(String.format(Locale.US, "%.1f×", z.zoom), color = XPanTheme.amber, fontSize = 14.5.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
            Text("· ${z.focalMM}mm", color = white(0.9f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
            LensTag(vm)
            Icon(Icons.Filled.Cancel, "Close zoom dial", Modifier.size(18.dp).tap(onClick = vm::closeDial), white(0.6f))
        }
        Canvas(
            Modifier.padding(top = 4.dp).fillMaxWidth().height(96.dp).graphicsLayer { clip = true }.semantics {
                contentDescription = "Zoom"
                stateDescription = String.format(Locale.US, "%.1f times", z.zoom)
                // In octaves, so that every step feels the same
                progressBarRangeInfo = ProgressBarRangeInfo(log2(z.zoom).toFloat(), log2(range.start).toFloat()..log2(range.endInclusive).toFloat())
                setProgress {
                    vm.zoomTo(Math.pow(2.0, it.toDouble()).coerceIn(range))
                    vm.closeDialLater()
                    true
                }
            }.pointerInput(vm) {
                var total = Offset.Zero
                detectDragGestures(
                    onDragStart = { total = Offset.Zero; scrub.begin() },
                    onDragEnd = vm::closeDialLater, onDragCancel = vm::closeDialLater
                ) { change, by ->
                    change.consume()
                    total += by / density
                    if (total.y > 48 && abs(total.x) < 34) {
                        feedback.light()
                        vm.closeDial()
                    } else scrub.move(total.x)
                }
            }
        ) {
            val r = max(195.dp.toPx(), size.width * 0.54f)
            val c = Offset(size.width / 2, r + 14.dp.toPx())
            fun at(angle: Double, radius: Float) = Offset(c.x + (sin(angle) * radius).toFloat(), c.y - (cos(angle) * radius).toFloat())
            val disc = Path().apply {
                val outer = r + 12.dp.toPx()
                val inner = r - 66.dp.toPx()
                arcTo(androidx.compose.ui.geometry.Rect(c, outer), -142f, 104f, true)
                arcTo(androidx.compose.ui.geometry.Rect(c, inner), -38f, -104f, false)
                close()
            }
            drawPath(disc, Color.Black.copy(alpha = 0.8f))
            drawPath(disc, white(0.22f), style = Stroke(1.1.dp.toPx()))
            val now = log2(z.zoom.coerceIn(range))
            val first = log2(range.start)
            val steps = ((log2(range.endInclusive) - first) * 12 + 0.01).toInt()
            for (i in 0..steps) {
                val angle = (first + i / 12.0 - now) * PER_OCTAVE
                if (abs(angle) > 0.84) continue
                val major = i % 6 == 0
                val fade = max(0.08, 1 - abs(angle) / 0.86).toFloat()
                drawLine(
                    white(fade * if (major) 0.95f else 0.48f), at(angle, r + 7.dp.toPx()), at(angle, r - (if (major) 16 else 7).dp.toPx()),
                    (if (major) 2.1f else 1.1f).dp.toPx()
                )
            }
            for ((value, text) in marks) {
                val angle = (log2(value) - now) * PER_OCTAVE
                if (abs(angle) > 0.72) continue
                val near = abs(value - z.zoom) / max(0.5, value) < 0.08
                val style = TextStyle(
                    if (near) XPanTheme.amber else white(0.76f), if (near) 12.5.sp else 10.5.sp, if (near) FontWeight.Black else FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                val label = measurer.measure(text, style)
                val p = at(angle, r - 35.dp.toPx())
                rotate((angle * 180 / PI).toFloat(), p) { drawText(label, topLeft = p - Offset(label.size.width / 2f, label.size.height / 2f)) }
            }
            drawLine(XPanTheme.orange, Offset(c.x, c.y - r - 12.dp.toPx()), Offset(c.x, c.y - r + 20.dp.toPx()), 3.dp.toPx(), StrokeCap.Round)
        }
    }
}

private const val PER_OCTAVE = 0.44
