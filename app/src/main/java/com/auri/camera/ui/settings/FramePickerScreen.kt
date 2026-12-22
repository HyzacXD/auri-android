package com.auri.camera.ui.settings

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.frame.FrameRenderer
import com.auri.camera.model.AppSettings
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.Pill
import com.auri.camera.ui.common.ToggleRow
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

private val categories = listOf("All", "Leica", "XPan / Hasselblad", "Film & Instant")

/** The 24 frames with a live example (`FramePickerSheet`). [sample]: the last photo, if there is one. */
@Composable
fun FramePickerScreen(settings: AppSettings, sample: Bitmap?, exif: ExifMetadata, onClose: () -> Unit) {
    val feedback = LocalUiFeedback.current
    val context = LocalContext.current
    val style by settings.frameStyle.collectAsStateWithLifecycle()
    val auto by settings.autoFrame.collectAsStateWithLifecycle()
    var category by rememberSaveable { mutableStateOf("All") }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(sample, style) {
        preview = withContext(Dispatchers.Default) {
            FrameRenderer.getInstance(context).applyFrame(
                sampleOf(sample), style, exif, settings.customDeviceName.value, settings.customSubtitle.value, settings.masterLensLabel.value
            )
        }
    }
    BackHandler(onBack = onClose)
    BoxWithConstraints(Modifier.fillMaxSize().background(AuriColors.sheet).systemBarsPadding()) {
        val stage = min(250.dp, maxHeight * 0.4f)
        Column(Modifier.fillMaxSize()) {
            TopBar("Leica & XPan Frames (24)", end = { BarButton("Done", onClick = onClose) })
            Box(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(stage).clip(RoundedCornerShape(16.dp)).background(Color(0.08f, 0.08f, 0.08f)).padding(12.dp),
                Alignment.Center
            ) {
                preview?.let { Image(it.asImageBitmap(), "Preview of ${style.displayName}", Modifier.fillMaxSize()) } ?: CircularProgressIndicator(color = XPanTheme.orange)
            }
            ToggleRow("Auto-apply selected frame on capture", auto, Modifier.padding(horizontal = 18.dp), size = 13.5.sp, onChange = settings::setAutoFrame)
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
                for (c in categories) Pill(c, category == c, vertical = 6.dp) { category = c }
            }
            LazyVerticalGrid(
                GridCells.Adaptive(150.dp), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(FrameStyle.entries.filter { category == "All" || it == FrameStyle.NONE || it.category == category }, { it.name }) { s ->
                    FrameCell(s, s == style) {
                        feedback.tick()
                        settings.setFrameStyle(s)
                        if (s != FrameStyle.NONE) settings.setAutoFrame(true)
                    }
                }
            }
        }
    }
}

/** A small copy, because [FrameRenderer] may return the picture it was given. */
private fun sampleOf(sample: Bitmap?): Bitmap {
    if (sample == null) return Bitmap.createBitmap(650, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF242E3D.toInt()) }
    val k = minOf(1.0, 720.0 / max(sample.width, sample.height))
    return Bitmap.createScaledBitmap(sample, max(1, (sample.width * k).roundToInt()), max(1, (sample.height * k).roundToInt()), true)
}

@Composable
private fun FrameCell(s: FrameStyle, on: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { selected = on }.clip(shape)
            .background(if (on) XPanTheme.orange.copy(alpha = 0.16f) else Color(0.11f, 0.11f, 0.11f)).border(1.2.dp, if (on) XPanTheme.orange else white(0.08f), shape)
            .tap(onClick = onClick).padding(12.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(s.displayName, color = Color.White, fontSize = 12.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(s.category, color = if (on) XPanTheme.orange else white(0.5f), fontSize = 10.sp, maxLines = 1)
        }
        Text(
            s.shortTag, Modifier.clip(CircleShape).background(if (on) XPanTheme.orange else white(0.10f)).padding(horizontal = 6.dp, vertical = 1.dp),
            if (on) Color.Black else white(0.75f), 9.5.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, maxLines = 1
        )
    }
}
