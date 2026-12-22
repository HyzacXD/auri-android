package com.auri.camera.ui.overlay

import android.graphics.Bitmap
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.camera.CaptureUi
import com.auri.camera.camera.SpiritLevel
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.white
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Locale

/** "REAL DETAILS / With Iro." when a special mode begins. */
@Composable
fun ModeSplash(title: String) = Box(
    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.76f)).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, Alignment.Center
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.padding(horizontal = 16.dp), Color.White, 28.sp, fontWeight = FontWeight.Black, letterSpacing = 3.sp, textAlign = TextAlign.Center, lineHeight = 34.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("With ", color = white(0.75f), fontSize = 18.sp, fontWeight = FontWeight.Light, fontStyle = FontStyle.Italic)
            Text("Iro", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(".", color = XPanTheme.orange, fontSize = 24.sp, fontWeight = FontWeight.Black)
        }
        Text("COMPUTATIONAL OPTICS", color = white(0.48f), fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 2.4.sp)
    }
}

private val negative = ColorFilter.colorMatrix(
    ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
)

/** 1 negative, 2 grey bath, 3 the finished photo appears, 4 it flies to the album. */
@Composable
fun FilmDevelopOverlay(image: Bitmap, phase: Int) {
    val fly by animateFloatAsState(if (phase == 4) 1f else 0f, tween(330), label = "fly")
    val grey by animateFloatAsState(if (phase == 2) 0.96f else 0f, tween(if (phase == 2) 200 else 580, easing = FastOutSlowInEasing), label = "grey")
    Box(Modifier.fillMaxSize().graphicsLayer { clip = true }.clearAndSetSemantics {}) {
        Image(
            remember(image) { image.asImageBitmap() }, null,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = 1 - 0.84f * fly
                scaleY = scaleX
                translationX = -110.dp.toPx() * fly
                translationY = 260.dp.toPx() * fly
                alpha = 1 - 0.85f * fly
            },
            contentScale = ContentScale.Crop, colorFilter = if (phase == 1) negative else null
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = grey }.background(Color(132, 131, 134)))
    }
}

/** The frames of HQ, HQ RAW and Ultra Pixel: one field each. */
@Composable
fun HqOverlay(capture: StateFlow<CaptureUi>, isXPan: Boolean) {
    val c by capture.collectAsStateWithLifecycle()
    val n = c.hqTarget.coerceAtLeast(1)
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))) {
        when {
            // From the middle outwards along the panorama
            isXPan -> Column(Modifier.fillMaxSize()) {
                val order = if (n == 5) listOf(2, 1, 3, 0, 4) else List(n) { it }
                for (row in 0 until n) order.indexOf(row).let { Field(it, it < c.hqFrames, Modifier.weight(1f).fillMaxWidth()) }
            }
            n == 4 -> Column(Modifier.fillMaxSize()) {
                for (r in 0..1) Row(Modifier.weight(1f)) {
                    for (i in r * 2..r * 2 + 1) Field(i, i < c.hqFrames, Modifier.weight(1f).fillMaxHeight())
                }
            }
            else -> Row(Modifier.fillMaxSize()) { for (i in 0 until n) Field(i, i < c.hqFrames, Modifier.weight(1f).fillMaxHeight()) }
        }
        Text(
            "${c.label} · ${(c.progress * 100).toInt()}%",
            Modifier.align(Alignment.TopCenter).padding(start = 8.dp, end = 8.dp, top = 38.dp).background(Color.Black.copy(alpha = 0.72f), CircleShape)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            Color.White, 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 10.dp).fillMaxWidth().height(3.5.dp).background(white(0.18f), CircleShape)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(c.progress.toFloat().coerceIn(0.04f, 1f)).background(XPanTheme.orange, CircleShape))
        }
    }
}

@Composable
private fun Field(index: Int, done: Boolean, modifier: Modifier) = Box(
    modifier.background(Color.Black.copy(alpha = if (done) 0.05f else 0.45f)).border(0.5.dp, white(0.15f)).clearAndSetSemantics {}, Alignment.Center
) {
    Text("${index + 1}", color = if (done) XPanTheme.orange else white(0.35f), fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
}

/** Sixty marks that fill while the night exposure runs. */
@Composable
fun NightOverlay(capture: StateFlow<CaptureUi>, level: StateFlow<SpiritLevel>, seconds: StateFlow<Int>) {
    val c by capture.collectAsStateWithLifecycle()
    val total by seconds.collectAsStateWithLifecycle()
    val tripod by remember(level) { level.map { it.isTripodSteady }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    BoxWithConstraints(Modifier.fillMaxSize(), Alignment.Center) {
        val dial = min(maxWidth * 0.8f, maxOf(134.dp, min(maxWidth, maxHeight) * 0.48f))
        val done = (1 - c.nightRemainingSec / total.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.radialGradient(listOf(XPanTheme.orange.copy(alpha = 0.16f), Color.Black.copy(alpha = 0.68f)), center, maxOf(size.width, size.height) * 0.65f))
            for (i in 0 until 32) drawCircle(
                white(0.55f), (if (i % 3 == 0) 0.9f else 0.55f) * density,
                Offset((i * 73 + 19) % 100 / 100f * size.width, (i * 41 + 31) % 100 / 100f * size.height)
            )
            for (t in 0 until 60) rotate(t * 6f) {
                val s = if (t % 5 == 0) Size(2.2.dp.toPx(), 9.dp.toPx()) else Size(1.2.dp.toPx(), 5.dp.toPx())
                drawRect(if (t / 60.0 <= done) XPanTheme.orange else white(0.2f), Offset(center.x - s.width / 2, center.y - dial.toPx() / 2 - s.height / 2), s)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.NightsStay, null, Modifier.size(18.dp), XPanTheme.amber)
            Text(
                String.format(Locale.US, "%.1fs", c.nightRemainingSec), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Text(
                "${if (tripod) "TRIPOD" else "HOLD STEADY"} · ${c.nightFrames}F", color = XPanTheme.orange, fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp
            )
        }
        Text(
            c.label.uppercase(), Modifier.align(Alignment.TopCenter).padding(start = 8.dp, end = 8.dp, top = 38.dp)
                .background(Color.Black.copy(alpha = 0.65f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
            white(0.85f), 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}
