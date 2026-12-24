package com.auri.camera.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.gpu.ModeIntro
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.io.IOException
import kotlin.math.abs

// MARK: - Int-backed Enum Serializer Helper

internal open class IntEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val toInt: (T) -> Int,
    private val fromInt: (Int) -> T
) : KSerializer<T> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(serialName, PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: T) = encoder.encodeInt(toInt(value))
    override fun deserialize(decoder: Decoder): T = fromInt(decoder.decodeInt())
}

// MARK: - Core Enums (exact raw values from AppModels.swift)

@Serializable
enum class CaptureBody(
    val rawValue: String,
    val pillLabel: String,
    val badgeLabel: String,
    val menuTitle: String,
    val aspectRatio: Float
) {
    @SerialName("xpan") XPAN("xpan", "XPAN", "65:24", "65:24 · XPAN", 65.0f / 24.0f),
    @SerialName("x2d") PHOTO_43("x2d", "4:3", "4:3", "4:3 · Full Sensor", 4.0f / 3.0f),
    @SerialName("32") RATIO_32("32", "3:2", "3:2", "3:2 · Classic", 3.0f / 2.0f),
    @SerialName("169") RATIO_169("169", "16:9", "16:9", "16:9 · Widescreen", 16.0f / 9.0f),
    @SerialName("11") RATIO_11("11", "1:1", "1:1", "1:1 · Square", 1.0f);

    val id: String get() = rawValue
    val isXPan: Boolean get() = this == XPAN

    companion object {
        val photoAspectRatios: List<CaptureBody> = listOf(PHOTO_43, RATIO_32, RATIO_169, RATIO_11)
        fun fromRawValue(raw: String?): CaptureBody? = entries.find { it.rawValue == raw }
    }
}

private object DeviceCaptureOrientationSerializer : IntEnumSerializer<DeviceCaptureOrientation>(
    "DeviceCaptureOrientation",
    { it.rawValue },
    { DeviceCaptureOrientation.fromRawValue(it) ?: DeviceCaptureOrientation.PORTRAIT }
)

/**
 * Gravity-derived physical camera orientation (works even when screen rotation lock is enabled).
 */
@Serializable(with = DeviceCaptureOrientationSerializer::class)
enum class DeviceCaptureOrientation(val rawValue: Int) {
    /** Upright portrait (earpiece top, gravity -Y). */
    PORTRAIT(0),
    /** Turned 90° CCW (earpiece left, power button top, gravity -X). */
    LANDSCAPE_LEFT(1),
    /** Turned 90° CW (earpiece right, volume buttons top, gravity +X). */
    LANDSCAPE_RIGHT(2),
    /** Upside down (earpiece bottom, gravity +Y). */
    PORTRAIT_UPSIDE_DOWN(3);

    val isLandscape: Boolean
        get() = this == LANDSCAPE_LEFT || this == LANDSCAPE_RIGHT

    /**
     * Hardware rotation angle in degrees (`0, 90, 180, 270`) so saved JPEG/DNG is right-side-up.
     * Matches iOS `AVCaptureConnection.videoRotationAngle` and Android Camera2 `JPEG_ORIENTATION`.
     */
    fun photoRotationAngle(isFrontCamera: Boolean, portraitBaseAngle: Int = 90): Int {
        val delta = when (this) {
            PORTRAIT -> 0
            PORTRAIT_UPSIDE_DOWN -> 180
            LANDSCAPE_LEFT -> if (isFrontCamera) 90 else 270
            LANDSCAPE_RIGHT -> if (isFrontCamera) 270 else 90
        }
        val angle = (portraitBaseAngle + delta) % 360
        return if (angle < 0) angle + 360 else angle
    }

