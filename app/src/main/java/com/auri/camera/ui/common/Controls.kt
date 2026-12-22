package com.auri.camera.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auri.camera.model.XPanTheme

/** A tap without a ripple, as on iOS. Compose enlarges small touch targets to 48 dp by itself. */
@Composable
fun Modifier.tap(enabled: Boolean = true, onClick: () -> Unit): Modifier =
    clickable(remember { MutableInteractionSource() }, null, enabled, role = Role.Button, onClick = onClick)

@Composable
fun Pill(
    text: String, selected: Boolean, modifier: Modifier = Modifier, size: TextUnit = 12.sp, color: Color = XPanTheme.orange,
    onColor: Color = Color.Black, offColor: Color = white(0.8f), horizontal: Dp = 13.dp, vertical: Dp = 7.dp, onClick: () -> Unit
) = Text(
    text, color = if (selected) onColor else offColor, fontSize = size, fontWeight = FontWeight.Bold, maxLines = 1,
    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
    modifier = modifier.semantics { this.selected = selected }.clip(CircleShape).background(if (selected) color else white(0.10f)).tap(onClick = onClick)
        .padding(horizontal, vertical)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuriSlider(
    value: Double, range: ClosedFloatingPointRange<Double>, label: String, modifier: Modifier = Modifier, steps: Int = 0, onChange: (Double) -> Unit
) {
    val colors = SliderDefaults.colors(
        activeTrackColor = XPanTheme.orange, inactiveTrackColor = white(0.18f), activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent
    )
    Slider(
        value.toFloat(), { onChange(it.toDouble().coerceIn(range)) }, modifier.height(32.dp).semantics { contentDescription = label },
        valueRange = range.start.toFloat()..range.endInclusive.toFloat(), steps = steps, colors = colors,
        thumb = { Box(Modifier.size(20.dp).shadow(2.dp, CircleShape).background(Color.White, CircleShape)) },
        track = {
            SliderDefaults.Track(it, Modifier.height(4.dp), colors = colors, drawStopIndicator = null, thumbTrackGapSize = 0.dp, trackInsideCornerSize = 0.dp)
        }
    )
}

@Composable
fun LabeledSlider(
    label: String, value: Double, range: ClosedFloatingPointRange<Double>, format: (Double) -> String, modifier: Modifier = Modifier,
    onChange: (Double) -> Unit
) = Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.width(76.dp), color = white(0.8f), fontSize = 11.5.sp, maxLines = 1)
    AuriSlider(value, range, label, Modifier.weight(1f), onChange = onChange)
    Text(format(value), Modifier.width(44.dp), Color.White, 11.sp, fontFamily = FontFamily.Monospace, textAlign = TextAlign.End, maxLines = 1)
}

@Composable
fun ToggleRow(
    label: String, on: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, size: TextUnit = 13.sp, detail: String? = null,
    weight: FontWeight = FontWeight.SemiBold, onChange: (Boolean) -> Unit
) = Row(
    modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(remember { MutableInteractionSource() }, null, enabled, role = Role.Switch) { onChange(!on) }
        .semantics(mergeDescendants = true) {},
    verticalAlignment = Alignment.CenterVertically
) {
    androidx.compose.foundation.layout.Column(Modifier.weight(1f).padding(end = 8.dp)) {
        Text(label, color = white(if (enabled) 1f else 0.4f), fontSize = size, fontWeight = weight)
        if (detail != null) Text(detail, color = white(if (enabled) 0.55f else 0.3f), fontSize = 12.sp, lineHeight = 15.sp)
    }
    Switch(
        on, onChange, enabled = enabled,
        colors = SwitchDefaults.colors(checkedTrackColor = XPanTheme.orange, checkedThumbColor = Color.White, uncheckedTrackColor = white(0.15f), uncheckedBorderColor = Color.Transparent)
    )
}

/** Title in the middle, buttons at both ends. */
@Composable
fun TopBar(title: String, modifier: Modifier = Modifier, start: @Composable RowScope.() -> Unit = {}, end: @Composable RowScope.() -> Unit = {}) =
    Box(modifier.fillMaxWidth().height(52.dp).padding(horizontal = 14.dp)) {
        Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically, content = start)
        Text(
            title, Modifier.align(Alignment.Center).padding(horizontal = 84.dp).semantics { heading() }, Color.White, 16.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Row(Modifier.align(Alignment.CenterEnd), Arrangement.spacedBy(10.dp), Alignment.CenterVertically, end)
    }

@Composable
fun BarButton(text: String, color: Color = XPanTheme.orange, enabled: Boolean = true, onClick: () -> Unit) = Text(
    text, Modifier.tap(enabled, onClick).padding(vertical = 12.dp), color.copy(alpha = if (enabled) 1f else 0.4f), 14.sp, fontWeight = FontWeight.Bold,
    maxLines = 1
)

@Composable
fun SearchField(query: String, modifier: Modifier = Modifier, size: TextUnit = 13.5.sp, vertical: Dp = 9.dp, onChange: (String) -> Unit) = Row(
    modifier.clip(RoundedCornerShape(12.dp)).background(white(0.08f)).padding(horizontal = 12.dp, vertical = vertical),
    Arrangement.spacedBy(8.dp), Alignment.CenterVertically
) {
    Icon(Icons.Filled.Search, null, Modifier.size(16.dp), white(0.45f))
    Box(Modifier.weight(1f)) {
        if (query.isEmpty()) Text("Search looks...", color = white(0.4f), fontSize = size)
        BasicTextField(
            query, onChange, Modifier.fillMaxWidth().semantics { contentDescription = "Search looks" }, singleLine = true,
            textStyle = TextStyle(Color.White, size), cursorBrush = SolidColor(XPanTheme.orange)
        )
    }
    if (query.isNotEmpty()) Icon(Icons.Filled.Cancel, "Clear search", Modifier.size(16.dp).tap { onChange("") }, white(0.45f))
}

@Composable
fun SectionHeader(title: String, color: Color, subtitle: String = "") = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp)).background(AuriColors.panel.copy(alpha = 0.96f)).padding(horizontal = 10.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically
) {
    Text(title, Modifier.weight(1f).semantics { heading() }, color, 10.5.sp, fontWeight = FontWeight.Black, letterSpacing = 1.3.sp, maxLines = 1)
    Text(subtitle, color = white(0.45f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun Message(title: String, text: String?, onClose: () -> Unit) {
    if (text != null) AlertDialog(onClose, { TextButton(onClose) { Text("OK") } }, title = { Text(title) }, text = { Text(text) })
}

@Composable
fun Confirm(title: String, text: String, action: String, onClose: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onClose, { TextButton({ onClose(); onConfirm() }) { Text(action, color = AuriColors.destructive) } },
    dismissButton = { TextButton(onClose) { Text("Cancel") } }, title = { Text(title) }, text = { Text(text) }
)
