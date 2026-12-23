package com.auri.camera.ui.settings

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.UnfoldMore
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureFXStyle
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.LensSwitchFX
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.ShutterSoundOption
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.Confirm
import com.auri.camera.ui.common.LabeledSlider
import com.auri.camera.ui.common.ToggleRow
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.ui.lab.LabViewModel
import com.auri.camera.update.Release
import com.auri.camera.update.UpdateChannel
import com.auri.camera.update.Updater
import com.auri.camera.BuildConfig
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/** Every row of `SettingsView`. [hardwareReport] is asked for when its section opens. */
@Composable
fun SettingsScreen(
    settings: AppSettings, library: LibraryStore, hardwareReport: () -> String, onOpenFrames: () -> Unit, onReplayIntro: () -> Unit, onClose: () -> Unit,
    update: Release? = null, onReport: () -> Unit = {},
    updateStatus: String? = null, onCheckNow: () -> Unit = {},
    fullResTest: String? = null, onTestFullRes: () -> Unit = {}, onOpenUpdate: () -> Unit = {}
) {
    val context = LocalContext.current
    var clearing by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    val assets by library.assets.collectAsStateWithLifecycle()
    val used by library.totalBytes.collectAsStateWithLifecycle()
    val updateFile by Updater.leftover.collectAsStateWithLifecycle()
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(AuriColors.sheet).systemBarsPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("Camera Settings", end = { BarButton("Done", onClick = onClose) })
        Column(Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 28.dp)) {
            Section("CAPTURE & SAVE") {
                Choice("Capture Animation", settings.captureFX, CaptureFXStyle.entries, { it.label }, settings::setCaptureFX)
                Toggle("Save RAW (DNG)", settings.saveRawDng, settings::setSaveRawDng)
                Toggle("Keep Full-Frame Original", settings.keepOriginal, settings::setKeepOriginal)
                Toggle("Auto-Apply Frame Watermark", settings.autoFrame, settings::setAutoFrame)
                Toggle("Show Corner Badge", settings.showLunaLogo, settings::setShowLunaLogo)
                Choice("Night Stacking Duration", settings.nightSeconds, AppSettings.nightDurationSteps, { "$it seconds" }, settings::setNightSeconds)
                Toggle("Night AI Denoise", settings.nightAiDenoise, settings::setNightAiDenoise)
                val ai by settings.nightAiDenoise.collectAsStateWithLifecycle()
                val amount by settings.nightAiDenoiseAmount.collectAsStateWithLifecycle()
                if (ai) LabeledSlider("Amount", amount, 0.1..1.0, { "${(it * 100).roundToInt()}" }, Modifier.heightIn(min = 44.dp)) {
                    settings.setNightAiDenoiseAmount((it * 20).roundToInt() / 20.0)
                }
                Choice("Long Exposure Mode", settings.longExpMode, LongExposureMode.entries, { it.fullTitle }, settings::setLongExpMode)
                Choice(
                    "Long Exposure Duration", settings.longExpSeconds, AppSettings.longExpDurationSteps,
                    { if (it == 0) "Bulb (Manual Stop)" else "$it seconds" }, settings::setLongExpSeconds
                )
            }
            Section(
                "AURI LIBRARY",
                "Keeps ungraded masters so any photo can be re-edited. Over the limit, the oldest photos that are not favorites are removed after the next shot."
            ) {
                Toggle("Save Captures to Auri Library", settings.saveToAuriLibrary, settings::setSaveToAuriLibrary)
                val on by settings.saveToAuriLibrary.collectAsStateWithLifecycle()
                Toggle(
                    "Keep RAW DNG in Auri Library", settings.keepRawDngInAuriLibrary, settings::setKeepRawDngInAuriLibrary, on,
                    "Saves full DNG alongside the ungraded master for RAW & Process Zero shots"
                )
                Choice(
                    "Storage Limit", settings.auriLibraryCapGB, AppSettings.libraryCapSteps, { if (it == 0.0) "Unlimited" else "${it.toInt()} GB" },
                    settings::setAuriLibraryCapGB
                )
                Line { Text("Used: ${Formatter.formatShortFileSize(context, used)} · ${LabViewModel.photos(assets.size)}" +
                    if (updateFile > 0) " · Update file: ${Formatter.formatShortFileSize(context, updateFile)}" else "", color = white(0.6f), fontSize = 14.sp) }
                val any = assets.isNotEmpty() || updateFile > 0
                Line(Modifier.tap(any) { if (assets.isEmpty()) Updater.clear(context.applicationContext) else clearing = true }) {
                    Text(if (assets.isEmpty() && any) "Delete Update File" else "Clear Auri Library", color = AuriColors.destructive.copy(alpha = if (any) 1f else 0.4f), fontSize = 14.sp)
                }
            }
            Section("LEICA & XPAN FRAMES") {
                val frame by settings.frameStyle.collectAsStateWithLifecycle()
                Line(Modifier.tap(onClick = onOpenFrames)) {
                    Text("Browse 24 Frame Styles", Modifier.weight(1f), Color.White, 14.sp)
                    Text(frame.displayName, color = XPanTheme.orange, fontSize = 12.sp)
                }
                Field("Device Label", settings.customDeviceName, ExifMetadata.readableHardwareModel(), settings::setCustomDeviceName)
                Field("Custom Tag", settings.customSubtitle, "Optional subtitle", settings::setCustomSubtitle)
                Field("Master Lens", settings.masterLensLabel, "SUMMILUX-M 1:1.4/35 ASPH.", settings::setMasterLensLabel)
            }
            Section("CONTROLS & AUDIO") {
                Choice("Shutter Sound", settings.shutterSound, ShutterSoundOption.entries, { it.label }, settings::setShutterSound)
                Toggle("Shutter & UI Sounds", settings.soundEnabled, settings::setSoundEnabled)
                Toggle("Focus Lock Sound", settings.focusSoundEnabled, settings::setFocusSoundEnabled)
                Toggle("Respect Silent Mode", settings.respectSilentSwitch, settings::setRespectSilentSwitch)
                Toggle("Volume Button Shutter", settings.volumeShutter, settings::setVolumeShutter)
            }
            Section("VIEWFINDER & TRANSITIONS") {
                Toggle("3×3 Composition Grid", settings.showGrid, settings::setShowGrid)
                Toggle("Electronic Spirit Level", settings.showLevel, settings::setShowLevel)
                Choice("Lens Switch FX", settings.lensSwitchFX, LensSwitchFX.entries, { it.label }, settings::setLensSwitchFX)
            }
            val algo by settings.normalAlgo.collectAsStateWithLifecycle()
            Section("ADVANCED", algo.descriptionText) {
                Toggle(
                    "Use Neural Chip (NPU)", settings.useNpu, settings::setUseNpu,
                    detail = "Turn off if Night or Aperture is slow or looks wrong. The graphics chip or the processor takes over."
                )
                Toggle(
                    "Zero Shutter Lag", settings.zeroShutterLag, settings::setZeroShutterLag,
                    detail = "Photo mode shows the moment you press, not the one just after. Some phones process such photos less."
                )
                Choice("Capture Engine", settings.normalAlgo, NormalAlgo.entries, { it.label }, settings::setNormalAlgo)
            }
            Section("SYSTEM") {
                Line(if (update == null) Modifier else Modifier.tap(onClick = onOpenUpdate)) {
                    Text("Version ${BuildConfig.VERSION_NAME}", Modifier.weight(1f), Color.White, 14.sp)
                    if (update != null) Text("Get ${update.versionName}", color = XPanTheme.orange, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                Toggle(
                    "Check for Updates", settings.checkForUpdates, settings::setCheckForUpdates,
                    detail = "Looks on GitHub for a newer version when Auri opens. Sends nothing about you or your photos."
                )
                Choice("Update Channel", settings.updateChannel, UpdateChannel.entries, { it.label }) {
                    settings.setUpdateChannel(it)
                    onCheckNow()
                }
                Line(Modifier.tap(onClick = onCheckNow)) {
                    Text("Check Now", Modifier.weight(1f), XPanTheme.orange, 14.sp)
                    if (updateStatus != null) Text(updateStatus, color = white(0.6f), fontSize = 13.sp)
                }
                Line(Modifier.tap(onClick = onReplayIntro)) { Text("Replay Intro & Tour", color = XPanTheme.orange, fontSize = 14.sp) }
                Line(Modifier.tap(onClick = onReport)) { Text("Report a Problem", color = XPanTheme.orange, fontSize = 14.sp) }
                Line(Modifier.tap(onClick = onTestFullRes)) {
                    Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                        Text("Test Full Resolution", color = XPanTheme.orange, fontSize = 14.sp)
                        Text("Tries every way this phone may have to its largest photos and keeps the first that works.", color = white(0.5f), fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
                fullResTest?.let {
                    SelectionContainer { Text(it, Modifier.padding(bottom = 12.dp), white(0.6f), 11.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 16.sp) }
                }
                Line(Modifier.tap { report = if (report == null) hardwareReport() else null }) {
                    Text("Camera & Iro Capabilities", Modifier.weight(1f), Color.White, 14.sp)
                    Icon(if (report == null) Icons.Filled.KeyboardArrowDown else Icons.Filled.KeyboardArrowUp, null, Modifier.size(20.dp), white(0.5f))
                }
                report?.let {
                    SelectionContainer { Text(it, Modifier.padding(bottom = 12.dp), white(0.6f), 11.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 16.sp) }
                }
            }
        }
    }
    if (clearing) Confirm(
        "Clear Auri Library?", "Deletes every editable master in Auri, favorites included. Photos already saved to your gallery stay there.",
        "Delete ${LabViewModel.photos(assets.size)}", { clearing = false }
    ) {
        library.clearAll()
        Updater.clear(context.applicationContext)
    }
}

@Composable
private fun Section(title: String, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Text(title, Modifier.padding(start = 14.dp, top = 22.dp, bottom = 7.dp).semantics { heading() }, white(0.55f), 12.sp)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0.11f, 0.11f, 0.12f)).padding(horizontal = 14.dp), content = content)
    if (footer != null) Text(footer, Modifier.padding(horizontal = 14.dp, vertical = 7.dp), white(0.5f), 12.sp, lineHeight = 16.sp)
}

