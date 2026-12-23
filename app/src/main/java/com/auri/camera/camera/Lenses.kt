package com.auri.camera.camera

import com.auri.camera.model.DeviceCaptureOrientation
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PhysicalLensKind(val rawValue: String) {
    ULTRA_WIDE("UW"), WIDE("WIDE"), TELEPHOTO("TELE"), MACRO("MACRO"), FRONT("FRONT")
}

/** A zoom button. [displayZoom] is what the user sees: 1.0 is the main camera. */
data class LensStop(val id: String, val focalMM: Int, val displayZoom: Double, val label: String, val kind: PhysicalLensKind)

/** What one camera id reports, without Android types so that the rules below can be tested. */
data class CameraInfo(
    val id: String,
    val front: Boolean,
    /** 35 mm equivalent; 0 when the camera reports nonsense. */
    val focal35: Int,
    val aperture: Double,
    val sensorOrientation: Int = 90,
    /** In `cameraIdList`. Other ids may still open, or only exist as part of a logical camera. */
    val listed: Boolean = true,
    /** Members of a logical camera. */
    val physicalIds: Set<String> = emptySet(),
    val limits: SensorLimits = SensorLimits(),
    val zoom: ClosedFloatingPointRange<Float> = 1f..1f,
    /** Nearest focus in dioptres; 0 = fixed focus. */
    val nearestFocus: Float = 0f,
    val hasRaw: Boolean = false,
    val hasManualSensor: Boolean = false,
    val hasOis: Boolean = false
) {
    val isLogical get() = physicalIds.isNotEmpty()
}

/** ISO and shutter range (seconds) of a sensor. */
data class SensorLimits(val minIso: Float = 100f, val maxIso: Float = 3200f, val minSec: Double = 1e-4, val maxSec: Double = 0.5)

/** One way to reach a lens: open [camera] and set its zoom to [zoomAtNative] for the lens's own angle of view. */
data class LensRoute(val camera: CameraInfo, val zoomAtNative: Double) {
    /** RAW ignores the zoom, so it only matches the viewfinder where [camera] itself is not zoomed for a lens at [localZoom].
     * Two reports of the same lens can differ by a millimetre. */
    fun rawMatchesView(localZoom: Double) = localZoom < 1.01 && abs(zoomAtNative - 1) < 0.1
}

class Lens(val kind: PhysicalLensKind, val focalMM: Int, val displayZoom: Double, val routes: List<LensRoute>) {
    val camera get() = routes.first().camera

    /** Digital zoom this lens allows on top of its own view. */
    val digitalZoom: Double get() = routes.first().let { it.camera.zoom.endInclusive / it.zoomAtNative }
}

/**
 * The lenses of a phone and the zoom rules of `CameraEngine.swift`. Stops come from the real focal lengths; any number of
 * telephotos is supported.
 */
class LensSet(val back: List<Lens>, val front: Lens?) {
    val wide: Lens? = back.find { it.kind == PhysicalLensKind.WIDE }
    val ultraWide: Lens? = back.find { it.kind == PhysicalLensKind.ULTRA_WIDE }
    val teles: List<Lens> = back.filter { it.kind == PhysicalLensKind.TELEPHOTO }

    val minZoom: Double get() = min(1.0, back.firstOrNull()?.displayZoom ?: 1.0)
    val maxZoom: Double get() {
        val last = teles.lastOrNull() ?: wide ?: return 1.0
        return min(last.displayZoom * last.digitalZoom, if (last === wide) 10.0 else max(15.0, last.displayZoom * 5))
    }

    fun stops(isFront: Boolean): List<LensStop> {
        if (isFront) return listOf(LensStop("front_1x", front?.focalMM ?: 24, 1.0, "1", PhysicalLensKind.FRONT))
        val main = wide ?: return emptyList()
        val stops = back.map { l ->
            val id = when (l.kind) {
                PhysicalLensKind.ULTRA_WIDE -> "uw"
                PhysicalLensKind.WIDE -> "wide"
                else -> if (l === teles.first()) "tele" else "tele${l.focalMM}"
            }
            LensStop(id, l.focalMM, l.displayZoom, label(l.displayZoom), l.kind)
        }
        if (main.digitalZoom < 2 || teles.any { abs(it.displayZoom / 2 - 1) < 0.2 }) return stops
        return (stops + LensStop("w2x", main.focalMM * 2, 2.0, "2", PhysicalLensKind.WIDE)).sortedBy { it.displayZoom }
    }

    /**
     * The lens for [zoom]. A lens cannot show more than its own view, so zooming out leaves it right there. Zooming in, the
     * wider lens stays a little longer, which keeps a pinch from switching to and fro; a lens's own zoom always gets that lens.
     */
    fun lensFor(zoom: Double, current: Lens?): Lens? {
        val main = wide ?: return null
        fun reaches(l: Lens) = zoom >= l.displayZoom * if (current == null || current.displayZoom >= l.displayZoom || zoom < l.displayZoom * 1.002) 0.998 else 1.03
        return teles.lastOrNull(::reaches) ?: if (reaches(main)) main else ultraWide ?: main
    }

    /** Zoom relative to the lens's own angle of view. Macro shows the ultra-wide at about the main camera's framing. */
    fun localZoom(zoom: Double, lens: Lens, macro: Boolean): Double {
        val local = max(1.0, zoom / lens.displayZoom)
        return if (macro) min(6.0, local) else local
    }

