package com.auri.camera.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterNone
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.ApertureControls
import com.auri.camera.ui.common.AuriSlider
import com.auri.camera.ui.common.LabeledSlider
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.PalettePad
import com.auri.camera.ui.common.Pill
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.ui.filters.accent
import com.auri.camera.ui.filters.badge
import com.auri.camera.ui.filters.subtitle
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun CameraSheet(vm: CameraViewModel, sheet: CameraViewModel.Sheet, screen: Dp, modifier: Modifier = Modifier) = when (sheet) {
    CameraViewModel.Sheet.FILTER -> FilterSheet(vm, modifier)
    CameraViewModel.Sheet.PRO -> ProSheet(vm, maxOf(120.dp, screen * 0.58f - 112.dp), modifier)
    CameraViewModel.Sheet.MORE -> MoreSheet(vm, modifier)
    CameraViewModel.Sheet.VIDEO -> VideoSheet(vm, maxOf(120.dp, screen * 0.5f - 60.dp), modifier)
    CameraViewModel.Sheet.APERTURE -> Panel(listOf(Color(0.07f, 0.07f, 0.085f, 0.97f), Color(0.07f, 0.07f, 0.085f, 0.97f)), vm, modifier) {
        val p by vm.aperture.params.collectAsStateWithLifecycle()
        val film by vm.videoSettings.params.collectAsStateWithLifecycle()
        val depth by vm.aperture.depthState.collectAsStateWithLifecycle()
        if (vm.isVideo) ApertureControls(film.aperture, depth, onClose = vm::closeSheet) { a -> vm.videoSettings.set(film.copy(aperture = a)) }
        else ApertureControls(p, depth, onClose = vm::closeSheet, onChange = vm.aperture::set)
    }
}

