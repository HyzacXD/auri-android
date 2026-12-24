package com.auri.camera.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.auri.camera.R

/** Keeps the process alive while the noise of a video is reduced. Without it the work waits for the next start of the app. */
class CleaningService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Video noise reduction", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Reducing the noise of your video").setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            ServiceCompat.startForeground(this, NOTE_ID, note, type)
        } catch (e: IllegalStateException) {
            // The hours that the system allows for this in a day are used up
            Log.w("AuriVideo", "no time left in the background", e)
            stopSelf()
        }
        synchronized(CleaningService) {
            running = this
            if (!wanted) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() = synchronized(CleaningService) { running = null }

    companion object {
        private const val CHANNEL = "video_cleaning"
        private const val NOTE_ID = 2
        private var wanted = false
        /** Set once it is in the foreground; stopping it earlier would crash the app. */
        private var running: CleaningService? = null

        fun start(context: Context) {
            synchronized(this) { wanted = true }
            try {
                ContextCompat.startForegroundService(context, Intent(context, CleaningService::class.java))
            } catch (e: IllegalStateException) {
                Log.w("AuriVideo", "no foreground service", e)
            }
        }

        fun stop() = synchronized(this) {
            wanted = false
            running?.stopSelf()
        }
    }
}
