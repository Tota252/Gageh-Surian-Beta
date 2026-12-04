package com.example

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Klien HTTP ringan untuk memicu pengiriman Firebase Cloud Messaging (FCM)
 * melalui Cloudflare Worker gratis (Free Tier) tanpa Cloud Functions/Blaze.
 */
object FcmWorkerClient {
    private const val TAG = "GagehFcmWorker"
    private const val WORKER_URL = "https://gageh-fcm-notif.totarahman2204.workers.dev"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isSecretConfigured(): Boolean {
        val secret = BuildConfig.FCM_WORKER_SECRET.trim()
        return secret.isNotBlank() && secret != "FCM_WORKER_SECRET_DEFAULT_VALUE"
    }

    fun sendPushNotificationAsync(
        targetToken: String,
        title: String,
        body: String,
        type: String,
        trxId: String = "",
        tag: String = ""
    ) {
        val cleanToken = targetToken.trim()
        if (cleanToken.isBlank() || !isSecretConfigured()) return

        workerScope.launch {
            runCatching {
                val payload = JSONObject().apply {
                    put("token", cleanToken)
                    put("title", title.ifBlank { "Gageh Surian" })
                    put("body", body)
                    put("type", type.ifBlank { "info" })
                    if (trxId.isNotBlank()) put("trxId", trxId)
                    if (tag.isNotBlank()) put("tag", tag)
                }.toString()

                val req = Request.Builder()
                    .url(WORKER_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-FCM-Secret", BuildConfig.FCM_WORKER_SECRET.trim())
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Worker push HTTP ${resp.code}")
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Worker push failed: ${err.message}")
            }
        }
    }

    fun sendTopicPushAsync(
        topic: String,
        title: String,
        body: String,
        type: String = "broadcast"
    ) {
        val cleanTopic = topic.trim()
        if (cleanTopic.isBlank() || !isSecretConfigured()) return

        workerScope.launch {
            runCatching {
                val payload = JSONObject().apply {
                    put("topic", cleanTopic)
                    put("title", title.ifBlank { "Gageh Surian" })
                    put("body", body)
                    put("type", type.ifBlank { "broadcast" })
                }.toString()

                val req = Request.Builder()
                    .url(WORKER_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-FCM-Secret", BuildConfig.FCM_WORKER_SECRET.trim())
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()

                httpClient.newCall(req).execute().close()
            }
        }
    }
}

/**
 * Pengelola token FCM lokal dengan cache SharedPreferences agar sinkronisasi
 * ke Firestore hanya berjalan saat token atau akun berubah (0 Firestore reads).
 */
object FcmTokenManager {
    private const val PREF_NAME = "gageh_fcm_cache"
    private const val KEY_CACHED_TOKEN = "fcm_token"
    private const val KEY_SYNCED_SIGNATURE = "synced_signature"
    private const val KEY_TOPIC_SIGNATURE = "topic_signature"
    private const val TOPIC_ALL = "gageh_all"
    private const val TOPIC_DRIVERS = "gageh_drivers"
    private const val TOPIC_PASSENGERS = "gageh_passengers"

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSyncAttemptMs: Long = 0L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getCachedToken(context: Context): String =
        prefs(context).getString(KEY_CACHED_TOKEN, "")?.trim().orEmpty()

    fun cacheToken(context: Context, token: String) {
        val clean = token.trim()
        if (clean.isBlank()) return
        val existing = getCachedToken(context)
        if (existing != clean) {
            prefs(context).edit()
                .putString(KEY_CACHED_TOKEN, clean)
                .remove(KEY_SYNCED_SIGNATURE)
                .apply()
        }
    }

    fun clearSyncMarker(context: Context) {
        val appCtx = context.applicationContext
        prefs(appCtx).edit()
            .remove(KEY_SYNCED_SIGNATURE)
            .remove(KEY_TOPIC_SIGNATURE)
            .apply()
        runCatching {
            val fm = FirebaseMessaging.getInstance()
            fm.unsubscribeFromTopic(TOPIC_DRIVERS)
            fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
        }
    }

    fun prefetchToken(context: Context) {
        fetchAndCacheToken(context.applicationContext, forceSync = false)
    }

    fun fetchAndCacheToken(context: Context, forceSync: Boolean = false) {
        val appCtx = context.applicationContext
        runCatching {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    val clean = token?.trim().orEmpty()
                    if (clean.isNotBlank()) {
                        cacheToken(appCtx, clean)
                        syncTokenToFirestoreIfNeeded(appCtx, forceSync = forceSync, knownToken = clean)
                    }
                }
        }
        syncTopicSubscriptions(appCtx)
    }

    fun syncTokenToFirestoreIfNeeded(
        context: Context,
        forceSync: Boolean = false,
        knownToken: String? = null
    ) {
        val appCtx = context.applicationContext
        val token = knownToken?.trim().orEmpty().ifBlank { getCachedToken(appCtx) }
        if (token.isBlank()) {
            fetchAndCacheToken(appCtx, forceSync = forceSync)
            return
        }
        syncTopicSubscriptions(appCtx)

        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) return

        val col = if (session.role == "driver") "drivers" else "passengers"
        val signature = "${session.role}|${session.userId}|$token"
        val alreadySynced = prefs(appCtx).getString(KEY_SYNCED_SIGNATURE, "").orEmpty() == signature
        if (!forceSync && alreadySynced) return

        val now = System.currentTimeMillis()
        if (!forceSync && (now - lastSyncAttemptMs) < 15_000L) return
        lastSyncAttemptMs = now

        syncScope.launch {
            val ok = runCatching {
                BackgroundFirestorePoller.patchUserFcmToken(
                    context = appCtx,
                    collection = col,
                    userId = session.userId,
                    fcmToken = token
                )
            }.getOrDefault(false)
            if (ok) {
                prefs(appCtx).edit().putString(KEY_SYNCED_SIGNATURE, signature).apply()
            }
        }
    }

