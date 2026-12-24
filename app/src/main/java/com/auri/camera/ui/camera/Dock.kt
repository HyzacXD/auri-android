package com.auri.camera.ui.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RawOn
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.video.VideoCurve
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Height without the space for the navigation bar; constant, so the viewfinder never jumps. */
internal val DOCK_HEIGHT = 200.dp
/** From the bottom of the dock to the top of the shutter row. */
internal val DOCK_BELOW_LENSES = 146.dp

/** Lenses and mode menu, shutter row, mode tabs. */
@Composable
internal fun Dock(vm: CameraViewModel, width: Dp, bottom: Dp, modifier: Modifier = Modifier) = Column(
    modifier.widthIn(max = 480.dp).fillMaxWidth().height(DOCK_HEIGHT + bottom), horizontalAlignment = Alignment.CenterHorizontally
) {
    val room = minOf(width, 480.dp)
    val capturing by remember { vm.engine.capture.map { it.isCapturing }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    Row(Modifier.height(54.dp).padding(horizontal = 6.dp), Arrangement.spacedBy(8.dp), Alignment.Bottom) {
        val menu = ScreenRules.isHq(vm.mode) || vm.mode == CaptureMode.LONG_EXP
        val body by vm.settings.body.collectAsStateWithLifecycle()
        val aperture = !menu && ScreenRules.isStandard(vm.mode) && !body.isXPan
        LensBar(vm, room - 12.dp - if (menu) 116.dp else if (vm.isVideo) 104.dp else if (aperture) 92.dp else 0.dp)
        Box(Modifier.alpha(if (vm.dialOpen) 0.01f else if (menu && capturing) 0.45f else 1f)) {
            val enabled = !vm.dialOpen && !capturing
            if (ScreenRules.isHq(vm.mode)) HqMenu(vm, enabled)
            else if (menu) SceneMenu(vm, enabled)
            else if (vm.isVideo) VideoButton(vm, !vm.dialOpen)
            else if (aperture) Box(Modifier.beacon(vm.tour == TourStep.APERTURE && vm.sheet == null, 20.dp)) { ApertureButton(vm, !vm.dialOpen) }
        }
    }
    Row(Modifier.fillMaxWidth().height(88.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), Alignment.Center) { Album(vm, capturing) }
        if (vm.timerOn) TimerLever(vm) else Shutter(vm, capturing)
        Box(Modifier.weight(1f), Alignment.Center) { LookButton(vm) }
    }
    Tabs(vm, room)
}

@Composable
private fun Album(vm: CameraViewModel, capturing: Boolean) {
    val last by vm.engine.lastPhoto.collectAsStateWithLifecycle()
    val stored by vm.library.latestThumbnail.collectAsStateWithLifecycle()
    val queue by vm.engine.processingCount.collectAsStateWithLifecycle()
    val picture = last?.picture?.takeIf { vm.isVisible(last) } ?: stored.takeIf { !vm.isLocked }
    val scale = remember { Animatable(1f) }
    val shown = remember { arrayOf(last) }
    LaunchedEffect(last) {
        if (last === shown[0]) return@LaunchedEffect
        shown[0] = last
        scale.animateTo(1.18f, tween(110))
        scale.animateTo(1f, tween(150))
    }
    Box(
        Modifier.semantics(mergeDescendants = true) { contentDescription = "Auri Lab" }.size(56.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .tap { vm.open(CameraViewModel.Page.LAB) },
        Alignment.Center
    ) {
        Box(
            Modifier.size(52.dp).clip(CircleShape).background(dark)
                .border(if (queue > 0) 2.4.dp else 2.dp, if (queue > 0) XPanTheme.amber else white(0.8f), CircleShape), Alignment.Center
        ) {
            if (picture != null) Image(
                remember(picture) { picture.asImageBitmap() }, null, Modifier.fillMaxSize().padding(1.5.dp).clip(CircleShape), contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.Medium
            ) else Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(22.dp), white(0.72f))
            if (capturing) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
                val done by remember { vm.engine.capture.map { (it.progress * 100).toInt() }.distinctUntilChanged() }.collectAsStateWithLifecycle(0)
                Text("$done%", color = XPanTheme.orange, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            } else if (queue > 0) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.38f)))
                CircularProgressIndicator(Modifier.size(20.dp), XPanTheme.amber, 2.dp)
            }
        }
        if (queue > 0) Text(
            "$queue", Modifier.align(Alignment.TopEnd).background(XPanTheme.amber, CircleShape).padding(horizontal = 5.dp, vertical = 1.dp), Color.Black, 10.sp,
            fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, lineHeight = 12.sp
        )
    }
}

