package com.example

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Bound-only service used to persist foreground state transitions cleanly
 * when the user swipes the task away from Recents.
 */
class AppTaskWatcherService : Service() {
    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): AppTaskWatcherService = this@AppTaskWatcherService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appCtx = applicationContext
        if (SessionPrefs.isAppForeground) {
            SessionPrefs.isAppForeground = false
            SessionPrefs.markForegroundExit(appCtx)
        }
        BackgroundPollScheduler.cancelAll(appCtx)
        stopSelf()
    }
}
