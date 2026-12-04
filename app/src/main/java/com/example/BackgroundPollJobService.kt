package com.example

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager

/**
 * Legacy JobService kept only to cleanly retire older scheduled jobs/alarms
 * now that push delivery is driven by Firebase Cloud Messaging (FCM).
 */
class BackgroundPollJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        BackgroundPollScheduler.cancelAll(applicationContext)
        if (params != null) {
            runCatching { jobFinished(params, false) }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

object BackgroundPollScheduler {
    private const val JOB_ID_FAST = 41010
    private const val JOB_ID_PERIODIC = 41011
    private const val ALARM_REQ_CODE = 41012

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(appCtx.packageName) }.getOrDefault(false)
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun onAppForegrounded(context: Context) {
        cancelAll(context)
    }

    fun onAppBackgrounded(context: Context) {
        cancelAll(context)
    }

    fun onAppSwipedFromRecents(context: Context) {
        cancelAll(context)
    }

    fun onServiceKilledUnexpectedly(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context)
    ) {
        cancelAll(context)
    }

    fun syncSchedule(context: Context) {
        cancelAll(context)
    }

    fun scheduleNextAlarm(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        delayOverrideMs: Long? = null
    ) {
        cancelAll(context)
    }

    fun scheduleFastJobCheck(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        forceImmediate: Boolean = false
    ) {
        cancelAll(context)
    }

    fun ensurePeriodicBackupOnly(context: Context) {
        cancelAll(context)
    }

    private fun createAlarmPendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, BackgroundPollReceiver::class.java).apply {
            action = BackgroundPollReceiver.ACTION_POLL_ALARM
        }
        return PendingIntent.getBroadcast(
            appCtx,
            ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        runCatching { am?.cancel(createAlarmPendingIntent(appCtx)) }
        BackgroundMonitorService.stop(appCtx)
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        runCatching {
            scheduler?.cancel(JOB_ID_FAST)
            scheduler?.cancel(JOB_ID_PERIODIC)
        }
    }
}
