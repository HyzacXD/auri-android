package com.auri.camera.ui.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.LocalFlorist
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.camera.FlashMode
import com.auri.camera.camera.VideoUi
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.LightMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.video.SubjectBox
import com.auri.camera.video.VideoCurve
import com.auri.camera.video.VideoShape
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Locale

internal val dark = Color(0.14f, 0.14f, 0.14f, 0.92f)
internal val glossyOrange = Brush.verticalGradient(listOf(XPanTheme.orange, Color(0.89f, 0.36f, 0.05f)))
private val NO_BOX = SubjectBox(0f, 0f, 0f, 0f)
internal val focusGreen = Color(0.486f, 1f, 0.541f)

/** Gear, flash, format | Leica style, Authentic Lighting, Pro. [narrow]: phones below 380 dp. */
@Composable
internal fun CameraTopBar(vm: CameraViewModel, narrow: Boolean, modifier: Modifier = Modifier) {
    val s = vm.settings
    val body by s.body.collectAsStateWithLifecycle()
    val style by s.leicaStyle.collectAsStateWithLifecycle()
    val authentic by s.authenticLighting.collectAsStateWithLifecycle()
    val hdr by s.ultraHdr.collectAsStateWithLifecycle()
    val status by vm.engine.status.collectAsStateWithLifecycle()
    val gap = if (narrow) 5.dp else 7.dp
    Row(modifier.fillMaxWidth().height(46.dp).padding(horizontal = if (narrow) 8.dp else 10.dp), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
        RoundButton(Icons.Filled.Settings, "Settings", false) { vm.open(CameraViewModel.Page.SETTINGS) }
        if (status.hasFlash || status.flash != FlashMode.OFF) RoundButton(
            when (status.flash) {
                FlashMode.OFF -> Icons.Filled.FlashOff
                FlashMode.ON -> Icons.Filled.FlashOn
                FlashMode.TORCH -> Icons.Filled.FlashlightOn
            }, "Flash", status.flash != FlashMode.OFF, status.flash.name.lowercase()
        ) { vm.engine.cycleFlash() }
        if (vm.isVideo) VideoShapeMenu(vm)
        else if (!body.isXPan) FormatMenu(body.pillLabel, CaptureBody.photoAspectRatios, body, { it.menuTitle }) {
            vm.sounds.tick()
            s.setBody(it)
        }
        Spacer(Modifier.weight(1f))
        val on = style != LeicaGlobalStyle.OFF
        BarPill(on, XPanTheme.leicaRed, XPanTheme.leicaRed.copy(alpha = 0.26f), "Leica Style", style.label, vm::nextLeicaStyle) {
            Box(Modifier.size(7.5.dp).background(if (on) XPanTheme.leicaRed else white(0.35f), CircleShape))
            Text(if (on) style.shortLabel else "LEICA", color = white(if (on) 1f else 0.82f), fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 0.4.sp)
        }
        val light = authentic || hdr
        BarPill(light, XPanTheme.amber, XPanTheme.amber, "Light", LightMode.of(authentic, hdr).label, vm::nextLight) {
            val color = if (light) Color.Black else white(0.82f)
            // A narrow phone shows no text, so the sign itself has to tell
            if (hdr && narrow) Text("HDR", color = color, fontSize = 9.sp, fontWeight = FontWeight.Black)
            else Icon(if (light) Icons.Filled.WbSunny else Icons.Outlined.WbSunny, null, Modifier.size(13.dp), color)
            if (!narrow) Text(if (hdr) "HDR" else "LIGHT", color = color, fontSize = 10.5.sp, fontWeight = FontWeight.Black, letterSpacing = 0.3.sp)
        }
        RoundButton(Icons.Filled.Tune, "Pro controls", !vm.adjust.isZero || !vm.manual.isAutoExposure) { vm.toggle(CameraViewModel.Sheet.PRO) }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, label: String, active: Boolean, state: String? = null, onClick: () -> Unit) = Icon(
    icon, null,
    Modifier.semantics {
        contentDescription = label
        if (state != null) stateDescription = state
    }.size(38.dp).clip(CircleShape).background(dark).border(1.dp, if (active) XPanTheme.orange.copy(alpha = 0.7f) else white(0.12f), CircleShape)
        .tap(onClick = onClick).padding(10.dp),
    if (active) XPanTheme.orange else white(0.9f)
)

@Composable
private fun BarPill(on: Boolean, border: Color, fill: Color, label: String, state: String, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) = Row(
    Modifier.semantics(mergeDescendants = true) {
        contentDescription = label
        stateDescription = state
    }.height(31.dp).clip(CircleShape).background(if (on) fill else dark)
        .border(if (on) 1.4.dp else 1.dp, if (on) border else white(0.16f), CircleShape).tap(onClick = onClick).padding(horizontal = 9.dp),
    Arrangement.spacedBy(5.dp), Alignment.CenterVertically, content
)

@Composable
private fun <T> FormatMenu(label: String, all: List<T>, now: T, title: (T) -> String, onChoose: (T) -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.semantics(mergeDescendants = true) { contentDescription = "Aspect ratio" }.height(32.dp).clip(CircleShape).background(glossyOrange)
            .tap { open = true }.padding(start = 10.dp, end = 7.dp),
        Arrangement.spacedBy(1.dp), Alignment.CenterVertically
    ) {
        Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Black, fontStyle = FontStyle.Italic, maxLines = 1)
        Icon(Icons.Filled.ExpandMore, null, Modifier.size(13.dp), Color.White)
    }
    DropdownMenu(open, { open = false }, containerColor = XPanTheme.card) {
        for (b in all) MenuRow(title(b), null, b == now) {
            open = false
            onChoose(b)
        }
    }
}