/** Rounded sheet with a handle; dragging it down closes it. */
@Composable
internal fun Panel(colors: List<Color>, vm: CameraViewModel, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    Column(
        modifier.widthIn(max = 560.dp).fillMaxWidth().clip(shape).background(Brush.verticalGradient(colors)).border(1.dp, white(0.1f), shape)
            // Taps between the controls must not reach the viewfinder
            .pointerInput(vm) {
                var down = 0f
                detectVerticalDragGestures(onDragStart = { down = 0f }, onDragEnd = { if (down > 60 * density) vm.closeSheet() }) { _, by -> down += by }
            }
            .tap(enabled = true) {}.semantics { contentDescription = "" }
            .navigationBarsPadding().padding(bottom = 16.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally
    ) {
        Box(Modifier.padding(top = 8.dp).size(40.dp, 4.dp).background(white(0.28f), CircleShape))
        content()
    }
}

@Composable
internal fun CloseButton(vm: CameraViewModel) =
    Icon(Icons.Filled.Close, "Close", Modifier.size(28.dp).clip(CircleShape).background(white(0.13f)).tap(onClick = vm::closeSheet).padding(7.dp), Color.White)

// --- looks

@Composable
private fun FilterSheet(vm: CameraViewModel, modifier: Modifier) =
    Panel(listOf(Color(0.10f, 0.10f, 0.12f, 0.97f), Color(0.06f, 0.06f, 0.07f, 0.99f)), vm, modifier) {
        val s = vm.settings
        val key by s.filterKey.collectAsStateWithLifecycle()
        val pinned by s.pinnedFavorites.collectAsStateWithLifecycle()
        val version by vm.catalog.version.collectAsStateWithLifecycle()
        val strength by s.filterStrength.collectAsStateWithLifecycle()
        val active = remember(key, version) { vm.catalog.byKey(key) }
        val top = remember(pinned, version) { vm.catalog.top5Entries(pinned) }
        val feedback = LocalUiFeedback.current
        val choose = { k: String ->
            feedback.tick()
            s.setFilterKey(k)
        }
        val browse = {
            feedback.tick()
            vm.open(CameraViewModel.Page.LOOKS)
        }
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(active.name, Modifier.weight(1f, false), Color.White, 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    active.badge()?.let {
                        Text(
                            it, Modifier.background(if (active.isLunaAi) XPanTheme.leicaRed else white(0.16f), CircleShape).padding(horizontal = 6.dp, vertical = 1.dp),
                            Color.White, 9.sp, fontWeight = FontWeight.Black, lineHeight = 13.sp, maxLines = 1
                        )
                    }
                }
                Text(active.subtitle(), color = white(0.55f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(
                Modifier.beacon(vm.tour == TourStep.LOOK_LIBRARY, 14.dp).clip(CircleShape).background(XPanTheme.orange).tap(onClick = browse).padding(horizontal = 11.dp, vertical = 6.dp),
                Arrangement.spacedBy(4.dp), Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.GridView, null, Modifier.size(12.dp), Color.White)
                Text("All Looks", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(13.dp), Color.White)
            }
            CloseButton(vm)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            LookCard("Original", "RAW", white(0.55f), key == "original") { choose("original") }
            // A look from the library that is not in the quick bar yet, with a star to put it there
            if (active.key != "original" && top.none { it.key == active.key }) LookCard(active.name, active.badge() ?: "ACTIVE", active.accent, true, {
                feedback.selection()
                s.togglePinFavorite(active.key)
                vm.show("Pinned ${active.name} to Top 5")
            }) {}
            for (e in top) Box(Modifier.beacon(vm.tour == TourStep.LOOK_PICK && e == top.first(), 13.dp)) { LookCard(e.name, e.badge() ?: e.cat.take(6).uppercase(), e.accent, key == e.key, pinned = true) { choose(e.key) } }
            Column(
                Modifier.size(72.dp, 64.dp).clip(RoundedCornerShape(13.dp)).background(white(0.06f)).border(1.dp, white(0.14f), RoundedCornerShape(13.dp))
                    .tap(onClick = browse), Arrangement.Center, Alignment.CenterHorizontally
            ) {
                Icon(Icons.Filled.AddCircle, null, Modifier.size(20.dp), XPanTheme.orange)
                Text(
                    "Browse\n${remember(version) { vm.catalog.all().size }}", color = white(0.75f), fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center, lineHeight = 13.sp
                )
            }
        }
        PalettePad(vm.palette, Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(92.dp).beacon(vm.tour == TourStep.LOOK_MOOD, 14.dp)) { vm.palette = it }
        LabeledSlider("STRENGTH", strength, 0.0..1.0, { "${(it * 100).roundToInt()}%" }, Modifier.padding(horizontal = 18.dp).beacon(vm.tour == TourStep.LOOK_STRENGTH, 14.dp)) { if (key != "original") s.setFilterStrength(it) }
    }

@Composable
private fun LookCard(title: String, tag: String, accent: Color, on: Boolean, onPin: (() -> Unit)? = null, pinned: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(13.dp)
    Column(
        Modifier.semantics { selected = on }.size(96.dp, 64.dp).clip(shape).background(if (on) XPanTheme.orange.copy(alpha = 0.2f) else white(0.07f))
            .border(if (on) 1.5.dp else 1.dp, if (on) XPanTheme.orange else white(0.12f), shape).tap(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        Row(Modifier.fillMaxWidth().height(12.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Box(Modifier.size(14.dp, 3.5.dp).background(accent, RoundedCornerShape(2.dp)))
            if (onPin != null) Icon(Icons.Filled.StarBorder, "Pin $title", Modifier.size(14.dp).tap(onClick = onPin), XPanTheme.amber)
            else if (pinned) Icon(Icons.Filled.Star, null, Modifier.size(10.dp), XPanTheme.amber.copy(alpha = 0.85f))
        }
        Spacer(Modifier.weight(1f))
        Text(
            title, color = Color.White, fontSize = 11.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 2, lineHeight = 12.sp,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            tag, color = if (on) XPanTheme.orange else white(0.45f), fontSize = 8.5.sp, fontWeight = FontWeight.Black, letterSpacing = 0.5.sp, maxLines = 1,
            lineHeight = 11.sp
        )
    }
}

// --- manual controls and colour

@Composable
private fun ProSheet(vm: CameraViewModel, height: Dp, modifier: Modifier) =
    Panel(listOf(Color(0.067f, 0.067f, 0.075f, 0.98f), Color(0.067f, 0.067f, 0.075f, 0.98f)), vm, modifier) {
        val status by vm.engine.status.collectAsStateWithLifecycle()
        val m = vm.manual
        val a = vm.adjust
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text("Pro Manual & Color", Modifier.weight(1f).semantics { heading() }, Color.White, 15.sp, fontWeight = FontWeight.Bold)
            Pill("Reset", false, offColor = XPanTheme.orange, horizontal = 12.dp, vertical = 5.dp, onClick = vm::resetPro)
            CloseButton(vm)
        }
        Text(
            "+ Save as Custom Filter",
            Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(CircleShape).background(XPanTheme.orange)
                .tap { vm.presetName = "${vm.catalog.byKey(vm.settings.filterKey.value).name} Custom" }.padding(vertical = 9.dp),
            Color.White, 12.5.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center
        )
        Column(Modifier.heightIn(max = height).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
            Heading("CAMERA EXPOSURE & OPTICS")
            LabeledSlider("EV", m.ev.toDouble(), -3.0..3.0, { String.format(Locale.US, "%+.1f", it) }) { vm.change(m.copy(ev = (it * 10).roundToInt() / 10f)) }
            if (status.canExposeManually) {
                Choices("Shutter", ManualCamParams.shutterSpeeds.map { it.label }, m.shutterIndex) { vm.change(m.copy(shutterIndex = it)) }
                Choices("ISO", ManualCamParams.isoSteps.map { it.label }, m.isoIndex) { vm.change(m.copy(isoIndex = it)) }
            } else Text("This camera sets shutter speed and ISO by itself.", color = white(0.5f), fontSize = 11.5.sp)
            Choices("White Balance", ManualCamParams.wbPresets.map { it.label }, m.wbPreset) { vm.change(m.copy(wbPreset = it)) }
            if (status.canFocusManually) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Choice("AF", m.manualFocus < 0) { vm.change(m.copy(manualFocus = -1f)) }
                AuriSlider(m.manualFocus.coerceAtLeast(0f).toDouble(), 0.0..1.0, "Manual focus", Modifier.weight(1f)) { vm.change(m.copy(manualFocus = it.toFloat())) }
                Text(
                    if (m.manualFocus < 0) "AUTO" else String.format(Locale.US, "MF %.2f", m.manualFocus), Modifier.widthIn(min = 54.dp), Color.White, 10.5.sp,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.End
                )
            }
            HorizontalDivider(color = white(0.14f))
            Heading("COLOR & FILM OPTICS")
            val signed = { v: Double -> String.format(Locale.US, "%+.0f", v) }
            val plain = { v: Double -> String.format(Locale.US, "%.0f", v) }
            LabeledSlider("Contrast", a.contrast, -100.0..100.0, signed) { vm.adjust = a.copy(contrast = it) }
            LabeledSlider("Temp", a.temperature, -100.0..100.0, signed) { vm.adjust = a.copy(temperature = it) }
            LabeledSlider("Tint", a.tint, -100.0..100.0, signed) { vm.adjust = a.copy(tint = it) }
            LabeledSlider("Saturation", a.saturation, -100.0..100.0, signed) { vm.adjust = a.copy(saturation = it) }
            LabeledSlider("Sharpness", a.sharpness, 0.0..100.0, plain) { vm.adjust = a.copy(sharpness = it) }
            LabeledSlider("Vignette +", a.vignetteBoost, 0.0..100.0, plain) { vm.adjust = a.copy(vignetteBoost = it) }
            LabeledSlider("Grain +", a.grainBoost, 0.0..100.0, plain) { vm.adjust = a.copy(grainBoost = it) }
            LabeledSlider("Halation +", a.halationBoost, 0.0..100.0, plain) { vm.adjust = a.copy(halationBoost = it) }
        }
    }

@Composable
internal fun Heading(text: String) =
    Text(text, Modifier.semantics { heading() }, XPanTheme.orange, 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)

@Composable
internal fun Choices(title: String, labels: List<String>, now: Int, onChoose: (Int) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
    Text("$title: ${labels[now]}", color = white(0.8f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) { labels.forEachIndexed { i, l -> Choice(l, i == now) { onChoose(i) } } }
}

@Composable
internal fun Choice(text: String, on: Boolean, onClick: () -> Unit) {
    val feedback = LocalUiFeedback.current
    Pill(text, on, size = 11.sp, horizontal = 10.dp, vertical = 5.dp) {
        feedback.tick()
        onClick()
    }
}

// --- more

@Composable
private fun MoreSheet(vm: CameraViewModel, modifier: Modifier) =
    Panel(listOf(Color(0.24f, 0.24f, 0.27f, 0.96f), Color(0.075f, 0.075f, 0.085f, 0.99f)), vm, modifier) {
        val s = vm.settings
        val algo by s.normalAlgo.collectAsStateWithLifecycle()
        val night by s.nightSeconds.collectAsStateWithLifecycle()
        val grid by s.showGrid.collectAsStateWithLifecycle()
        val third = Modifier.weight(1f)
        Row(Modifier.padding(horizontal = 14.dp)) {
            Disc("Engine", algo.shortTag, Icons.Filled.Memory, algo != NormalAlgo.HARDWARE_ISP, third, XPanTheme.amber, vm::nextEngine)
            Disc("Fast Mode", "Quick", Icons.Filled.Speed, vm.mode == CaptureMode.FAST, third) { vm.toggle(CaptureMode.FAST) }
            Disc("Double Exp", "2-Shot", Icons.Filled.FilterNone, vm.mode == CaptureMode.DOUBLE_EXP, third) { vm.toggle(CaptureMode.DOUBLE_EXP) }
        }
        Row(Modifier.padding(horizontal = 14.dp)) {
            Disc("Iro Night", "${night}s", Icons.Filled.NightsStay, vm.mode == CaptureMode.NIGHT, third) { vm.toggle(CaptureMode.NIGHT) }
            Disc("Self-Timer", if (vm.timerOn) "${vm.timerSeconds.toInt()}s" else "Lever", Icons.Filled.Timer, vm.timerOn, third, onClick = vm::toggleTimer)
            Disc("3×3 Grid", if (grid) "On" else "Off", Icons.Filled.GridOn, grid, third) { s.setShowGrid(!grid) }
        }
    }

@Composable
private fun Disc(title: String, detail: String, icon: ImageVector, on: Boolean, modifier: Modifier, accent: Color = XPanTheme.orange, onClick: () -> Unit) {
    val feedback = LocalUiFeedback.current
    Column(
        modifier.semantics(mergeDescendants = true) { selected = on }.tap {
            feedback.tick()
            onClick()
        }.padding(vertical = 6.dp),
        Arrangement.spacedBy(3.dp), Alignment.CenterHorizontally
    ) {
        Icon(
            icon, null, Modifier.size(52.dp).background(Color(0.165f, 0.165f, 0.18f), CircleShape).border(if (on) 2.dp else 1.dp, if (on) accent else white(0.12f), CircleShape)
                .padding(15.dp), if (on) accent else white(0.88f)
        )
        Text(title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, color = if (on) accent else white(0.5f), fontSize = 9.5.sp, lineHeight = 12.sp)
    }
}
