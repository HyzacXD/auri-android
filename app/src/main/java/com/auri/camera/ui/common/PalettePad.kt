package com.auri.camera.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.XPanTheme
import kotlin.math.abs
import kotlin.math.exp

/** Colour from left (muted) to right (vivid), tone from bottom (dark) to top (bright), -100..100 each (`PalettePad2D`). */
@Composable
fun PalettePad(palette: PaletteSelection, modifier: Modifier = Modifier, onChange: (PaletteSelection) -> Unit) {
    val feedback = LocalUiFeedback.current
    val now by rememberUpdatedState(palette)
    val change by rememberUpdatedState(onChange)
    val shape = RoundedCornerShape(14.dp)
    fun moved(tone: Double, color: Double): Boolean {
        change(PaletteSelection((now.tone + tone).coerceIn(-100.0, 100.0), (now.color + color).coerceIn(-100.0, 100.0)))
        return true
    }
    Box(
        modifier.clip(shape).background(Brush.horizontalGradient(listOf(Color(0.42f, 0.42f, 0.42f), XPanTheme.orange)))
            .background(Brush.verticalGradient(listOf(white(0.42f), Color.Transparent, Color.Black.copy(alpha = 0.68f))))
            .border(1.dp, white(0.18f), shape)
            .semantics {
                contentDescription = "Palette"
                stateDescription = "Tone ${palette.tone.toInt()}, color ${palette.color.toInt()}"
                customActions = listOf(
                    CustomAccessibilityAction("Brighter") { moved(10.0, 0.0) }, CustomAccessibilityAction("Darker") { moved(-10.0, 0.0) },
                    CustomAccessibilityAction("More vivid") { moved(0.0, 10.0) }, CustomAccessibilityAction("More muted") { moved(0.0, -10.0) }
                )
            }
            .pointerInput(Unit) {
                fun set(p: Offset) {
                    // Snaps to the middle
                    fun value(v: Double) = if (abs(v) < 4) 0.0 else v
                    val c = value((p.x / size.width).coerceIn(0f, 1f) * 200.0 - 100)
                    val t = value(100 - (p.y / size.height).coerceIn(0f, 1f) * 200.0)
                    if ((c == 0.0 && now.color != 0.0) || (t == 0.0 && now.tone != 0.0)) feedback.selection()
                    change(PaletteSelection(t, c))
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    set(down.position)
                    drag(down.id) {
                        it.consume()
                        set(it.position)
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val edge = 12.dp.toPx()
            val knob = Offset(
                ((palette.color + 100) / 200 * size.width).toFloat().coerceIn(edge, size.width - edge),
                ((100 - palette.tone) / 200 * size.height).toFloat().coerceIn(edge, size.height - edge)
            )
            for (r in 0 until 5) for (c in 0 until 9) {
                val dot = Offset(size.width * (c + 0.5f) / 9, size.height * (r + 0.5f) / 5)
                val d = (dot - knob).getDistance() / density
                val boost = exp(-(d * d) / (2 * 26 * 26))
                drawCircle(white(0.28f + 0.48f * boost), (1.6f + boost * 2.2f) * density, dot)
            }
            drawCircle(Color.Black.copy(alpha = 0.25f), 12.dp.toPx(), knob + Offset(0f, 1.dp.toPx()))
            drawCircle(Color.White, 10.dp.toPx(), knob)
            drawCircle(XPanTheme.orange, 10.dp.toPx(), knob, style = Stroke(2.5.dp.toPx()))
        }
        val label = @Composable { text: String -> Text(text, color = white(0.75f), fontSize = 8.5.sp, fontWeight = FontWeight.Bold) }
        Box(Modifier.align(Alignment.TopCenter).padding(top = 2.dp)) { label("BRIGHT") }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            label("MUTED")
            Text("TONE ${palette.tone.toInt()} · COLOR ${palette.color.toInt()}", color = white(0.75f), fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            label("VIVID")
        }
        AnimatedVisibility(!palette.isNeutral, Modifier.align(Alignment.TopEnd), fadeIn() + scaleIn(initialScale = 0.85f), fadeOut() + scaleOut(targetScale = 0.85f)) {
            Row(
                Modifier.padding(6.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)).border(0.8.dp, white(0.22f), CircleShape)
                    .tap { feedback.tick(); onChange(PaletteSelection()) }.padding(horizontal = 8.dp, vertical = 4.dp),
                Arrangement.spacedBy(3.dp), Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Refresh, null, Modifier.size(10.dp), Color.White)
                Text("Reset", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
