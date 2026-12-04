package com.example

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Bound-only service used exclusively to detect when the user swipes the task
 * away from Recents so background alarms and jobs can be armed immediately
 * without posting any foreground/permanent notification.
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
            BackgroundFirestorePoller.resetBaselineNow(appCtx)
        }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            BackgroundPollScheduler.cancelAll(appCtx)
            stopSelf()
            return
        }
        runCatching {
            BackgroundPollScheduler.onAppSwipedFromRecents(appCtx)
        }
    }
}
