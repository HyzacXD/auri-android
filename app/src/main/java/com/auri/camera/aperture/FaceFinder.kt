package com.auri.camera.aperture

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.TimeUnit

fun interface FaceFinder {
    /** Largest face after turning [bitmap] clockwise by [quarterTurnsCW], or `null`. Blocking; not for the main thread. */
    fun largest(bitmap: Bitmap, quarterTurnsCW: Int, accurate: Boolean): UnitRect?
}

/** ML Kit's bundled detector, in place of `VNDetectFaceRectanglesRequest`. */
class MlKitFaceFinder : FaceFinder {
    private val fast by lazy { client(FaceDetectorOptions.PERFORMANCE_MODE_FAST) }
    private val accurate by lazy { client(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE) }

    private fun client(mode: Int): FaceDetector =
        FaceDetection.getClient(FaceDetectorOptions.Builder().setPerformanceMode(mode).build())

    override fun largest(bitmap: Bitmap, quarterTurnsCW: Int, accurate: Boolean): UnitRect? {
        val turns = Math.floorMod(quarterTurnsCW, 4)
        val w = (if (turns % 2 == 0) bitmap.width else bitmap.height).toDouble()
        val h = (if (turns % 2 == 0) bitmap.height else bitmap.width).toDouble()
        return try {
            val task = (if (accurate) this.accurate else fast).process(InputImage.fromBitmap(bitmap, turns * 90))
            Tasks.await(task, 5, TimeUnit.SECONDS).map { it.boundingBox }
                .maxByOrNull { it.width().toLong() * it.height() }
                ?.let { UnitRect(it.left / w, it.top / h, it.width() / w, it.height() / h) }
        } catch (_: Exception) {
            null // without a face the focus falls back to the centre
        }
    }
}
