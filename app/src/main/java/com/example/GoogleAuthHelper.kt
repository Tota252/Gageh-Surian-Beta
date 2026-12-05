package com.example

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object GoogleAuthHelper {
    private const val TAG = "GagehGoogleAuth"

    fun signIn(
        activity: Activity,
        scope: CoroutineScope,
        onResultJson: (String) -> Unit
    ) {
        val appCtx = activity.applicationContext
        if (!FcmTokenManager.ensureFirebaseInitialized(appCtx)) {
            onResultJson(errorJson(cancelled = false, message = "Firebase belum siap di perangkat ini."))
            return
        }

        val clientId = runCatching {
            activity.getString(R.string.default_web_client_id).trim()
        }.getOrDefault("")
        if (clientId.isBlank()) {
            onResultJson(
                errorJson(
                    cancelled = false,
                    message = "Konfigurasi Google Sign-In (default_web_client_id) belum tersedia."
                )
            )
            return
        }

        val credentialManager = CredentialManager.create(activity)
        val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInOption)
            .build()

        scope.launch {
            try {
                val response = credentialManager.getCredential(activity, request)
                val credential = response.credential
                if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
                    val idToken = googleCred.idToken
                    val firebaseCredential = GoogleAuthProvider.getCredential(idToken, null)
                    val authUser = signInFirebaseCredential(firebaseCredential)
                    val email = (authUser?.email ?: googleCred.id).trim().lowercase()
                    val displayName = (authUser?.displayName ?: googleCred.displayName ?: "").trim()
                    val photoUrl = (authUser?.photoUrl?.toString() ?: googleCred.profilePictureUri?.toString() ?: "").trim()
                    val uid = authUser?.uid?.trim().orEmpty()

                    val json = JSONObject().apply {
                        put("ok", uid.isNotBlank() && email.isNotBlank())
                        put("cancelled", false)
                        put("uid", uid)
                        put("email", email)
                        put("displayName", displayName)
                        put("photoUrl", photoUrl)
                    }.toString()
                    onResultJson(json)
                } else {
                    onResultJson(errorJson(cancelled = false, message = "Tipe kredensial Google tidak dikenali."))
                }
            } catch (e: GetCredentialCancellationException) {
                Log.w(TAG, "Google Sign-In cancelled or dismissed: ${e.message}", e)
                onResultJson(errorJson(cancelled = true, message = "Login Google dibatalkan."))
            } catch (e: NoCredentialException) {
                Log.w(TAG, "No Google credential available: ${e.message}", e)
                onResultJson(
                    errorJson(
                        cancelled = false,
                        message = "Tidak ada Akun Google aktif di HP ini. Tambahkan akun Google di Pengaturan HP terlebih dahulu."
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Google Sign-In failed", e)
                onResultJson(
                    errorJson(
                        cancelled = false,
                        message = e.localizedMessage ?: "Gagal login menggunakan Akun Google."
                    )
                )
            }
        }
    }

    fun signOut(context: Context, scope: CoroutineScope) {
        val appCtx = context.applicationContext
        val credentialManager = CredentialManager.create(appCtx)
        scope.launch {
            withContext(NonCancellable) {
                runCatching {
                    credentialManager.clearCredentialState(ClearCredentialStateRequest())
                }.onFailure { err ->
                    Log.w(TAG, "Failed to clear credential state: ${err.message}")
                }
                runCatching {
                    if (FcmTokenManager.ensureFirebaseInitialized(appCtx)) {
                        Firebase.auth.signOut()
                    }
                }
            }
        }
    }

    private suspend fun signInFirebaseCredential(
        credential: com.google.firebase.auth.AuthCredential
    ) = suspendCancellableCoroutine { cont ->
        Firebase.auth.signInWithCredential(credential)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.user)
            }
            .addOnFailureListener { err ->
                if (cont.isActive) cont.resumeWithException(err)
            }
    }

    private fun errorJson(cancelled: Boolean, message: String): String =
        JSONObject().apply {
            put("ok", false)
            put("cancelled", cancelled)
            put("error", message)
        }.toString()
}
