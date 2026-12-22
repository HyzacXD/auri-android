package com.auri.camera.ui.lab

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.FilterEntry
import com.auri.camera.model.FrameStyle
import com.auri.camera.engine.UltraHdr
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.LightMode
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.ApertureControls
import com.auri.camera.ui.common.AuriSlider
import com.auri.camera.ui.common.LabeledSlider
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.PalettePad
import com.auri.camera.ui.common.Pill
import com.auri.camera.ui.common.SearchField
import com.auri.camera.ui.common.SectionHeader
import com.auri.camera.ui.common.ToggleRow
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun LabPanel(editor: LabEditor, catalog: LutCatalog) = when (editor.tab) {
    LabTab.LOOKS -> LooksPanel(editor, catalog)
    LabTab.LIGHT -> LightPanel(editor)
    LabTab.ADJUST -> AdjustPanel(editor)
    LabTab.APERTURE -> AperturePanel(editor)
    LabTab.CROP -> CropPanel(editor)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LooksPanel(editor: LabEditor, catalog: LutCatalog) {
    val feedback = LocalUiFeedback.current
    val version by catalog.version.collectAsStateWithLifecycle()
    val favorites by catalog.favoriteKeys.collectAsStateWithLifecycle()
    var category by rememberSaveable { mutableStateOf("All") }
    var query by rememberSaveable { mutableStateOf("") }
    val sections = remember(version, favorites, category, query) { catalog.groupedSections(category, query) }
    val p = editor.params
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            SearchField(query, Modifier.weight(1f), 12.sp, 7.dp) { query = it }
            AuriSlider(p.filterStrength, 0.0..1.0, "Look strength", Modifier.width(96.dp)) { v -> editor.edit { it.copy(filterStrength = v) } }
            Text(
                "${(p.filterStrength * 100).toInt()}%", Modifier.width(34.dp), white(0.75f), 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End, maxLines = 1
            )
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(LutCatalog.categories) { cat ->
                val fav = cat == LutCatalog.FAVORITES_CATEGORY
                Pill(
                    if (fav && favorites.isNotEmpty()) "★ Favorites (${favorites.size})" else cat, category == cat, size = 11.sp,
                    color = if (fav) XPanTheme.amber else XPanTheme.orange, offColor = if (fav) XPanTheme.amber else white(0.78f), horizontal = 10.dp, vertical = 5.dp
                ) {
                    feedback.tick()
                    category = cat
                }
            }
        }
        if (sections.isEmpty()) Column(Modifier.fillMaxWidth().padding(26.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            val fav = category == LutCatalog.FAVORITES_CATEGORY && query.isBlank()
            Icon(if (fav) Icons.Filled.StarBorder else Icons.Filled.Search, null, Modifier.size(24.dp), XPanTheme.amber.copy(alpha = 0.7f))
            Text(if (fav) "Tap ☆ on any filter to pin it to Favorites." else "No matching filters.", color = white(0.6f), fontSize = 12.sp)
        } else LazyColumn(contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (sec in sections) {
                stickyHeader(sec.id) { SectionHeader(sec.title, if (sec.isFavorites) XPanTheme.amber else XPanTheme.orange, sec.subtitle) }
                items(sec.items.chunked(2), { "${sec.id}/${it[0].key}" }) { pair ->
                    CellRow(pair) { entry ->
                        LookCell(entry, p.filterKey == entry.key, entry.key in favorites, {
                            feedback.selection()
                            catalog.toggleFavorite(entry.key)
                        }) {
                            feedback.tick()
                            editor.edit { it.copy(filterKey = entry.key) }
                        }
                    }
                }
            }
        }
    }
}

/** One or two cells of equal width. */
@Composable
private fun <T> CellRow(cells: List<T>, cell: @Composable (T) -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
    for (c in cells) Box(Modifier.weight(1f)) { cell(c) }
    if (cells.size == 1) Spacer(Modifier.weight(1f))
}

@Composable
private fun LookCell(entry: FilterEntry, on: Boolean, favorite: Boolean, onStar: () -> Unit, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (on) XPanTheme.orange.copy(alpha = 0.24f) else white(0.06f))
            .border(1.dp, if (on) XPanTheme.orange else Color.Transparent, shape),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).semantics(mergeDescendants = true) { selected = on }.tap(onClick = onClick).padding(start = 8.dp, top = 9.dp, bottom = 9.dp),
            Arrangement.spacedBy(6.dp), Alignment.CenterVertically
        ) {
            val accent = if (entry.isLunaAi) XPanTheme.introRed else if (entry.cat == "Leica") XPanTheme.leicaRed else XPanTheme.orange
            Box(Modifier.size(3.dp, 18.dp).background(accent, CircleShape))
            Text(entry.name, color = Color.White, fontSize = 11.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(
            if (favorite) Icons.Filled.Star else Icons.Filled.StarBorder, if (favorite) "Remove ${entry.name} from favorites" else "Add ${entry.name} to favorites",
            Modifier.size(32.dp).tap(onClick = onStar).padding(8.dp), if (favorite) XPanTheme.amber else white(0.32f)
        )
    }
}

