package com.auri.camera.ui.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastAll
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.camera.CameraEngine
import com.auri.camera.camera.CameraStatus
import com.auri.camera.camera.PhysicalLensKind
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.ui.overlay.FilmDevelopOverlay
import com.auri.camera.ui.overlay.HqOverlay
import com.auri.camera.ui.overlay.NightOverlay
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Locale
import kotlin.math.abs

private val corner = 14.dp

/** The live picture with everything on top of it. */
@Composable
internal fun Viewfinder(vm: CameraViewModel, width: Dp, height: Dp, onAskPermission: () -> Unit) {
    val engine = vm.engine
    val status by engine.status.collectAsStateWithLifecycle()
    val capturing by remember { engine.capture.map { it.isCapturing }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    val grid by vm.settings.showGrid.collectAsStateWithLifecycle()
    val level by vm.settings.showLevel.collectAsStateWithLifecycle()
    val chosen by vm.settings.body.collectAsStateWithLifecycle()
    val film by vm.videoSettings.params.collectAsStateWithLifecycle()
    val body = if (vm.isVideo) film.shape.body ?: CaptureBody.RATIO_169 else chosen
    Box(Modifier.size(width, height)) {
        if (status.hasPermission) Live(engine) else PermissionPanel(status, onAskPermission) { vm.open(CameraViewModel.Page.LAB) }
        Pictures(vm, capturing)
        if (grid && !capturing) Grid()
        if (level && !capturing) Level(engine)
        vm.focusPoint?.let { Reticle(vm, Modifier.offset(width * it.x - 60.dp, height * it.y - 60.dp).size(120.dp)) }
        Cutscenes(vm, capturing, body.isXPan)
        Corners(if (body.isXPan) 0.22f else 0.08f)
        if (status.hasPermission) {
            Touches(vm)
            if (!capturing) EvSlider(
                vm.manual.ev, Modifier.align(Alignment.CenterEnd).padding(end = 6.dp).size(48.dp, minOf(168.dp, height * 0.65f))
            ) { vm.change(vm.manual.copy(ev = it)) }
            if (vm.isVideo) VideoOverlay(vm)
            // The zoom readout needs this place in the narrow XPAN picture
            if (!capturing && !(body.isXPan && vm.zoomHud)) ZeroLagButton(vm, status, Modifier.align(Alignment.BottomEnd))
        }
        ZoomHud(vm, Modifier.align(Alignment.BottomCenter))
        IntroLabel(vm, Modifier.align(Alignment.BottomCenter))
        status.problem?.let {
            Text(
                it, Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f), CircleShape).padding(horizontal = 14.dp, vertical = 7.dp),
                Color.White, 12.sp, fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/** Zero shutter lag, only where it changes the photo. */
@Composable
private fun ZeroLagButton(vm: CameraViewModel, status: CameraStatus, modifier: Modifier) {
    val algo by vm.settings.normalAlgo.collectAsStateWithLifecycle()
    val on by vm.settings.zeroShutterLag.collectAsStateWithLifecycle()
    if (!ScreenRules.offersZeroLag(vm.mode, algo, status, vm.manual.isAutoExposure)) return
    Box(
        modifier.semantics {
            contentDescription = "Zero Shutter Lag"
            stateDescription = if (on) "on" else "off"
        }.size(48.dp).tap(onClick = vm::toggleZeroLag), Alignment.Center
    ) {
        Icon(
            Icons.Filled.Bolt, null, Modifier.size(32.dp).background(Color.Black.copy(alpha = if (on) 0.45f else 0.22f), CircleShape).padding(6.dp),
            if (on) XPanTheme.amber.copy(alpha = 0.95f) else white(0.55f)
        )
    }
}

/** A window of its own below the interface: the shortest way from the camera to the eye. */
@Composable
private fun Live(engine: CameraEngine) = AndroidExternalSurface(Modifier.fillMaxSize().clearAndSetSemantics {}, isOpaque = true) {
    onSurface { surface, _, _ ->
        engine.setScreen(surface)
        surface.onChanged { _, _ -> engine.redraw() }
        surface.onDestroyed { engine.setScreen(null) }
    }
}

/** A separate window cannot be clipped, so the corners are painted over. */
@Composable
private fun Corners(alpha: Float) = Canvas(Modifier.fillMaxSize()) {
    val r = CornerRadius(corner.toPx())
    val outside = Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(Offset.Zero, size))
        addRoundRect(RoundRect(Rect(Offset.Zero, size), r))
    }
    drawPath(outside, Color.Black)
    val line = 1.dp.toPx()
    drawRoundRect(white(alpha), Offset(line / 2, line / 2), Size(size.width - line, size.height - line), r, androidx.compose.ui.graphics.drawscope.Stroke(line))
}

@Composable
private fun PermissionPanel(status: CameraStatus, onAsk: () -> Unit, onLab: () -> Unit) = Column(
    Modifier.fillMaxSize().padding(horizontal = 24.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally
) {
    Icon(Icons.Filled.PhotoCamera, null, Modifier.size(40.dp), XPanTheme.orange)
    Text("Camera Access Required", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    Text(
        "Allow Auri to use the camera, or open Auri Lab to grade photos you already have.", color = Color.Gray, fontSize = 12.5.sp,
        textAlign = TextAlign.Center, lineHeight = 17.sp
    )
    com.auri.camera.ui.common.Pill("Allow Camera", true, onColor = Color.White, size = 13.sp, horizontal = 18.dp, vertical = 9.dp, onClick = onAsk)
    com.auri.camera.ui.common.Pill("Open Auri Lab", false, size = 13.sp, horizontal = 18.dp, vertical = 9.dp, onClick = onLab)
}

/** The first of two exposures, or the long exposure so far. */
@Composable
private fun BoxScope.Pictures(vm: CameraViewModel, capturing: Boolean) {
    val first by vm.engine.firstExposure.collectAsStateWithLifecycle()
    if (vm.mode == CaptureMode.DOUBLE_EXP) first?.let { f ->
        val ghost = remember(f) { turned(f.image, f.orientation).asImageBitmap() }
        Image(ghost, "First exposure", Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.48f)
    }
    if (vm.mode != CaptureMode.LONG_EXP || !capturing) return
    val fx by vm.engine.fx.collectAsStateWithLifecycle()
    fx.longPreview?.let { Image(remember(it) { it.asImageBitmap() }, "Exposure so far", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    val c by vm.engine.capture.collectAsStateWithLifecycle()
    val scene by vm.settings.longExpMode.collectAsStateWithLifecycle()
    val time = if (c.longTargetSec > 0) String.format(Locale.US, "%.1fs / %.0fs", c.longElapsedSec, c.longTargetSec)
    else String.format(Locale.US, "%02d:%02d", c.longElapsedSec.toInt() / 60, c.longElapsedSec.toInt() % 60)
    Row(
        Modifier.align(Alignment.TopCenter).padding(top = 38.dp).background(Color.Red.copy(alpha = 0.84f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).background(Color.White, CircleShape))
        Text("${scene.label} · $time · ${c.longFrames}f", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1)
    }
    val steady by remember { vm.engine.level.map { it.isTripodSteady }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    Text(
        if (steady) "Tripod Locked · Tap shutter to finish early" else "Handheld Stabilized · Tap shutter to finish",
        Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
        white(0.88f), 11.sp, textAlign = TextAlign.Center
    )
}

/** An upright picture as it lies on the portrait screen, small: it is only looked through. */
private fun turned(b: Bitmap, o: DeviceCaptureOrientation): Bitmap {
    val k = minOf(1f, 1280f / maxOf(b.width, b.height))
    if (k == 1f && o == DeviceCaptureOrientation.PORTRAIT) return b
    val m = Matrix().apply {
        postScale(k, k)
        postRotate(o.uprightToPortraitDegrees.toFloat())
    }
    return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
}

@Composable
private fun Grid() = Canvas(Modifier.fillMaxSize()) {
    for (i in 1..2) {
        val x = size.width * i / 3
        val y = size.height * i / 3
        drawLine(white(0.22f), Offset(x, 0f), Offset(x, size.height), 0.8.dp.toPx())
        drawLine(white(0.22f), Offset(0f, y), Offset(size.width, y), 0.8.dp.toPx())
    }
}

/** Reads the sensor only while drawing, so nothing is composed again. */
@Composable
private fun Level(engine: CameraEngine) {
    val state = engine.level.collectAsStateWithLifecycle()
    val orientation by remember { engine.level.map { it.orientation }.distinctUntilChanged() }.collectAsStateWithLifecycle(engine.level.value.orientation)
    val turn by animateFloatAsState(orientation.hudRotationDegrees.toFloat(), tween(180), label = "level")
    Canvas(Modifier.fillMaxSize()) {
        val l = state.value
        rotate(turn) {
            val c = center
            for (side in listOf(-1, 1)) {
                val x = c.x + side * 29.dp.toPx()
                drawLine(white(0.35f), Offset(x - 5.dp.toPx(), c.y), Offset(x + 5.dp.toPx(), c.y), 1.2.dp.toPx())
            }
            translate(top = (l.pitchDeg * 0.6).coerceIn(-14.0, 14.0).toFloat() * density) {
                rotate(-l.rollDeg.coerceIn(-15.0, 15.0).toFloat()) {
                    val half = 22.dp.toPx()
                    val color = if (abs(l.rollDeg) < 1.5) Color.White else XPanTheme.amber.copy(alpha = 0.85f)
                    drawLine(color, Offset(c.x - half, c.y), Offset(c.x + half, c.y), 1.8.dp.toPx())
                }
            }
        }
    }
}

/** White while focusing, green when sharp, amber when locked. */
@Composable
private fun Reticle(vm: CameraViewModel, modifier: Modifier) {
    val f by vm.engine.focusUi.collectAsStateWithLifecycle()
    val side by animateDpAsState(if (f.isSettled) 58.dp else 74.dp, spring(0.72f, Spring.StiffnessMediumLow * 2), label = "reticle")
    val dim by animateFloatAsState(if (vm.focusDimmed && !f.isLocked) 0.32f else 1f, tween(350), label = "dim")
    val color = if (f.isLocked) XPanTheme.amber else if (f.isSettled) focusGreen else Color.White
    Box(modifier.graphicsLayer { alpha = dim }, Alignment.Center) {
        Box(Modifier.size(side).border(if (f.isLocked) 2.2.dp else 1.8.dp, color, RoundedCornerShape(6.dp)))
        Box(Modifier.size(4.dp).background(color, CircleShape))
        if (f.isLocked) Text(
            "AE/AF LOCK", Modifier.align(Alignment.TopCenter).background(XPanTheme.amber, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
            Color.Black, 8.5.sp, fontWeight = FontWeight.Black, lineHeight = 10.sp
        )
    }
}

@Composable
private fun Cutscenes(vm: CameraViewModel, capturing: Boolean, isXPan: Boolean) {
    val fx by vm.engine.fx.collectAsStateWithLifecycle()
    val bursting by remember { vm.engine.capture.map { it.isBurst }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    if (!bursting && fx.developPhase > 0) fx.frozenFrame?.let { FilmDevelopOverlay(it, fx.developPhase) }
    if (capturing && ScreenRules.isHq(vm.mode)) HqOverlay(vm.engine.capture, isXPan)
    if (capturing && vm.mode == CaptureMode.NIGHT) NightOverlay(vm.engine.capture, vm.engine.level, vm.settings.nightSeconds)

    // The curtain of every shot; only a blink during a burst, so that framing stays possible
    val curtain = remember { Animatable(0f) }
    val shown = remember { intArrayOf(fx.curtainToken) }
    LaunchedEffect(fx.curtainToken) {
        if (fx.curtainToken == shown[0]) return@LaunchedEffect
        shown[0] = fx.curtainToken
        curtain.snapTo(if (bursting) 0.22f else 0.72f)
        delay(if (bursting) 35 else 45)
        curtain.animateTo(0f, tween(if (bursting) 65 else 95, easing = LinearEasing))
    }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = curtain.value }.background(Color(0.015f, 0.015f, 0.015f)))
    // Clipped by its parent only here: the curtain slides in from outside
    Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) {
        AnimatedVisibility(fx.lensCurtainClosed, enter = slideInVertically(tween(110)) { -it }, exit = slideOutVertically(tween(160)) { -it }) {
            Box(Modifier.fillMaxSize().background(Color(0.02f, 0.02f, 0.02f)))
        }
    }
}

/** Tap: focus. Hold 0.45 s: lock. Two fingers: zoom. */
@Composable
private fun Touches(vm: CameraViewModel) = Box(
    Modifier.fillMaxSize().semantics {
        contentDescription = "Viewfinder"
        customActions = listOf(
            CustomAccessibilityAction("Focus in the middle") { vm.tapFocus(Offset(500f, 500f), 1000f, 1000f); true },
            CustomAccessibilityAction("Lock focus and exposure") { vm.lockFocus(Offset(500f, 500f), 1000f, 1000f); true }
        )
    }.pointerInput(vm) {
        val slop = 14.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown()
            var pinch = false
            var zoom = 0.0
            var moved = Offset.Zero
            var held = false
            // After a stutter the finger may be up already: its event gets a moment to arrive before a tap counts as a hold
            while (true) {
                val event = try {
                    val left = 450 - (System.currentTimeMillis() - downTime(down.uptimeMillis))
                    if (pinch || held || moved.getDistance() > slop) awaitPointerEvent()
                    else withTimeout(left.coerceAtLeast(60)) { awaitPointerEvent() }
                } catch (_: PointerEventTimeoutCancellationException) {
                    held = true
                    vm.lockFocus(down.position, size.width.toFloat(), size.height.toFloat())
                    continue
                }
                val fingers = event.changes.count { it.pressed }
                if (fingers >= 2 && !held) {
                    if (!pinch) zoom = vm.engine.zoom.value.zoom
                    pinch = true
                    val by = event.calculateZoom()
                    if (by != 1f) {
                        zoom *= by
                        vm.zoomTo(zoom)
                    }
                    event.changes.forEach { it.consume() }
                } else event.changes.firstOrNull { it.id == down.id }?.let { moved += it.positionChange() }
                if (event.changes.fastAll { !it.pressed }) break
            }
            if (!pinch && !held && moved.getDistance() <= slop) vm.tapFocus(down.position, size.width.toFloat(), size.height.toFloat())
        }
    }
)

/** Pointer times count from the start of the phone. */
private fun downTime(uptime: Long) = System.currentTimeMillis() - (android.os.SystemClock.uptimeMillis() - uptime)

/** Exposure compensation from +3 (top) to -3 stops; a double tap returns to zero (`VerticalEVSlider`). */
@Composable
private fun EvSlider(ev: Float, modifier: Modifier, onChange: (Float) -> Unit) {
    val feedback = LocalUiFeedback.current
    val now by rememberUpdatedState(ev)
    val change by rememberUpdatedState(onChange)
    var dragging by remember { mutableStateOf(false) }
    val active = dragging || abs(ev) > 0.05f
    val text = String.format(Locale.US, "%+.1f", ev)
    Box(
        modifier.semantics {
            contentDescription = "Exposure compensation"
            stateDescription = text
            progressBarRangeInfo = ProgressBarRangeInfo(ev, -3f..3f, 59)
            setProgress { change((it.coerceIn(-3f, 3f) * 10).toInt() / 10f); true }
        }.pointerInput(Unit) {
            var lastUp = 0L
            var lastMoved = true
            fun set(y: Float) {
                val v = ScreenRules.evAt(y / size.height)
                if (v == now) return
                change(v)
                if (v == 0f) feedback.selection()
            }
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                if (down.uptimeMillis - lastUp < 300 && !lastMoved) {
                    lastMoved = true
                    change(0f)
                    feedback.selection()
                    drag(down.id) { it.consume() }
                    return@awaitEachGesture
                }
                dragging = true
                lastMoved = false
                set(down.position.y)
                drag(down.id) {
                    it.consume()
                    if (abs(it.position.y - down.position.y) > 6.dp.toPx()) lastMoved = true
                    set(it.position.y)
                    lastUp = it.uptimeMillis
                }
                lastUp = maxOf(lastUp, down.uptimeMillis)
                dragging = false
            }
        }
    ) {
        Column(Modifier.align(Alignment.Center).alpha(if (active) 0.95f else 0.35f), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            for (i in 0 until 9) Box(Modifier.size(if (i == 4) 14.dp else 7.dp, 1.5.dp).background(white(if (i == 4) 0.85f else 0.35f)))
        }
        val place = Modifier.align(androidx.compose.ui.BiasAlignment(0f, (-ev / 3f * 0.88f)))
        Column(place, horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.WbSunny, null, Modifier.size(15.dp), XPanTheme.amber)
            if (active) Text(
                text, Modifier.background(Color.Black.copy(alpha = 0.65f), CircleShape).padding(horizontal = 4.dp), Color.White, 9.5.sp,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, lineHeight = 13.sp
            )
        }
    }
}

/** The name of a mode while the picture acts it out. */
@Composable
private fun IntroLabel(vm: CameraViewModel, modifier: Modifier) {
    val label = vm.intro
    var last by remember { mutableStateOf("") }
    if (label != null) last = label
    AnimatedVisibility(label != null && !vm.zoomHud, modifier, fadeIn(tween(180)), fadeOut(tween(280))) {
        Text(
            last, Modifier.padding(bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }.background(Color.Black.copy(alpha = 0.72f), CircleShape)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            Color.White, 14.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ZoomHud(vm: CameraViewModel, modifier: Modifier) = AnimatedVisibility(vm.zoomHud && !vm.dialOpen, modifier, fadeIn(), fadeOut()) {
    val z by vm.engine.zoom.collectAsStateWithLifecycle()
    Row(
        Modifier.padding(bottom = 12.dp).background(Color.Black.copy(alpha = 0.72f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically
    ) {
        Text(
            String.format(Locale.US, "%.1f× · %dmm", z.zoom, z.focalMM), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        LensTag(vm)
    }
}

@Composable
internal fun LensTag(vm: CameraViewModel) {
    val status by vm.engine.status.collectAsStateWithLifecycle()
    val special = status.lensTag == PhysicalLensKind.TELEPHOTO.rawValue || status.macro
    Text(
        status.lensTag, Modifier.background(if (special) XPanTheme.amber else XPanTheme.orange, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
        Color.Black, 9.5.sp, fontWeight = FontWeight.Black, lineHeight = 12.sp
    )
}
