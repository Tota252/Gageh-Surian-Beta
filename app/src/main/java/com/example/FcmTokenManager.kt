package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object FcmTokenManager {
    private const val TAG = "GagehFcmToken"
    private const val PREF_NAME = "gageh_fcm_prefs"
    private const val KEY_FCM_TOKEN = "fcm_token"
    private const val KEY_LAST_SYNCED_TOKEN = "last_synced_token"
    private const val KEY_LAST_SYNCED_USER_KEY = "last_synced_user_key"
    private const val KEY_LAST_SYNCED_AT_MS = "last_synced_at_ms"

    private const val PROJECT_ID = "gageh-surian"
    private const val FIREBASE_WEB_API_KEY = "AIzaSyDUj0vSZPUZJ7-4RVCsWk6m-770kBd6iHc"
    private const val FIRESTORE_BASE =
        "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val syncExecutor = Executors.newSingleThreadExecutor()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getCachedToken(context: Context): String {
        return prefs(context).getString(KEY_FCM_TOKEN, "")?.trim().orEmpty()
    }

    @SuppressLint("ApplySharedPref")
    fun saveLocalToken(context: Context, token: String) {
        val clean = token.trim()
        if (clean.isBlank()) return
        val current = getCachedToken(context)
        if (clean == current) return
        prefs(context).edit()
            .putString(KEY_FCM_TOKEN, clean)
            .commit()
    }

    fun prefetchToken(context: Context) {
        fetchAndCacheToken(context.applicationContext, forceSync = false, onTokenReady = null)
    }

    fun fetchAndCacheToken(
        context: Context,
        forceSync: Boolean = false,
        onTokenReady: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        runCatching {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    val freshToken = task.result?.trim().orEmpty()
                    if (freshToken.isNotBlank()) {
                        saveLocalToken(appCtx, freshToken)
                        syncTokenToFirestoreIfNeeded(appCtx, freshToken, force = forceSync)
                        onTokenReady?.invoke(freshToken)
                        return@addOnCompleteListener
                    }
                } else {
                    Log.w(TAG, "Failed fetching FCM token, using cached fallback", task.exception)
                }
                val fallback = getCachedToken(appCtx)
                if (fallback.isNotBlank()) {
                    syncTokenToFirestoreIfNeeded(appCtx, fallback, force = forceSync)
                }
                onTokenReady?.invoke(fallback)
            }
        }.onFailure { err ->
            Log.w(TAG, "FirebaseMessaging.getInstance().token error", err)
            val fallback = getCachedToken(appCtx)
            onTokenReady?.invoke(fallback)
        }
    }

    fun syncTokenToFirestoreIfNeeded(
        context: Context,
        token: String = getCachedToken(context),
        force: Boolean = false
    ) {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) return
        saveLocalToken(context, cleanToken)

        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn || session.userId.isBlank()) return

        val collection = if (session.role == "driver") "drivers" else "passengers"
        val userKey = "${session.role}:${session.userId}"

        val p = prefs(appCtx)
        val lastSyncedToken = p.getString(KEY_LAST_SYNCED_TOKEN, "") ?: ""
        val lastSyncedUser = p.getString(KEY_LAST_SYNCED_USER_KEY, "") ?: ""
        if (!force && cleanToken == lastSyncedToken && userKey == lastSyncedUser) {
            return
        }

        syncExecutor.execute {
            runCatching {
                val url =
                    "$FIRESTORE_BASE/$collection/${session.userId}?updateMask.fieldPaths=fcmToken&updateMask.fieldPaths=lastFcmUpdate"
                val nowMs = System.currentTimeMillis()
                val jsonBody = JSONObject().apply {
                    put("fields", JSONObject().apply {
                        put("fcmToken", JSONObject().put("stringValue", cleanToken))
                        put("lastFcmUpdate", JSONObject().put("integerValue", nowMs.toString()))
                    })
                }.toString()

                var authToken = getValidAuthToken(appCtx, forceRefresh = false)
                var synced = false
                for (attempt in 0..1) {
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .patch(jsonBody.toRequestBody(JSON_MEDIA))
                    if (!authToken.isNullOrBlank()) {
                        reqBuilder.header("Authorization", "Bearer $authToken")
                    }
                    val code = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        resp.code
                    }
                    if (code in 200..299) {
                        synced = true
                        break
                    }
                    if (code == 401 && attempt == 0) {
                        SessionPrefs.clearCachedAuthToken(appCtx)
                        authToken = getValidAuthToken(appCtx, forceRefresh = true)
                    } else {
                        Log.w(TAG, "Firestore token PATCH returned HTTP $code for $collection/${session.userId}")
                        break
                    }
                }
                if (synced) {
                    p.edit()
                        .putString(KEY_LAST_SYNCED_TOKEN, cleanToken)
                        .putString(KEY_LAST_SYNCED_USER_KEY, userKey)
                        .putLong(KEY_LAST_SYNCED_AT_MS, nowMs)
                        .apply()
                    Log.d(TAG, "Synced FCM token to $collection/${session.userId} (zero-read write)")
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed syncing FCM token to Firestore", err)
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    fun clearSyncMarker(context: Context) {
        prefs(context).edit()
            .remove(KEY_LAST_SYNCED_TOKEN)
            .remove(KEY_LAST_SYNCED_USER_KEY)
            .commit()
    }

    private fun getValidAuthToken(context: Context, forceRefresh: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            SessionPrefs.getCachedAuthToken(context)?.let { (tok, exp) ->
                if (now < exp - 60_000L) return tok
            }
        }
        return runCatching {
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$FIREBASE_WEB_API_KEY"
            val req = Request.Builder()
                .url(url)
                .post("""{"returnSecureToken":true}""".toRequestBody(JSON_MEDIA))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                val idToken = json.optString("idToken")
                val expiresIn = json.optString("expiresIn").toLongOrNull() ?: 3600L
                if (idToken.isNotBlank()) {
                    SessionPrefs.setCachedAuthToken(context, idToken, now + expiresIn * 1000L)
                    idToken
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
