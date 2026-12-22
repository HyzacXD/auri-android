package com.auri.camera.ui.common

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.aperture.ApertureMask
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.aperture.ApertureRulerScale
import com.auri.camera.aperture.ApertureStyle
import com.auri.camera.aperture.ApertureStyleGroup
import com.auri.camera.aperture.spec
import com.auri.camera.model.XPanTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** All settings of the simulated aperture (`ApertureControlsView`). */
@Composable
fun ApertureControls(
    p: ApertureParams, depthState: ApertureDepthEstimator.State, modifier: Modifier = Modifier, usingDepthSensor: Boolean = false,
    onClose: (() -> Unit)? = null, onChange: (ApertureParams) -> Unit
) {
    val feedback = LocalUiFeedback.current
    val choose = { s: ApertureStyle ->
        feedback.tick()
        onChange(p.copy(style = s, enabled = true))
    }
    val pill = @Composable { text: String, on: Boolean, action: () -> Unit ->
        Pill(text, on, size = 10.5.sp, horizontal = 11.dp) {
            feedback.tick()
            action()
        }
    }
    Column(modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Aperture", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                val status = when {
                    !p.enabled -> "Slide to turn on"
                    depthState == ApertureDepthEstimator.State.LOADING -> "Preparing depth model…"
                    depthState == ApertureDepthEstimator.State.FAILED -> "Depth unavailable: starbursts only"
                    else -> "${p.style.title} · ${if (usingDepthSensor) "Depth sensor + AI depth" else "AI depth"}"
                }
                Text(status, color = white(0.6f), fontSize = 10.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
            pill(if (p.creative) "CREATIVE" else "AUTO", p.creative) { onChange(p.copy(creative = !p.creative)) }
            pill(if (p.enabled) "ON" else "OFF", p.enabled) { onChange(p.copy(enabled = !p.enabled)) }
            if (onClose != null) Icon(
                Icons.Filled.Close, "Close", Modifier.size(28.dp).clip(CircleShape).background(white(0.12f)).tap(onClick = onClose).padding(7.dp), Color.White
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(p.fLabel, color = if (p.enabled) XPanTheme.amber else white(0.6f), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            ApertureRuler(p.fStop, Modifier.alpha(if (p.enabled) 1f else 0.6f)) { onChange(p.copy(fStop = it, enabled = true)) }
        }
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(6.dp)) {
            for (g in ApertureStyleGroup.entries) pill(g.rawValue.uppercase(), p.style.group == g) {
                if (p.style.group != g) choose(ApertureStyle.entries.first { it.group == g })
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            for (s in ApertureStyle.entries.filter { it.group == p.style.group }) {
                val on = p.style == s
                val shape = RoundedCornerShape(12.dp)
                Column(
                    Modifier.size(76.dp, 66.dp).semantics(mergeDescendants = true) { selected = on }.clip(shape).background(white(if (on) 0.14f else 0.06f))
                        .border(1.4.dp, if (on) XPanTheme.orange else Color.Transparent, shape).tap { choose(s) },
                    Arrangement.spacedBy(3.dp, Alignment.CenterVertically), Alignment.CenterHorizontally
                ) {
                    Icon(remember(s) { apertureIcon(s) }, null, Modifier.size(34.dp), if (on) XPanTheme.amber else white(0.8f))
                    Text(s.title, color = white(if (on) 1f else 0.75f), fontSize = 10.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            val percent = { v: Double -> "${(v * 100).roundToInt()}" }
            LabeledSlider("Starburst", p.starburst, 0.0..1.0, percent) { onChange(p.copy(starburst = it)) }
            Text("Rays on lamps and small lights in dim scenes", color = white(0.5f), fontSize = 10.sp)
            LabeledSlider("Cat's Eye", p.catEye, 0.0..1.0, percent) { onChange(p.copy(catEye = it)) }
            LabeledSlider("Rotation", p.rotationDeg, -90.0..90.0, { "${it.roundToInt()}°" }) { onChange(p.copy(rotationDeg = it)) }
        }
    }
}

private val icons = HashMap<ApertureStyle, ImageBitmap>()

/** The blur disc of [s] itself. Main thread only. */
private fun apertureIcon(s: ApertureStyle): ImageBitmap = icons.getOrPut(s) {
    val n = 102
    val mask = ApertureMask.bake(s.spec, s.spec.roundness, 0.0, n)
    Bitmap.createBitmap(IntArray(n * n) { (mask[it].toInt() and 255 shl 24) or 0xFFFFFF }, n, n, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** ƒ-stop ruler: the needle stands still, the scale slides underneath (`ApertureRuler.swift`). */
@Composable
fun ApertureRuler(fStop: Double, modifier: Modifier = Modifier, onChange: (Double) -> Unit) {
    val feedback = LocalUiFeedback.current
    val change by rememberUpdatedState(onChange)
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()
    val spacing = with(LocalDensity.current) { 58.dp.toPx() }
    val decay = splineBasedDecay<Float>(LocalDensity.current)
    val scroll = remember { Animatable(ApertureRulerScale.position(fStop).toFloat()) }  // in stops, may overshoot a little
    val state = remember { RulerState(fStop) }

    fun moved(raw: Float) {
        val p = ApertureRulerScale.scrolledPosition(raw.toDouble())
        if (ApertureRulerScale.crossesStop(state.position, p)) feedback.selection()
        state.position = p
        val f = ApertureRulerScale.fStop(p)
        if (f != state.value) {
            state.value = f
            change(f)
        }
    }

    fun animate(to: Double) {
        state.motion?.cancel()
        state.motion = scope.launch {
            state.userDriven = true
            try {
                scroll.animateTo(to.toFloat()) { moved(value) }
                change(state.value)  // also when it did not move: choosing the shown stop turns the effect on
            } finally {
                state.userDriven = false
            }
        }
    }

    // Follows a value set elsewhere. The ruler may rest between two shown values, so move only when they really differ
    LaunchedEffect(fStop) {
        if (!state.userDriven && fStop != state.value) {
            state.value = fStop
            state.position = ApertureRulerScale.position(fStop)
            scroll.snapTo(state.position.toFloat())
        }
    }
    val max = ApertureRulerScale.maxPosition
    Box(
        modifier.fillMaxWidth().height(46.dp)
            .semantics {
                contentDescription = "Aperture"
                stateDescription = "f ${ApertureRulerScale.label(fStop)}"
                progressBarRangeInfo = ProgressBarRangeInfo(ApertureRulerScale.position(fStop).toFloat(), 0f..max.toFloat(), 8)
                setProgress { animate(it.roundToInt().toDouble().coerceIn(0.0, max)); true }
            }
            .pointerInput(Unit) {
                detectTapGestures { animate((scroll.value + (it.x - size.width / 2f) / spacing).roundToInt().toDouble().coerceIn(0.0, max)) }
            }
            .draggable(
                rememberDraggableState { delta ->
                    scope.launch {
                        val outside = scroll.value < 0 || scroll.value > max
                        scroll.snapTo(scroll.value - delta / spacing * if (outside) 0.4f else 1f)
                        moved(scroll.value)
                    }
                },
                Orientation.Horizontal,
                onDragStarted = {
                    state.motion?.cancel()
                    state.userDriven = true
                },
                onDragStopped = { velocity ->
                    // Stops sooner than a list would, as on iOS (`decelerationRate = .fast`)
                    val glide = decay.calculateTargetValue(0f, -velocity) / spacing * 0.5
                    animate(ApertureRulerScale.settled(scroll.value + glide))
                }
            )
    ) {
        Canvas(
            Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                drawRect(
                    Brush.horizontalGradient(0f to Color.Transparent, 0.16f to Color.Black, 0.84f to Color.Black, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn
                )
            }
        ) {
            fun mark(x: Float, height: Float, alpha: Float) = drawRoundRect(
                white(alpha), Offset(x - 0.75.dp.toPx(), size.height - height), Size(1.5.dp.toPx(), height), CornerRadius(0.75.dp.toPx())
            )
            val stops = ApertureParams.stops
            for (i in stops.indices) {
                val x = size.width / 2 + (i - scroll.value) * spacing
                if (x < -spacing || x > size.width + spacing) continue
                mark(x, 16.dp.toPx(), 0.95f)
                val text = measurer.measure(ApertureRulerScale.label(stops[i]), TextStyle(white(0.8f), 11.sp, FontWeight.SemiBold))
                drawText(text, topLeft = Offset(x - text.size.width / 2f, 4.dp.toPx()))
                if (i < stops.size - 1) for (k in 1 until 5) mark(x + spacing * k / 5, 9.dp.toPx(), 0.38f)
            }
        }
        Box(Modifier.align(Alignment.BottomCenter).width(3.dp).height(26.dp).background(XPanTheme.orange, CircleShape))
    }
}

private class RulerState(var value: Double) {
    var position = ApertureRulerScale.position(value)
    var motion: Job? = null
    var userDriven by mutableStateOf(false)
}
