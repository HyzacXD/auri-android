package com.auri.camera

import android.app.Application
import com.auri.camera.audio.AuriSounds
import com.auri.camera.camera.CameraEngine
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.AppSettings
import com.auri.camera.ui.camera.CameraViewModel

class AuriApplication : Application() {
    val sounds by lazy { AuriSounds(this, AppSettings.shared) }

    /** One for the whole process: photos still being processed outlive the screen. */
    val camera by lazy { CameraEngine(this, AppSettings.shared, sounds) }

    /** The screen the camera works for. The app and the camera over the lock screen can overlap for a moment. */
    internal var cameraScreen: CameraViewModel? = null

    override fun onCreate() {
        super.onCreate()
        GpuContext.init(this)
        AppSettings.init(this)
    }
}
