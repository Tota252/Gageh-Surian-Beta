package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) return
        runCatching {
            BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true)
            BackgroundPollScheduler.syncSchedule(appCtx)
            BackgroundPollScheduler.scheduleNextAlarm(appCtx, session, delayOverrideMs = 1_500L)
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
