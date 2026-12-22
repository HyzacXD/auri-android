package com.auri.camera.ui.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.Pill
import com.auri.camera.ui.common.animationsOff
import com.auri.camera.ui.common.outfit
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

/** The hands-on tour after the intro. Every step ends when it was done, not when it was read. [part]: which of the four bars. */
enum class TourStep(val part: Int, val title: String, val text: String) {
    FOCUS(0, "Hold to keep focus", "Press and hold what matters in the picture."),
    APERTURE(1, "Melt the background", "Tap ƒ below, then slide the scale."),
    LOOK(2, "Give it a look", "Tap the name beside the shutter."),
    /** These four are done inside the look menu. */
    LOOK_PICK(2, "Pick one you like", "Swipe through the cards and tap. The picture changes right away."),
    LOOK_MOOD(2, "Set the mood", "Drag the dot: up is brighter, right is more colourful."),
    LOOK_STRENGTH(2, "Too much?", "Slide Strength down for a lighter touch."),
    LOOK_LIBRARY(2, "Want more?", "All Looks has over 250. Tap ★ on a favourite there and it joins these cards."),
    SHUTTER(3, "Now take one", "The big orange button."),
    DONE(3, "That's all you need", "Auri checks GitHub for new versions when it opens. You can turn that off in Settings.");

    val isInLookMenu get() = this in LOOK_PICK..LOOK_LIBRARY
}

/** Waits until the current step was done. */
@Composable
internal fun TourProgress(vm: CameraViewModel, ready: Boolean) {
    val step = vm.tour
    LaunchedEffect(ready, step) {
        if (!ready) return@LaunchedEffect
        when (step) {
            null -> vm.beginTour()
            TourStep.FOCUS -> {
                vm.engine.focusUi.first { it.isLocked }
                delay(1_100)
                vm.tourGoesOn(step)
            }
            TourStep.APERTURE -> {
                val old = vm.aperture.params.value
                // A moment to look at it after the last change
                vm.aperture.params.collectLatest {
                    if (!it.enabled || old.enabled && it.fStop == old.fStop && it.style == old.style) return@collectLatest
                    delay(2_400)
                    vm.closeSheet()
                    vm.tourGoesOn(step)
                }
            }
            TourStep.LOOK -> {
                snapshotFlow { vm.sheet }.first { it == CameraViewModel.Sheet.FILTER }
                delay(500)
                vm.tourGoesOn(step)
            }
            // A moment to look at it after the last change
            TourStep.LOOK_PICK -> vm.settings.filterKey.drop(1).collectLatest {
                delay(1_800)
                // Strength does nothing without a look
                if (it != "original") vm.tourGoesOn(step)
            }
            TourStep.LOOK_MOOD -> snapshotFlow { vm.palette }.drop(1).collectLatest {
                delay(1_600)
                vm.tourGoesOn(step)
            }
            TourStep.LOOK_STRENGTH -> vm.settings.filterStrength.drop(1).collectLatest {
                delay(1_600)
                vm.tourGoesOn(step)
            }
            TourStep.LOOK_LIBRARY -> Unit  // Next, or the library itself
            TourStep.SHUTTER -> {
                snapshotFlow { vm.shutterPressed }.first { it }
                delay(1_600)
                vm.tourGoesOn(step)
            }
            TourStep.DONE -> Unit
        }
    }
}

/** Whoever closes the look menu early has seen enough of it. */
@Composable
internal fun TourLeavesLookMenu(vm: CameraViewModel) = LaunchedEffect(vm.sheet) {
    if (vm.sheet != CameraViewModel.Sheet.FILTER) vm.tourLeftLookMenu()
}

@Composable
internal fun TourCard(vm: CameraViewModel, visible: Boolean, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf(TourStep.FOCUS) }
    vm.tour?.let { last = it }
    // Not from 0: what is fully transparent once stays hidden from screen readers
    AnimatedVisibility(visible && vm.tour != null, modifier, fadeIn(tween(260), 0.02f), fadeOut(tween(200))) {
        val shape = RoundedCornerShape(20.dp)
        Column(
            Modifier.padding(12.dp).widthIn(max = 420.dp).fillMaxWidth().clip(shape).background(Color(0.03f, 0.03f, 0.035f, 0.94f))
                .border(1.dp, white(0.10f), shape).padding(start = 18.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
            Arrangement.spacedBy(3.dp)
        ) {
            Row(Modifier.heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
                    for (part in 0..TourStep.DONE.part) Box(Modifier.size(20.dp, 3.dp).background(if (part <= last.part) XPanTheme.orange else white(0.2f), CircleShape))
                }
                if (last != TourStep.DONE) Text(
                    "Skip", Modifier.clip(CircleShape).tap { vm.skipTour() }.padding(horizontal = 14.dp, vertical = 8.dp), white(0.65f), 14.sp, fontFamily = outfit()
                )
                if (last.isInLookMenu) Text(
                    "Next", Modifier.clip(CircleShape).tap { vm.tourNext() }.padding(horizontal = 14.dp, vertical = 8.dp), XPanTheme.orange, 14.sp,
                    fontFamily = outfit(), fontWeight = FontWeight.Medium
                )
            }
            Column(Modifier.padding(end = 10.dp), Arrangement.spacedBy(3.dp)) {
                Text(last.title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White, fontSize = 21.sp, fontFamily = outfit(), fontWeight = FontWeight.Medium)
                val inside = last == TourStep.APERTURE && vm.sheet == CameraViewModel.Sheet.APERTURE
                Text(if (inside) "Slide the scale. Lower numbers blur more." else last.text, color = white(0.72f), fontSize = 14.5.sp, fontFamily = outfit(), lineHeight = 19.sp)
            }
            if (last == TourStep.DONE) Pill("Start shooting", true, Modifier.padding(top = 9.dp), size = 14.sp, horizontal = 20.dp, vertical = 11.dp) { vm.endTour() }
        }
    }
}

/** A ring that leaves the control the tour talks about; without animations it stays around it. */
internal fun Modifier.beacon(on: Boolean, corner: Dp): Modifier = if (!on) this else composed {
    val context = LocalContext.current
    val t by if (remember { animationsOff(context) }) remember { mutableFloatStateOf(0.25f) }
    else rememberInfiniteTransition(label = "beacon").animateFloat(0f, 1f, infiniteRepeatable(tween(1_500, easing = LinearEasing), RepeatMode.Restart), label = "beacon")
    drawWithContent {
        drawContent()
        val out = 1.dp.toPx() + 9.dp.toPx() * t * (2 - t)
        drawRoundRect(
            XPanTheme.orange.copy(alpha = 0.95f * (1 - t)), Offset(-out, -out), Size(size.width + 2 * out, size.height + 2 * out),
            CornerRadius(corner.toPx() + out), Stroke(2.2.dp.toPx())
        )
    }
}