    /**
     * EXIF orientation mapping a portrait-locked buffer into gravity-upright orientation
     * (Android `ExifInterface` equivalent of iOS `videoBufferToUprightOrientation`).
     */
    val exifOrientation: Int
        get() = when (this) {
            PORTRAIT -> ExifInterface.ORIENTATION_NORMAL
            LANDSCAPE_LEFT -> ExifInterface.ORIENTATION_ROTATE_270
            LANDSCAPE_RIGHT -> ExifInterface.ORIENTATION_ROTATE_90
            PORTRAIT_UPSIDE_DOWN -> ExifInterface.ORIENTATION_ROTATE_180
        }

    /**
     * Clockwise rotation in degrees to display a gravity-upright image inside a portrait-locked
     * viewfinder (Android equivalent of `uprightToPortraitScreenUIImageOrientation`).
     */
    val uprightToPortraitDegrees: Int
        get() = when (this) {
            PORTRAIT -> 0
            LANDSCAPE_LEFT -> 90
            LANDSCAPE_RIGHT -> 270
            PORTRAIT_UPSIDE_DOWN -> 180
        }

    /**
     * Rotation angle (degrees CW in y-down portrait screen coordinates) keeping HUD overlays
     * aligned with gravity.
     */
    val hudRotationDegrees: Double
        get() = when (this) {
            PORTRAIT -> 0.0
            LANDSCAPE_LEFT -> 90.0
            LANDSCAPE_RIGHT -> -90.0
            PORTRAIT_UPSIDE_DOWN -> 180.0
        }

    companion object {
        fun fromRawValue(raw: Int): DeviceCaptureOrientation? = entries.find { it.rawValue == raw }

        /** Maps Android `OrientationEventListener` degrees (0..359) to [DeviceCaptureOrientation]. */
        fun fromSensorOrientationDegrees(degrees: Int): DeviceCaptureOrientation {
            if (degrees < 0) return PORTRAIT
            val norm = ((degrees % 360) + 360) % 360
            return when {
                norm in 45 until 135 -> LANDSCAPE_RIGHT
                norm in 135 until 225 -> PORTRAIT_UPSIDE_DOWN
                norm in 225 until 315 -> LANDSCAPE_LEFT
                else -> PORTRAIT
            }
        }
    }
}

@Serializable
enum class CaptureMode(
    val rawValue: String,
    val title: String,
    /** Shown for a moment when the mode begins. */
    val introLabel: String?,
    val intro: ModeIntro?,
    val lunaBadgeSuffix: String
) {
    @SerialName("normal") NORMAL("normal", "NORMAL", null, null, ""),
    @SerialName("fast") FAST("fast", "FAST", null, null, ""),
    @SerialName("hq") HQ("hq", "HQ", "HQ", ModeIntro.SHARPEN, ""),
    @SerialName("hq_raw") HQ_RAW("hq_raw", "HQ RAW", "HQ RAW", ModeIntro.SHARPEN, " RAW"),
    @SerialName("up") UP("up", "UP", "Ultra Pixel", ModeIntro.SHARPEN, " UP"),
    @SerialName("night") NIGHT("night", "NIGHT", "Night", ModeIntro.LIFT, " Night Art"),
    @SerialName("long_exp") LONG_EXP("long_exp", "LONG EXP", "Long Exposure", ModeIntro.TRAILS, " Long Exp"),
    @SerialName("double_exp") DOUBLE_EXP("double_exp", "DOUBLE EXP", null, null, ""),
    @SerialName("video") VIDEO("video", "VIDEO", "Video", null, "");

    val id: String get() = rawValue

    /** Whether the flash fires; the torch works everywhere. */
    val usesFlash: Boolean get() = this == NORMAL || this == FAST || this == DOUBLE_EXP

    companion object {
        fun fromRawValue(raw: String?): CaptureMode? = entries.find { it.rawValue == raw }
    }
}

private object LeicaGlobalStyleSerializer : IntEnumSerializer<LeicaGlobalStyle>(
    "LeicaGlobalStyle",
    { it.rawValue },
    { LeicaGlobalStyle.fromRawValue(it) ?: LeicaGlobalStyle.OFF }
)

