package com.auri.camera.ui.lab

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.outlined.FilterVintage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.auri.camera.library.AssetSource
import com.auri.camera.library.AuriAsset
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.Message
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.ui.library.BusyOverlay
import com.auri.camera.ui.library.LibraryScreen
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Editor and album over the camera (`AuriLabRootView`). [session]: a capture that is not in the library. */
@Composable
fun LabRoot(session: LabSource.Session?, model: LabViewModel = viewModel(), onDone: () -> Unit) {
    LaunchedEffect(Unit) { model.open(session) }
    val leave = {
        model.close()
        onDone()
    }
    when (val route = model.route) {
        LabViewModel.Route.Finishing -> {
            BackHandler(onBack = leave)
            Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
                BackToCamera(Modifier.align(Alignment.TopCenter), leave)
                Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = XPanTheme.orange)
                    Text("Finishing your photo…", color = Color.White, fontSize = 14.sp)
                }
            }
        }
        LabViewModel.Route.Library -> LibraryScreen(model.store, model.busy, model::openAsset, model::import, model::exportAll, leave)
        is LabViewModel.Route.Photo -> {
            val asset = (route.editor.source as? LabSource.Asset)?.asset
            val all by model.store.assets.collectAsStateWithLifecycle()
            val current = asset?.let { a -> all.find { it.id == a.id } }
            // Deleted or pruned while open
            LaunchedEffect(asset != null && current == null) { if (asset != null && current == null) model.showLibrary() }
            LabScreen(route.editor, current, model, leave)
        }
    }
    Message(if (model.route is LabViewModel.Route.Library) "Auri Library" else "Auri Lab", model.message) { model.message = null }
}

@Composable
private fun BackToCamera(modifier: Modifier, onClick: () -> Unit) =
    Icon(Icons.Filled.KeyboardArrowDown, "Back to camera", modifier.size(72.dp, 48.dp).tap(onClick = onClick).padding(8.dp), white(0.8f))

@Composable
internal fun LabScreen(editor: LabEditor, asset: AuriAsset?, model: LabViewModel, onDone: () -> Unit) {
    val feedback = LocalUiFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val done by rememberUpdatedState(onDone)
    val pull = remember(editor) { Animatable(0f) }
    var comparing by remember(editor) { mutableStateOf(false) }
    var stage by remember { mutableStateOf(Rect.Zero) }
    var info by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }
    BackHandler { onDone() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { editor.saveEverything() }

    BoxWithConstraints(
        // The gestures belong to the part that stands still, because the page moves with the finger
        Modifier.fillMaxSize().background(Color.Black).systemBarsPadding().pointerInput(editor) {
            stageGestures(
                stage = { stage },
                onTap = { p ->
                    val shown = pictureIn(stage, editor)
                    if (editor.tab == LabTab.APERTURE && shown != null && shown.contains(p)) {
                        feedback.light()
                        editor.setFocus((p.x - shown.left).toDouble() / shown.width, (p.y - shown.top).toDouble() / shown.height)
                    }
                },
                onCompare = { comparing = it },
                onPull = { scope.launch { pull.snapTo(it) } },
                onRelease = { leave -> if (leave) done() else scope.launch { pull.animateTo(0f, spring(0.85f, 430f)) } }
            )
        }
    ) {
        val panel = min(290f, maxHeight.value * 0.5f - 60).coerceAtLeast(120f).dp
        Column(Modifier.fillMaxSize().offset { IntOffset(0, pull.value.roundToInt()) }) {
            LabBar(editor, asset, model, onDone, { info = true }) { naming = "${model.catalog.byKey(editor.params.filterKey).name} Recipe" }
            Stage(editor, comparing, Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                if (pull.value == 0f) stage = it.boundsInParent()
            })
            Column(Modifier.fillMaxWidth().background(AuriColors.panel), Arrangement.spacedBy(10.dp)) {
                Row(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp), Arrangement.spacedBy(6.dp)) {
                    for (t in LabTab.entries) TabButton(t, editor.tab == t, Modifier.weight(1f)) { editor.open(t) }
                }
                Box(Modifier.fillMaxWidth().height(panel)) { LabPanel(editor, model.catalog) }
            }
        }
        model.busy?.let { BusyOverlay(it) }
    }
    if (info) InfoSheet(editor, asset) { info = false }
    naming?.let { name ->
        AlertDialog(
            { naming = null },
            {
                TextButton({
                    if (editor.saveRecipe(model.catalog, name)) {
                        naming = null
                        model.message = "Saved “${name.trim()}” to your filters."
                    }
                }, enabled = name.isNotBlank()) { Text("Save") }
            },
            dismissButton = { TextButton({ naming = null }) { Text("Cancel") } },
            title = { Text("Save Recipe") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Saves the look, strength, Leica style, palette and color adjustments as a reusable filter.")
                    OutlinedTextField(name, { naming = it }, singleLine = true, label = { Text("Recipe name") })
                }
            }
        )
    }
}