@Composable
private fun LightPanel(editor: LabEditor) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp)) {
    val p = editor.params
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (s in LeicaGlobalStyle.entries) Pill(
            s.label, p.leicaStyle == s, Modifier.weight(1f), 11.5.sp, XPanTheme.leicaRed, Color.White, white(0.6f), horizontal = 4.dp
        ) { editor.edit { it.copy(leicaStyle = s) } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (m in LightMode.entries) if (m != LightMode.ULTRA_HDR || UltraHdr.isSupported) Pill(
            if (m == LightMode.OFF) "Standard Light" else m.label, p.light == m, Modifier.weight(1f), 11.5.sp, XPanTheme.amber, Color.Black, white(0.6f), horizontal = 4.dp
        ) { editor.edit { it.withLight(m) } }
    }
    PalettePad(p.palette, Modifier.fillMaxWidth().height(165.dp)) { v -> editor.edit { it.copy(palette = v) } }
}

@Composable
private fun AdjustPanel(editor: LabEditor) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
    val p = editor.params
    LabeledSlider("Exposure", p.exposureEV, -2.0..2.0, { String.format(Locale.US, "%+.1f", it) }) { v -> editor.edit { it.copy(exposureEV = v) } }
    val row = @Composable { label: String, value: Double, from: Double, set: ColorAdjust.(Double) -> ColorAdjust ->
        LabeledSlider(label, value, from..100.0, { "${it.roundToInt()}" }) { v -> editor.edit { it.copy(adjust = it.adjust.set(v)) } }
    }
    val a = p.adjust
    row("Contrast", a.contrast, -100.0) { copy(contrast = it) }
    row("Temp", a.temperature, -100.0) { copy(temperature = it) }
    row("Tint", a.tint, -100.0) { copy(tint = it) }
    row("Saturation", a.saturation, -100.0) { copy(saturation = it) }
    row("Sharpness", a.sharpness, 0.0) { copy(sharpness = it) }
    row("Vignette", a.vignetteBoost, 0.0) { copy(vignetteBoost = it) }
    row("Grain", a.grainBoost, 0.0) { copy(grainBoost = it) }
    row("Halation", a.halationBoost, 0.0) { copy(halationBoost = it) }
}

@Composable
private fun AperturePanel(editor: LabEditor) {
    val state by ApertureDepthEstimator.shared.states.collectAsStateWithLifecycle()
    val a = editor.params.aperture
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
        Text(
            if (a.uprightFocus == null) "Tap the photo to choose what stays sharp" else "Tap the photo to move the focus", Modifier.fillMaxWidth(), white(0.6f),
            11.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center
        )
        ApertureControls(a, state) { v -> editor.edit { it.copy(aperture = v) } }
    }
}

private val frameGroups = listOf(
    "NO FRAME" to listOf(FrameStyle.NONE),
    "LEICA FRAMES" to FrameStyle.entries.filter { it.category == "Leica" },
    "XPAN & HASSELBLAD" to FrameStyle.entries.filter { it.category == "XPan / Hasselblad" },
    "FILM & INSTANT" to FrameStyle.entries.filter { it.category == "Film & Instant" }
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CropPanel(editor: LabEditor) {
    val feedback = LocalUiFeedback.current
    val p = editor.params
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(6.dp)) {
            for (b in CaptureBody.entries) Pill(b.badgeLabel, p.body == b, Modifier.weight(1f), 11.sp, offColor = Color.White, horizontal = 2.dp) { editor.setBody(b) }
        }
        ToggleRow("Corner badge", p.showLunaBadge, Modifier.padding(horizontal = 16.dp), size = 12.sp) { on -> editor.edit { it.copy(showLunaBadge = on) } }
        LazyColumn(contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((title, styles) in frameGroups) {
                stickyHeader(title) { SectionHeader(title, XPanTheme.orange) }
                items(styles.chunked(2), { it[0].name }) { pair ->
                    CellRow(pair) { s ->
                        val on = p.frameStyle == s
                        val shape = RoundedCornerShape(8.dp)
                        Row(
                            Modifier.fillMaxWidth().semantics(mergeDescendants = true) { selected = on }.clip(shape)
                                .background(if (on) XPanTheme.orange.copy(alpha = 0.26f) else white(0.06f)).border(1.dp, if (on) XPanTheme.orange else Color.Transparent, shape)
                                .tap {
                                    feedback.tick()
                                    editor.edit { it.copy(frameStyle = s) }
                                }.padding(horizontal = 10.dp, vertical = 9.dp),
                            Arrangement.spacedBy(4.dp), Alignment.CenterVertically
                        ) {
                            Text(
                                s.displayName, Modifier.weight(1f), Color.White, 11.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                s.shortTag, Modifier.clip(CircleShape).background(if (on) XPanTheme.orange else white(0.09f)).padding(horizontal = 5.dp),
                                if (on) Color.Black else white(0.6f), 9.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}
