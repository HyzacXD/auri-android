package com.auri.camera.model

import com.auri.camera.aperture.ApertureDepthMap
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.aperture.ApertureStyle
import com.auri.camera.aperture.ApertureStyleGroup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppModelsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun captureBodyRawValuesAndAspectRatiosMatchIos() {
        assertEquals(listOf("xpan", "x2d", "32", "169", "11"), CaptureBody.entries.map { it.rawValue })
        assertEquals(65.0f / 24.0f, CaptureBody.XPAN.aspectRatio, 1e-6f)
        assertEquals(4.0f / 3.0f, CaptureBody.PHOTO_43.aspectRatio, 1e-6f)
        assertEquals(3.0f / 2.0f, CaptureBody.RATIO_32.aspectRatio, 1e-6f)
        assertEquals(16.0f / 9.0f, CaptureBody.RATIO_169.aspectRatio, 1e-6f)
        assertEquals(1.0f, CaptureBody.RATIO_11.aspectRatio, 1e-6f)
        assertTrue(CaptureBody.XPAN.isXPan)
        assertFalse(CaptureBody.PHOTO_43.isXPan)
        assertEquals(4, CaptureBody.photoAspectRatios.size)
        assertFalse(CaptureBody.photoAspectRatios.contains(CaptureBody.XPAN))
        for (b in CaptureBody.entries) {
            assertEquals(b, CaptureBody.fromRawValue(b.rawValue))
        }
    }

    @Test
    fun deviceCaptureOrientationRotationMathsMatchIos() {
        // Legacy landscape sensor (portraitBaseAngle = 90)
        assertEquals(90, DeviceCaptureOrientation.PORTRAIT.photoRotationAngle(isFrontCamera = false))
        assertEquals(0, DeviceCaptureOrientation.LANDSCAPE_LEFT.photoRotationAngle(isFrontCamera = false))
        assertEquals(180, DeviceCaptureOrientation.LANDSCAPE_RIGHT.photoRotationAngle(isFrontCamera = false))
        assertEquals(270, DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN.photoRotationAngle(isFrontCamera = false))

        // Front camera swaps landscape left/right
        assertEquals(180, DeviceCaptureOrientation.LANDSCAPE_LEFT.photoRotationAngle(isFrontCamera = true))
        assertEquals(0, DeviceCaptureOrientation.LANDSCAPE_RIGHT.photoRotationAngle(isFrontCamera = true))

        // Portrait sensor base angle = 0
        assertEquals(0, DeviceCaptureOrientation.PORTRAIT.photoRotationAngle(false, portraitBaseAngle = 0))
        assertEquals(270, DeviceCaptureOrientation.LANDSCAPE_LEFT.photoRotationAngle(false, portraitBaseAngle = 0))
        assertEquals(90, DeviceCaptureOrientation.LANDSCAPE_RIGHT.photoRotationAngle(false, portraitBaseAngle = 0))
        assertEquals(180, DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN.photoRotationAngle(false, portraitBaseAngle = 0))

        // HUD rotations
        assertEquals(0.0, DeviceCaptureOrientation.PORTRAIT.hudRotationDegrees, 1e-9)
        assertEquals(90.0, DeviceCaptureOrientation.LANDSCAPE_LEFT.hudRotationDegrees, 1e-9)
        assertEquals(-90.0, DeviceCaptureOrientation.LANDSCAPE_RIGHT.hudRotationDegrees, 1e-9)
        assertEquals(180.0, DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN.hudRotationDegrees, 1e-9)
    }

    @Test
    fun enumsHaveExactRawValuesAndCounts() {
        assertEquals(9, CaptureMode.entries.size)
        assertEquals(
            listOf("normal", "fast", "hq", "hq_raw", "up", "night", "long_exp", "double_exp", "video"),
            CaptureMode.entries.map { it.rawValue }
        )
        assertEquals("Night", CaptureMode.NIGHT.introLabel)
        assertEquals(" Night Art", CaptureMode.NIGHT.lunaBadgeSuffix)

        assertEquals(listOf(0, 1, 2), LeicaGlobalStyle.entries.map { it.rawValue })
        assertEquals(listOf(0, 1), CaptureFXStyle.entries.map { it.rawValue })
        assertEquals(listOf(0, 1, 2, 3), ShutterSoundOption.entries.map { it.rawValue })
        assertEquals(listOf(0, 1), LensSwitchFX.entries.map { it.rawValue })
        assertEquals(listOf(0, 1, 2), NormalAlgo.entries.map { it.rawValue })
        assertEquals(listOf(0, 1, 2, 3, 4, 5), LongExposureMode.entries.map { it.rawValue })
        assertEquals(listOf(2, 2, 0, 30, 2, 2), LongExposureMode.entries.map { it.defaultDurationSec })
        assertTrue(LongExposureMode.STAR_TRAILS.requiresHomography)
        assertTrue(LongExposureMode.STARRY_SKY.requiresHomography)
        assertFalse(LongExposureMode.NEON_TRAILS.requiresHomography)

        assertEquals(24, FrameStyle.entries.size)
        assertEquals((0..23).toList(), FrameStyle.entries.map { it.rawValue })
        assertEquals("None", FrameStyle.NONE.category)
        assertEquals("Leica", FrameStyle.LEICA_CLASSIC_WHITE.category)
        assertEquals("XPan / Hasselblad", FrameStyle.HASSELBLAD_CLASSIC.category)
        assertEquals("Film & Instant", FrameStyle.FILM_35MM_SPROCKET.category)

        assertEquals(15, ApertureStyle.entries.size)
        assertEquals(3, ApertureStyleGroup.entries.size)
        assertEquals(ApertureStyle.SOAP_BUBBLE, ApertureStyle.fromRawValue("soapBubble"))
    }

    @Test
    fun paletteColorAdjustAndManualParamsMath() {
        val neutral = PaletteSelection(0.4, -0.4)
        assertTrue(neutral.isNeutral)
        assertEquals(1.0, PaletteSelection(0.0, 0.0).colorCharacter, 1e-9)
        assertEquals(1.8, PaletteSelection(0.0, 100.0).colorCharacter, 1e-9)
        assertEquals(0.2, PaletteSelection(0.0, -100.0).colorCharacter, 1e-9)

        assertTrue(ColorAdjust().isZero)
        assertFalse(ColorAdjust(halationBoost = 1.0).isZero)

        assertTrue(ManualCamParams().isAutoExposure)
        assertFalse(ManualCamParams(shutterIndex = 1).isAutoExposure)
        assertFalse(ManualCamParams(isoIndex = 2).isAutoExposure)
        assertEquals(14, ManualCamParams.shutterSpeeds.size)
        assertEquals(9, ManualCamParams.isoSteps.size)
        assertEquals(6, ManualCamParams.wbPresets.size)
    }

    @Test
    fun apertureParamsMathAndSerialization() {
        val p = ApertureParams(
            enabled = true,
            fStop = 1.4,
            style = ApertureStyle.SOAP_BUBBLE,
            focusX = 0.25,
            focusY = 0.75,
            orientation = 1,
            metricDepth = ApertureDepthMap(2, 2, floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)),
            depthZoom = 2.5
        )
        assertEquals("ƒ1.4", p.fLabel)
        assertEquals("ƒ11", p.copy(fStop = 11.0).fLabel)
        assertEquals(0.75 to 0.75, p.uprightFocus)
        assertEquals(0.25 to 0.25, p.copy(orientation = 2).uprightFocus)
        assertEquals(0.75 to 0.25, p.copy(orientation = 3).uprightFocus)
        assertEquals(0.25 to 0.75, p.copy(orientation = 0).uprightFocus)
        assertEquals(0.75, p.mirroredFocus().focusX!!, 1e-9)
        assertEquals(90.0, p.viewfinderRotationDeg, 1e-9)
        assertEquals(-90.0, p.copy(orientation = 2).viewfinderRotationDeg, 1e-9)

        // metricDepth & depthZoom must never serialize
        val encoded = json.encodeToString(p)
        assertFalse(encoded.contains("metricDepth"))
        assertFalse(encoded.contains("depthZoom"))
        assertTrue(encoded.contains("\"soapBubble\""))
        val decoded = json.decodeFromString<ApertureParams>(encoded)
        assertNull(decoded.metricDepth)
        assertEquals(1.0, decoded.depthZoom, 1e-9)
        assertEquals(ApertureStyle.SOAP_BUBBLE, decoded.style)
        assertEquals(1.4, decoded.fStop, 1e-9)
    }

    @Test
    fun exifMetadataFormattingAndFocal35Math() {
        val exif = ExifMetadata(
            make = "Google",
            model = "Pixel 9 Pro",
            focal35 = 24,
            fNumber = 1.68,
            exposureTime = 1.0 / 250.0,
            iso = 400,
            dateTime = "2026:12:21 20:55:10"
        )
        assertEquals("Google Pixel 9 Pro", exif.deviceLabel)
        assertEquals("24mm", exif.focalString)
        assertEquals("f/1.7", exif.apertureString)
        assertEquals("1/250s", exif.shutterString)
        assertEquals("ISO400", exif.isoString)
        assertEquals("24mm   f/1.7   1/250s   ISO400", exif.specLine)
        assertEquals("2026.12.21  20:55", exif.dateLabel)

        // Long shutter (>= 0.5s) formats in seconds
        assertEquals("2.5s", exif.copy(exposureTime = 2.5).shutterString)
        // Deduplicate manufacturer prefix
        assertEquals("Xiaomi 15 Ultra", ExifMetadata(make = "Xiaomi", model = "Xiaomi 15 Ultra").deviceLabel)
        assertEquals("Google Pixel 9", ExifMetadata.readableHardwareModel("google", "Pixel 9"))
        assertEquals("Samsung SM-S928B", ExifMetadata.readableHardwareModel("samsung", "Samsung SM-S928B"))

        // 35mm equivalent focal length: 6.9mm lens on 9.8x7.3mm (~1/1.3") sensor -> ~24mm
        val eq = ExifMetadata.computeFocal35(focalLengthMm = 6.9f, sensorWidthMm = 9.8f, sensorHeightMm = 7.3f)
        assertEquals(24, eq)
    }

    @Test
    fun catalogJsonDeserializesIntoFilterEntries() {
        // Locate assets/luts/catalog.json relative to module or repo root
        val candidates = listOf(
            File("src/main/assets/luts/catalog.json"),
            File("app/src/main/assets/luts/catalog.json")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("catalog.json must exist in assets/luts/", file)
        val entries = json.decodeFromString<List<FilterEntry>>(file!!.readText())
        assertTrue("Expected >200 filter entries, got ${entries.size}", entries.size > 200)
        val original = entries.find { it.key == "original" }
        assertNotNull(original)
        val m9 = entries.find { it.key == "leica_m9_neural" }
        assertNotNull(m9)
        assertTrue(m9!!.isLunaAi)
        val xpan = entries.find { it.key == "xpan_portrait" }
        assertNotNull(xpan?.xpan)
        assertEquals(1.07f, xpan!!.xpan!!.r!!, 1e-5f)
    }
}
