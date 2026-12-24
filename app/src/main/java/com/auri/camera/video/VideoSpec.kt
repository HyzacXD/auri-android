package com.auri.camera.video

import com.auri.camera.aperture.ApertureParams
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class VideoSize(val label: String, val long: Int, val short: Int) {
    HD("1080p", 1920, 1080), UHD("4K", 3840, 2160)
}

enum class VideoCodec(val label: String, val mime: String) {
    HEVC("HEVC", "video/hevc"), AVC("H.264", "video/avc")
}

enum class Steadiness(val label: String, val note: String) {
    OFF("Off", "For a tripod"),
    OPTICAL("Optical", "Only the lens moves; nothing is cropped"),
    STANDARD("Standard", "Electronic and optical together"),
    ACTIVE("Active", "Auri's own, for walking; crops more")
}

enum class VideoDenoise(val label: String, val frames: Int) { OFF("Off", 1), LIGHT("Light", 4), STRONG("Strong", 10) }

/** What the user chose; the phone may offer less, see [VideoPlan]. */
@Serializable
data class VideoParams(
    val size: VideoSize = VideoSize.HD,
    val fps: Int = 30,
    val shape: VideoShape = VideoShape.WIDE,
    val codec: VideoCodec = VideoCodec.HEVC,
    val curve: VideoCurve = VideoCurve.STANDARD,
    val steadiness: Steadiness = Steadiness.STANDARD,
    /** Times the bits a second that Auri finds right for size, speed and colour. */
    val bitrate: Double = 1.0,
    /** Off unless asked for: the phone cleans every frame already, and the time is better spent on steady frame rates. */
    val denoise: VideoDenoise = VideoDenoise.OFF,
    /** Focus follows the tapped subject, or a face. */
    val tracking: Boolean = true,
    /** Shows log and HLG with normal contrast; the file stays as chosen. */
    val viewAssist: Boolean = true,
    /** What [viewAssist] shows, see [ViewLuts]. */
    val view: String = ViewLuts.NEUTRAL,
    val lowCut: Boolean = false,
    /** Simulated blur behind the subject, by f-stop. The focus goes with the subject, so none is stored. */
    val aperture: ApertureParams = ApertureParams(fStop = 2.8),
    /** 0..1: how much of the look stays off the skin. */
    val skinProtect: Double = 0.0,
    /** -1..1 */
    val skinWarmth: Double = 0.0,
    val skinLight: Double = 0.0,
    val surroundingsLight: Double = 0.0,
    val surroundingsColour: Double = 0.0
) {
    /** Skin and surroundings are graded apart. */
    val grades get() = skinProtect != 0.0 || skinWarmth != 0.0 || skinLight != 0.0 || surroundingsLight != 0.0 || surroundingsColour != 0.0

    fun withoutGrades() = copy(skinProtect = 0.0, skinWarmth = 0.0, skinLight = 0.0, surroundingsLight = 0.0, surroundingsColour = 0.0)
}

/** What a camera can record. */
data class VideoOffer(
    /** Frames a second that each size reaches with a picture of 16:9. */
    val sizes: Map<VideoSize, List<Int>> = emptyMap(),
    /** The same with the whole 4:3 sensor. */
    val whole: Map<VideoSize, List<Int>> = emptyMap(),
    /** 10-bit HLG stream. */
    val hlg: Boolean = false,
    /** Accepts a tone curve of ours with this many points; 0 = no. */
    val curvePoints: Int = 0,
    val makerSteady: Boolean = false,
    val optical: Boolean = false
) {
    fun rates(size: VideoSize?, shape: VideoShape): List<Int> =
        (sizes[size].orEmpty() + if (shape.wantsSensor) whole[size].orEmpty() else emptyList()).distinct().sorted()
}

