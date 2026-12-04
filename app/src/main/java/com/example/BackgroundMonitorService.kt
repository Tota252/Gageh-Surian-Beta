package com.example

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.ServiceCompat

/**
 * Legacy foreground polling service disabled in favor of pure FCM push notifications
 * so Firestore daily read quotas and Android battery optimizations are respected.
 */
class BackgroundMonitorService : Service() {

    companion object {
        const val ACTION_START_OR_SYNC = "com.example.ACTION_BG_MONITOR_START"
        const val ACTION_WAKE_POLL = "com.example.ACTION_BG_MONITOR_WAKE"
        const val ACTION_STOP = "com.example.ACTION_BG_MONITOR_STOP"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var lastLoopHeartbeatMs: Long = 0L
            private set

        fun isHealthy(maxStaleMs: Long = 8_000L): Boolean = false

        fun createStartIntent(context: Context, action: String = ACTION_STOP): Intent {
            return Intent(context.applicationContext, BackgroundMonitorService::class.java).apply {
                this.action = action
            }
        }

        fun startOrSync(context: Context, wakeImmediately: Boolean = false): Boolean {
            stop(context)
            return false
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            isServiceRunning = false
            NotificationHelper.cancelBackgroundServiceNotification(appCtx)
            runCatching {
                appCtx.stopService(Intent(appCtx, BackgroundMonitorService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isServiceRunning = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        NotificationHelper.cancelBackgroundServiceNotification(applicationContext)
        stopSelf()
        return START_NOT_STICKY
    }
}