    companion object {
        fun label(zoom: Double): String =
            String.format(Locale.US, "%.1f", zoom).removeSuffix(".0").let { if (it.startsWith("0.")) it.drop(1) else it }

        /** Longer than any built-in lens that is not part of the phone's logical camera. */
        private const val CONVERTER_FOCAL = 150

        /**
         * Sorts out the cameras. Bogus ids (no focal length) are dropped. Ids that are neither listed nor part of a logical
         * camera and report a very long lens need a screw-on converter: without it they show an upside-down blur, so they
         * only count with [teleconverter]. With [throughLogical], unlisted members are reached through their logical camera first.
         */
        fun of(cameras: List<CameraInfo>, teleconverter: Boolean = false, throughLogical: Boolean = false): LensSet {
            val real = cameras.filter { it.focal35 > 0 && it.limits.maxIso > 0 }
            val members = real.flatMap { it.physicalIds }.toSet()
            val back = real.filter { c ->
                !c.front && (teleconverter || members.isEmpty() || c.isLogical || c.id in members || c.focal35 < CONVERTER_FOCAL)
            }
            val main = back.filter { it.focal35 in 20..36 }.minWithOrNull(compareBy({ abs(it.focal35 - 24) }, { it.isLogical }, { !it.listed }))
                ?: back.minByOrNull { abs(it.focal35 - 24) }
            val lenses = ArrayList<Lens>()
            if (main != null) {
                val logical = back.filter { it.isLogical && it.listed }
                for (c in back.sortedWith(compareBy({ it.isLogical }, { !it.listed }, { it.aperture }))) {
                    val zoom = c.focal35.toDouble() / main.focal35
                    // A second camera with the same view adds nothing
                    if (lenses.any { abs(it.displayZoom / zoom - 1) < 0.12 }) continue
                    val kind = when {
                        zoom < 0.88 -> PhysicalLensKind.ULTRA_WIDE
                        zoom < 1.4 -> PhysicalLensKind.WIDE
                        else -> PhysicalLensKind.TELEPHOTO
                    }
                    if (kind != PhysicalLensKind.TELEPHOTO && lenses.any { it.kind == kind }) continue
                    // Some phones only open the members of a logical camera through it
                    val via = logical.filter { it !== c && c.id in it.physicalIds }
                        .map { LensRoute(it, c.focal35.toDouble() / it.focal35) }
                        .filter { it.zoomAtNative >= it.camera.zoom.start * 0.97 && it.zoomAtNative <= it.camera.zoom.endInclusive }
                    lenses += Lens(kind, c.focal35, if (kind == PhysicalLensKind.WIDE) 1.0 else zoom, if (throughLogical && !c.listed) via + LensRoute(c, 1.0) else listOf(LensRoute(c, 1.0)) + via)
                }
            }
            val front = real.filter { it.front }.minWithOrNull(compareBy({ !it.listed }, { it.isLogical }, { it.focal35 }))
            return LensSet(lenses.sortedBy { it.displayZoom }, front?.let { Lens(PhysicalLensKind.FRONT, it.focal35, 1.0, listOf(LensRoute(it, 1.0))) })
        }
    }
}

object FrameGeometry {
    /** EXIF orientation of sensor data that must be turned [degrees] clockwise and then, for the front camera, mirrored. */
    fun exifOrientation(degrees: Int, mirrored: Boolean): Int = when (((degrees % 360) + 360) % 360) {
        90 -> if (mirrored) 5 else 6
        180 -> if (mirrored) 4 else 3
        270 -> if (mirrored) 7 else 8
        else -> if (mirrored) 2 else 1
    }

    /** The EXIF orientation that turns an upright photo back to the portrait-locked screen. */
    fun toPortraitScreen(o: DeviceCaptureOrientation): Int = exifOrientation(o.uprightToPortraitDegrees, false)

    /** The EXIF orientation that turns a viewfinder frame upright. */
    fun toUpright(o: DeviceCaptureOrientation): Int = exifOrientation(360 - o.uprightToPortraitDegrees, false)

    /**
     * A touch in the portrait viewfinder, which is filled by a frame of aspect [frameAspect] (width / height), as a point
     * (0..1) on the sensor.
     */
    fun viewToSensor(
        x: Float, y: Float, viewWidth: Float, viewHeight: Float, frameAspect: Float, isFront: Boolean, sensorOrientation: Int
    ): Pair<Float, Float> {
        val u = (x / max(1f, viewWidth)).coerceIn(0f, 1f)
        val v = (y / max(1f, viewHeight)).coerceIn(0f, 1f)
        val view = max(1f, viewWidth) / max(1f, viewHeight)
        val frame = max(0.2f, frameAspect)
        var uf = u
        var vf = v
        if (view > frame) vf = 0.5f + (v - 0.5f) * frame / view else uf = 0.5f + (u - 0.5f) * view / frame
        if (isFront) uf = 1 - uf
        val (sx, sy) = when (((sensorOrientation % 360) + 360) % 360) {
            0 -> uf to vf
            180 -> (1 - uf) to (1 - vf)
            270 -> (1 - vf) to uf
            else -> vf to (1 - uf)
        }
        return sx.coerceIn(0.02f, 0.98f) to sy.coerceIn(0.02f, 0.98f)
    }

    /** Left, top, right, bottom of a metering square around a point (0..1), inside a [width] x [height] sensor. */
    fun meteringRect(x: Float, y: Float, width: Int, height: Int, share: Float = 0.12f): IntArray {
        val side = (min(width, height) * share).roundToInt().coerceAtLeast(2)
        val left = (x * width - side / 2f).roundToInt().coerceIn(0, max(0, width - side))
        val top = (y * height - side / 2f).roundToInt().coerceIn(0, max(0, height - side))
        return intArrayOf(left, top, min(width, left + side), min(height, top + side))
    }
}
