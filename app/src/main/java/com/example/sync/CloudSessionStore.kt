package com.example.sync

import android.content.Context
import android.content.SharedPreferences
import com.example.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

data class CloudStoreMembership(
    val storeId: String,
    val storeCode: String,
    val storeName: String,
    val roleCode: String
)

data class CloudMerchantMembership(
    val merchantId: String,
    val merchantCode: String,
    val merchantName: String,
    val roleCode: String,
    val stores: List<CloudStoreMembership>
)

data class CloudSession(
    val serverUrl: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val userEmail: String = "",
    val userFullName: String = "",
    val platformRole: String = "",
    val activeMerchantId: String = "",
    val activeMerchantName: String = "",
    val activeStoreId: String = "",
    val activeStoreName: String = "",
    val memberships: List<CloudMerchantMembership> = emptyList(),
    val autoSyncEnabled: Boolean = true,
    val lastSyncAt: Long = 0L,
    val lastMigrationCompletedAt: Long = 0L,
    val isAccountSuspended: Boolean = false
) {
    val isAuthenticated: Boolean
        get() = serverUrl.isNotBlank() && accessToken.isNotBlank() && activeMerchantId.isNotBlank() && activeStoreId.isNotBlank()

    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && activeMerchantId.isNotBlank() && activeStoreId.isNotBlank()
}

/**
 * Persists RM.POS Cloud SaaS authentication & active tenant/store binding separately
 * from local PIN authentication and SQLCipher encryption keys.
 *
 * SECURITY (Phase 3): Access & Refresh JWT tokens are encrypted via [SecureTokenCipher]
 * (Android Keystore AES-256-GCM) before being persisted to SharedPreferences.
 */
class CloudSessionStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): CloudSession {
        val defaultUrl = BuildConfig.CLOUD_API_BASE_URL.trim()
        val savedUrl = prefs.getString(KEY_SERVER_URL, null)?.trim().orEmpty()
        val memberships = parseMemberships(prefs.getString(KEY_MEMBERSHIPS_JSON, null))

        val rawAccess = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val rawRefresh = prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        val accessToken = com.example.security.SecureTokenCipher.decrypt(appContext, rawAccess)
        val refreshToken = com.example.security.SecureTokenCipher.decrypt(appContext, rawRefresh)

        // Transparently upgrade any legacy plaintext tokens to AES-256-GCM ciphertext
        if ((rawAccess.isNotBlank() && !com.example.security.SecureTokenCipher.isEncryptedFormat(rawAccess)) ||
            (rawRefresh.isNotBlank() && !com.example.security.SecureTokenCipher.isEncryptedFormat(rawRefresh))
        ) {
            updateTokens(accessToken, refreshToken)
        }

