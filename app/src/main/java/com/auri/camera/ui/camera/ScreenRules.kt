package com.auri.camera.ui.camera

import com.auri.camera.camera.CameraStatus
import com.auri.camera.camera.FlashMode
import com.auri.camera.camera.LensStop
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.video.VideoPlan
import com.auri.camera.video.VideoShape
import com.auri.camera.video.VideoSize
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Numbers of the camera screen without any Android in them. Lengths in dp. */
object ScreenRules {
    /** The viewfinder inside the free area. XPAN stands upright: the phone is turned for a panorama. */
    fun viewfinder(body: CaptureBody, width: Float, height: Float): Pair<Float, Float> = when (body) {
        CaptureBody.XPAN -> {
            val w = min((height - 8) * 24 / 65, width - 8)
            w to min(height - 8, w * 65 / 24)
        }
        CaptureBody.RATIO_11 -> min(width - 8, height - 8).let { it to it }
        else -> {
            val h = min(width * body.aspectRatio, height)
            min(width, h / body.aspectRatio) to h
        }
    }

    /** The same for a film. */
    fun viewfinder(shape: VideoShape, width: Float, height: Float): Pair<Float, Float> = shape.body?.let { viewfinder(it, width, height) } ?: run {
        val h = min(width * shape.ratio.toFloat(), height)
        h / shape.ratio.toFloat() to h
    }

    /** Zoom after dragging by [dx] dp: 122 dp double or halve it. Close to a lens it snaps to the lens. */
    fun scrubbed(from: Double, dx: Float, range: ClosedFloatingPointRange<Double>, stops: List<LensStop>): Double {
        val z = (from * 2.0.pow(-dx / 122.0)).coerceIn(range)
        return stops.firstOrNull { it.displayZoom in range && abs(z - it.displayZoom) / max(0.5, it.displayZoom) < 0.028 }?.displayZoom ?: z
    }

    /** Changes when the dial passes one of its marks. */
    fun zoomMark(zoom: Double): Int = (log2(max(0.25, zoom)) * 12).roundToInt()

    /** Numbers on the dial: every lens, and round values where there is room. */
    fun dialMarks(stops: List<LensStop>, range: ClosedFloatingPointRange<Double>): List<Pair<Double, String>> {
        val marks = stops.filter { it.displayZoom in range }.map { it.displayZoom to "${it.label}×" }.toMutableList()
        for (z in listOf(3.0, 5.0, 10.0, 15.0)) {
            if (z in range && marks.none { abs(log2(it.first / z)) < 0.3 }) marks += z to "${z.toInt()}×"
        }
        return marks.sortedBy { it.first }
    }

    /** Exposure compensation at [y] (0 top .. 1 bottom); snaps to zero. */
    fun evAt(y: Float): Float {
        val raw = 3f - y.coerceIn(0f, 1f) * 6f
        return if (abs(raw) < 0.12f) 0f else (raw * 10).roundToInt() / 10f
    }

    /** Seconds of the self-timer after dragging its lever up by [up] dp from [start]. */
    fun timerAfterDrag(start: Double, up: Float): Double = (start + up / 18.0).roundToInt().coerceIn(1, 10).toDouble()

    /** Length of a recording. */
    fun clock(seconds: Double): String {
        val s = seconds.toLong()
        return if (s < 3600) "%d:%02d".format(s / 60, s % 60) else "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    }

    /** Size and rate on the button beside the lenses. */
    fun videoTag(p: VideoPlan?): String = p?.let { "${if (it.size == VideoSize.UHD) "4K" else if (it.size == VideoSize.HD) "1080" else "SD"}·${it.fps}" } ?: "VIDEO"

    fun isHq(m: CaptureMode) = m == CaptureMode.HQ || m == CaptureMode.HQ_RAW || m == CaptureMode.UP

    /** Whether the zero shutter lag switch changes anything. Fast and photos made from RAW always ask for it; flash and manual exposure rule it out. */
    fun offersZeroLag(m: CaptureMode, algo: NormalAlgo, s: CameraStatus, autoExposure: Boolean) =
        m == CaptureMode.NORMAL && s.canZeroLag && (algo == NormalAlgo.HARDWARE_ISP || !s.hasRaw) && s.flash != FlashMode.ON && autoExposure

    fun isStandard(m: CaptureMode) = m == CaptureMode.NORMAL || m == CaptureMode.FAST

    /** The seconds shown while the timer runs, rounded up so that it ends at 1. */
    fun countdown(left: Double): Int = max(1, ceil(left).toInt())
}