/** One recording as it will really be. Everything the camera session depends on is in here, so a change restarts it. */
data class VideoPlan(
    val size: VideoSize?,
    val fps: Int,
    val curve: VideoCurve,
    val source: LightSource?,
    val codec: VideoCodec,
    val tenBit: Boolean,
    val maker: Boolean,
    val optical: Boolean,
    /** Our own stabilisation with this share of the picture as reserve on each side; 0 = none. */
    val margin: Double,
    val shape: VideoShape = VideoShape.WIDE,
    /** The camera delivers its whole 4:3 sensor. */
    val whole: Boolean = false,
    /** `null`: the film is the whole picture. */
    val cut: VideoCut? = null
) {
    val ownSteady get() = margin > 0

    /** Share of the upright picture's width and height that is in the film. [sideways]: the sensor lies when the phone stands. */
    fun kept(sideways: Boolean): Pair<Float, Float> = cut?.let { if (sideways) it.keepShort to it.keepLong else it.keepLong to it.keepShort } ?: (1f to 1f)

    /** Place in the film of a point (0..1) of the camera's frame, and back; [kept]: of that axis. Without the correction of the moment. */
    fun inView(v: Float, kept: Float = 1f) = 0.5f + ((v - margin) / (1 - 2 * margin) - 0.5).toFloat() / kept
    fun inFrame(v: Float, kept: Float = 1f) = (margin + (0.5 + (v - 0.5) * kept) * (1 - 2 * margin)).toFloat()

    companion object {
        /** [encodes10]: the phone has an encoder for 10-bit HEVC that takes pictures from the GPU. */
        fun of(p: VideoParams, o: VideoOffer, encodes10: Boolean): VideoPlan {
            val size = p.size.takeIf { it in o.sizes } ?: o.sizes.keys.minByOrNull { it.ordinal }
            val rates = o.rates(size, p.shape)
            val fps = if (p.fps in rates) p.fps else rates.filter { it <= p.fps }.maxOrNull() ?: rates.minOrNull() ?: 30
            val whole = p.shape.wantsSensor && fps in o.whole[size].orEmpty()
            val hlg = o.hlg && encodes10
            // HLG without its 10 bits shows steps in every sky
            val curve = if (p.curve == VideoCurve.HLG && !hlg) VideoCurve.STANDARD else p.curve
            val source = when {
                curve == VideoCurve.STANDARD -> null
                hlg -> LightSource.HLG
                o.curvePoints >= LEAST_POINTS -> LightSource.CARRIER
                else -> LightSource.APPROXIMATE
            }
            val tenBit = curve != VideoCurve.STANDARD && encodes10
            // The maker's own is made for 30 frames a second and 16:9; beyond that phones may ignore or refuse it
            val maker = p.steadiness == Steadiness.STANDARD && o.makerSteady && fps <= 30 && !whole
            val margin = when (p.steadiness) {
                Steadiness.STANDARD -> if (maker) 0.0 else 0.06
                Steadiness.ACTIVE -> 0.10
                else -> 0.0
            }
            return VideoPlan(
                size, fps, curve, source, if (tenBit) VideoCodec.HEVC else p.codec, tenBit, maker, o.optical && p.steadiness != Steadiness.OFF, margin,
                p.shape, whole
            )
        }

        private const val LEAST_POINTS = 32
        /** For [VideoParams.bitrate]. */
        val BITRATES = 0.4..3.0

        /** Bits a second. Log keeps detail that a grade brings up later, so it gets more. */
        fun bitrate(width: Int, height: Int, fps: Int, codec: VideoCodec, curve: VideoCurve): Int {
            val perPixel = (if (codec == VideoCodec.HEVC) 0.26 else 0.36) * (if (curve.isLog) 1.6 else 1.0)
            val perSecond = width.toDouble() * height * (30 + max(0, fps - 30) * 0.6) * perPixel * min(1.0, 0.75 + 0.25 * 2_073_600 / (width * height))
            return perSecond.roundToInt().coerceIn(4_000_000, 160_000_000)
        }
    }
}
