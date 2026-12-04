package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BackgroundPollReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_POLL_ALARM = "com.example.ACTION_BACKGROUND_POLL_ALARM"
        const val ACTION_REVIVE_MONITOR = "com.example.ACTION_REVIVE_MONITOR"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            BackgroundPollScheduler.cancelAll(appCtx)
            return
        }

        if (SessionPrefs.isAppForeground) {
            if (session.needsOngoingForegroundNotification) {
                runCatching { BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = false) }
            } else {
                BackgroundMonitorService.stop(appCtx)
            }
            BackgroundPollScheduler.ensurePeriodicBackupOnly(appCtx)
            return
        }

        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:bg_poll_wake")?.apply {
                setReferenceCounted(false)
                acquire(12_000L)
            }
        }.getOrNull()

        receiverScope.launch {
            try {
                if (session.needsOngoingForegroundNotification) {
                    val fgsHealthyBefore = BackgroundMonitorService.isHealthy()
                    val fgsStarted = runCatching {
                        BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = true)
                    }.getOrDefault(false)
                    if (!fgsHealthyBefore || !fgsStarted || intent?.action == ACTION_REVIVE_MONITOR) {
                        withTimeoutOrNull(8_500L) {
                            BackgroundFirestorePoller.pollOnce(appCtx)
                        }
                    }
                } else {
                    BackgroundMonitorService.stop(appCtx)
                    withTimeoutOrNull(8_500L) {
                        BackgroundFirestorePoller.pollOnce(appCtx)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                val latest = SessionPrefs.getSession(appCtx)
                if (latest.isLoggedIn && !SessionPrefs.isAppForeground) {
                    if (latest.needsOngoingForegroundNotification && !BackgroundMonitorService.isServiceRunning) {
                        runCatching { BackgroundMonitorService.startOrSync(appCtx, wakeImmediately = false) }
                    } else if (!latest.needsOngoingForegroundNotification) {
                        BackgroundMonitorService.stop(appCtx)
                    }
                    BackgroundPollScheduler.scheduleNextAlarm(appCtx, latest)
                    BackgroundPollScheduler.scheduleFastJobCheck(appCtx, latest)
                    BackgroundPollScheduler.ensurePeriodicBackupOnly(appCtx)
                } else if (!latest.isLoggedIn) {
                    BackgroundPollScheduler.cancelAll(appCtx)
                }
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                runCatching { pendingResult.finish() }
            }
        }
    }
}