/** Takes a photo when the finger lifts; held down it takes a series. */
@Composable
private fun Shutter(vm: CameraViewModel, capturing: Boolean) {
    val c by remember { vm.engine.capture.map { it.isBurst to it.burstCount }.distinctUntilChanged() }.collectAsStateWithLifecycle(false to 0)
    val (burst, count) = c
    val filming by remember { vm.engine.video.map { it.isRecording }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.video.value.isRecording)
    val stop = filming || capturing && (vm.mode == CaptureMode.NIGHT || vm.mode == CaptureMode.LONG_EXP)
    val scale by animateFloatAsState(if (vm.shutterPressed || capturing && !stop) 0.88f else 1f, tween(110), label = "shutter")
    Box(
        Modifier.semantics {
            role = Role.Button
            contentDescription = if (stop) "Stop" else if (vm.isVideo) "Record" else "Shutter"
            onClick { vm.shutterClick(); true }
        }.size(76.dp).beacon(vm.tour == TourStep.SHUTTER, 38.dp).graphicsLayer { scaleX = scale; scaleY = scale }.pointerInput(vm) {
            awaitEachGesture {
                awaitFirstDown().consume()
                vm.shutterDown()
                // The finger may leave the button, as on iOS
                try {
                    do {
                        val e = awaitPointerEvent()
                        e.changes.forEach { it.consume() }
                    } while (e.changes.any { it.pressed })
                    vm.shutterUp()
                } finally {
                    vm.shutterUp(cancelled = true)
                }
            }
        }.background(white(0.14f), CircleShape).border(if (burst) 2.8.dp else 2.dp, if (burst) XPanTheme.amber else white(0.32f), CircleShape),
        Alignment.Center
    ) {
        if (stop) Box(Modifier.size(28.dp).background(XPanTheme.introRed, RoundedCornerShape(8.dp)))
        else if (vm.isVideo) Box(Modifier.size(62.dp).background(recordRed, CircleShape))
        else Box(Modifier.size(62.dp).clip(CircleShape).background(SolidColor(Color(0.918f, 0.416f, 0.024f))).background(shutterGloss), Alignment.Center) {
            if (burst && count > 0) Text("$count", color = Color.Black.copy(alpha = 0.88f), fontSize = 20.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
        }
    }
}

private val shutterGloss = object : androidx.compose.ui.graphics.ShaderBrush() {
    override fun createShader(size: androidx.compose.ui.geometry.Size) = androidx.compose.ui.graphics.RadialGradientShader(
        Offset(size.width * 0.35f, size.height * 0.28f), size.width * 34 / 62,
        listOf(Color(1f, 0.69f, 0.29f), Color(0.976f, 0.541f, 0.106f), Color(0.918f, 0.416f, 0.024f))
    )
}

/** Dragging up winds the timer, 1 to 10 seconds; the button in the middle starts and stops it. */
@Composable
private fun TimerLever(vm: CameraViewModel) {
    val feedback = LocalUiFeedback.current
    val running = vm.timerLeft != null
    fun wind(to: Double) {
        if (running || to == vm.timerSeconds) return
        vm.timerSeconds = to
        feedback.tick()
    }
    Box(
        Modifier.size(76.dp).semantics {
            contentDescription = "Self-timer"
            stateDescription = "${vm.timerSeconds.toInt()} seconds"
            progressBarRangeInfo = ProgressBarRangeInfo(vm.timerSeconds.toFloat(), 1f..10f, 8)
            setProgress { wind(Math.round(it).coerceIn(1, 10).toDouble()); true }
        }.pointerInput(vm) {
            var start = 0.0
            var up = 0f
            detectVerticalDragGestures(onDragStart = { start = vm.timerSeconds; up = 0f }) { change, by ->
                change.consume()
                up -= by / density
                if (vm.timerLeft == null) wind(ScreenRules.timerAfterDrag(start, up))
            }
        }.background(dark, CircleShape).border(2.dp, XPanTheme.orange, CircleShape),
        Alignment.Center
    ) {
        val turn by animateFloatAsState((vm.timerSeconds / 10 * 140 - 70).toFloat(), tween(90), label = "lever")
        Box(
            Modifier.offset(y = (-31).dp).size(6.dp, 30.dp).graphicsLayer {
                transformOrigin = TransformOrigin(0.5f, 46f / 30f)
                rotationZ = turn
            }.background(white(0.9f), CircleShape)
        )
        Column(
            Modifier.semantics(mergeDescendants = true) { contentDescription = if (running) "Stop timer" else "Start timer" }.size(48.dp).clip(CircleShape)
                .background(if (running) XPanTheme.introRed else XPanTheme.orange).tap(onClick = vm::startOrStopTimer),
            Arrangement.Center, Alignment.CenterHorizontally
        ) {
            Icon(if (running) Icons.Filled.Stop else Icons.Filled.Timer, null, Modifier.size(18.dp), Color.White)
            Text(
                "${vm.timerLeft?.let(ScreenRules::countdown) ?: vm.timerSeconds.toInt()}s", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace, lineHeight = 12.sp
            )
        }
    }
}

@Composable
private fun LookButton(vm: CameraViewModel) {
    val key by vm.settings.filterKey.collectAsStateWithLifecycle()
    val version by vm.catalog.version.collectAsStateWithLifecycle()
    val curve by remember { vm.engine.video.map { it.plan?.curve }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
    // Log and HLG are recorded without a look
    val rests = vm.isVideo && curve != null && curve != VideoCurve.STANDARD
    val name = if (rests) curve!!.short else remember(key, version) { vm.catalog.byKey(key).name }
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.semantics(mergeDescendants = true) { contentDescription = "Look: $name" }.widthIn(max = 94.dp).fillMaxWidth().height(48.dp).beacon(vm.tour == TourStep.LOOK && vm.sheet == null, 14.dp).clip(shape)
            .background(Color(0.055f, 0.055f, 0.063f)).border(1.dp, Color(0.24f, 0.24f, 0.24f), shape).tap { vm.toggle(if (rests) CameraViewModel.Sheet.VIDEO else CameraViewModel.Sheet.FILTER) }
            .padding(horizontal = 6.dp),
        Arrangement.spacedBy(3.dp, Alignment.CenterVertically), Alignment.CenterHorizontally
    ) {
        val line = Modifier.size(52.dp, 2.2.dp).background(Brush.horizontalGradient(listOf(XPanTheme.orange, XPanTheme.amber)), CircleShape)
        Box(line)
        Text(
            name, color = Color.White, fontSize = if (name.length > 13) 9.5.sp else 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            lineHeight = 14.sp
        )
        Box(line)
    }
}

/** Opens the rarer modes. */
private const val PLUS = "+"

@Composable
private fun Tabs(vm: CameraViewModel, room: Dp) {
    val body by vm.settings.body.collectAsStateWithLifecycle()
    val m = vm.mode
    val standard = ScreenRules.isStandard(m)
    val pad = if (room < 350.dp) 4.dp else if (room < 390.dp) 7.dp else 9.dp
    Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 4.dp), Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        val tab = @Composable { text: String, on: Boolean, action: () -> Unit ->
            val plus = text == PLUS
            Text(
                text, Modifier.semantics { selected = on; role = Role.Tab; if (plus) contentDescription = "More modes" }.clip(CircleShape).background(if (on) Color(0.157f, 0.157f, 0.18f) else Color.Transparent)
                    .border(1.1.dp, if (on) white(0.4f) else Color.Transparent, CircleShape).tap(onClick = action).padding(horizontal = pad, vertical = 8.dp),
                white(if (on) 1f else 0.66f), if (plus) 17.sp else if (room < 390.dp) 10.5.sp else 11.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1, softWrap = false, lineHeight = 14.sp, textAlign = TextAlign.Center
            )
        }
        tab("XPAN", body.isXPan && standard) { vm.selectTab(CaptureMode.NORMAL, CaptureBody.XPAN) }
        tab("PHOTO", !body.isXPan && standard, vm::selectPhoto)
        tab("VIDEO", m == CaptureMode.VIDEO) { vm.selectTab(CaptureMode.VIDEO) }
        tab("HQ", ScreenRules.isHq(m), vm::selectHq)
        tab("NIGHT", m == CaptureMode.NIGHT) { vm.selectTab(CaptureMode.NIGHT) }
        tab("LONG EXP", m == CaptureMode.LONG_EXP) { vm.selectTab(CaptureMode.LONG_EXP) }
        tab(PLUS, vm.sheet == CameraViewModel.Sheet.MORE || m == CaptureMode.DOUBLE_EXP || m == CaptureMode.FAST) { vm.toggle(CameraViewModel.Sheet.MORE) }
    }
}