@Serializable(with = LeicaGlobalStyleSerializer::class)
enum class LeicaGlobalStyle(
    val rawValue: Int,
    val label: String,
    val shortLabel: String
) {
    OFF(0, "Off", "STD"),
    AUTHENTIC(1, "Leica Authentic", "AUTH"),
    VIBRANT(2, "Leica Vibrant", "VIB");

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): LeicaGlobalStyle? = entries.find { it.rawValue == raw }
    }
}

private object CaptureFXStyleSerializer : IntEnumSerializer<CaptureFXStyle>(
    "CaptureFXStyle",
    { it.rawValue },
    { CaptureFXStyle.fromRawValue(it) ?: CaptureFXStyle.CURTAIN }
)

@Serializable(with = CaptureFXStyleSerializer::class)
enum class CaptureFXStyle(val rawValue: Int, val label: String) {
    FILM_DEVELOP(0, "Film Develop"),
    CURTAIN(1, "Curtain Shutter");

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): CaptureFXStyle? = entries.find { it.rawValue == raw }
    }
}

private object ShutterSoundOptionSerializer : IntEnumSerializer<ShutterSoundOption>(
    "ShutterSoundOption",
    { it.rawValue },
    { ShutterSoundOption.fromRawValue(it) ?: ShutterSoundOption.LEICA_MECH }
)

@Serializable(with = ShutterSoundOptionSerializer::class)
enum class ShutterSoundOption(val rawValue: Int, val label: String) {
    CAMERA_SIM(0, "Classic Film"),
    OPPO(1, "Soft Shutter"),
    LEICA_MECH(2, "Leica Mechanical"),
    LEICA_MODERN(3, "Leica Modern");

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): ShutterSoundOption? = entries.find { it.rawValue == raw }
    }
}

private object LensSwitchFXSerializer : IntEnumSerializer<LensSwitchFX>(
    "LensSwitchFX",
    { it.rawValue },
    { LensSwitchFX.fromRawValue(it) ?: LensSwitchFX.ZOOM_BLUR }
)

@Serializable(with = LensSwitchFXSerializer::class)
enum class LensSwitchFX(val rawValue: Int, val label: String) {
    ZOOM_BLUR(0, "Zoom Blur"),
    SHUTTER_CLOSE(1, "Shutter Curtain");

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): LensSwitchFX? = entries.find { it.rawValue == raw }
    }
}

private object NormalAlgoSerializer : IntEnumSerializer<NormalAlgo>(
    "NormalAlgo",
    { it.rawValue },
    { NormalAlgo.fromRawValue(it) ?: NormalAlgo.HARDWARE_ISP }
)

@Serializable(with = NormalAlgoSerializer::class)
enum class NormalAlgo(
    val rawValue: Int,
    val label: String,
    val shortTag: String,
    val descriptionText: String
) {
    HARDWARE_ISP(
        0,
        "Hardware ISP",
        "ISP",
        "Native hardware ISP with Leica/LUT color science. Fastest shutter and cleanest everyday output."
    ),
    RAW_HDR(
        1,
        "RAW 1× HDR+",
        "RAW HDR+",
        "Skips most of the phone's own processing: 1 to 5 RAW shots are merged and developed by Auri. More room in skies and shadows, but slower and without digital zoom. HQ RAW does nearly the same, with 3 to 6 shots."
    ),
    PROCESS_ZERO(
        2,
        "Process Zero (RAW)",
        "PROC ZERO",
        "Minimal Bayer RAW development (0 NR, 0 sharpening, 0 local tone mapping) for pure, organic optical sensor rendering. Saves a JPEG; the DNG is added only when Save RAW (DNG) is on."
    );

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): NormalAlgo? = entries.find { it.rawValue == raw }
    }
}

