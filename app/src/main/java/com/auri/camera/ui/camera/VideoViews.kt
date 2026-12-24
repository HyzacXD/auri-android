package com.auri.camera.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.ApertureRuler
import com.auri.camera.ui.common.LabeledSlider
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.video.Steadiness
import com.auri.camera.video.VideoCodec
import com.auri.camera.video.VideoCurve
import com.auri.camera.video.VideoDenoise
import com.auri.camera.video.VideoEncoder
import com.auri.camera.video.VideoPlan
import com.auri.camera.video.VideoSize
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal val recordRed = Color(0.93f, 0.16f, 0.14f)

/** Subject, time, sound level, pause and photo, on top of the viewfinder. */
@Composable
internal fun BoxScope.VideoOverlay(vm: CameraViewModel) {
    val recording by remember { vm.engine.video.map { it.isRecording }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.video.value.isRecording)
    SubjectFrame(vm)
    // Above the photo button while recording
    BlurButton(vm, Modifier.align(Alignment.BottomEnd).padding(bottom = if (recording) 56.dp else 0.dp))
    if (!recording) return
    val v by vm.engine.video.collectAsStateWithLifecycle()
    Row(
        Modifier.align(Alignment.TopCenter).padding(top = 38.dp).background(if (v.isPaused) Color.Black.copy(alpha = 0.7f) else recordRed.copy(alpha = 0.86f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        Arrangement.spacedBy(7.dp), Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).background(if (v.isPaused) XPanTheme.amber else Color.White, CircleShape))
        Text(
            ScreenRules.clock(v.seconds), Modifier.semantics { contentDescription = if (v.isPaused) "Recording paused" else "Recording" }, Color.White, 13.sp,
            fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1
        )
        if (v.hasSound) SoundLevel(v.sound) else Icon(Icons.Filled.MicOff, "No sound", Modifier.size(13.dp), Color.White)
    }
    RoundAction(if (v.isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause, if (v.isPaused) "Go on" else "Pause", Modifier.align(Alignment.BottomStart), vm.engine::pauseRecording)
    RoundAction(Icons.Filled.PhotoCamera, "Take a photo", Modifier.align(Alignment.BottomEnd), vm.engine::photoFromVideo)
}

/** Opens the f-stops; looks and blur rest in log. */
@Composable
private fun BlurButton(vm: CameraViewModel, modifier: Modifier) {
    val p by vm.videoSettings.params.collectAsStateWithLifecycle()
    if (p.curve != VideoCurve.STANDARD) return
    val a = p.aperture
    Box(
        modifier.semantics(mergeDescendants = true) {
            contentDescription = "Background blur"
            stateDescription = if (a.enabled) a.fLabel else "Off"
        }.size(64.dp).tap { vm.toggle(CameraViewModel.Sheet.APERTURE) }, Alignment.Center
    ) {
        Box(Modifier.size(42.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape).border(1.dp, if (a.enabled) XPanTheme.amber else white(0.3f), CircleShape), Alignment.Center) {
            Text(if (a.enabled) a.fLabel else "ƒ", color = if (a.enabled) XPanTheme.amber else Color.White, fontSize = if (a.enabled) 12.sp else 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) = Box(modifier.size(64.dp).tap(onClick = onClick), Alignment.Center) {
    Icon(icon, label, Modifier.size(42.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape).border(1.dp, white(0.3f), CircleShape).padding(10.dp), Color.White)
}

@Composable
private fun SoundLevel(level: Float) = Canvas(Modifier.size(34.dp, 8.dp)) {
    val bars = 8
    val step = size.width / bars
    for (i in 0 until bars) {
        val on = level * bars > i
        val x = step * (i + 0.5f)
        drawLine(if (!on) white(0.28f) else if (i >= bars - 1) XPanTheme.amber else Color.White, Offset(x, 0f), Offset(x, size.height), step * 0.55f)
    }
}

/** Four corners around what the focus follows. */
@Composable
private fun SubjectFrame(vm: CameraViewModel) {
    val s by remember { vm.engine.video.map { it.subject }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
    val subject = s ?: return
    val color = if (!subject.isSure) white(0.45f) else if (subject.chosen) XPanTheme.amber else white(0.85f)
    Canvas(Modifier.fillMaxSize()) {
        val b = subject.box
        val left = (b.x - b.width / 2).coerceIn(0f, 1f) * size.width
        val right = (b.x + b.width / 2).coerceIn(0f, 1f) * size.width
        val top = (b.y - b.height / 2).coerceIn(0f, 1f) * size.height
        val bottom = (b.y + b.height / 2).coerceIn(0f, 1f) * size.height
        val l = min(min(right - left, bottom - top) * 0.28f, 18.dp.toPx())
        for ((x, dx) in listOf(left to l, right to -l)) for ((y, dy) in listOf(top to l, bottom to -l)) {
            drawLine(color, Offset(x, y), Offset(x + dx, y), 2.dp.toPx(), StrokeCap.Round)
            drawLine(color, Offset(x, y), Offset(x, y + dy), 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

/** Size, colour, stabilisation, noise and portrait. What would restart the camera rests during a recording. */
@Composable
internal fun VideoSheet(vm: CameraViewModel, height: Dp, modifier: Modifier) =
    Panel(listOf(Color(0.067f, 0.067f, 0.075f, 0.98f), Color(0.067f, 0.067f, 0.075f, 0.98f)), vm, modifier) {
        val p by vm.videoSettings.params.collectAsStateWithLifecycle()
        val v by remember { vm.engine.video.map { it.copy(seconds = 0.0, sound = 0f, subject = null) }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.engine.video.value)
        val set = vm.videoSettings::set
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text("Video", Modifier.weight(1f).semantics { heading() }, Color.White, 15.sp, fontWeight = FontWeight.Bold)
            CloseButton(vm)
        }
        Column(Modifier.heightIn(max = height).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            val plan = v.plan
            if (!v.isRecording) {
                val sizes = v.offer.sizes.keys.toList()
                if (sizes.isNotEmpty()) Choices("Size", sizes.map { it.label }, sizes.indexOf(plan?.size ?: p.size).coerceAtLeast(0)) { set(p.copy(size = sizes[it])) }
                val rates = v.offer.sizes[plan?.size].orEmpty().ifEmpty { listOf(30) }
                Choices("Frames per Second", rates.map { "$it" }, rates.indexOf(plan?.fps ?: p.fps).coerceAtLeast(0)) { set(p.copy(fps = rates[it])) }
                // HLG needs ten bits from the camera to the file
                val curves = VideoCurve.entries.filter { it != VideoCurve.HLG || v.offer.hlg && com.auri.camera.video.VideoEncoder.encodes10 }
                val curve = plan?.curve ?: p.curve
                Choices("Colour", curves.map { it.label }, curves.indexOf(curve).coerceAtLeast(0)) { set(p.copy(curve = curves[it])) }
                Note(
                    if (curve == VideoCurve.STANDARD) "Your look and all colour settings are part of the video."
                    else "${curve.note.trimEnd('.')}. Looks rest.${if (plan != null) if (plan.tenBit) " 10-bit HEVC." else " 8-bit: this phone offers no more, grade gently." else ""}"
                )
            }
            if ((plan?.curve ?: p.curve) != VideoCurve.STANDARD) Switch("Show with normal contrast", "Only on the screen", p.viewAssist) { set(p.copy(viewAssist = it)) }
            if (!v.isRecording) {
                Choices("Stabilisation", Steadiness.entries.map { it.label }, p.steadiness.ordinal) { set(p.copy(steadiness = Steadiness.entries[it])) }
                Note(p.steadiness.note + if (p.steadiness == Steadiness.OPTICAL && !v.offer.optical) ". This lens has none." else ".")
            }
            Choices("Noise Reduction", VideoDenoise.entries.map { it.label }, p.denoise.ordinal) { set(p.copy(denoise = VideoDenoise.entries[it])) }
            Switch("Focus tracking", "Follows faces, or what you tap", p.tracking) { set(p.copy(tracking = it)) }
            if (!v.isRecording) {
                Switch("Wind filter", "Cuts low rumble from the sound", p.lowCut) { set(p.copy(lowCut = it)) }
                if (plan?.tenBit != true) Choices("Format", VideoCodec.entries.map { it.label }, (plan?.codec ?: p.codec).ordinal) { set(p.copy(codec = VideoCodec.entries[it])) }
            }
            if (!v.isRecording && plan != null) {
                val size = plan.size ?: VideoSize.HD
                val bits = { q: Double -> VideoEncoder.bits(plan, size.long, size.short, q) }
                LabeledSlider("Bitrate", p.bitrate, VideoPlan.BITRATES, { "${(bits(it) / 1e6).roundToInt()} Mb" }) { q -> set(p.copy(bitrate = if (abs(q - 1) < 0.06) 1.0 else q)) }
                Note("${if (p.bitrate == 1.0) "Recommended. " else ""}Megabits a second. Ten minutes take about ${String.format(Locale.US, "%.1f", bits(p.bitrate) * 600.0 / 8e9)} GB.")
            }
            HorizontalDivider(color = white(0.14f))
            Heading("PORTRAIT")
            if ((plan?.curve ?: p.curve) != VideoCurve.STANDARD) Note("Portrait works with Standard colour.")
            else {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Text("Background Blur", Modifier.weight(1f), Color.White, 12.sp, fontWeight = FontWeight.SemiBold)
                    if (p.aperture.enabled) Choice("Turn off", false) { set(p.copy(aperture = p.aperture.copy(enabled = false))) }
                    Text(if (p.aperture.enabled) p.aperture.fLabel else "Off", color = if (p.aperture.enabled) XPanTheme.amber else white(0.5f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                ApertureRuler(p.aperture.fStop, Modifier.alpha(if (p.aperture.enabled) 1f else 0.6f)) { set(p.copy(aperture = p.aperture.copy(fStop = it, enabled = true))) }
                Note("Slide for more or less. Shapes are behind the ƒ button on the picture. Needs a fast phone.")
                val signed = { x: Double -> String.format(Locale.US, "%+.0f", x * 100) }
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Text("Skin and Surroundings", Modifier.weight(1f), Color.White, 12.sp, fontWeight = FontWeight.SemiBold)
                    if (p.grades) Choice("Reset", false) { set(p.withoutGrades()) }
                }
                LabeledSlider("Natural Skin", p.skinProtect, 0.0..1.0, { "${(it * 100).toInt()}%" }) { set(p.copy(skinProtect = it)) }
                LabeledSlider("Skin Warmth", p.skinWarmth, -1.0..1.0, signed) { set(p.copy(skinWarmth = it)) }
                LabeledSlider("Skin Light", p.skinLight, -1.0..1.0, signed) { set(p.copy(skinLight = it)) }
                LabeledSlider("Surroundings Light", p.surroundingsLight, -1.0..1.0, signed) { set(p.copy(surroundingsLight = it)) }
                LabeledSlider("Surroundings Colour", p.surroundingsColour, -1.0..1.0, signed) { set(p.copy(surroundingsColour = it)) }
            }
        }
    }

@Composable
private fun Note(text: String) = Text(text, color = white(0.5f), fontSize = 11.sp, lineHeight = 14.sp)

@Composable
private fun Switch(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
        Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, color = white(0.5f), fontSize = 10.5.sp, lineHeight = 13.sp)
    }
    Choice(if (on) "On" else "Off", on) { onChange(!on) }
}
