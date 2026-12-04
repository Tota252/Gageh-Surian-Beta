package com.example

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.util.concurrent.Executors

object NotificationSoundPlayer {
    @Volatile
    private var ringPlayer: MediaPlayer? = null

    @Volatile
    private var oneShotPlayer: MediaPlayer? = null

    @Volatile
    private var lastSystemNotifSoundMs: Long = 0L

    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoStopRunnable: Runnable? = null
    private var fallbackRingRunnable: Runnable? = null

    private val notifAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private val ringAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    fun noteSystemNotificationPlayed() {
        lastSystemNotifSoundMs = System.currentTimeMillis()
    }

    fun playOneShot(context: Context, kind: String) {
        val now = System.currentTimeMillis()
        if (now - lastSystemNotifSoundMs < 700L) {
            return
        }

        val appCtx = context.applicationContext
        audioExecutor.execute {
            runCatching {
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
                if (ringerMode == AudioManager.RINGER_MODE_SILENT) return@execute

                vibrateNotification(appCtx, urgent = (kind == "order" || kind == "call"))

                val notifVol = am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1
                val ringVol = am?.getStreamVolume(AudioManager.STREAM_RING) ?: 1
                if (ringerMode != AudioManager.RINGER_MODE_NORMAL || (notifVol <= 0 && ringVol <= 0)) return@execute

                val rawRes = when (kind) {
                    "chat" -> R.raw.notif_chat
                    "call" -> R.raw.ring_call
                    else -> R.raw.notif_order
                }
                playRawResourceOnStream(
                    appCtx = appCtx,
                    rawRes = rawRes,
                    looping = false,
                    attrs = if (kind == "call" || kind == "order") ringAudioAttributes else notifAudioAttributes
                )
            }
        }
    }

    fun scheduleRingFallback(
        context: Context,
        kind: String = "order",
        delayMs: Long = 1_800L,
        maxDurationMs: Long = 30_000L
    ) {
        val appCtx = context.applicationContext
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        val starter = Runnable {
            fallbackRingRunnable = null
            if (ringPlayer == null && !SessionPrefs.isAppForeground) {
                startRinging(appCtx, kind, maxDurationMs)
            }
        }
        fallbackRingRunnable = starter
        mainHandler.postDelayed(starter, delayMs.coerceAtLeast(300L))
    }

    fun startRinging(context: Context, kind: String = "call", maxDurationMs: Long = 45_000L) {
        val appCtx = context.applicationContext
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRingRunnable = null
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null

        audioExecutor.execute {
            runCatching {
                releaseRingPlayerInternal()
                stopVibration(appCtx)

                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
                if (ringerMode == AudioManager.RINGER_MODE_SILENT) return@execute

                vibrateRingLoop(appCtx)

                val ringVol = am?.getStreamVolume(AudioManager.STREAM_RING) ?: 1
                val notifVol = am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1
                if (ringerMode == AudioManager.RINGER_MODE_NORMAL && (ringVol > 0 || notifVol > 0)) {
                    val rawRes = if (kind == "order") R.raw.notif_order else R.raw.ring_call
                    playRawResourceOnStream(appCtx, rawRes, looping = true, attrs = ringAudioAttributes)
                }
            }
        }

        if (maxDurationMs > 0L) {
            val stopper = Runnable { stopRinging(appCtx) }
            autoStopRunnable = stopper
            mainHandler.postDelayed(stopper, maxDurationMs)
        }
    }

    fun stopRinging(context: Context? = null) {
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRingRunnable = null
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        val appCtx = context?.applicationContext
        audioExecutor.execute {
            releaseRingPlayerInternal()
            appCtx?.let { stopVibration(it) }
        }
    }

    private fun releaseRingPlayerInternal() {
        runCatching {
            ringPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
        }
        ringPlayer = null
    }

    private fun releaseOneShotPlayerInternal() {
        runCatching {
            oneShotPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
        }
        oneShotPlayer = null
    }

    private fun playRawResourceOnStream(
        appCtx: Context,
        rawRes: Int,
        looping: Boolean,
        attrs: AudioAttributes = notifAudioAttributes
    ) {
        try {
            val uri = Uri.parse("android.resource://${appCtx.packageName}/$rawRes")
            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(appCtx, uri)
                isLooping = looping
                prepare()
            }
            if (looping) {
                releaseRingPlayerInternal()
                ringPlayer = player
                player.setOnErrorListener { mp, _, _ ->
                    runCatching { mp.release() }
                    if (ringPlayer === mp) ringPlayer = null
                    true
                }
                player.start()
            } else {
                releaseOneShotPlayerInternal()
                oneShotPlayer = player
                player.setOnCompletionListener { mp ->
                    runCatching { mp.release() }
                    if (oneShotPlayer === mp) oneShotPlayer = null
                }
                player.setOnErrorListener { mp, _, _ ->
                    runCatching { mp.release() }
                    if (oneShotPlayer === mp) oneShotPlayer = null
                    true
                }
                player.start()
            }
        } catch (_: Exception) {
        }
    }

    private fun getVibrator(context: Context): Vibrator? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull()
    }

    private fun vibrateNotification(context: Context, urgent: Boolean) {
        val vib = getVibrator(context) ?: return
        if (!vib.hasVibrator()) return
        val pattern = if (urgent) longArrayOf(0, 350, 120, 350) else longArrayOf(0, 180, 90, 180)
        vibratePattern(vib, pattern, repeat = -1)
    }

    private fun vibrateRingLoop(context: Context) {
        val vib = getVibrator(context) ?: return
        if (!vib.hasVibrator()) return
        vibratePattern(vib, longArrayOf(0, 800, 300, 800, 400), repeat = 0)
    }

    private fun stopVibration(context: Context) {
        runCatching { getVibrator(context)?.cancel() }
    }

    private fun vibratePattern(vib: Vibrator, pattern: LongArray, repeat: Int) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val effect = VibrationEffect.createWaveform(pattern, repeat)
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                    .build()
                vib.vibrate(effect, attrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(pattern, repeat)
                @Suppress("DEPRECATION")
                vib.vibrate(effect, notifAudioAttributes)
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, repeat)
            }
        }
    }
}
