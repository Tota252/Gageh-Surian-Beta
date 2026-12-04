package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BackgroundPollReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_POLL_ALARM = "com.example.ACTION_BACKGROUND_POLL_ALARM"
        const val ACTION_REVIVE_MONITOR = "com.example.ACTION_REVIVE_MONITOR"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        BackgroundPollScheduler.cancelAll(context.applicationContext)
    }
}
