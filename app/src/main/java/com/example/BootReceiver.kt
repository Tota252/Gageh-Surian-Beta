package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        runCatching { NotificationHelper.ensureChannels(appCtx) }
        runCatching { BackgroundPollScheduler.cancelAll(appCtx) }
        val session = SessionPrefs.getSession(appCtx)
        if (session.isLoggedIn) {
            runCatching { FcmTokenManager.fetchAndCacheToken(appCtx, forceSync = false) }
        }
    }
}

class StopRingingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        runCatching {
            NotificationSoundPlayer.stopRinging(context.applicationContext)
        }
    }
}
