package com.auri.camera.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.auri.camera.model.ExifMetadata
import com.auri.camera.ui.camera.CameraScreen
import com.auri.camera.ui.camera.CameraViewModel
import com.auri.camera.ui.camera.CameraViewModel.Page
import com.auri.camera.ui.camera.PresetDialog
import com.auri.camera.ui.common.AuriTheme
import com.auri.camera.ui.common.Message
import com.auri.camera.ui.filters.FilterLibraryScreen
import com.auri.camera.ui.filters.rememberCubeImport
import com.auri.camera.ui.intro.IntroScreen
import com.auri.camera.ui.lab.LabRoot
import com.auri.camera.ui.lab.LabViewModel
import com.auri.camera.ui.settings.FramePickerScreen
import com.auri.camera.ui.settings.SettingsScreen
import com.auri.camera.ui.settings.UpdatePage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Intro, camera and the pages over it. Only what is visible is composed, so a covered viewfinder costs nothing. */
@Composable
fun AuriApp(vm: CameraViewModel) = AuriTheme(vm.sounds) {
    val introSeen by vm.settings.hasCompletedIntro.collectAsStateWithLifecycle()
    val introDone = introSeen || vm.isLocked
    val page = vm.page
    val context = LocalContext.current

    LifecycleStartEffect(Unit) {
        vm.sounds.start()
        onStopOrDispose {
            vm.stopTimer()
            vm.sounds.stop()
        }
    }
    // The Lab needs the memory and the GPU more than a viewfinder nobody sees
    val cameraWanted = introDone && page != Page.LAB
    // The question comes before the intro, so that the camera can use its time
    var permissionSettled by remember {
        mutableStateOf(introDone || context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionSettled = true }
    LaunchedEffect(Unit) {
        if (permissionSettled) return@LaunchedEffect
        vm.askedForCamera = true
        permission.launch(Manifest.permission.CAMERA)
    }
    val introPlays = !introDone && permissionSettled
    LifecycleStartEffect(cameraWanted, introPlays) {
        if (cameraWanted) vm.startCamera() else if (introPlays) vm.useIntroTime()
        onStopOrDispose {
            val leaving = !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            // From the intro to the viewfinder the camera simply goes on
            if (cameraWanted || introPlays && leaving) vm.stopCamera(leaving)
        }
    }

    val fullScreen = !introDone || page == null
    val capturing by remember { vm.engine.capture.map { it.isCapturing }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    val view = LocalView.current
    LaunchedEffect(fullScreen) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        val bars = WindowCompat.getInsetsController(window, view)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullScreen) bars.hide(WindowInsetsCompat.Type.statusBars()) else bars.show(WindowInsetsCompat.Type.statusBars())
    }
    // A long exposure must not end because the screen goes dark
    val filming by remember { vm.engine.video.map { it.isRecording }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    LaunchedEffect(capturing || filming, vm.timerLeft != null) { view.keepScreenOn = capturing || filming || vm.timerLeft != null }

    val import = rememberCubeImport(vm.catalog) { entry, text ->
        if (entry != null) vm.settings.setFilterKey(entry.key)
        vm.show(text)
        vm.importResult = text
    }
    AnimatedContent(
        if (!introDone) null else page?.name ?: "CAMERA", Modifier.fillMaxSize().background(Color.Black),
        { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) }, label = "page"
    ) { shown ->
        when (shown) {
            null -> if (permissionSettled) IntroScreen(vm.sounds, vm::introSeen)
            "CAMERA" -> CameraScreen(vm)
            Page.SETTINGS.name -> SettingsScreen(
                vm.settings, vm.library, vm.engine::hardwareReport, { vm.open(Page.FRAMES) },
                vm::replayIntro, vm::closePage, vm.update, vm::reportProblem, vm.updateStatus, vm::checkNow,
                vm.engine.fullResTest.collectAsStateWithLifecycle().value, vm.engine::testFullRes, { vm.open(Page.UPDATE) }
            )
            Page.UPDATE.name -> UpdatePage(vm.update, vm.updateStatus, vm::checkNow) { vm.open(Page.SETTINGS) }
            Page.FRAMES.name -> {
                val last by vm.engine.lastPhoto.collectAsStateWithLifecycle()
                FramePickerScreen(vm.settings, last?.picture, last?.exif ?: ExifMetadata(), vm::closePage)
            }
            Page.LOOKS.name -> FilterLibraryScreen(
                vm.settings, vm.catalog, import, { vm.presetName = "${vm.catalog.byKey(vm.settings.filterKey.value).name} Recipe" }, onClose = vm::closePage
            )
            else -> {
                val lab: LabViewModel = viewModel()
                // A camera intent closes the Lab from outside
                DisposableEffect(Unit) { onDispose { if (vm.page != Page.LAB) lab.close() } }
                LabRoot(remember { vm.session() }, lab, vm::closePage)
            }
        }
    }
    PresetDialog(vm)
    ReportDialog(vm)
    // The toast belongs to the camera screen
    if (page != null) Message("Import .cube LUT", vm.importResult) { vm.importResult = null } else vm.importResult = null
}
