package com.auri.camera.camera

import android.graphics.Bitmap
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier

// The published state of `CameraEngine.swift`, grouped by how often it changes.

enum class FlashMode { OFF, ON, TORCH }

data class CameraStatus(
    val hasPermission: Boolean = false,
    /** The viewfinder is live. */
    val isRunning: Boolean = false,
    /** Set while the camera cannot be opened; the engine keeps trying. */
    val problem: String? = null,
    val isFront: Boolean = false,
    val flash: FlashMode = FlashMode.OFF,
    val lensStops: List<LensStop> = emptyList(),
    val activeLensIndex: Int = 0,
    val minZoom: Double = 1.0,
    val maxZoom: Double = 10.0,
    val hasMacro: Boolean = false,
    val macro: Boolean = false,
    val lensTag: String = PhysicalLensKind.WIDE.rawValue,
    val hasRaw: Boolean = false,
    val hasFlash: Boolean = false,
    val canFocusManually: Boolean = false,
    val canExposeManually: Boolean = false,
    /** The camera can answer with a picture from the moment of the press, and leaves the choice to the app. */
    val canZeroLag: Boolean = false,
    val maxPhotoMP: Int = 12
)

data class ZoomState(val zoom: Double = 1.0, val focalMM: Int = 24)

data class Telemetry(
    val iso: Float = 100f, val shutterSec: Double = 1.0 / 120, val aperture: Double = 1.8, val ev100: Double = 9.0,
    val sceneTier: SceneTier = SceneTier.DAYLIGHT
)

data class CaptureUi(
    /** An exclusive capture (everything but single photos) runs. */
    val isCapturing: Boolean = false,
    val progress: Double = 0.0,
    val label: String = "",
    val isBurst: Boolean = false,
    val burstCount: Int = 0,
    val hqFrames: Int = 0,
    val hqTarget: Int = 5,
    val nightRemainingSec: Double = 0.0,
    val nightFrames: Int = 0,
    val longElapsedSec: Double = 0.0,
    /** 0 = until stopped. */
    val longTargetSec: Double = 0.0,
    val longFrames: Int = 0
)

/** Pictures and animations over the viewfinder. */
data class ViewfinderFx(
    val frozenFrame: Bitmap? = null,
    /** 0 off, 1 latent image, 2 developing, 3 finished picture, 4 fading. */
    val developPhase: Int = 0,
    val curtainToken: Int = 0,
    val lensCurtainClosed: Boolean = false,
    /** The long exposure so far, turned to the portrait screen. */
    val longPreview: Bitmap? = null
)

class LastPhoto(
    /** The finished photo, reduced for the screen. */
    val picture: Bitmap,
    /** The ungraded picture, only when the library did not get it. */
    val master: Bitmap?,
    val params: RenderParams,
    val exif: ExifMetadata
)

class FirstExposure(val image: Bitmap, val orientation: DeviceCaptureOrientation)
