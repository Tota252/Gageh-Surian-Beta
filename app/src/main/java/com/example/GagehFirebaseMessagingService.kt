package com.example

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GagehFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "GagehFCM"
        private const val PROJECT_ID = "gageh-surian"
        private const val FIRESTORE_BASE = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        fun updateTokenOnServer(context: Context, token: String) {
            if (token.isBlank()) return
            val appCtx = context.applicationContext
            val session = SessionPrefs.getSession(appCtx)
            if (!session.isLoggedIn) return

            val userId = session.userId
            if (userId.isBlank()) return

            val collection = if (session.role == "driver") "drivers" else "passengers"
            val url = "$FIRESTORE_BASE/$collection/$userId?updateMask.fieldPaths=fcmToken&updateMask.fieldPaths=lastFcmUpdate"

            val authToken = SessionPrefs.getCachedAuthToken(appCtx)?.first

            val nowMs = System.currentTimeMillis()
            val jsonBody = JSONObject().apply {
                put("fields", JSONObject().apply {
                    put("fcmToken", JSONObject().put("stringValue", token))
                    put("lastFcmUpdate", JSONObject().put("integerValue", nowMs.toString()))
                })
            }.toString()

            Thread {
                runCatching {
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .patch(jsonBody.toRequestBody(JSON_MEDIA))
                    if (!authToken.isNullOrBlank()) {
                        reqBuilder.header("Authorization", "Bearer $authToken")
                    }
                    httpClient.newCall(reqBuilder.build()).execute().close()
                }
            }.start()
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(TAG, "Refreshed FCM token: $token")
        updateTokenOnServer(applicationContext, token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val appCtx = applicationContext

        val data = remoteMessage.data
        val notification = remoteMessage.notification

        val title = data["title"]?.takeIf { it.isNotBlank() }
            ?: notification?.title
            ?: getString(R.string.app_name)

        val body = data["body"]?.takeIf { it.isNotBlank() }
            ?: notification?.body
            ?: "Ada informasi atau orderan baru masuk."

        val tag = data["tag"]?.takeIf { it.isNotBlank() }
            ?: data["type"]?.let { "fcm-$it-${System.currentTimeMillis()}" }
            ?: "fcm-msg-${System.currentTimeMillis()}"

        val trxId = data["trxId"]?.takeIf { it.isNotBlank() } ?: ""
        val payloadJson = data["payloadJson"]?.takeIf { it.isNotBlank() } ?: ""
        val type = data["type"]?.lowercase() ?: ""

        val isCall = type.contains("call") || tag.startsWith("call-")
        val isOrder = type.contains("order") || tag.startsWith("inc-") || tag.startsWith("pax-")
        val urgent = isCall || isOrder || type.contains("urgent") || type.contains("alert")

        // Ensure notification channels exist with IMPORTANCE_HIGH
        NotificationHelper.ensureChannels(appCtx)

        // Show status notification with high priority
        NotificationHelper.showStatusNotification(
            context = appCtx,
            title = title,
            body = body,
            tag = tag,
            urgent = urgent,
            payloadJson = payloadJson
        )

        // Play appropriate sound or ringtone
        if (isCall) {
            NotificationSoundPlayer.startRinging(appCtx, "call", maxDurationMs = 35_000L)
        } else if (isOrder) {
            NotificationSoundPlayer.startRinging(appCtx, "order", maxDurationMs = 25_000L)
        } else {
            NotificationSoundPlayer.playOneShot(appCtx, "chat")
        }
    }
}
