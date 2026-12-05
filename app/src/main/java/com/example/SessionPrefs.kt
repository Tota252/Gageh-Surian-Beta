package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

data class BackgroundSession(
    val role: String = "",
    val userId: String = "",
    val userName: String = "",
    val isOnline: Boolean = false,
    val activeOrderId: String = "",
    val activeOrderStatus: String = "",
    val driverBalance: Long = -1L,
    val server: String = "27373"
) {
    val isLoggedIn: Boolean
        get() = (role.trim().lowercase() == "driver" || role.trim().lowercase() == "passenger") && userId.isNotBlank()

    val hasActiveTransaction: Boolean
        get() {
            if (activeOrderId.isBlank()) return false
            val st = activeOrderStatus.trim().lowercase()
            return st != "completed" && st != "cancelled" && st != "no_driver" && st != "ended"
        }

    val needsOngoingForegroundNotification: Boolean
        get() = when {
            !isLoggedIn -> false
            role.trim().lowercase() == "driver" -> isOnline || hasActiveTransaction
            role.trim().lowercase() == "passenger" -> hasActiveTransaction
            else -> false
        }
}

object SessionPrefs {
    private const val PREF_NAME = "gageh_bg_session"
    private const val LEDGER_PREF_NAME = "gageh_persistent_ledger"
    private const val KEY_ROLE = "role"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USER_NAME = "user_name"
    private const val KEY_IS_ONLINE = "is_online"
    private const val KEY_ACTIVE_ORDER_ID = "active_order_id"
    private const val KEY_ACTIVE_ORDER_STATUS = "active_order_status"
    private const val KEY_DRIVER_BALANCE = "driver_balance"
    private const val KEY_SERVER = "account_server"
    private const val KEY_FULL_APP_STATE_JSON = "full_app_state_snapshot_v2"
    private const val KEY_LAST_FG_EXIT_MS = "last_fg_exit_ms"
    private const val KEY_SEEN_KEYS = "seen_keys"
    private const val KEY_TOPUP_STATUSES = "topup_statuses"
    private const val KEY_DRIVER_BALANCE_PREFIX = "known_bal_"
    private const val KEY_ID_TOKEN = "cached_id_token"
    private const val KEY_ID_TOKEN_EXPIRES = "cached_id_token_expires"
    private const val MAX_SEEN_KEYS = 400