/** A film keeps its shape while it is recorded. */
@Composable
private fun VideoShapeMenu(vm: CameraViewModel) {
    val p by vm.videoSettings.params.collectAsStateWithLifecycle()
    val recording by remember { vm.engine.video.map { it.isRecording }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.video.value.isRecording)
    if (!recording) FormatMenu(p.shape.label, VideoShape.entries, p.shape, { it.title }) {
        vm.sounds.tick()
        vm.videoSettings.set(p.copy(shape = it))
    }
}

@Composable
internal fun MenuRow(title: String, icon: ImageVector?, on: Boolean, onClick: () -> Unit) = DropdownMenuItem(
    { Text(title, color = Color.White, fontSize = 14.sp) }, onClick,
    leadingIcon = {
        if (on) Icon(Icons.Filled.Check, "Selected", tint = XPanTheme.orange) else if (icon != null) Icon(icon, null, tint = white(0.85f))
    }
)

/** Light, engine, queue, and what is special right now. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatusStrip(vm: CameraViewModel, modifier: Modifier = Modifier) = Row(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
    val s = vm.settings
    val capturing by remember { vm.engine.capture.map { it.isCapturing }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    val queue by vm.engine.processingCount.collectAsStateWithLifecycle()
    val algo by s.normalAlgo.collectAsStateWithLifecycle()
    val tier by remember { vm.engine.telemetry.map { it.sceneTier }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.telemetry.value.sceneTier)
    val focus by vm.engine.focusUi.collectAsStateWithLifecycle()
    val film by remember { vm.engine.video.map { VideoUi(plan = it.plan, isRecording = it.isRecording, subject = it.subject?.copy(box = NO_BOX, isSure = true)) }.distinctUntilChanged() }.collectAsStateWithLifecycle(VideoUi())
    val status by vm.engine.status.collectAsStateWithLifecycle()
    FlowRow(Modifier.weight(1f), Arrangement.spacedBy(7.dp), Arrangement.spacedBy(5.dp)) {
        val led = if (capturing || film.isRecording) Color.Red else if (queue > 0) XPanTheme.amber else Color(0.2f, 0.78f, 0.35f, 0.85f)
        Box(
            Modifier.semantics { contentDescription = if (capturing) "Capturing" else if (queue > 0) "Processing" else "Ready" }
                .padding(top = 6.5.dp).size(8.dp).shadow(4.dp, CircleShape, ambientColor = led, spotColor = led).background(led, CircleShape)
        )
        if (vm.isVideo) Tag(Color.Black.copy(alpha = 0.58f), Modifier.semantics { contentDescription = "Video settings" }, { vm.toggle(CameraViewModel.Sheet.VIDEO) }) {
            Text(film.plan?.let { if (it.curve == VideoCurve.STANDARD) it.codec.label else it.curve.short } ?: "VIDEO", color = XPanTheme.orange, fontSize = 9.5.sp, fontWeight = FontWeight.Black)
            if (film.plan?.tenBit == true) Text("· 10-BIT", color = white(0.8f), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "· ${if (focus.isLocked) "LOCK" else if (focus.isTapActive) "AF-S" else if (film.subject != null) "TRACK" else "AF-C"}", fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                color = if (focus.isLocked) XPanTheme.amber else if (focus.isTapActive) XPanTheme.orange else focusGreen
            )
        } else Tag(Color.Black.copy(alpha = 0.58f), Modifier.semantics { contentDescription = "Capture engine: ${algo.label}" }, vm::nextEngine) {
            Text(algo.shortTag, color = if (algo == NormalAlgo.PROCESS_ZERO) XPanTheme.amber else XPanTheme.orange, fontSize = 9.5.sp, fontWeight = FontWeight.Black)
            Text("· ${tier.label}", color = white(0.8f), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "· ${if (focus.isLocked) "LOCK" else if (focus.isTapActive) "AF-S" else "AF-C"}", fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                color = if (focus.isLocked) XPanTheme.amber else if (focus.isTapActive) XPanTheme.orange else focusGreen
            )
        }
        AnimatedVisibility(queue > 0 && !capturing, enter = fadeIn() + scaleIn(initialScale = 0.92f), exit = fadeOut() + scaleOut(targetScale = 0.92f)) {
            Tag(Color.Black.copy(alpha = 0.72f), Modifier.border(0.8.dp, XPanTheme.amber.copy(alpha = 0.45f), CircleShape)) {
                CircularProgressIndicator(Modifier.size(10.dp), XPanTheme.amber, 1.5.dp)
                Text(if (queue <= 1) "SAVING" else "QUEUE · $queue", color = XPanTheme.amber, fontSize = 9.5.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
            }
        }
        val cleaning by vm.engine.cleaner.state.collectAsStateWithLifecycle()
        cleaning?.takeIf { !film.isRecording }?.let {
            Tag(Color.Black.copy(alpha = 0.72f), Modifier.border(0.8.dp, XPanTheme.amber.copy(alpha = 0.45f), CircleShape)) {
                Text("NOISE · ${(it.progress * 100).toInt()}%", color = XPanTheme.amber, fontSize = 9.5.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
            }
        }
        if (focus.isLocked) Tag(XPanTheme.amber, Modifier.semantics { contentDescription = "Unlock focus and exposure" }, vm::unlock) {
            Icon(Icons.Filled.Lock, null, Modifier.size(10.dp), Color.Black)
            Text("AE/AF LOCK", color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Black)
        }
        if (status.macro) Tag(XPanTheme.amber, Modifier.semantics { contentDescription = "Macro on" }, vm::toggleMacro) {
            Icon(Icons.Filled.LocalFlorist, null, Modifier.size(11.dp), Color.Black)
            Text("MACRO", color = Color.Black, fontSize = 9.5.sp, fontWeight = FontWeight.Black)
        }
        if (vm.mode == CaptureMode.NIGHT) {
            val sec by s.nightSeconds.collectAsStateWithLifecycle()
            Duration("Night duration", "${sec}s", { Icon(Icons.Filled.Bedtime, null, Modifier.size(11.dp), Color.Black) }) {
                vm.sounds.tick()
                s.cycleNightDuration()
            }
        }
        if (vm.mode == CaptureMode.LONG_EXP && !capturing) {
            val sec by s.longExpSeconds.collectAsStateWithLifecycle()
            Duration("Exposure duration", if (sec == 0) "BULB" else "${sec}s", { Icon(Icons.Filled.Timer, null, Modifier.size(11.dp), Color.Black) }) {
                vm.sounds.tick()
                s.cycleLongExpDuration()
            }
        }
        if (vm.timerOn) TimerTag(vm)
        val first by vm.engine.firstExposure.collectAsStateWithLifecycle()
        if (vm.mode == CaptureMode.DOUBLE_EXP && first != null) {
            Tag(XPanTheme.orange, Modifier.semantics { contentDescription = "Discard the first exposure" }, { vm.engine.clearDoubleExposure() }) {
                Text("2× SHOT 2", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Icon(Icons.Filled.Cancel, null, Modifier.size(12.dp), Color.White)
            }
        }
    }
    val auto by s.autoFrame.collectAsStateWithLifecycle()
    val frame by s.frameStyle.collectAsStateWithLifecycle()
    if (auto && frame != FrameStyle.NONE && !vm.isVideo) Tag(white(0.16f), Modifier.semantics { contentDescription = "Frame: ${frame.displayName}" }, { vm.open(CameraViewModel.Page.FRAMES) }) {
        Text(frame.shortTag, color = Color.White, fontSize = 9.5.sp, fontWeight = FontWeight.Bold)
    }
}

/** On its own, because it changes twenty times a second. */
@Composable
private fun TimerTag(vm: CameraViewModel) = Tag(XPanTheme.introRed.copy(alpha = 0.88f)) {
    Text(String.format(Locale.US, "%.2fs", vm.timerLeft ?: vm.timerSeconds), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
}

@Composable
private fun Duration(label: String, text: String, icon: @Composable () -> Unit, onClick: () -> Unit) =
    Tag(XPanTheme.amber, Modifier.semantics { contentDescription = "$label: $text" }, onClick) {
        icon()
        Text(text, color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }

@Composable
private fun Tag(color: Color, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) = Row(
    modifier.clip(CircleShape).background(color).then(if (onClick != null) Modifier.tap(onClick = onClick) else Modifier).height(21.dp).padding(horizontal = 9.dp),
    Arrangement.spacedBy(4.dp), Alignment.CenterVertically, content
)