// --- the button beside the lenses

@Composable
private fun DockButton(text: String, icon: ImageVector, label: String, state: String, on: Boolean, enabled: Boolean, end: ImageVector, onClick: () -> Unit) = Row(
    Modifier.semantics(mergeDescendants = true) {
        contentDescription = label
        stateDescription = state
    }.height(42.dp).clip(CircleShape).background(if (on) glossyOrange else SolidColor(dark)).border(1.dp, white(0.22f), CircleShape)
        .tap(enabled, onClick).padding(horizontal = 10.dp),
    Arrangement.spacedBy(4.dp), Alignment.CenterVertically
) {
    Icon(icon, null, Modifier.size(15.dp), Color.White)
    Text(text, color = white(if (on) 1f else 0.86f), fontSize = 11.sp, fontWeight = FontWeight.Black, maxLines = 1, softWrap = false)
    Icon(end, null, Modifier.size(12.dp), white(0.85f))
}

@Composable
private fun HqMenu(vm: CameraViewModel, enabled: Boolean) = Box {
    var open by remember { mutableStateOf(false) }
    val status by vm.engine.status.collectAsStateWithLifecycle()
    val items = listOf(
        HqItem(CaptureMode.HQ, "HQ", "HQ · Multi-Frame", Icons.Filled.Layers),
        HqItem(CaptureMode.HQ_RAW, "HQ RAW", "HQ RAW · ${if (status.hasRaw) "16-bit DNG" else "No RAW on this lens"}", Icons.Filled.RawOn),
        HqItem(CaptureMode.UP, "ULTRA", "Ultra Pixel · ${if (status.maxPhotoMP >= 40) "${status.maxPhotoMP} MP" else "2× Super-Res"}", Icons.Filled.ZoomIn)
    )
    val now = items.first { it.mode == vm.mode }
    DockButton(now.label, now.icon, "HQ mode", now.title, true, enabled, Icons.Filled.UnfoldMore) { open = true }
    DropdownMenu(open, { open = false }, containerColor = XPanTheme.card) {
        for (i in items) MenuRow(i.title, i.icon, i.mode == vm.mode) {
            open = false
            vm.chooseHq(i.mode)
        }
    }
}