    @Volatile
    var isAppForeground: Boolean = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun ledgerPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(LEDGER_PREF_NAME, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref")
    fun saveSession(context: Context, session: BackgroundSession) {
        val currentServer = prefs(context).getString(KEY_SERVER, "27373") ?: "27373"
        val resolvedServer = session.server.trim().ifBlank { currentServer }.ifBlank { "27373" }
        prefs(context).edit()
            .putString(KEY_ROLE, session.role.trim())
            .putString(KEY_USER_ID, session.userId.trim())
            .putString(KEY_USER_NAME, session.userName.trim())
            .putBoolean(KEY_IS_ONLINE, session.isOnline)
            .putString(KEY_ACTIVE_ORDER_ID, session.activeOrderId.trim())
            .putString(KEY_ACTIVE_ORDER_STATUS, session.activeOrderStatus.trim())
            .putLong(KEY_DRIVER_BALANCE, session.driverBalance)
            .putString(KEY_SERVER, resolvedServer)
            .commit()
        if (session.role == "driver" && session.userId.isNotBlank() && session.driverBalance >= 0L) {
            if (getKnownDriverBalance(context, session.userId) < 0L) {
                setKnownDriverBalance(context, session.userId, session.driverBalance)
            }
        }
    }

    fun getSession(context: Context): BackgroundSession {
        val p = prefs(context)
        val role = p.getString(KEY_ROLE, "") ?: ""
        val userId = p.getString(KEY_USER_ID, "") ?: ""
        if (role.isNotBlank() && userId.isNotBlank()) {
            return BackgroundSession(
                role = role,
                userId = userId,
                userName = p.getString(KEY_USER_NAME, "") ?: "",
                isOnline = p.getBoolean(KEY_IS_ONLINE, false),
                activeOrderId = p.getString(KEY_ACTIVE_ORDER_ID, "") ?: "",
                activeOrderStatus = p.getString(KEY_ACTIVE_ORDER_STATUS, "") ?: "",
                driverBalance = p.getLong(KEY_DRIVER_BALANCE, -1L),
                server = (p.getString(KEY_SERVER, "27373") ?: "27373").ifBlank { "27373" }
            )
        }
        val snapshot = getFullAppStateSnapshot(context)
        if (snapshot.isNotBlank()) {
            runCatching {
                val json = JSONObject(snapshot)
                val r = json.optString("role")
                val userData = json.optJSONObject("userData")
                val uid = userData?.optString("id") ?: ""
                val uname = userData?.optString("name") ?: ""
                val online = userData?.optBoolean("isOnline", false) ?: false
                val activeId = json.optString("activeOrderId")
                val activeData = json.optJSONObject("activeOrderData")
                val activeStatus = activeData?.optString("status") ?: ""
                val bal = json.optLong("driverBalance", if (r.lowercase() == "driver") (userData?.optLong("balance", 0L) ?: 0L) else -1L)
                val srv = userData?.optString("server") ?: "27373"
                if (r.isNotBlank() && uid.isNotBlank()) {
                    return BackgroundSession(
                        role = r,
                        userId = uid,
                        userName = uname,
                        isOnline = online,
                        activeOrderId = activeId,
                        activeOrderStatus = activeStatus,
                        driverBalance = bal,
                        server = srv.ifBlank { "27373" }
                    )
                }
            }
        }
        return BackgroundSession(
            role = role,
            userId = userId,
            userName = p.getString(KEY_USER_NAME, "") ?: "",
            isOnline = p.getBoolean(KEY_IS_ONLINE, false),
            activeOrderId = p.getString(KEY_ACTIVE_ORDER_ID, "") ?: "",
            activeOrderStatus = p.getString(KEY_ACTIVE_ORDER_STATUS, "") ?: "",
            driverBalance = p.getLong(KEY_DRIVER_BALANCE, -1L),
            server = (p.getString(KEY_SERVER, "27373") ?: "27373").ifBlank { "27373" }
        )
    }

    @SuppressLint("ApplySharedPref")
    fun updateAccountServer(context: Context, server: String) {
        val clean = server.trim().ifBlank { "27373" }
        prefs(context).edit().putString(KEY_SERVER, clean).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun saveFullAppStateSnapshot(context: Context, json: String) {
        if (json.isBlank()) return
        ledgerPrefs(context).edit().putString(KEY_FULL_APP_STATE_JSON, json).commit()
    }

    fun getFullAppStateSnapshot(context: Context): String =
        ledgerPrefs(context).getString(KEY_FULL_APP_STATE_JSON, "") ?: ""

    fun getKnownDriverBalance(context: Context, driverId: String): Long {
        if (driverId.isBlank()) return -1L
        return ledgerPrefs(context).getLong("$KEY_DRIVER_BALANCE_PREFIX$driverId", -1L)
    }

    @SuppressLint("ApplySharedPref")
    fun setKnownDriverBalance(context: Context, driverId: String, balance: Long) {
        if (driverId.isBlank() || balance < 0L) return
        ledgerPrefs(context).edit().putLong("$KEY_DRIVER_BALANCE_PREFIX$driverId", balance).commit()
        prefs(context).edit().putLong(KEY_DRIVER_BALANCE, balance).commit()
    }

    fun updateTrackedBalance(context: Context, driverId: String, balance: Long) {
        setKnownDriverBalance(context, driverId, balance)
    }

    @SuppressLint("ApplySharedPref")
    fun updateTrackedOnline(context: Context, isOnline: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_ONLINE, isOnline).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun updateTrackedOrder(context: Context, orderId: String, status: String) {
        prefs(context).edit()
            .putString(KEY_ACTIVE_ORDER_ID, orderId.trim())
            .putString(KEY_ACTIVE_ORDER_STATUS, status.trim())
            .commit()
    }

    @SuppressLint("ApplySharedPref")
    fun clearSession(context: Context) {
        prefs(context).edit().clear().commit()
        ledgerPrefs(context).edit().remove(KEY_FULL_APP_STATE_JSON).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun markForegroundExit(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_FG_EXIT_MS, System.currentTimeMillis()).commit()
    }

    fun getLastForegroundExitMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_FG_EXIT_MS, 0L)

    fun getCachedAuthToken(context: Context): Pair<String, Long>? {
        val p = ledgerPrefs(context)
        val token = p.getString(KEY_ID_TOKEN, null) ?: return null
        val expires = p.getLong(KEY_ID_TOKEN_EXPIRES, 0L)
        if (token.isBlank() || expires <= 0L) return null
        return token to expires
    }

    fun setCachedAuthToken(context: Context, token: String, expiresAtMs: Long) {
        ledgerPrefs(context).edit()
            .putString(KEY_ID_TOKEN, token)
            .putLong(KEY_ID_TOKEN_EXPIRES, expiresAtMs)
            .apply()
    }

    fun clearCachedAuthToken(context: Context) {
        ledgerPrefs(context).edit()
            .remove(KEY_ID_TOKEN)
            .remove(KEY_ID_TOKEN_EXPIRES)
            .apply()
    }

    @Synchronized
    fun hasSeenEvent(context: Context, key: String): Boolean {
        if (key.isBlank()) return true
        val set = ledgerPrefs(context).getStringSet(KEY_SEEN_KEYS, emptySet()) ?: emptySet()
        return set.contains(key)
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun markEventSeen(context: Context, key: String): Boolean {
        if (key.isBlank()) return false
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_SEEN_KEYS, emptySet()) ?: emptySet()).toMutableList()
        if (current.contains(key)) return false
        current.add(key)
        while (current.size > MAX_SEEN_KEYS) {
            current.removeAt(0)
        }
        p.edit().putStringSet(KEY_SEEN_KEYS, current.toSet()).commit()
        return true
    }

    @Synchronized
    fun getTopupStatus(context: Context, trxId: String): String? {
        val raw = ledgerPrefs(context).getString(KEY_TOPUP_STATUSES, null) ?: return null
        return raw.split(";").firstOrNull { it.startsWith("$trxId=") }?.substringAfter('=')
    }

    @Synchronized
    fun setTopupStatus(context: Context, trxId: String, status: String) {
        val p = ledgerPrefs(context)
        val raw = p.getString(KEY_TOPUP_STATUSES, "") ?: ""
        val map = LinkedHashMap<String, String>()
        raw.split(";").filter { it.contains("=") }.forEach { entry ->
            val idx = entry.indexOf('=')
            map[entry.substring(0, idx)] = entry.substring(idx + 1)
        }
        map[trxId] = status
        while (map.size > 50) {
            val firstKey = map.keys.firstOrNull() ?: break
            map.remove(firstKey)
        }
        val serialized = map.entries.joinToString(";") { "${it.key}=${it.value}" }
        p.edit().putString(KEY_TOPUP_STATUSES, serialized).apply()
    }
}