        return CloudSession(
            serverUrl = savedUrl.ifBlank { defaultUrl },
            accessToken = accessToken,
            refreshToken = refreshToken,
            userEmail = prefs.getString(KEY_USER_EMAIL, "").orEmpty(),
            userFullName = prefs.getString(KEY_USER_FULL_NAME, "").orEmpty(),
            platformRole = prefs.getString(KEY_PLATFORM_ROLE, "").orEmpty(),
            activeMerchantId = prefs.getString(KEY_MERCHANT_ID, "").orEmpty(),
            activeMerchantName = prefs.getString(KEY_MERCHANT_NAME, "").orEmpty(),
            activeStoreId = prefs.getString(KEY_STORE_ID, "").orEmpty(),
            activeStoreName = prefs.getString(KEY_STORE_NAME, "").orEmpty(),
            memberships = memberships,
            autoSyncEnabled = prefs.getBoolean(KEY_AUTO_SYNC, true),
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L),
            lastMigrationCompletedAt = prefs.getLong(KEY_LAST_MIGRATION_AT, 0L),
            isAccountSuspended = prefs.getBoolean(KEY_ACCOUNT_SUSPENDED, false)
        )
    }

    fun saveSession(session: CloudSession) {
        val encAccess = com.example.security.SecureTokenCipher.encrypt(appContext, session.accessToken)
        val encRefresh = com.example.security.SecureTokenCipher.encrypt(appContext, session.refreshToken)
        prefs.edit()
            .putString(KEY_SERVER_URL, normalizeBaseUrl(session.serverUrl))
            .putString(KEY_ACCESS_TOKEN, encAccess)
            .putString(KEY_REFRESH_TOKEN, encRefresh)
            .putString(KEY_USER_EMAIL, session.userEmail)
            .putString(KEY_USER_FULL_NAME, session.userFullName)
            .putString(KEY_PLATFORM_ROLE, session.platformRole)
            .putString(KEY_MERCHANT_ID, session.activeMerchantId)
            .putString(KEY_MERCHANT_NAME, session.activeMerchantName)
            .putString(KEY_STORE_ID, session.activeStoreId)
            .putString(KEY_STORE_NAME, session.activeStoreName)
            .putString(KEY_MEMBERSHIPS_JSON, encodeMemberships(session.memberships))
            .putBoolean(KEY_AUTO_SYNC, session.autoSyncEnabled)
            .putLong(KEY_LAST_SYNC_AT, session.lastSyncAt)
            .putLong(KEY_LAST_MIGRATION_AT, session.lastMigrationCompletedAt)
            .putBoolean(KEY_ACCOUNT_SUSPENDED, session.isAccountSuspended)
            .apply()
    }

    fun updateTokens(accessToken: String, refreshToken: String) {
        val encAccess = com.example.security.SecureTokenCipher.encrypt(appContext, accessToken)
        val encRefresh = com.example.security.SecureTokenCipher.encrypt(appContext, refreshToken)
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, encAccess)
            .putString(KEY_REFRESH_TOKEN, encRefresh)
            .putBoolean(KEY_ACCOUNT_SUSPENDED, false)
            .apply()
    }

    fun updateActiveStore(merchantId: String, merchantName: String, storeId: String, storeName: String) {
        prefs.edit()
            .putString(KEY_MERCHANT_ID, merchantId)
            .putString(KEY_MERCHANT_NAME, merchantName)
            .putString(KEY_STORE_ID, storeId)
            .putString(KEY_STORE_NAME, storeName)
            .apply()
    }

    fun updateLastSyncAt(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_SYNC_AT, timestampMs).apply()
    }

    fun updateLastMigrationCompletedAt(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_MIGRATION_AT, timestampMs).apply()
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun markAccountSuspended(suspended: Boolean) {
        prefs.edit().putBoolean(KEY_ACCOUNT_SUSPENDED, suspended).apply()
    }

    fun clearAuthKeepServerUrl() {
        val currentUrl = load().serverUrl
        prefs.edit()
            .clear()
            .putString(KEY_SERVER_URL, currentUrl)
            .putBoolean(KEY_AUTO_SYNC, true)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "rmpos_cloud_session_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_USER_FULL_NAME = "user_full_name"
        private const val KEY_PLATFORM_ROLE = "platform_role"
        private const val KEY_MERCHANT_ID = "active_merchant_id"
        private const val KEY_MERCHANT_NAME = "active_merchant_name"
        private const val KEY_STORE_ID = "active_store_id"
        private const val KEY_STORE_NAME = "active_store_name"
        private const val KEY_MEMBERSHIPS_JSON = "memberships_json"
        private const val KEY_AUTO_SYNC = "auto_sync_enabled"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_MIGRATION_AT = "last_migration_at"
        private const val KEY_ACCOUNT_SUSPENDED = "account_suspended"

        fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return trimmed
        }

        private fun encodeMemberships(memberships: List<CloudMerchantMembership>): String {
            val arr = JSONArray()
            memberships.forEach { m ->
                val obj = JSONObject()
                obj.put("merchant_id", m.merchantId)
                obj.put("merchant_code", m.merchantCode)
                obj.put("merchant_name", m.merchantName)
                obj.put("role_code", m.roleCode)
                val storesArr = JSONArray()
                m.stores.forEach { s ->
                    val so = JSONObject()
                    so.put("id", s.storeId)
                    so.put("code", s.storeCode)
                    so.put("name", s.storeName)
                    so.put("role_code", s.roleCode)
                    storesArr.put(so)
                }
                obj.put("stores", storesArr)
                arr.put(obj)
            }
            return arr.toString()
        }

        fun parseMemberships(rawJson: String?): List<CloudMerchantMembership> {
            if (rawJson.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(rawJson)
                buildList {
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val storesArr = m.optJSONArray("stores") ?: JSONArray()
                        val stores = buildList {
                            for (j in 0 until storesArr.length()) {
                                val s = storesArr.optJSONObject(j) ?: continue
                                add(
                                    CloudStoreMembership(
                                        storeId = s.opt("id")?.toString().orEmpty(),
                                        storeCode = s.optString("code", ""),
                                        storeName = s.optString("name", ""),
                                        roleCode = s.optString("role_code", m.optString("role_code", ""))
                                    )
                                )
                            }
                        }
                        add(
                            CloudMerchantMembership(
                                merchantId = m.opt("merchant_id")?.toString().orEmpty(),
                                merchantCode = m.optString("merchant_code", ""),
                                merchantName = m.optString("merchant_name", ""),
                                roleCode = m.optString("role_code", ""),
                                stores = stores
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}
