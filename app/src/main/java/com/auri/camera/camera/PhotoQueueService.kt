package com.auri.camera.camera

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

/** Keeps the process alive while queued photos are finished after the app was left. */
class PhotoQueueService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Finishing photos", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Finishing your photos")
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0
        ServiceCompat.startForeground(this, NOTE_ID, note, type)
        synchronized(PhotoQueueService) {
            running = this
            if (!wanted) stopSelf()
        }
        return START_NOT_STICKY
    }

    /** About three minutes have passed; staying longer would crash the app. */
    override fun onTimeout(startId: Int) = stopSelf()

    override fun onDestroy() = synchronized(PhotoQueueService) { running = null }

    companion object {
        private const val CHANNEL = "photos"
        private const val NOTE_ID = 1

        private var wanted = false
        /** Set once it is in the foreground; stopping it earlier would crash the app. */
        private var running: PhotoQueueService? = null

        fun start(context: Context) {
            synchronized(this) { wanted = true }
            try {
                ContextCompat.startForegroundService(context, Intent(context, PhotoQueueService::class.java))
            } catch (e: IllegalStateException) {
                // Too late to ask; the queue goes on for as long as the system lets it
                Log.w("AuriCamera", "no foreground service", e)
            }
        }

        fun stop() = synchronized(this) {
            wanted = false
            running?.stopSelf()
        }
    }
}