private object LongExposureModeSerializer : IntEnumSerializer<LongExposureMode>(
    "LongExposureMode",
    { it.rawValue },
    { LongExposureMode.fromRawValue(it) ?: LongExposureMode.NEON_TRAILS }
)

/**
 * Complete Ambilight / Long Exposure sub-modes (AmbilightEngine modes 0..5 + `ambilight_parameter.xml`).
 */
@Serializable(with = LongExposureModeSerializer::class)
enum class LongExposureMode(
    val rawValue: Int,
    val label: String,
    val fullTitle: String,
    val shortDetail: String,
    val iconName: String,
    /** Default capture duration in seconds (0 = manual BULB, max 60s). */
    val defaultDurationSec: Int
) {
    NEON_TRAILS(0, "NEON", "Neon Trails", "Traffic", "car.2.fill", 2),
    SILKY_WATER(1, "SILKY", "Silky Water", "Flow", "drop.fill", 2),
    LIGHT_PAINTING(2, "LIGHT", "Light Painting", "Bulb", "scribble.variable", 0),
    STAR_TRAILS(3, "STARS", "Star Trails", "30s+", "sparkle", 30),
    MOVING_CROWD(4, "CROWD", "Moving Crowd", "Motion", "figure.walk.motion", 2),
    STARRY_SKY(5, "SKY", "Starry Sky", "Astro", "moon.stars.fill", 2);

    val id: Int get() = rawValue

    /** Whether this mode needs full 3×3 homography alignment when handheld (stars/sky). */
    val requiresHomography: Boolean get() = this == STAR_TRAILS || this == STARRY_SKY

    companion object {
        fun fromRawValue(raw: Int): LongExposureMode? = entries.find { it.rawValue == raw }
    }
}

private object SceneTierSerializer : IntEnumSerializer<SceneTier>(
    "SceneTier",
    { it.rawValue },
    { SceneTier.fromRawValue(it) ?: SceneTier.DAYLIGHT }
)

@Serializable(with = SceneTierSerializer::class)
enum class SceneTier(val rawValue: Int, val label: String) {
    DAYLIGHT(0, "DAYLIGHT"),
    INDOOR(1, "INDOOR"),
    DIM(2, "DIM"),
    DARK(3, "LOW LIGHT");

    companion object {
        fun fromRawValue(raw: Int): SceneTier? = entries.find { it.rawValue == raw }
    }
}

// MARK: - Complete Frame / Watermark Styles (24 styles: XPan-Mode + the base camera app)

private object FrameStyleSerializer : IntEnumSerializer<FrameStyle>(
    "FrameStyle",
    { it.rawValue },
    { FrameStyle.fromRawValue(it) ?: FrameStyle.NONE }
)

