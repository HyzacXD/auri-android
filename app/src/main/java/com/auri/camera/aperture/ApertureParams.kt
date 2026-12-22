package com.auri.camera.aperture

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.Locale

/**
 * Grouping for simulated aperture blade/creative styles (ported from `ApertureModel.swift`).
 */
enum class ApertureStyleGroup(val rawValue: String) {
    LENSES("Lenses"),
    CREATIVE("Creative"),
    VINTAGE("Vintage");

    val id: String get() = rawValue

    companion object {
        fun fromRawValue(raw: String?): ApertureStyleGroup? = entries.find { it.rawValue == raw }
    }
}

/**
 * Simulated virtual aperture diaphragm styles (exact raw values from `ApertureModel.swift`).
 */
@Serializable
enum class ApertureStyle(
    val rawValue: String,
    val group: ApertureStyleGroup,
    val title: String
) {
    @SerialName("round") ROUND("round", ApertureStyleGroup.LENSES, "Round"),
    @SerialName("hex6") HEX6("hex6", ApertureStyleGroup.LENSES, "6-Blade"),
    @SerialName("hept7") HEPT7("hept7", ApertureStyleGroup.LENSES, "7-Blade"),
    @SerialName("oct8") OCT8("oct8", ApertureStyleGroup.LENSES, "8-Blade"),
    @SerialName("nona9") NONA9("nona9", ApertureStyleGroup.LENSES, "9-Blade"),
    @SerialName("penta5") PENTA5("penta5", ApertureStyleGroup.LENSES, "5-Blade"),
    @SerialName("star8") STAR8("star8", ApertureStyleGroup.CREATIVE, "8-Pt Star"),
    @SerialName("cross4") CROSS4("cross4", ApertureStyleGroup.CREATIVE, "Cross"),
    @SerialName("snow6") SNOW6("snow6", ApertureStyleGroup.CREATIVE, "Snowflake"),
    @SerialName("heart") HEART("heart", ApertureStyleGroup.CREATIVE, "Heart"),
    @SerialName("sparkle") SPARKLE("sparkle", ApertureStyleGroup.CREATIVE, "Sparkle"),
    @SerialName("ninja") NINJA("ninja", ApertureStyleGroup.VINTAGE, "Ninja Star"),
    @SerialName("soapBubble") SOAP_BUBBLE("soapBubble", ApertureStyleGroup.VINTAGE, "Soap Bubble"),
    @SerialName("swirly") SWIRLY("swirly", ApertureStyleGroup.VINTAGE, "Swirly"),
    @SerialName("anamorphic") ANAMORPHIC("anamorphic", ApertureStyleGroup.VINTAGE, "Anamorphic");

    val id: String get() = rawValue

    companion object {
        fun fromRawValue(raw: String?): ApertureStyle? = entries.find { it.rawValue == raw }
    }
}

/**
 * Virtual aperture render parameters carried inside `RenderParams` (ported from `ApertureModel.swift`).
 *
 * [metricDepth] and [depthZoom] are transient runtime-only fields and are never serialized.
 */
@Serializable
data class ApertureParams(
    val enabled: Boolean = false,
    val fStop: Double = 2.0,
    val style: ApertureStyle = ApertureStyle.ROUND,
    /** `false` = physically coupled (round wide open, rays only stopped down); `true` = shape & rays at every stop. */
    val creative: Boolean = false,
    /** 0..1 user sunstar intensity. */
    val starburst: Double = 0.5,
    /** 0..1 user cat-eye barrel vignetting amount. */
    val catEye: Double = 0.4,
    val rotationDeg: Double = 0.0,
    /** Tap-to-focus point, normalized in portrait viewfinder (origin top-left). `null` = automatic. */
    val focusX: Double? = null,
    val focusY: Double? = null,
    /** `DeviceCaptureOrientation.rawValue` at the time of the frame / shutter press. */
    val orientation: Int = 0,
    /** Metric disparity (1/m) of this photo, gravity-upright. Never persisted. */
    @Transient
    val metricDepth: ApertureDepthMap? = null,
    /** Digital zoom of the frame [metricDepth] belongs to. Never persisted. */
    @Transient
    val depthZoom: Double = 1.0
) {
    val fLabel: String
        get() = if (fStop >= 10.0) {
            String.format(Locale.US, "ƒ%.0f", fStop)
        } else {
            String.format(Locale.US, "ƒ%.1f", fStop)
        }

    /** Focus point re-expressed in the gravity-upright photo (origin top-left). */
    val uprightFocus: Pair<Double, Double>?
        get() {
            val x = focusX ?: return null
            val y = focusY ?: return null
            return when (orientation) {
                1 -> y to (1.0 - x)           // landscapeLeft: screen-right is the sky
                2 -> (1.0 - y) to x           // landscapeRight: screen-left is the sky
                3 -> (1.0 - x) to (1.0 - y)
                else -> x to y
            }
        }

    /** Same subject when the preview was mirrored but the photo is not (or vice versa). */
    fun mirroredFocus(): ApertureParams = copy(focusX = focusX?.let { 1.0 - it })

    /** Clockwise degrees that turn an upright shape into the portrait-locked viewfinder. */
    val viewfinderRotationDeg: Double
        get() = when (orientation) {
            1 -> 90.0
            2 -> -90.0
            3 -> 180.0
            else -> 0.0
        }

    companion object {
        val stops: DoubleArray = doubleArrayOf(1.2, 1.4, 1.8, 2.0, 2.8, 4.0, 5.6, 8.0, 11.0, 16.0)
    }
}