    private fun syncTopicSubscriptions(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        val desiredSig = if (session.isLoggedIn) "${session.role}:${session.userId}" else "guest"
        val prevSig = prefs(appCtx).getString(KEY_TOPIC_SIGNATURE, "").orEmpty()
        if (desiredSig == prevSig) return

        runCatching {
            val fm = FirebaseMessaging.getInstance()
            fm.subscribeToTopic(TOPIC_ALL)
            when (session.role) {
                "driver" -> {
                    fm.subscribeToTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
                }
                "passenger" -> {
                    fm.subscribeToTopic(TOPIC_PASSENGERS)
                    fm.unsubscribeFromTopic(TOPIC_DRIVERS)
                }
                else -> {
                    fm.unsubscribeFromTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
                }
            }
            prefs(appCtx).edit().putString(KEY_TOPIC_SIGNATURE, desiredSig).apply()
        }
    }
}

/**
 * Service penerima Firebase Cloud Messaging (FCM) berprioritas tinggi.
 * Saat pesan/data masuk dari server ketika aplikasi ditutup total dari recent apps
 * maupun saat layar mati, Android membangunkan service ini lalu meneruskan tampilan
 * notifikasi sepenuhnya ke modul terisolasi `GagehNotificationEngine.notify(...)`.
 */
class GagehFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val appCtx = applicationContext
        FcmTokenManager.cacheToken(appCtx, token)
        FcmTokenManager.syncTokenToFirestoreIfNeeded(appCtx, forceSync = true, knownToken = token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val appCtx = applicationContext
        val data = remoteMessage.data

        val type = data["type"].orEmpty().trim()
        val trxId = data["trxId"].orEmpty().trim()
        val title = data["title"]?.takeIf { it.isNotBlank() }
            ?: remoteMessage.notification?.title?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)
        val body = data["body"]?.takeIf { it.isNotBlank() }
            ?: data["message"]?.takeIf { it.isNotBlank() }
            ?: remoteMessage.notification?.body?.takeIf { it.isNotBlank() }
            ?: "Ada pembaruan baru di Gageh Surian."

        if (SessionPrefs.isAppForeground && !type.equals("admin", true) && !type.equals("broadcast", true)) {
            return
        }

        val nowMs = System.currentTimeMillis()
        val rawTag = data["tag"].orEmpty().trim()
        val typeLower = type.lowercase()
        val resolvedTag = when {
            rawTag.isNotBlank() -> rawTag
            typeLower.contains("call") -> "fcm-call-${trxId.ifBlank { nowMs.toString() }}_$nowMs"
            typeLower == "chat" -> "fcm-chat-${trxId.ifBlank { nowMs.toString() }}-$nowMs"
            typeLower == "broadcast" || typeLower == "admin" -> "fcm-broadcast-$nowMs"
            typeLower.contains("order") -> "fcm-order-${trxId.ifBlank { nowMs.toString() }}-$typeLower-$nowMs"
            else -> "fcm-info-$nowMs"
        }

        if (!SessionPrefs.markEventSeen(appCtx, resolvedTag)) {
            return
        }

        val payloadJson = runCatching {
            JSONObject().apply {
                data.forEach { (k, v) -> put(k, v) }
                if (!has("title")) put("title", title)
                if (!has("body")) put("body", body)
                if (!has("message")) put("message", body)
                if (trxId.isNotBlank() && !has("trxId")) put("trxId", trxId)
                if (type.isNotBlank() && !has("type")) put("type", type)
            }.toString()
        }.getOrDefault("")

        GagehNotificationEngine.notify(
            context = appCtx,
            title = title,
            body = body,
            tag = resolvedTag,
            urgent = true,
            payloadJson = payloadJson,
            type = type
        )
    }
}
