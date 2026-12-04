package com.example

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject

class GagehFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "GagehFCM"

        fun updateTokenOnServer(context: Context, token: String) {
            FcmTokenManager.syncTokenToFirestoreIfNeeded(context.applicationContext, token)
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(TAG, "FCM onNewToken received")
        FcmTokenManager.saveLocalToken(applicationContext, token)
        FcmTokenManager.syncTokenToFirestoreIfNeeded(applicationContext, token, force = true)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val appCtx = applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:fcm_receive_wake")?.apply {
                setReferenceCounted(false)
                acquire(5_000L)
            }
        }.getOrNull()

        try {
            val data = remoteMessage.data
            val notification = remoteMessage.notification

            val title = data["title"]?.trim()?.takeIf { it.isNotBlank() }
                ?: notification?.title?.trim()?.takeIf { it.isNotBlank() }
                ?: getString(R.string.app_name)

            val body = data["body"]?.trim()?.takeIf { it.isNotBlank() }
                ?: notification?.body?.trim()?.takeIf { it.isNotBlank() }
                ?: "Ada informasi atau orderan baru masuk."

            val rawType = data["type"]?.trim()?.lowercase().orEmpty()
            val explicitTag = data["tag"]?.trim().orEmpty()
            val explicitEventKey = data["eventKey"]?.trim().orEmpty()
            val trxId = data["trxId"]?.trim()
                ?: data["orderId"]?.trim()
                ?: ""

            val resolvedPayloadJson = data["payloadJson"]?.trim()?.takeIf { it.isNotBlank() }
                ?: JSONObject().apply {
                    put("title", title)
                    put("body", body)
                    put("type", rawType.ifBlank { "info" })
                    if (trxId.isNotBlank()) put("trxId", trxId)
                    for ((k, v) in data) {
                        if (k !in setOf("title", "body", "type", "trxId", "payloadJson")) {
                            put(k, v)
                        }
                    }
                }.toString()

            val uniqueSuffix = remoteMessage.messageId?.takeIf { it.isNotBlank() }
                ?: System.currentTimeMillis().toString()

            val tag = explicitTag.ifBlank {
                when {
                    rawType.contains("call") -> {
                        if (trxId.isNotBlank()) "call-${trxId}_$uniqueSuffix" else "fcm-call-$uniqueSuffix"
                    }
                    rawType == "order_new" || rawType == "order_incoming" || rawType == "incoming_order" -> {
                        if (trxId.isNotBlank()) "inc-$trxId-$uniqueSuffix" else "fcm-order-$uniqueSuffix"
                    }
                    rawType.contains("order") -> "fcm-order-$uniqueSuffix"
                    rawType == "chat" || rawType.contains("chat") -> {
                        if (trxId.isNotBlank()) "chat-$trxId-$uniqueSuffix" else "fcm-chat-$uniqueSuffix"
                    }
                    rawType.isNotBlank() -> "fcm-$rawType-$uniqueSuffix"
                    else -> "fcm-info-$uniqueSuffix"
                }
            }

            val dedupKey = explicitEventKey.ifBlank { explicitTag }
            if (dedupKey.isNotBlank() && !SessionPrefs.markEventSeen(appCtx, dedupKey)) {
                Log.d(TAG, "Duplicate explicit FCM event skipped: $dedupKey")
                return
            }

            val isCall = rawType.contains("call") || tag.lowercase().startsWith("call-")
            val isIncomingOrder = rawType == "order_new" ||
                rawType == "order_incoming" ||
                rawType == "incoming_order" ||
                rawType == "order_arrived" ||
                tag.lowercase().startsWith("inc-")
            val isOrderOrBroadcast = rawType.contains("order") ||
                rawType == "broadcast" ||
                rawType == "admin" ||
                rawType.contains("urgent") ||
                rawType.contains("alert") ||
                tag.lowercase().startsWith("pax-") ||
                tag.lowercase().startsWith("drv-") ||
                tag.lowercase().startsWith("admin-")
            val urgent = isCall || isIncomingOrder || isOrderOrBroadcast

            NotificationHelper.ensureChannels(appCtx)

            val shown = NotificationHelper.showStatusNotification(
                context = appCtx,
                title = title,
                body = body,
                tag = tag,
                urgent = urgent,
                payloadJson = resolvedPayloadJson,
                notifType = rawType
            )

            Log.d(TAG, "FCM received (type=$rawType, tag=$tag, shown=$shown)")

            if (isCall) {
                NotificationSoundPlayer.startRinging(appCtx, "call", maxDurationMs = 35_000L)
            } else if (isIncomingOrder) {
                NotificationSoundPlayer.startRinging(appCtx, "order", maxDurationMs = 25_000L)
            } else if (isOrderOrBroadcast) {
                NotificationSoundPlayer.playOneShot(appCtx, "order")
            } else {
                NotificationSoundPlayer.playOneShot(appCtx, "chat")
            }
        } catch (err: Exception) {
            Log.e(TAG, "Error handling FCM message", err)
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }
}