@Composable
private fun Line(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().heightIn(min = 48.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically, content
)

@Composable
private fun Toggle(label: String, value: StateFlow<Boolean>, set: (Boolean) -> Unit, enabled: Boolean = true, detail: String? = null) {
    val on by value.collectAsStateWithLifecycle()
    ToggleRow(label, on, enabled = enabled, size = 14.sp, detail = detail, weight = FontWeight.Normal, onChange = set)
}

@Composable
private fun <T> Choice(label: String, value: StateFlow<T>, options: List<T>, text: (T) -> String, set: (T) -> Unit) {
    val current by value.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    Line(Modifier.semantics(mergeDescendants = true) {}.tap { open = true }) {
        Text(label, Modifier.weight(1f), Color.White, 14.sp)
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text(current), color = white(0.6f), fontSize = 14.sp, maxLines = 1)
                Icon(Icons.Filled.UnfoldMore, null, Modifier.size(16.dp), white(0.5f))
            }
            DropdownMenu(open, { open = false }) {
                for (o in options) DropdownMenuItem(
                    { Text(text(o), color = if (o == current) XPanTheme.orange else Color.White, fontWeight = if (o == current) FontWeight.Bold else FontWeight.Normal) },
                    { open = false; set(o) }
                )
            }
        }
    }
}

@Composable
private fun Field(label: String, value: StateFlow<String>, hint: String, set: (String) -> Unit) {
    // Its own state: a text field must see every key press at once
    var text by remember { mutableStateOf(value.value) }
    Line {
        Text(label, color = Color.White, fontSize = 14.sp)
        Box(Modifier.weight(1f), Alignment.CenterEnd) {
            if (text.isEmpty()) Text(hint, color = white(0.35f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                text, { text = it; set(it) }, Modifier.fillMaxWidth().semantics { contentDescription = label }, singleLine = true,
                textStyle = TextStyle(white(0.7f), 14.sp, textAlign = TextAlign.End), cursorBrush = SolidColor(XPanTheme.orange)
            )
        }
    }
}