@Serializable(with = FrameStyleSerializer::class)
enum class FrameStyle(
    val rawValue: Int,
    val category: String,
    val displayName: String,
    val shortTag: String
) {
    NONE(0, "None", "No Frame", "OFF"),
    // Leica Series
    LEICA_CLASSIC_WHITE(1, "Leica", "Leica Classic White", "LC W"),
    LEICA_FILM_DARK(2, "Leica", "Leica Classic Dark", "LC D"),
    LEICA_BLUR_LIGHT(3, "Leica", "Leica Translucent Light", "LB L"),
    LEICA_BLUR_DARK(4, "Leica", "Leica Translucent Dark", "LB D"),
    LEICA_LIMITED(5, "Leica", "Leica Gallery Mat", "LTD"),
    LEICA_EXIF_GRID(6, "Leica", "Leica Editorial Bar", "GRID"),
    LEICA_VERTICAL_SIDE(7, "Leica", "Leica Side Border", "SIDE"),
    LEICA_MASTER_LENS(8, "Leica", "Leica Master Lens", "LENS"),
    LEICA_TOP_CENTER(9, "Leica", "Leica Minimal Top", "TOP"),
    LEICA_GOLD_EDITION(10, "Leica", "Leica Noir Gold", "GOLD"),
    LEICA_LIVE_MOMENT(11, "Leica", "Leica Viewfinder", "LIVE"),
    // XPan & Hasselblad Series
    HASSELBLAD_CLASSIC(12, "XPan / Hasselblad", "Hasselblad Classic", "HB C"),
    XPAN_GALLERY_MAT(13, "XPan / Hasselblad", "XPAN Gallery Mat", "XPAN"),
    HASSELBLAD_STRIP(14, "XPan / Hasselblad", "Hasselblad Strip", "HB S"),
    HASSELBLAD_IN_IMAGE(15, "XPan / Hasselblad", "In-Image Device", "IN"),
    HASSELBLAD_LOGO_ONLY(16, "XPan / Hasselblad", "Create to Inspire", "LOGO"),
    AMBIENT_COLOR_BLUR(17, "XPan / Hasselblad", "Ambient Color Blur", "AMB"),
    // Film & Instant Series
    FILM_35MM_SPROCKET(18, "Film & Instant", "35mm Film Strip", "35MM"),
    FILM_TEXTURED_PAPER(19, "Film & Instant", "Archival Paper Mat", "MAT"),
    FILM_FROSTED_GOLD(20, "Film & Instant", "Frosted Bronze Mat", "FRST"),
    POLAROID_WHITE(21, "Film & Instant", "Instant Print White", "POL W"),
    POLAROID_BLACK(22, "Film & Instant", "Instant Print Dark", "POL B"),
    MINIMAL_STAMP(23, "Film & Instant", "Minimal EXIF Stamp", "TAG");

    val id: Int get() = rawValue

    companion object {
        fun fromRawValue(raw: Int): FrameStyle? = entries.find { it.rawValue == raw }
    }
}

// MARK: - 2D Palette, Manual Controls & Adjustments

@Serializable
data class PaletteSelection(
    /** `-100` (Dark) .. `+100` (Bright). */
    val tone: Double = 0.0,
    /** `-100` (Muted) .. `+100` (Vivid). */
    val color: Double = 0.0
) {
    val isNeutral: Boolean get() = abs(tone) < 0.5 && abs(color) < 0.5

    /** Matches `Palette.kt`: `colorCharacter = 1 + (color / 100) * 0.8` (`0.2 .. 1.8`). */
    val colorCharacter: Double get() = 1.0 + (color / 100.0) * 0.8
}

@Serializable
data class ColorAdjust(
    val contrast: Double = 0.0,      // -100 .. +100
    val temperature: Double = 0.0,   // -100 .. +100
    val tint: Double = 0.0,          // -100 .. +100
    val saturation: Double = 0.0,    // -100 .. +100
    val sharpness: Double = 0.0,     // 0 .. 100
    val vignetteBoost: Double = 0.0, // 0 .. 100
    val grainBoost: Double = 0.0,    // 0 .. 100
    val halationBoost: Double = 0.0  // 0 .. 100
) {
    val isZero: Boolean
        get() = abs(contrast) < 0.5 && abs(temperature) < 0.5 && abs(tint) < 0.5 &&
            abs(saturation) < 0.5 && sharpness < 0.5 && vignetteBoost < 0.5 &&
            grainBoost < 0.5 && halationBoost < 0.5
}

