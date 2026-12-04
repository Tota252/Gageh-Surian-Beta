package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        runCatching { NotificationHelper.ensureChannels(appCtx) }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) return
        runCatching {
            if (session.needsOngoingForegroundNotification) {
                BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true)
            }
            BackgroundPollScheduler.syncSchedule(appCtx)
            BackgroundPollScheduler.scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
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
