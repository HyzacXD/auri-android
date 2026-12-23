package com.auri.camera.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withStateAtLeast
import com.auri.camera.BuildConfig
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.update.NoteLine
import com.auri.camera.update.Release
import com.auri.camera.update.ReleaseDetails
import com.auri.camera.update.UpdateState
import com.auri.camera.update.Updater
import com.auri.camera.update.openRelease

/** The page of a new version. [release] is null while Auri still looks for it; [status] says how that goes. */
@Composable
fun UpdatePage(release: Release?, status: String?, onLook: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var details by remember(release) { mutableStateOf<ReleaseDetails?>(null) }
    var failed by remember(release) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val state by Updater.state.collectAsStateWithLifecycle()
    LaunchedEffect(release, attempt) {
        if (release == null) return@LaunchedEffect onLook()
        Updater.look(context.applicationContext, release)
        failed = false
        details = Updater.details(release)
        failed = details == null
    }
    // Straight on to the installer, but never over another app
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(state) {
        val ready = state as? UpdateState.Ready ?: return@LaunchedEffect
        if (ready.fresh && ready.versionCode == release?.versionCode) owner.lifecycle.withStateAtLeast(Lifecycle.State.RESUMED) { Updater.install(context, ready) }
    }
    fun load() {
        val apk = details?.apk ?: return
        if (release != null) Updater.load(context.applicationContext, release, apk)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) load()
    }
    val gitHub = { if (release != null) openRelease(context, release) }
    UpdateScreen(
        release, details, if (failed) "Could not reach GitHub" else status, state, context.packageManager::canRequestPackageInstalls,
        onAllow = {
            try {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } catch (_: ActivityNotFoundException) {
                gitHub()
            }
        },
        onDownload = ::load, onCancel = { Updater.clear(context.applicationContext) },
        onInstall = { (state as? UpdateState.Ready)?.let { Updater.install(context, it) } },
        onRetry = { attempt++ }, onGitHub = gitHub, onClose = onClose
    )
}

@Composable
fun UpdateScreen(
    release: Release?, details: ReleaseDetails?, status: String?, state: UpdateState, mayInstall: () -> Boolean, onAllow: () -> Unit, onDownload: () -> Unit,
    onCancel: () -> Unit, onInstall: () -> Unit, onRetry: () -> Unit, onGitHub: () -> Unit, onClose: () -> Unit
) {
    val context = LocalContext.current
    var explaining by remember { mutableStateOf(false) }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(AuriColors.sheet).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("Update", start = { BarButton("Settings", onClick = onClose) })
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(
                release?.let { "Auri ${it.versionName}" } ?: "Auri", Modifier.padding(top = 18.dp).semantics { heading() }, Color.White, 26.sp,
                fontWeight = FontWeight.Bold
            )
            Text("You have ${BuildConfig.VERSION_NAME}", Modifier.padding(top = 4.dp, bottom = 14.dp), white(0.6f), 14.sp)
            if (details == null) Text(status ?: "Loading…", color = white(0.6f), fontSize = 14.sp)
            else for (line in remember(details) { NoteLine.parse(details.notes) }) Note(line)
        }
        if (release != null) Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally
        ) {
            val apk = details?.apk
            when (state) {
                is UpdateState.Loading -> {
                    LinearProgressIndicator(
                        { if (state.total > 0) state.done.toFloat() / state.total else 0f }, Modifier.fillMaxWidth(), XPanTheme.orange, white(0.15f)
                    )
                    Text(
                        "${Formatter.formatShortFileSize(context, state.done)} of ${Formatter.formatShortFileSize(context, state.total)}",
                        color = white(0.6f), fontSize = 13.sp
                    )
                    Wide("Cancel", false, onCancel)
                }
                UpdateState.Checking -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), XPanTheme.orange, white(0.15f))
                    Text("Checking the file…", color = white(0.6f), fontSize = 13.sp)
                }
                is UpdateState.Ready -> Wide("Install", true, onInstall)
                else -> {
                    if (state is UpdateState.Failed) Text(state.text, color = AuriColors.destructive, fontSize = 13.sp)
                    if (apk != null) Wide("Download and Install · ${Formatter.formatShortFileSize(context, apk.size)}", true) {
                        if (mayInstall()) onDownload() else explaining = true
                    } else if (details != null) Text("This release has no file for your version of Auri.", color = white(0.6f), fontSize = 13.sp)
                    else if (status != null) Wide("Try Again", true, onRetry)
                }
            }
            Wide("Open on GitHub", false, onGitHub)
        }
    }
    if (explaining) AlertDialog(
        { explaining = false }, { TextButton({ explaining = false; onAllow() }) { Text("Continue") } },
        dismissButton = { TextButton({ explaining = false; onGitHub() }) { Text("Use GitHub Instead") } },
        title = { Text("Let Auri install its updates?") },
        text = {
            Text(
                "Android needs your permission once before an app may install anything. On the next screen, turn on the switch for Auri, then come back.\n\n" +
                    "Auri uses it only for its own updates, only after you tap Download, and Android still asks you each time.\n\n" +
                    "If you'd rather not, download the update in your browser from Auri's page on GitHub."
            )
        }
    )
}

@Composable
private fun Note(line: NoteLine) {
    val text = remember(line) {
        buildAnnotatedString { for ((part, bold) in line.parts) if (bold) withStyle(SpanStyle(Color.White, fontWeight = FontWeight.Bold)) { append(part) } else append(part) }
    }
    when (line.kind) {
        NoteLine.Kind.HEADING -> Text(text, Modifier.padding(top = 14.dp, bottom = 4.dp).semantics { heading() }, Color.White, 16.sp, fontWeight = FontWeight.Bold)
        NoteLine.Kind.BULLET -> Row(Modifier.padding(vertical = 3.dp), Arrangement.spacedBy(8.dp)) {
            Text("•", color = XPanTheme.orange, fontSize = 14.sp, lineHeight = 20.sp)
            Text(text, color = white(0.75f), fontSize = 14.sp, lineHeight = 20.sp)
        }
        NoteLine.Kind.TEXT -> Text(text, Modifier.padding(vertical = 3.dp), white(0.75f), 14.sp, lineHeight = 20.sp)
    }
}

@Composable
private fun Wide(text: String, filled: Boolean, onClick: () -> Unit) = Box(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (filled) XPanTheme.orange else white(0.1f)).tap(onClick = onClick),
    Alignment.Center
) { Text(text, color = if (filled) Color.Black else Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