@Serializable
data class ManualCamParams(
    val ev: Float = 0.0f,           // -3.0 .. +3.0
    val shutterIndex: Int = 0,      // 0 = AUTO, 1..N = shutterSpeeds
    val isoIndex: Int = 0,          // 0 = AUTO, 1..N = isoSteps
    val wbPreset: Int = 0,          // 0 = AUTO, 1..5 = wbPresets
    val manualFocus: Float = -1.0f  // -1 = AF, 0.0 .. 1.0 = lensPosition
) {
    data class ShutterStep(val label: String, val seconds: Double)
    data class IsoStep(val label: String, val value: Float)
    data class WbPreset(val label: String, val kelvin: Float, val tint: Float)

    val isAutoExposure: Boolean get() = shutterIndex == 0 && isoIndex == 0

    companion object {
        val shutterSpeeds: List<ShutterStep> = listOf(
            ShutterStep("AUTO", 0.0),
            ShutterStep("1/8000", 1.0 / 8000.0),
            ShutterStep("1/4000", 1.0 / 4000.0),
            ShutterStep("1/2000", 1.0 / 2000.0),
            ShutterStep("1/1000", 1.0 / 1000.0),
            ShutterStep("1/500", 1.0 / 500.0),
            ShutterStep("1/250", 1.0 / 250.0),
            ShutterStep("1/125", 1.0 / 125.0),
            ShutterStep("1/60", 1.0 / 60.0),
            ShutterStep("1/30", 1.0 / 30.0),
            ShutterStep("1/15", 1.0 / 15.0),
            ShutterStep("1/8", 1.0 / 8.0),
            ShutterStep("1/4", 1.0 / 4.0),
            ShutterStep("1/2", 0.5)
        )

        val isoSteps: List<IsoStep> = listOf(
            IsoStep("AUTO", 0f),
            IsoStep("50", 50f),
            IsoStep("100", 100f),
            IsoStep("200", 200f),
            IsoStep("400", 400f),
            IsoStep("800", 800f),
            IsoStep("1600", 1600f),
            IsoStep("3200", 3200f),
            IsoStep("6400", 6400f)
        )

        val wbPresets: List<WbPreset> = listOf(
            WbPreset("AUTO", 0f, 0f),
            WbPreset("Tungsten", 3200f, 0f),
            WbPreset("Fluorescent", 4200f, 12f),
            WbPreset("Daylight", 5500f, 0f),
            WbPreset("Cloudy", 6500f, 5f),
            WbPreset("Shade", 7500f, 8f)
        )
    }
}

// MARK: - XPan Filter Procedural Specification

@Serializable
data class XPanFilterMath(
    val c: Float? = null,   // contrast (default 1.0)
    val l: Float? = null,   // black lift (default 0.0)
    val s: Float? = null,   // saturation (default 1.0)
    val r: Float? = null,   // red gain (default 1.0)
    val g: Float? = null,   // green gain (default 1.0)
    val b: Float? = null,   // blue gain (default 1.0)
    val m: Boolean? = null, // monochrome
    val t: Float? = null,   // temp (-1..1)
    val i: Float? = null,   // tint (-1..1)
    val sh: Float? = null,  // sharpen (0..1)
    val sr: Float? = null,  // shadow R (-40..40)
    val sg: Float? = null,  // shadow G
    val sb: Float? = null,  // shadow B
    val hr: Float? = null,  // highlight R (-40..40)
    val hg: Float? = null,  // highlight G
    val hb: Float? = null,  // highlight B
    val hk: Boolean? = null // highlight S-curve slope protection above 0.72 (v8)
)

@Serializable
data class SavedPreset(
    val id: String,
    val name: String,
    val baseFilterKey: String,
    val filterStrength: Double,
    val leicaStyle: Int,
    val palette: PaletteSelection,
    val adjust: ColorAdjust
)

@Serializable
data class FilterEntry(
    val cat: String,
    val name: String,
    val key: String,
    val lut: String? = null,
    val preset: String? = null,
    val aiMode: Int? = null,
    val vignette: Float? = null,
    val grain: Float? = null,
    val softGlow: Float? = null,
    val halo: Float? = null,
    val haloR: Float? = null,
    val haloG: Float? = null,
    val haloB: Float? = null,
    val xpan: XPanFilterMath? = null,
    @Transient
    val customPath: String? = null,
    @Transient
    val savedPreset: SavedPreset? = null
) {
    val id: String get() = key
    val isLunaAi: Boolean get() = (aiMode ?: 0) != 0
    val defaultVignette: Double get() = (vignette ?: 0f).toDouble()
    val defaultGrain: Double get() = (grain ?: 0f).toDouble()
    val defaultSoftGlow: Double get() = (softGlow ?: 0f).toDouble()
    val defaultHalo: Double get() = (halo ?: 0f).toDouble()
    val haloColor: Triple<Float, Float, Float>
        get() = Triple(haloR ?: 1.0f, haloG ?: 0.30f, haloB ?: 0.12f)
}

