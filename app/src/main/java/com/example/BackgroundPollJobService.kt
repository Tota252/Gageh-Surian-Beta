package com.example

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BackgroundPollJobService : JobService() {

    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeTask: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            BackgroundPollScheduler.cancelAll(appCtx)
            return false
        }

        activeTask?.cancel()
        activeTask = jobScope.launch {
            try {
                if (!SessionPrefs.isAppForeground) {
                    if (session.needsOngoingForegroundNotification) {
                        val fgsHealthyBefore = BackgroundMonitorService.isHealthy()
                        val fgsStarted = runCatching {
                            BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true)
                        }.getOrDefault(false)
                        if (!fgsHealthyBefore || !fgsStarted) {
                            runCatching { BackgroundFirestorePoller.pollOnce(appCtx) }
                        }
                    } else {
                        BackgroundMonitorService.stop(appCtx)
                        runCatching { BackgroundFirestorePoller.pollOnce(appCtx) }
                    }
                }
            } finally {
                if (params != null) {
                    runCatching { jobFinished(params, false) }
                }
                val latest = SessionPrefs.getSession(appCtx)
                if (latest.isLoggedIn && !SessionPrefs.isAppForeground) {
                    if (latest.needsOngoingForegroundNotification && !BackgroundMonitorService.isServiceRunning) {
                        runCatching { BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = false) }
                    } else if (!latest.needsOngoingForegroundNotification) {
                        BackgroundMonitorService.stop(appCtx)
                    }
                    BackgroundPollScheduler.scheduleNextAlarm(appCtx, latest)
                    BackgroundPollScheduler.scheduleFastJobCheck(appCtx, latest)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeTask?.cancel()
        return SessionPrefs.getSession(applicationContext).isLoggedIn
    }

    override fun onDestroy() {
        activeTask?.cancel()
        jobScope.cancel()
        super.onDestroy()
    }
}

object BackgroundPollScheduler {
    private const val JOB_ID_FAST = 41010
    private const val JOB_ID_PERIODIC = 41011
    private const val ALARM_REQ_CODE = 41012

