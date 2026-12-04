package com.example

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class FcmWorkerPushResult(
    val success: Boolean,
    val httpCode: Int = 0,
    val responseBody: String = "",
    val errorMessage: String = ""
)

object FcmWorkerClient {
    private const val TAG = "GagehFcmWorker"
    const val WORKER_ENDPOINT = "https://gageh-fcm-notif.totarahman2204.workers.dev"
    private const val HEADER_SECRET = "X-FCM-Secret"
    private const val PLACEHOLDER_SECRET = "your_fcm_worker_secret_here"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val workerExecutor = Executors.newCachedThreadPool()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isSecretConfigured(): Boolean {
        val secret = BuildConfig.FCM_WORKER_SECRET.trim()
        return secret.isNotBlank() && secret != PLACEHOLDER_SECRET
    }

    fun sendPushNotificationSync(
        targetToken: String,
        title: String,
        body: String,
        type: String
    ): FcmWorkerPushResult {
        val cleanToken = targetToken.trim()
        if (cleanToken.isBlank()) {
            return FcmWorkerPushResult(
                success = false,
                errorMessage = "Token FCM tujuan kosong"
            )
        }
        val secret = BuildConfig.FCM_WORKER_SECRET.trim()
        if (secret.isBlank() || secret == PLACEHOLDER_SECRET) {
            Log.e(TAG, "FCM_WORKER_SECRET is missing or still set to placeholder")
            return FcmWorkerPushResult(
                success = false,
                errorMessage = "Secret FCM_WORKER_SECRET belum diatur di panel Secrets AI Studio"
            )
        }

        val payloadJson = JSONObject().apply {
            put("token", cleanToken)
            put("title", title.ifBlank { "Gageh Surian" })
            put("body", body.ifBlank { "Ada pemberitahuan baru dari Gageh Surian." })
            put("type", type.ifBlank { "info" })
        }.toString()

        return try {
            val request = Request.Builder()
                .url(WORKER_ENDPOINT)
                .header("Content-Type", "application/json")
                .header(HEADER_SECRET, secret)
                .post(payloadJson.toRequestBody(JSON_MEDIA))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val respText = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                if (response.isSuccessful) {
                    Log.d(TAG, "FCM push sent via Worker (type=$type, code=${response.code})")
                    FcmWorkerPushResult(
                        success = true,
                        httpCode = response.code,
                        responseBody = respText
                    )
                } else {
                    Log.w(TAG, "Worker rejected FCM push (type=$type, code=${response.code}): $respText")
                    FcmWorkerPushResult(
                        success = false,
                        httpCode = response.code,
                        responseBody = respText,
                        errorMessage = "HTTP ${response.code}"
                    )
                }
            }
        } catch (err: Exception) {
            Log.e(TAG, "Failed calling Cloudflare FCM Worker", err)
            FcmWorkerPushResult(
                success = false,
                errorMessage = err.message ?: "Network error"
            )
        }
    }

    fun sendPushNotificationAsync(
        targetToken: String,
        title: String,
        body: String,
        type: String,
        onComplete: ((FcmWorkerPushResult) -> Unit)? = null
    ) {
        workerExecutor.execute {
            val result = sendPushNotificationSync(
                targetToken = targetToken,
                title = title,
                body = body,
                type = type
            )
            onComplete?.invoke(result)
        }
    }
}