private const val MARGIN = 10f  // dp around the picture

/** Where the picture is inside the [stage]. */
private fun AwaitPointerEventScope.pictureIn(stage: Rect, editor: LabEditor) = pictureIn(stage, editor, MARGIN * density)

private fun pictureIn(stage: Rect, editor: LabEditor, margin: Float): Rect? {
    val image = editor.image ?: return null
    val k = min((stage.width - 2 * margin) / image.width, (stage.height - 2 * margin) / image.height)
    if (k <= 0) return null
    val w = image.width * k
    val h = image.height * k
    return Rect(Offset(stage.center.x - w / 2, stage.center.y - h / 2), androidx.compose.ui.geometry.Size(w, h))
}

/** Tap: focus. Hold: compare. Pull down: back to the camera. One detector, so they can never get mixed up. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.stageGestures(
    stage: () -> Rect, onTap: AwaitPointerEventScope.(Offset) -> Unit, onCompare: (Boolean) -> Unit, onPull: (Float) -> Unit, onRelease: (Boolean) -> Unit
) = awaitEachGesture {
    val down = awaitFirstDown()
    if (!stage().contains(down.position)) return@awaitEachGesture
    var last: PointerInputChange = down
    val speed = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }

    val lifted = try {
        withTimeout(180) {
            var up: Boolean? = null
            while (up == null) {
                val c = follow(down.id, speed)
                if (c != null) last = c
                if (c == null || !c.pressed) up = true
                else if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) up = false
            }
            up
        }
    } catch (_: PointerEventTimeoutCancellationException) {
        onCompare(true)
        try {
            while (follow(down.id, speed)?.pressed == true) Unit
        } finally {
            onCompare(false)
        }
        return@awaitEachGesture
    }
    if (lifted) return@awaitEachGesture onTap(down.position)

    fun distance(): Float {
        val d = last.position - down.position
        return if (d.y > abs(d.x) * 1.3f) d.y else 0f
    }
    var finished = false
    try {
        while (true) {
            val c = follow(down.id, speed) ?: break
            last = c
            if (!c.pressed) break
            onPull(distance())
        }
        val d = distance()
        finished = d > 120 * density || (d > 0 && d + speed.calculateVelocity().y * 0.25f > 320 * density)
    } finally {
        onRelease(finished)
    }
}

/** The next event of finger [id]; `null` when it is gone. */
private suspend fun AwaitPointerEventScope.follow(id: PointerId, speed: VelocityTracker): PointerInputChange? {
    val change = awaitPointerEvent().changes.find { it.id == id } ?: return null
    speed.addPosition(change.uptimeMillis, change.position)
    change.consume()
    return change
}

@Composable
private fun LabBar(editor: LabEditor, asset: AuriAsset?, model: LabViewModel, onDone: () -> Unit, onInfo: () -> Unit, onRecipe: () -> Unit) {
    var more by remember { mutableStateOf(false) }
    var save by remember { mutableStateOf(false) }
    Box {
        TopBar("", start = {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, Modifier.size(20.dp), XPanTheme.orange)
            BarButton("Library", onClick = model::showLibrary)
        }, end = {
            Box {
                Icon(Icons.Filled.MoreHoriz, "More", Modifier.size(40.dp).tap { more = true }.padding(8.dp), Color.White)
                DropdownMenu(more, { more = false }) {
                    val item = @Composable { text: String, action: () -> Unit ->
                        DropdownMenuItem({ Text(text) }, { more = false; action() })
                    }
                    if (asset != null) item(if (asset.isFavorite) "Remove Favorite" else "Favorite") { model.store.toggleFavorite(asset.id) }
                    item("Info", onInfo)
                    item("Save Recipe…", onRecipe)
                    HorizontalDivider()
                    if (asset != null) item("Reset to As-Shot", editor::resetToAsShot)
                    item("Reset to Ungraded Original", editor::resetToUngraded)
                }
            }
            Box {
                Text(
                    "Save",
                    Modifier.clip(CircleShape).background(XPanTheme.leicaRed.copy(alpha = if (editor.image == null) 0.4f else 1f))
                        .tap(editor.image != null) { if (asset?.hasDng == true) save = true else model.export(editor) }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    Color.White, 13.sp, fontWeight = FontWeight.Bold
                )
                if (asset != null) DropdownMenu(save, { save = false }) {
                    DropdownMenuItem({ Text("Save to Gallery") }, { save = false; model.export(editor) })
                    DropdownMenuItem({ Text("Develop RAW & Save") }, { save = false; model.export(editor, fromDng = true) })
                    DropdownMenuItem({ Text("Export DNG") }, { save = false; model.exportDng(asset) })
                }
            }
        })
        BackToCamera(Modifier.align(Alignment.Center), onDone)
    }
}

