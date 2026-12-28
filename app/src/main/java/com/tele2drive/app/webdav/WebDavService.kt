package com.tele2drive.app.webdav

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tele2drive.app.PrefsStore

/** Keeps the WebDAV server alive in the background as a foreground service. */
class WebDavService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        val prefs = PrefsStore(this)
        val user = prefs.getString("webdav_user", "tele2drive")
        val pass = prefs.getString("webdav_pass", "")
        return try {
            WebDavController.stop() // restart cleanly, so a new password takes effect
            WebDavController.start(PORT, user, pass)
            START_STICKY
        } catch (_: Exception) {
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        WebDavController.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "File server", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Tele2Drive file server is running")
            .setContentText("WebDAV on port $PORT")
            .setOngoing(true)
            .build()

    companion object {
        const val PORT = 8080
        private const val CHANNEL_ID = "webdav"
        private const val NOTIF_ID = 42
    }
}
