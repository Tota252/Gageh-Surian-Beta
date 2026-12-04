package com.example

import android.app.Application

class GagehSurianApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { NotificationHelper.ensureChannels(this) }
    }
}