    private val inProcessScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var inProcessJob: Job? = null

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(appCtx.packageName) }.getOrDefault(false)
    }

    fun onAppForegrounded(context: Context) {
        val appCtx = context.applicationContext
        stopInProcessMonitor()
        cancelAlarmOnly(appCtx)
        val session = SessionPrefs.getSession(appCtx)
        if (session.isLoggedIn) {
            if (session.needsOngoingForegroundNotification) {
                runCatching { BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = false) }
            } else {
                BackgroundMonitorService.stop(appCtx)
            }
            ensurePeriodicBackupOnly(appCtx)
        } else {
            cancelAll(appCtx)
        }
    }

    fun onAppBackgrounded(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAll(appCtx)
            return
        }
        BackgroundFirestorePoller.resetBaselineNow(appCtx)
        if (session.needsOngoingForegroundNotification) {
            val fgsStarted = runCatching {
                BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true)
            }.getOrDefault(false)
            if (!fgsStarted) {
                startInProcessMonitor(appCtx)
            } else {
                stopInProcessMonitor()
            }
        } else {
            BackgroundMonitorService.stop(appCtx)
            startInProcessMonitor(appCtx)
        }
        scheduleNextAlarm(appCtx, session)
        scheduleFastJobCheck(appCtx, session)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun onAppSwipedFromRecents(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAll(appCtx)
            return
        }
        stopInProcessMonitor()
        if (session.needsOngoingForegroundNotification) {
            runCatching { BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true) }
        } else {
            BackgroundMonitorService.stop(appCtx)
        }
        scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
        scheduleFastJobCheck(appCtx, session, forceImmediate = true)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun onServiceKilledUnexpectedly(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context)
    ) {
        if (!session.needsOngoingForegroundNotification) return
        val appCtx = context.applicationContext
        runCatching {
            val reviveIntent = Intent(appCtx, BackgroundPollReceiver::class.java).apply {
                action = BackgroundPollReceiver.ACTION_REVIVE_MONITOR
            }
            appCtx.sendBroadcast(reviveIntent)
        }
        scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
        scheduleFastJobCheck(appCtx, session, forceImmediate = true)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun syncSchedule(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAll(appCtx)
            return
        }
        val fgsStarted = if (session.needsOngoingForegroundNotification) {
            runCatching {
                BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = false)
            }.getOrDefault(false)
        } else {
            BackgroundMonitorService.stop(appCtx)
            false
        }
        ensurePeriodicBackupOnly(appCtx)
        if (!SessionPrefs.isAppForeground) {
            scheduleNextAlarm(appCtx, session)
            scheduleFastJobCheck(appCtx, session)
            if (!session.needsOngoingForegroundNotification || !fgsStarted) {
                startInProcessMonitor(appCtx)
            } else {
                stopInProcessMonitor()
            }
        }
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun scheduleNextAlarm(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        delayOverrideMs: Long? = null
    ) {
        if (!session.isLoggedIn) return
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = createAlarmPendingIntent(appCtx)
        val isHot = session.needsOngoingForegroundNotification
        val serviceHealthy = isHot && BackgroundMonitorService.isHealthy()
        val delayMs = delayOverrideMs ?: when {
            serviceHealthy -> 30_000L
            isHot -> 5_000L
            else -> 45_000L
        }
        val triggerAtMs = System.currentTimeMillis() + delayMs

        runCatching { am.cancel(pi) }
        val exact = canScheduleExactAlarms(appCtx)
        val scheduledExact = if (exact) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }.isSuccess
        } else {
            false
        }
        if (!scheduledExact) {
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }

    fun scheduleFastJobCheck(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        forceImmediate: Boolean = false
    ) {
        if (!session.isLoggedIn) return
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val component = ComponentName(appCtx, BackgroundPollJobService::class.java)
        val isHot = session.needsOngoingForegroundNotification
        val serviceHealthy = !forceImmediate && isHot && BackgroundMonitorService.isHealthy()
        val minLatency = when {
            forceImmediate -> 800L
            serviceHealthy -> 30_000L
            isHot -> 5_000L
            else -> 45_000L
        }
        val maxDeadline = when {
            forceImmediate -> 3_000L
            serviceHealthy -> 45_000L
            isHot -> 8_000L
            else -> 60_000L
        }

        val scheduled = runCatching {
            val info = JobInfo.Builder(JOB_ID_FAST, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(minLatency)
                .setOverrideDeadline(maxDeadline)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
        if (scheduled.isFailure) {
            runCatching {
                val info = JobInfo.Builder(JOB_ID_FAST, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(minLatency)
                    .setOverrideDeadline(maxDeadline)
                    .build()
                scheduler.schedule(info)
            }
        }
    }

    fun ensurePeriodicBackupOnly(context: Context) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (scheduler.getPendingJob(JOB_ID_PERIODIC) != null) return
        val component = ComponentName(appCtx, BackgroundPollJobService::class.java)
        val scheduled = runCatching {
            val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
        if (scheduled.isFailure) {
            runCatching {
                val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L)
                    .build()
                scheduler.schedule(info)
            }
        }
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

    private fun cancelAlarmOnly(appCtx: Context) {
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(createAlarmPendingIntent(appCtx)) }
    }

    @Synchronized
    private fun startInProcessMonitor(appCtx: Context) {
        if (inProcessJob?.isActive == true) return
        inProcessJob = inProcessScope.launch {
            while (isActive) {
                val currentSession = SessionPrefs.getSession(appCtx)
                if (!currentSession.isLoggedIn || SessionPrefs.isAppForeground || BackgroundMonitorService.isHealthy()) {
                    break
                }
                runCatching { BackgroundFirestorePoller.pollOnce(appCtx) }
                val delayMs = if (currentSession.needsOngoingForegroundNotification) {
                    4_000L
                } else {
                    25_000L
                }
                delay(delayMs)
            }
        }
    }

    @Synchronized
    private fun stopInProcessMonitor() {
        inProcessJob?.cancel()
        inProcessJob = null
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        stopInProcessMonitor()
        cancelAlarmOnly(appCtx)
        BackgroundMonitorService.stop(appCtx)
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        runCatching {
            scheduler?.cancel(JOB_ID_FAST)
            scheduler?.cancel(JOB_ID_PERIODIC)
        }
    }
}
