package com.example

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BackgroundMonitorService : Service() {

    companion object {
        const val ACTION_START_OR_SYNC = "com.example.ACTION_BG_MONITOR_START"
        const val ACTION_WAKE_POLL = "com.example.ACTION_BG_MONITOR_WAKE"
        const val ACTION_STOP = "com.example.ACTION_BG_MONITOR_STOP"

        @Volatile
        private var wakeSignal: CompletableDeferred<Unit>? = null

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var lastLoopHeartbeatMs: Long = 0L
            private set

        fun isHealthy(maxStaleMs: Long = 12_000L): Boolean {
            if (!isServiceRunning) return false
            val hb = lastLoopHeartbeatMs
            return hb > 0L && (System.currentTimeMillis() - hb) <= maxStaleMs
        }

        fun createStartIntent(context: Context, action: String = ACTION_START_OR_SYNC): Intent {
            return Intent(context.applicationContext, BackgroundMonitorService::class.java).apply {
                this.action = action
            }
        }

        fun startOrSync(context: Context, wakeImmediately: Boolean = false): Boolean {
            val appCtx = context.applicationContext
            val session = SessionPrefs.getSession(appCtx)
            if (!session.needsOngoingForegroundNotification) {
                stop(appCtx)
                return false
            }
            val action = if (wakeImmediately) ACTION_WAKE_POLL else ACTION_START_OR_SYNC
            if (wakeImmediately) {
                wakeSignal?.complete(Unit)
            }
            return runCatching {
                ContextCompat.startForegroundService(appCtx, createStartIntent(appCtx, action))
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            isServiceRunning = false
            wakeSignal?.complete(Unit)
            NotificationHelper.cancelBackgroundServiceNotification(appCtx)
            runCatching {
                appCtx.stopService(Intent(appCtx, BackgroundMonitorService::class.java))
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorLoopJob: Job? = null
    private var lastNotifSignature: String = ""
    private var isExplicitStop: Boolean = false
    private var persistentWakeLock: PowerManager.WakeLock? = null
    private var persistentWifiLock: WifiManager.WifiLock? = null
    private var lastWakeRenewMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        lastLoopHeartbeatMs = System.currentTimeMillis()
        NotificationHelper.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val session = SessionPrefs.getSession(applicationContext)
        if (action == ACTION_STOP || !session.needsOngoingForegroundNotification) {
            isExplicitStop = true
            isServiceRunning = false
            releaseKeepAliveLocks()
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            NotificationHelper.cancelBackgroundServiceNotification(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        isExplicitStop = false
        isServiceRunning = true
        promoteToForeground(session)

        if (action == ACTION_WAKE_POLL) {
            wakeSignal?.complete(Unit)
        }
        ensureMonitorLoopRunning()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appCtx = applicationContext
        if (SessionPrefs.isAppForeground) {
            SessionPrefs.isAppForeground = false
            BackgroundFirestorePoller.resetBaselineNow(appCtx)
        }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            isExplicitStop = true
            BackgroundPollScheduler.cancelAll(appCtx)
            stopSelf()
            return
        }
        if (!session.needsOngoingForegroundNotification) {
            isExplicitStop = true
            runCatching { BackgroundPollScheduler.onAppSwipedFromRecents(appCtx) }
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            NotificationHelper.cancelBackgroundServiceNotification(appCtx)
            stopSelf()
            return
        }
        runCatching {
            BackgroundPollScheduler.onAppSwipedFromRecents(appCtx)
            startOrSync(appCtx, wakeImmediately = true)
        }
        wakeSignal?.complete(Unit)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (session.needsOngoingForegroundNotification && !SessionPrefs.isAppForeground) {
            runCatching {
                BackgroundPollScheduler.onServiceKilledUnexpectedly(appCtx, session)
            }
        }
        releaseKeepAliveLocks()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        NotificationHelper.cancelBackgroundServiceNotification(appCtx)
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        monitorLoopJob?.cancel()
        monitorLoopJob = null
        wakeSignal?.complete(Unit)
        wakeSignal = null
        releaseKeepAliveLocks()
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!isExplicitStop && session.needsOngoingForegroundNotification) {
            runCatching {
                BackgroundPollScheduler.onServiceKilledUnexpectedly(appCtx, session)
                startOrSync(appCtx, wakeImmediately = true)
            }
        } else if (!session.needsOngoingForegroundNotification) {
            NotificationHelper.cancelBackgroundServiceNotification(appCtx)
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(session: BackgroundSession) {
        val signature = "${session.role}|${session.isOnline}|${session.activeOrderId}|${session.activeOrderStatus}"
        val notification = NotificationHelper.buildBackgroundServiceNotification(this, session)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.BG_SERVICE_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.BG_SERVICE_NOTIF_ID,
                notification,
                0
            )
        } else {
            startForeground(NotificationHelper.BG_SERVICE_NOTIF_ID, notification)
        }
        lastNotifSignature = signature
    }

    private fun refreshNotificationIfChanged(session: BackgroundSession) {
        val signature = "${session.role}|${session.isOnline}|${session.activeOrderId}|${session.activeOrderStatus}"
        if (signature != lastNotifSignature) {
            lastNotifSignature = signature
            NotificationHelper.updateBackgroundServiceNotification(this, session)
        }
    }

    @Synchronized
    private fun syncKeepAliveLocks(session: BackgroundSession) {
        if (SessionPrefs.isAppForeground || !session.isLoggedIn) {
            releaseKeepAliveLocks()
            return
        }
        val appCtx = applicationContext
        val now = System.currentTimeMillis()
        if (persistentWakeLock == null) {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            persistentWakeLock = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:bg_monitor_keepalive")?.apply {
                    setReferenceCounted(false)
                }
            }.getOrNull()
        }
        if (persistentWakeLock?.isHeld != true || (now - lastWakeRenewMs) >= 4 * 60_000L) {
            lastWakeRenewMs = now
            runCatching { persistentWakeLock?.acquire(10 * 60_000L) }
        }

        val needsHighFreqNet = session.isOnline || session.activeOrderId.isNotBlank()
        if (needsHighFreqNet) {
            if (persistentWifiLock == null) {
                val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                persistentWifiLock = runCatching {
                    wm?.createWifiLock(lockMode, "gageh:bg_wifi_keepalive")?.apply {
                        setReferenceCounted(false)
                    }
                }.getOrNull()
            }
            if (persistentWifiLock?.isHeld != true) {
                runCatching { persistentWifiLock?.acquire() }
            }
        } else {
            runCatching {
                if (persistentWifiLock?.isHeld == true) persistentWifiLock?.release()
            }
        }
    }

    @Synchronized
    private fun releaseKeepAliveLocks() {
        runCatching {
            if (persistentWakeLock?.isHeld == true) persistentWakeLock?.release()
        }
        runCatching {
            if (persistentWifiLock?.isHeld == true) persistentWifiLock?.release()
        }
    }

    @Synchronized
    private fun ensureMonitorLoopRunning() {
        if (monitorLoopJob?.isActive == true) return
        monitorLoopJob = serviceScope.launch {
            val appCtx = applicationContext
            while (isActive) {
                val current = SessionPrefs.getSession(appCtx)
                if (!current.needsOngoingForegroundNotification) {
                    isExplicitStop = true
                    releaseKeepAliveLocks()
                    runCatching {
                        ServiceCompat.stopForeground(
                            this@BackgroundMonitorService,
                            ServiceCompat.STOP_FOREGROUND_REMOVE
                        )
                        NotificationHelper.cancelBackgroundServiceNotification(appCtx)
                        stopSelf()
                    }
                    break
                }

                lastLoopHeartbeatMs = System.currentTimeMillis()
                refreshNotificationIfChanged(current)
                syncKeepAliveLocks(current)

                if (!SessionPrefs.isAppForeground) {
                    try {
                        withTimeoutOrNull(8_000L) {
                            BackgroundFirestorePoller.pollOnce(appCtx)
                        }
                    } catch (_: Throwable) {
                    }
                }

                lastLoopHeartbeatMs = System.currentTimeMillis()
                val latest = SessionPrefs.getSession(appCtx)
                if (!latest.needsOngoingForegroundNotification) continue

                val waitMs = when {
                    SessionPrefs.isAppForeground -> 6_000L
                    latest.activeOrderId.isNotBlank() || (latest.role == "driver" && latest.isOnline) -> 3_000L
                    else -> 20_000L
                }
                val signal = CompletableDeferred<Unit>().also { wakeSignal = it }
                withTimeoutOrNull(waitMs) {
                    signal.await()
                }
            }
        }
    }
}