@Composable
private fun Stage(editor: LabEditor, comparing: Boolean, modifier: Modifier) = BoxWithConstraints(modifier, Alignment.Center) {
    val density = LocalDensity.current.density
    val image = if (comparing) editor.before ?: editor.image else editor.image
    when {
        image != null -> {
            val k = min((constraints.maxWidth - 2 * MARGIN * density) / image.width, (constraints.maxHeight - 2 * MARGIN * density) / image.height).coerceAtLeast(0f)
            val w = image.width * k / density
            val h = image.height * k / density
            Image(
                image.asImageBitmap(), "Photo preview. Touch and hold to compare with the ungraded picture", Modifier.size(w.dp, h.dp)
            )
            val focus = editor.params.aperture.uprightFocus
            if (editor.tab == LabTab.APERTURE && !comparing && focus != null) Box(Modifier.size(w.dp, h.dp)) {
                Box(
                    Modifier.offset((focus.first * w - 27).dp, (focus.second * h - 27).dp).size(54.dp)
                        .border(1.5.dp, XPanTheme.amber, RoundedCornerShape(4.dp))
                )
            }
        }
        editor.failed -> Text("This photo could not be opened.", color = white(0.6f), fontSize = 13.sp)
        else -> CircularProgressIndicator(color = XPanTheme.orange)
    }
    if (comparing) Text(
        "BEFORE (Ungraded)",
        Modifier.align(Alignment.TopCenter).padding(top = 10.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 10.dp, vertical = 4.dp),
        Color.White, 10.5.sp, fontWeight = FontWeight.Bold
    )
}

private val LabTab.icon: ImageVector
    get() = when (this) {
        LabTab.LOOKS -> Icons.Outlined.FilterVintage
        LabTab.LIGHT -> Icons.Filled.WbSunny
        LabTab.ADJUST -> Icons.Filled.Tune
        LabTab.APERTURE -> Icons.Filled.Camera
        LabTab.CROP -> Icons.Filled.Crop
    }

@Composable
private fun TabButton(tab: LabTab, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val color = if (on) Color.Black else white(0.75f)
    Column(
        modifier.clip(RoundedCornerShape(11.dp)).background(if (on) XPanTheme.orange else white(0.08f)).semantics(mergeDescendants = true) { selected = on }
            .tap(onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(tab.icon, null, Modifier.size(17.dp), color)
        Text(tab.title, color = color, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InfoSheet(editor: LabEditor, asset: AuriAsset?, onClose: () -> Unit) {
    val context = LocalContext.current
    val rows = remember(editor, asset) { infoRows(editor, asset) { Formatter.formatShortFileSize(context, it) } }
    ModalBottomSheet(onClose, containerColor = XPanTheme.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Text("Info", Modifier.fillMaxWidth().padding(bottom = 8.dp), Color.White, 17.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            for ((name, value) in rows) {
                Row(Modifier.fillMaxWidth().padding(vertical = 11.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(16.dp)) {
                    Text(name, color = Color.White, fontSize = 15.sp)
                    Text(value, Modifier.weight(1f), white(0.6f), 15.sp, textAlign = TextAlign.End)
                }
                HorizontalDivider(color = white(0.08f))
            }
            if (asset?.hasDng == true) Text("RAW DNG kept", Modifier.padding(vertical = 11.dp), XPanTheme.amber, 15.sp)
        }
    }
}

internal fun infoRows(editor: LabEditor, asset: AuriAsset?, size: (Long) -> String): List<Pair<String, String>> = buildList {
    val exif = editor.exif
    add("Camera" to exif.deviceLabel)
    exif.lensModel?.let { add("Lens" to it) }
    if (exif.focal35 != null) add("Focal length" to exif.focalString)
    if (exif.fNumber != null) add("Aperture" to exif.apertureString)
    if (exif.exposureTime != null) add("Shutter" to exif.shutterString)
    exif.iso?.let { add("ISO" to "$it") }
    val w = editor.pixelWidth
    val h = editor.pixelHeight
    add("Resolution" to String.format(Locale.US, "%d × %d (%.1f MP)", w, h, w.toDouble() * h / 1e6))
    if (asset != null) {
        add("Taken" to DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(asset.createdAt)))
        val algo = if (asset.normalAlgo == NormalAlgo.HARDWARE_ISP) "" else " · ${asset.normalAlgo.label}"
        add("Mode" to if (asset.source == AssetSource.IMPORTED) "Imported" else asset.captureMode.title + algo)
        add((if (asset.hasDng) "Size (with DNG)" else "Master size") to size(asset.fileSizeBytes))
    }
}
