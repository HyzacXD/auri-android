package com.auri.camera

import android.app.Application
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.aperture.NpuDepthModel
import com.auri.camera.audio.AuriSounds
import com.auri.camera.camera.CameraEngine
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.AppSettings
import com.auri.camera.ui.camera.CameraViewModel
import com.auri.camera.update.Updater
import kotlin.concurrent.thread

class AuriApplication : Application() {
    val sounds by lazy { AuriSounds(this, AppSettings.shared) }

    /** One for the whole process: photos still being processed outlive the screen. */
    val camera by lazy { CameraEngine(this, AppSettings.shared, sounds) }

    /** The screen the camera works for. The app and the camera over the lock screen can overlap for a moment. */
    internal var cameraScreen: CameraViewModel? = null

    override fun onCreate() {
        super.onCreate()
        // The NPU trial needs neither the GPU nor the settings, which belong to the app's own process
        if (Application.getProcessName() != packageName) return
        CrashReport.install(this)
        GpuContext.init(this)
        ApertureDepthEstimator.sharedModel = { NpuDepthModel(this) }
        AppSettings.init(this)
        thread(name = "updates") { Updater.tidy(this) }
    }
}