private class HqItem(val mode: CaptureMode, val label: String, val title: String, val icon: ImageVector)

private val LongExposureMode.icon: ImageVector
    get() = when (this) {
        LongExposureMode.NEON_TRAILS -> Icons.Filled.DirectionsCar
        LongExposureMode.SILKY_WATER -> Icons.Filled.WaterDrop
        LongExposureMode.LIGHT_PAINTING -> Icons.Filled.Gesture
        LongExposureMode.STAR_TRAILS -> Icons.Filled.AutoAwesome
        LongExposureMode.MOVING_CROWD -> Icons.AutoMirrored.Filled.DirectionsWalk
        LongExposureMode.STARRY_SKY -> Icons.Filled.NightsStay
    }

@Composable
private fun SceneMenu(vm: CameraViewModel, enabled: Boolean) = Box {
    var open by remember { mutableStateOf(false) }
    val scene by vm.settings.longExpMode.collectAsStateWithLifecycle()
    DockButton(scene.label, scene.icon, "Long exposure scene", scene.fullTitle, true, enabled, Icons.Filled.UnfoldMore) { open = true }
    DropdownMenu(open, { open = false }, containerColor = XPanTheme.card) {
        for (m in LongExposureMode.entries) MenuRow("${m.fullTitle} · ${m.shortDetail}", m.icon, m == scene) {
            open = false
            vm.chooseScene(m)
        }
    }
}

@Composable
private fun ApertureButton(vm: CameraViewModel, enabled: Boolean) {
    val p by vm.aperture.params.collectAsStateWithLifecycle()
    DockButton(
        if (p.enabled) p.fLabel else "ƒ", Icons.Filled.Camera, "Aperture", if (p.enabled) "${p.fLabel}, ${p.style.title}" else "Off", p.enabled, enabled,
        Icons.Filled.ExpandLess
    ) { vm.toggle(CameraViewModel.Sheet.APERTURE) }
}

@Composable
private fun VideoButton(vm: CameraViewModel, enabled: Boolean) {
    val plan by remember { vm.engine.video.map { it.plan }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.video.value.plan)
    val tag = ScreenRules.videoTag(plan)
    DockButton(tag, Icons.Filled.Videocam, "Video settings", tag, true, enabled, Icons.Filled.ExpandLess) { vm.toggle(CameraViewModel.Sheet.VIDEO) }
}
