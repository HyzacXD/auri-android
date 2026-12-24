package com.auri.camera.ui.camera

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.tap
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Viewfinder, bars, dock and sheets. */
@Composable
fun CameraScreen(vm: CameraViewModel) {
    val density = LocalDensity.current
    // Fixed type sizes, as on iOS: larger text would push the shutter off small screens
    CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) { Screen(vm) }
}

@Composable
private fun Screen(vm: CameraViewModel) = BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), Alignment.TopCenter) {
    val ask = rememberCameraPermission(vm)
    val chosen by vm.settings.body.collectAsStateWithLifecycle()
    val film by vm.videoSettings.params.collectAsStateWithLifecycle()
    AskForMicrophone(vm)
    val cutout = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
    val bottom = maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(), 10.dp)
    val top = maxOf(cutout, 12.dp) + 4.dp
    val stage = maxOf(180.dp, maxHeight - top - 52.dp - DOCK_HEIGHT - bottom)
    val (w, h) = if (vm.isVideo) ScreenRules.viewfinder(film.shape, maxWidth.value, stage.value) else ScreenRules.viewfinder(chosen, maxWidth.value, stage.value)
    val full = maxWidth
    val screen = maxHeight
    val toured by vm.settings.hasCompletedTour.collectAsStateWithLifecycle()
    val running by remember { vm.engine.status.map { it.isRunning }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    val touring = !toured && !vm.isLocked && running && vm.isPhoto
    TourProgress(vm, touring)
    TourLeavesLookMenu(vm)

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.padding(top = top).height(52.dp), Alignment.BottomCenter) { CameraTopBar(vm, narrow = full < 380.dp) }
        Box(Modifier.fillMaxWidth().height(stage), Alignment.Center) {
            Viewfinder(vm, w.dp, h.dp, ask)
            // Above the viewfinder where there is room, else inside it, never across its edge
            val gap = (stage - h.dp) / 2
            StatusStrip(vm, Modifier.align(Alignment.TopCenter).then(if (vm.isVideo) Modifier.width(w.dp) else Modifier).padding(top = if (gap >= 40.dp) 8.dp else gap + 8.dp))
            TourCard(vm, touring && vm.sheet == null && !vm.dialOpen, Modifier.align(Alignment.BottomCenter).padding(bottom = maxOf(gap, 0.dp)))
        }
        Dock(vm, full, bottom)
    }

    AnimatedVisibility(
        vm.dialOpen, Modifier.align(Alignment.BottomCenter).padding(bottom = DOCK_BELOW_LENSES + bottom),
        fadeIn(tween(180)) + scaleIn(spring(0.82f, Spring.StiffnessMedium), 0.9f, TransformOrigin(0.5f, 1f)),
        fadeOut(tween(180)) + scaleOut(tween(180), 0.9f, TransformOrigin(0.5f, 1f))
    ) { ZoomDial(vm) }

    // The aperture sheet does not darken: the viewfinder above it shows the effect. In the tour no sheet does
    val sheet = vm.sheet
    if (sheet != null) Box(Modifier.fillMaxSize().tap(onClick = vm::closeSheet).background(if (sheet == CameraViewModel.Sheet.APERTURE || sheet == CameraViewModel.Sheet.VIDEO || vm.tour != null) Color.Transparent else Color.Black.copy(alpha = 0.45f)))
    for (s in CameraViewModel.Sheet.entries) AnimatedVisibility(
        sheet == s, Modifier.align(Alignment.BottomCenter), slideInVertically(spring(0.85f, Spring.StiffnessMediumLow)) { it }, slideOutVertically(tween(200)) { it }
    ) { CameraSheet(vm, s, screen) }

    // Above an open sheet, which covers the lower half
    TourCard(vm, touring && sheet != null, Modifier.padding(top = top + 44.dp))

    val toast = vm.toast
    var lastToast by remember { mutableStateOf("") }
    if (toast != null) lastToast = toast
    AnimatedVisibility(toast != null, Modifier.padding(top = top + 94.dp, start = 16.dp, end = 16.dp), fadeIn(initialAlpha = 0.02f), fadeOut()) {
        Text(
            lastToast,
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }.clip(RoundedCornerShape(20.dp)).then(vm.toastAction?.let { Modifier.tap(onClick = it) } ?: Modifier).background(Color(0.14f, 0.14f, 0.14f, 0.94f), RoundedCornerShape(20.dp))
                .border(1.dp, XPanTheme.orange.copy(alpha = 0.5f), RoundedCornerShape(20.dp)).padding(horizontal = 16.dp, vertical = 9.dp),
            Color.White, 12.5.sp, fontWeight = FontWeight.SemiBold
        )
    }
    BackHandler(vm.sheet != null || vm.dialOpen) { if (vm.sheet != null) vm.closeSheet() else vm.closeDial() }
}

/** Asks once by itself. After a final "no" only the system settings can change it, so the button leads there. */
@Composable
private fun rememberCameraPermission(vm: CameraViewModel): () -> Unit {
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) vm.engine.start() }
    val granted = context.checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
    LaunchedEffect(Unit) {
        if (!granted && !asked && !vm.askedForCamera) {
            asked = true
            launcher.launch(Manifest.permission.CAMERA)
        }
    }
    return {
        val activity = context as? android.app.Activity
        if (activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true) launcher.launch(Manifest.permission.CAMERA)
        else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
    }
}

/** Once in every start of the app, when the video mode begins. Without it videos have no sound. */
@Composable
private fun AskForMicrophone(vm: CameraViewModel) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(vm.isVideo) {
        if (!vm.isVideo || vm.isLocked || vm.askedForSound) return@LaunchedEffect
        vm.askedForSound = true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) launcher.launch(Manifest.permission.RECORD_AUDIO)
    }
}

@Composable
internal fun PresetDialog(vm: CameraViewModel) {
    val offered = vm.presetName ?: return
    var name by remember(offered) { mutableStateOf(offered) }
    AlertDialog(
        { vm.presetName = null }, { TextButton({ vm.savePreset(name) }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton({ vm.presetName = null }) { Text("Cancel") } }, title = { Text("Save Custom Filter") },
        text = {
            Column {
                Text("Saves current filter, Leica style, 2D Palette, and Pro color adjustments.", Modifier.padding(bottom = 12.dp))
                OutlinedTextField(name, { name = it }, label = { Text("Filter name") }, singleLine = true)
            }
        }
    )
}
