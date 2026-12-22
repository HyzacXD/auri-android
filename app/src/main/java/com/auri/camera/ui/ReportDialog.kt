package com.auri.camera.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.CrashReport
import com.auri.camera.ui.camera.CameraViewModel
import com.auri.camera.ui.common.white

/** Shows the whole report before anything leaves the phone. */
@Composable
internal fun ReportDialog(vm: CameraViewModel) {
    val report = vm.report ?: return
    val context = LocalContext.current
    AlertDialog(
        vm::closeReport,
        confirmButton = {
            TextButton({ CrashReport.openIssue(context, report.text); vm.closeReport() }) { Text("GitHub") }
            TextButton({ CrashReport.share(context, report.text); vm.closeReport() }) { Text("Share") }
        },
        dismissButton = { TextButton(vm::closeReport) { Text("Not now") } },
        title = { Text(if (report.isCrash) "Auri closed unexpectedly" else "Report a problem") },
        text = {
            Column {
                Text(
                    (if (report.isCrash) "Sorry about that. This report can help fix it. " else "") +
                        "It holds no photos or location, and nothing is sent until you choose where. GitHub reports are public.",
                    fontSize = 14.sp
                )
                SelectionContainer {
                    Text(
                        report.text,
                        Modifier.padding(top = 12.dp).heightIn(max = 220.dp).clip(RoundedCornerShape(10.dp)).background(white(0.06f))
                            .verticalScroll(rememberScrollState()).padding(10.dp),
                        white(0.65f), 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp
                    )
                }
            }
        }
    )
}
