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

/** Runs the WebDAV and FTP servers as a foreground service, so Android does not kill them in the background. */
class WebDavService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        com.tele2drive.app.T2DEngine.init(application)
        com.tele2drive.app.T2DEngine.vm // starts Telegram and unlocks the vault
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        val prefs = PrefsStore(this)
        val user = "tele2drive"

        if (prefs.getBool("webdav_on", true)) {
            val port = prefs.getString("webdav_port", "8080").toIntOrNull() ?: 8080
            try {
                WebDavController.start(port, user, prefs.getString("webdav_pass", ""))
            } catch (_: Exception) {
                // WebDavController.status shows the reason in Settings
            }
        } else {
            WebDavController.stop()
        }

        if (prefs.getBool("ftp_on", false)) {
            val port = prefs.getString("ftp_port", "2121").toIntOrNull() ?: 2121
            try {
                FtpController.start(port, user, prefs.getString("ftp_pass", ""))
            } catch (_: Exception) {
                // FtpController.status shows the reason in Settings
            }
        } else {
            FtpController.stop()
        }

        if (!WebDavController.running && !FtpController.running) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        WebDavController.stop()
        FtpController.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "File servers", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Tele2Drive file servers are running")
            .setContentText("WebDAV and FTP, see Settings for ports")
            .setOngoing(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "webdav"
        private const val NOTIF_ID = 42
    }
}
