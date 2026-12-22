package com.auri.camera.ui

import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SavedPreset
import com.auri.camera.ui.filters.lookDescriptions
import com.auri.camera.ui.lab.LabEditor
import org.junit.Assert.assertEquals
import org.junit.Test

class LabRulesTest {
    private val under = SavedPreset("a", "A", "xpan_mono", 0.5, 2, PaletteSelection(10.0, 20.0), ColorAdjust(contrast = 30.0))

    @Test
    fun recipesDoNotNest() {
        val plain = LabEditor.recipePreset(RenderParams(filterKey = "k", filterStrength = 0.8), null, "id", "N")
        assertEquals(SavedPreset("id", "N", "k", 0.8, 0, PaletteSelection(), ColorAdjust()), plain)
        val onTop = LabEditor.recipePreset(RenderParams(filterKey = "a", filterStrength = 0.8), under, "id", "N")
        assertEquals(SavedPreset("id", "N", "xpan_mono", 0.4, 2, under.palette, under.adjust), onTop)
        val own = RenderParams(leicaStyle = LeicaGlobalStyle.AUTHENTIC, palette = PaletteSelection(1.0, 0.0), adjust = ColorAdjust(tint = 5.0))
        val mixed = LabEditor.recipePreset(own, under, "id", "N")
        assertEquals(Triple(1, own.palette, own.adjust), Triple(mixed.leicaStyle, mixed.palette, mixed.adjust))
    }

    @Test
    fun descriptionsAreComplete() {
        assertEquals(253, lookDescriptions.size)
        assertEquals("Moody black & gold", lookDescriptions["norm_blackgold"])
    }
}
