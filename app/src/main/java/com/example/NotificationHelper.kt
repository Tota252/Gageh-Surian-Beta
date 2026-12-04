package com.example

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object NotificationHelper {
    const val CHANNEL_CALL = "gageh_call_v5"
    const val CHANNEL_ORDER = "gageh_order_v3"
    const val CHANNEL_CHAT = "gageh_chat_v3"
    const val CHANNEL_BG_SERVICE = "gageh_bg_service_v2"
    const val BG_SERVICE_NOTIF_ID = 41001
    private const val LEGACY_BG_MONITOR_CHANNEL = "gageh_bg_service_v1"

    const val EXTRA_NOTIF_TAG = "extra_notif_tag"
    const val EXTRA_NOTIF_TITLE = "extra_notif_title"
    const val EXTRA_NOTIF_BODY = "extra_notif_body"
    const val EXTRA_NOTIF_TRX_ID = "extra_notif_trx_id"
    const val EXTRA_NOTIF_PAYLOAD = "extra_notif_payload"

    private const val LEGACY_CHANNEL_URGENT = "gageh_urgent_channel"
    private const val LEGACY_CHANNEL_INFO = "gageh_info_channel"
    private const val LEGACY_CHANNEL_CALL_V2 = "gageh_call_v2"
    private const val LEGACY_CHANNEL_CALL_V3 = "gageh_call_v3"
    private const val LEGACY_CHANNEL_CALL_V4 = "gageh_call_v4"
    private const val LEGACY_CHANNEL_ORDER_V2 = "gageh_order_v2"
    private const val LEGACY_CHANNEL_CHAT_V2 = "gageh_chat_v2"
    private const val LEGACY_CHANNEL_SYNC_V2 = "gageh_sync_v2"
    private const val LEGACY_CHANNEL_SYNC_V3 = "gageh_sync_v3"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        listOf(
            LEGACY_CHANNEL_URGENT,
            LEGACY_CHANNEL_INFO,
            LEGACY_CHANNEL_CALL_V2,
            LEGACY_CHANNEL_CALL_V3,
            LEGACY_CHANNEL_CALL_V4,
            LEGACY_CHANNEL_ORDER_V2,
            LEGACY_CHANNEL_CHAT_V2,
            LEGACY_CHANNEL_SYNC_V2,
            LEGACY_CHANNEL_SYNC_V3,
            LEGACY_BG_MONITOR_CHANNEL
        ).forEach { legacyId ->
            runCatching {
                if (manager.getNotificationChannel(legacyId) != null) {
                    manager.deleteNotificationChannel(legacyId)
                }
            }
        }

        val notifAudioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val ringAudioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_CALL) == null) {
                val callSound = rawSoundUri(context, R.raw.ring_call)
                val callChannel = NotificationChannel(
                    CHANNEL_CALL,
                    context.getString(R.string.notif_channel_call_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_call_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 800, 300, 800, 300, 800)
                    setSound(callSound, ringAudioAttrs)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(callChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_ORDER) == null) {
                val orderSound = rawSoundUri(context, R.raw.notif_order)
                val orderChannel = NotificationChannel(
                    CHANNEL_ORDER,
                    context.getString(R.string.notif_channel_order_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_order_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 150, 400)
                    setSound(orderSound, notifAudioAttrs)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(orderChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_CHAT) == null) {
                val chatSound = rawSoundUri(context, R.raw.notif_chat)
                val chatChannel = NotificationChannel(
                    CHANNEL_CHAT,
                    context.getString(R.string.notif_channel_chat_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_chat_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 220, 100, 220)
                    setSound(chatSound, notifAudioAttrs)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(chatChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_BG_SERVICE) == null) {
                val syncChannel = NotificationChannel(
                    CHANNEL_BG_SERVICE,
                    context.getString(R.string.notif_channel_sync_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notif_channel_sync_desc)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(syncChannel)
            }
        }
    }

    fun buildBackgroundServiceNotification(context: Context, session: BackgroundSession): Notification {
        ensureChannels(context)
        val statusLower = session.activeOrderStatus.trim().lowercase()
        val (title, desc) = when {
            session.role == "driver" && session.hasActiveTransaction -> {
                context.getString(R.string.bg_service_title_driver_active) to
                    context.getString(R.string.bg_service_desc_driver_active)
            }
            session.role == "driver" -> {
                context.getString(R.string.bg_service_title_driver_online) to
                    context.getString(R.string.bg_service_desc_driver)
            }
            session.role == "passenger" && (statusLower == "searching" || statusLower.isBlank()) -> {
                context.getString(R.string.bg_service_title_passenger_search) to
                    context.getString(R.string.bg_service_desc_passenger_search)
            }
            else -> {
                context.getString(R.string.bg_service_title_passenger_active) to
                    context.getString(R.string.bg_service_desc_passenger_active)
            }
        }
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            BG_SERVICE_NOTIF_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_BG_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_gageh)
            .setColor(0xFF059669.toInt())
            .setContentTitle(title)
            .setContentText(desc)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun updateBackgroundServiceNotification(context: Context, session: BackgroundSession) {
        if (!session.needsOngoingForegroundNotification) {
            cancelBackgroundServiceNotification(context)
            return
        }
        if (!hasNotificationPermission(context)) return
        runCatching {
            val notif = buildBackgroundServiceNotification(context, session)
            NotificationManagerCompat.from(context).notify(BG_SERVICE_NOTIF_ID, notif)
        }
    }

    fun cancelBackgroundServiceNotification(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(BG_SERVICE_NOTIF_ID)
        }
    }

    fun resolveNotificationId(tag: String): Int {
        val raw = tag.ifBlank { System.currentTimeMillis().toString() }.hashCode()
        return if (raw == 0 || raw == BG_SERVICE_NOTIF_ID) 1001 else raw
    }

    fun cancelNotificationByTag(context: Context, tag: String) {
        if (tag.isBlank()) return
        runCatching {
            NotificationManagerCompat.from(context).cancel(resolveNotificationId(tag))
        }
    }

    private fun rawSoundUri(context: Context, resId: Int): Uri =
        Uri.parse("android.resource://${context.packageName}/$resId")

    fun hasNotificationPermission(context: Context): Boolean {
        val notificationsEnabled = runCatching {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }.getOrDefault(true)
        if (!notificationsEnabled) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun showStatusNotification(
        context: Context,
        title: String,
        body: String,
        tag: String,
        urgent: Boolean,
        payloadJson: String = "",
        notifType: String = ""
    ): Boolean {
        ensureChannels(context)
        if (!hasNotificationPermission(context)) return false

        val notifId = resolveNotificationId(tag)
        val trxId = extractTrxIdFromTag(tag, payloadJson)
        val pendingIntent = createLaunchPendingIntent(
            context = context,
            requestCode = notifId,
            tag = tag,
            title = title,
            body = body,
            trxId = trxId,
            payloadJson = payloadJson
        )

        val longRing = isLongRingNotification(tag, notifType)
        val channelId = resolveChannelId(tag, urgent, notifType)
        val category = when (channelId) {
            CHANNEL_CALL -> NotificationCompat.CATEGORY_CALL
            CHANNEL_CHAT -> NotificationCompat.CATEGORY_MESSAGE
            else -> NotificationCompat.CATEGORY_STATUS
        }

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notif_gageh)
            .setColor(0xFF059669.toInt())
            .setContentTitle(title.ifBlank { context.getString(R.string.app_name) })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setDefaults(NotificationCompat.DEFAULT_LIGHTS)
            .setContentIntent(pendingIntent)
            .setPriority(if (longRing || urgent) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(category)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (longRing) {
            val stopIntent = Intent(context, StopRingingReceiver::class.java)
            val stopPendingIntent = PendingIntent.getBroadcast(
                context,
                notifId,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setDeleteIntent(stopPendingIntent)
        }

        val notification = builder.build().apply {
            if (longRing && !SessionPrefs.isAppForeground) {
                flags = flags or Notification.FLAG_INSISTENT
            }
        }

        return try {
            NotificationManagerCompat.from(context).notify(notifId, notification)
            NotificationSoundPlayer.noteSystemNotificationPlayed()
            if (longRing && !SessionPrefs.isAppForeground) {
                val ringKind = if (tag.lowercase().startsWith("call-") || tag.lowercase().contains("incoming-call")) {
                    "call"
                } else {
                    "order"
                }
                NotificationSoundPlayer.scheduleRingFallback(context, kind = ringKind, delayMs = 1_800L, maxDurationMs = 30_000L)
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isLongRingNotification(tag: String, notifType: String = ""): Boolean {
        val lower = tag.lowercase()
        val typeLower = notifType.lowercase()
        return lower.startsWith("call-") ||
            lower.contains("incoming-call") ||
            typeLower.contains("call") ||
            lower.startsWith("inc-") ||
            typeLower == "order_new" ||
            typeLower == "order_incoming" ||
            typeLower == "incoming_order" ||
            typeLower == "order_arrived" ||
            (lower.startsWith("pax-status-") && lower.endsWith("-arrived"))
    }

    private fun resolveChannelId(tag: String, urgent: Boolean, notifType: String = ""): String {
        val lower = tag.lowercase()
        val typeLower = notifType.lowercase()
        return when {
            lower.startsWith("call-") || lower.contains("incoming-call") || typeLower.contains("call") -> CHANNEL_CALL
            lower.startsWith("chat-") || typeLower == "chat" -> CHANNEL_CHAT
            urgent || typeLower.contains("order") || typeLower == "broadcast" || typeLower == "admin" ||
                lower.startsWith("inc-") || lower.startsWith("pax-") || lower.startsWith("fcm-order") ||
                lower.startsWith("drv-") || lower.startsWith("topup-") || lower.startsWith("admin-") ||
                lower.startsWith("acct-") || lower.startsWith("gageh-surian-test") -> CHANNEL_ORDER
            else -> CHANNEL_CHAT
        }
    }

    private fun extractTrxIdFromTag(tag: String, payloadJson: String = ""): String {
        val fromTag = when {
            tag.startsWith("inc-") -> tag.removePrefix("inc-").substringBeforeLast('-', "")
            tag.startsWith("call-") -> tag.removePrefix("call-").substringBefore('_', "")
            tag.startsWith("chat-") -> tag.removePrefix("chat-").substringBefore('-', "")
            tag.startsWith("pax-status-") -> tag.removePrefix("pax-status-").substringBeforeLast('-', "")
            tag.startsWith("pax-cancel-") -> tag.removePrefix("pax-cancel-")
            tag.startsWith("pax-nodrv-") -> tag.removePrefix("pax-nodrv-")
            tag.startsWith("pax-done-") -> tag.removePrefix("pax-done-")
            tag.startsWith("drv-cancel-") -> tag.removePrefix("drv-cancel-")
            tag.startsWith("topup-ok-") -> tag.removePrefix("topup-ok-")
            tag.startsWith("topup-rej-") -> tag.removePrefix("topup-rej-")
            else -> ""
        }
        if (fromTag.isNotBlank()) return fromTag
        if (payloadJson.isNotBlank()) {
            return runCatching {
                org.json.JSONObject(payloadJson).optString("trxId").trim()
            }.getOrDefault("")
        }
        return ""
    }

    private fun createLaunchPendingIntent(
        context: Context,
        requestCode: Int,
        tag: String,
        title: String,
        body: String,
        trxId: String,
        payloadJson: String
    ): PendingIntent {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.example.ACTION_OPEN_NOTIF_${tag.ifBlank { requestCode.toString() }}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIF_TAG, tag)
            putExtra(EXTRA_NOTIF_TITLE, title)
            putExtra(EXTRA_NOTIF_BODY, body)
            putExtra(EXTRA_NOTIF_TRX_ID, trxId)
            if (payloadJson.isNotBlank()) {
                putExtra(EXTRA_NOTIF_PAYLOAD, payloadJson)
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
