package com.auri.camera

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.auri.camera.model.CaptureMode
import com.auri.camera.ui.AuriApp
import com.auri.camera.ui.camera.CameraViewModel

/** What the app and the camera over the lock screen share. */
abstract class CameraActivity : ComponentActivity() {
    internal val camera: CameraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Every screen is dark, whatever the system's theme
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContent { AuriApp(camera) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The release of a key pressed before a dialog or another app came up never arrives
        if (!hasFocus) camera.shutterUp(cancelled = true)
    }

    /** Volume and camera keys release the shutter (`CaptureButtons.swift`). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val shutter = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_CAMERA
        if (!shutter || !camera.takesKeys) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) camera.shutterDown()
        } else camera.shutterUp(cancelled = event.isCanceled)
        return true
    }
}

class MainActivity : CameraActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Opened from the recent apps, the intent is an old one
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) follow(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    private fun follow(intent: Intent) {
        val page = intent.getStringExtra(PAGE)?.let { name -> CameraViewModel.Page.entries.find { it.name == name } }
        when (intent.action) {
            ACTION_XPAN -> camera.launch(CaptureMode.NORMAL, xpan = true)
            ACTION_HQ -> camera.launch(CaptureMode.HQ)
            ACTION_NIGHT -> camera.launch(CaptureMode.NIGHT)
            ACTION_LONG_EXPOSURE -> camera.launch(CaptureMode.LONG_EXP)
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA -> camera.closePage()
            else -> page?.let(camera::open)
        }
    }

    companion object {
        // Also in res/xml/shortcuts.xml
        const val ACTION_XPAN = "com.auri.camera.action.XPAN"
        const val ACTION_HQ = "com.auri.camera.action.HQ"
        const val ACTION_NIGHT = "com.auri.camera.action.NIGHT"
        const val ACTION_LONG_EXPOSURE = "com.auri.camera.action.LONG_EXPOSURE"
        private const val PAGE = "page"

        fun page(context: Context, p: CameraViewModel.Page): Intent =
            Intent(context, MainActivity::class.java).putExtra(PAGE, p.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * The camera over the lock screen. It shows only photos taken since it opened; the Lab, the looks and the settings ask for
 * the unlock first and then open in the app. It ends when it is left, so the next one starts without the photos of this one.
 */
class SecureCameraActivity : CameraActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        camera.lock { page ->
            val open = { startActivity(MainActivity.page(this, page)); finish() }
            val keyguard = getSystemService(KeyguardManager::class.java)
            if (!keyguard.isKeyguardLocked) open()
            else keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = open()
            })
        }
        super.onCreate(savedInstanceState)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }
}
