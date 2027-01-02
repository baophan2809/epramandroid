package com.baophan.epram

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps the process at a high priority while it holds
 * memory, so the system kills background apps before this one.
 */
class FillService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELEASE) {
            FillEngine.init(applicationContext)
            FillEngine.release()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Đang giữ RAM", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val immutable = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), immutable)
        val release = PendingIntent.getService(
            this, 1, Intent(this, FillService::class.java).setAction(ACTION_RELEASE), immutable
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ram)
            .setContentTitle("Ép RAM đang giữ bộ nhớ")
            .setContentText("Chạm để mở app, hoặc bấm Giải phóng để trả lại RAM.")
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Giải phóng", release)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "holding"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_RELEASE = "com.baophan.epram.action.RELEASE"

        fun start(context: Context) {
            // Starting can be refused if the app is no longer in the foreground; the fill still works without it.
            runCatching { ContextCompat.startForegroundService(context, Intent(context, FillService::class.java)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, FillService::class.java)) }
        }
    }
}