// MARK: - App Render Parameters

/** The three states of the LIGHT button. */
enum class LightMode(val label: String) {
    OFF("Off"), AUTHENTIC("Authentic"), ULTRA_HDR("Ultra HDR");

    companion object {
        fun of(authentic: Boolean, ultraHdr: Boolean) = if (authentic) AUTHENTIC else if (ultraHdr) ULTRA_HDR else OFF
    }
}

data class RenderParams(
    val filterKey: String = "original",
    val filterStrength: Double = 1.0,
    val leicaStyle: LeicaGlobalStyle = LeicaGlobalStyle.OFF,
    val authenticLighting: Boolean = false,
    val sceneTier: SceneTier = SceneTier.DAYLIGHT,
    val isNightStack: Boolean = false,
    val exposureSec: Double = 1.0 / 120.0,
    val zoomRatio: Float = 1.0f,
    /** f-number of the real lens, not of the simulated aperture. */
    val lensAperture: Double = 1.8,
    val palette: PaletteSelection = PaletteSelection(),
    val adjust: ColorAdjust = ColorAdjust(),
    /** Lab exposure in stops, applied to the ungraded picture. */
    val exposureEV: Double = 0.0,
    val aperture: ApertureParams = ApertureParams(),
    val body: CaptureBody = CaptureBody.PHOTO_43,
    val frameStyle: FrameStyle = FrameStyle.NONE,
    val autoFrame: Boolean = false,
    val showLunaBadge: Boolean = false,
    val lunaBadgeText: String = "IRO.",
    val customDeviceName: String = "",
    val customSubtitle: String = "",
    val masterLensName: String = "SUMMILUX-M 1:1.4/35 ASPH.",
    /** Highlights that shine on HDR screens. Instead of [authenticLighting], never with it. */
    val ultraHdr: Boolean = false
) {
    val light: LightMode get() = LightMode.of(authenticLighting, ultraHdr)

    fun withLight(mode: LightMode) = copy(authenticLighting = mode == LightMode.AUTHENTIC, ultraHdr = mode == LightMode.ULTRA_HDR)
}

// MARK: - Media Asset Loader

object BundledMedia {
    /**
     * Decodes a bundled media image from `assets/media/<name>` (defaults to `.png` when no
     * extension is supplied).
     */
    fun image(context: Context, name: String): Bitmap? {
        val fileName = if (name.contains('.')) name else "$name.png"
        return try {
            context.assets.open("media/$fileName").use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        } catch (_: IOException) {
            null
        }
    }
}

// MARK: - Brand Theme Colors (exact RGB values from AppModels.swift)

object XPanTheme {
    val orange = Color(red = 0.957f, green = 0.482f, blue = 0.125f)   // #F47B20
    val amber = Color(red = 1.0f, green = 0.753f, blue = 0.251f)      // #FFC040
    val leicaRed = Color(red = 0.886f, green = 0.106f, blue = 0.137f) // #E21B23
    val introRed = Color(red = 0.910f, green = 0.157f, blue = 0.157f) // #E82828
    val surface = Color(red = 0.086f, green = 0.086f, blue = 0.102f)  // #16161A
    val card = Color(red = 0.133f, green = 0.133f, blue = 0.157f)     // #222228
    val gold = Color(red = 0.902f, green = 0.647f, blue = 0.310f)     // #E6A54F
}
