package com.rmpos.manager.data

import android.content.Context
import com.rmpos.manager.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ManagerSessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("rmpos_manager_session", Context.MODE_PRIVATE)

    private fun getOrCreateKey(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "RMPOS_MANAGER_TOKEN_KEY"
        if (!ks.containsAlias(alias)) {
            val gen = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )
            gen.init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    alias,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        }
        return (ks.getEntry(alias, null) as java.security.KeyStore.SecretKeyEntry).secretKey
    }

    private fun encryptToken(plain: String): String {
        if (plain.isBlank()) return ""
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = android.util.Base64.encodeToString(cipher.iv, android.util.Base64.NO_WRAP)
        val ct = android.util.Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
        return "enc_v1:$iv:$ct"
    }

    private fun decryptToken(stored: String?): String {
        if (stored.isNullOrBlank()) return ""
        if (!stored.startsWith("enc_v1:")) return stored
        val parts = stored.removePrefix("enc_v1:").split(":")
        if (parts.size != 2) return ""
        return runCatching {
            val iv = android.util.Base64.decode(parts[0], android.util.Base64.NO_WRAP)
            val ct = android.util.Base64.decode(parts[1], android.util.Base64.NO_WRAP)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, getOrCreateKey(), javax.crypto.spec.GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun load(): ManagerSession = ManagerSession(
        baseUrl = prefs.getString("base_url", "").orEmpty(),
        accessToken = decryptToken(prefs.getString("access_token", "")),
        refreshToken = decryptToken(prefs.getString("refresh_token", "")),
        email = prefs.getString("email", "").orEmpty(),
        fullName = prefs.getString("full_name", "").orEmpty(),
        role = prefs.getString("role", "").orEmpty()
    )

    fun save(session: ManagerSession) {
        prefs.edit()
            .putString("base_url", session.baseUrl.trim().trimEnd('/'))
            .putString("access_token", encryptToken(session.accessToken))
            .putString("refresh_token", encryptToken(session.refreshToken))
            .putString("email", session.email)
            .putString("full_name", session.fullName)
            .putString("role", session.role)
            .apply()
    }

    fun clearAuthKeepUrl() {
        val url = load().baseUrl
        prefs.edit().clear().putString("base_url", url).apply()
    }
}

class ManagerApiClient(private val sessionStore: ManagerSessionStore) {

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun validateUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        val lower = clean.lowercase()
        val isHttps = lower.startsWith("https://")
        val isLocalDebug = BuildConfig.DEBUG && (
            lower.startsWith("http://10.0.2.2") ||
                lower.startsWith("http://127.0.0.1") ||
                lower.startsWith("http://localhost")
            )
        require(isHttps || isLocalDebug) { "HTTPS URL is required." }
        return clean
    }

    private suspend fun requestJson(
        method: String,
        path: String,
        body: JSONObject? = null,
        baseUrlOverride: String? = null,
        retryOn401: Boolean = true
    ): JSONObject = withContext(Dispatchers.IO) {
        val session = sessionStore.load()
        val base = validateUrl(baseUrlOverride ?: session.baseUrl)
        val reqBuilder = Request.Builder().url("$base$path")
        if (session.accessToken.isNotBlank() && baseUrlOverride == null) {
            reqBuilder.header("Authorization", "Bearer ${session.accessToken}")
        }
        val reqBody = body?.toString()?.toRequestBody(jsonType)
        when (method) {
            "POST" -> reqBuilder.post(reqBody ?: "{}".toRequestBody(jsonType))
            "PATCH" -> reqBuilder.patch(reqBody ?: "{}".toRequestBody(jsonType))
            "PUT" -> reqBuilder.put(reqBody ?: "{}".toRequestBody(jsonType))
            else -> reqBuilder.get()
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            if (resp.code == 401 && retryOn401 && session.refreshToken.isNotBlank() && !path.contains("/auth/refresh")) {
                if (refreshSession(base, session.refreshToken)) {
                    return@withContext requestJson(method, path, body, null, false)
                }
            }
            if (!resp.isSuccessful || !json.optBoolean("ok", true)) {
                val msg = json.optString("message", json.optString("error", "HTTP ${resp.code}"))
                if (json.optBoolean("mfa_required", false)) {
                    throw MfaRequiredException(msg)
                }
                throw IllegalStateException(msg)
            }
            json
        }
    }

    private fun refreshSession(base: String, refreshToken: String): Boolean {
        val req = Request.Builder()
            .url("$base/api/v1/auth/refresh")
            .post(JSONObject().put("refresh_token", refreshToken).toString().toRequestBody(jsonType))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrDefault(JSONObject())
                if (resp.isSuccessful && json.optBoolean("ok", false)) {
                    val cur = sessionStore.load()
                    sessionStore.save(
                        cur.copy(
                            accessToken = json.optString("access_token", cur.accessToken),
                            refreshToken = json.optString("refresh_token", cur.refreshToken)
                        )
                    )
                    true
                } else {
                    false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?): ManagerSession {
        val cleanUrl = validateUrl(baseUrl)
        val payload = JSONObject().apply {
            put("email", email.trim())
            put("password", password)
            if (!mfaCode.isNullOrBlank()) put("mfa_code", mfaCode.trim())
            put("platform", "ANDROID_MANAGER")
            put("device_name", "RM.POS Manager Android")
        }
        val json = requestJson("POST", "/api/v1/auth/login", payload, cleanUrl, false)
        val user = json.optJSONObject("user") ?: JSONObject()
        val sess = ManagerSession(
            baseUrl = cleanUrl,
            accessToken = json.optString("access_token", ""),
            refreshToken = json.optString("refresh_token", ""),
            email = user.optString("email", email),
            fullName = user.optString("full_name", ""),
            role = user.optString("platform_role", "")
        )
        sessionStore.save(sess)
        return sess
    }

    suspend fun logout() {
        runCatching {
            val sess = sessionStore.load()
            if (sess.isLoggedIn && sess.refreshToken.isNotBlank()) {
                requestJson("POST", "/api/v1/auth/logout", JSONObject().put("refresh_token", sess.refreshToken), retryOn401 = false)
            }
        }
        sessionStore.clearAuthKeepUrl()
    }

    private fun queryString(merchantId: Long?, storeId: Long?, extra: Map<String, String> = emptyMap()): String {
        val params = mutableListOf<String>()
        if (merchantId != null) params.add("merchant_id=$merchantId")
        if (storeId != null) params.add("store_id=$storeId")
        extra.forEach { (k, v) -> if (v.isNotBlank()) params.add("$k=${URLEncoder.encode(v, "UTF-8")}") }
        return if (params.isEmpty()) "" else "?" + params.joinToString("&")
    }

    suspend fun fetchDashboard(merchantId: Long?, storeId: Long?): DashboardKpis {
        val json = requestJson("GET", "/api/v1/dashboard${queryString(merchantId, storeId)}")
        val k = json.optJSONObject("kpis") ?: JSONObject()
        val dailyArr = json.optJSONObject("charts")?.optJSONArray("daily_sales") ?: JSONArray()
        val daily = buildList {
            for (i in 0 until dailyArr.length()) {
                val r = dailyArr.optJSONObject(i) ?: continue
                add(r.optString("day", "") to r.optLong("total_cents", 0L))
            }
        }
        return DashboardKpis(
            todaySalesCents = k.optLong("today_sales_cents", 0L),
            totalSalesCents = k.optLong("total_sales_cents", 0L),
            totalPurchasesCents = k.optLong("total_purchases_cents", 0L),
            totalExpensesCents = k.optLong("total_expenses_cents", 0L),
            customerDebtsCents = k.optLong("customer_debts_cents", 0L),
            supplierDebtsCents = k.optLong("supplier_debts_cents", 0L),
            activeMerchants = k.optInt("active_merchants", 0),
            activeStores = k.optInt("active_stores", 0),
            lowStockProducts = k.optInt("low_stock_products", 0),
            dailySeries = daily
        )
    }

    suspend fun fetchMerchants(): List<MerchantItem> {
        val arr = requestJson("GET", "/api/v1/merchants").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    MerchantItem(
                        id = o.optLong("id"),
                        code = o.optString("code"),
                        businessName = o.optString("business_name"),
                        ownerEmail = o.optString("owner_email"),
                        planCode = o.optString("plan_code", "PRO"),
                        status = o.optString("status", "ACTIVE"),
                        storesCount = o.optInt("stores_count", 0),
                        devicesCount = o.optInt("devices_count", 0)
                    )
                )
            }
        }
    }

    suspend fun updateMerchantStatus(id: Long, status: String) {
        requestJson("PATCH", "/api/v1/merchants/$id/status", JSONObject().put("status", status))
    }

    suspend fun fetchStores(merchantId: Long?): List<StoreItem> {
        val arr = requestJson("GET", "/api/v1/stores${queryString(merchantId, null)}").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    StoreItem(
                        id = o.optLong("id"),
                        merchantId = o.optLong("merchant_id"),
                        merchantName = o.optString("merchant_name"),
                        code = o.optString("code"),
                        name = o.optString("name"),
                        currency = o.optString("currency", "MAD"),
                        status = o.optString("status", "ACTIVE"),
                        lastSyncAt = o.optString("last_sync_at", "—")
                    )
                )
            }
        }
    }

    suspend fun fetchSales(merchantId: Long?, storeId: Long?, search: String): List<SaleSummaryItem> {
        val arr = requestJson("GET", "/api/v1/sales${queryString(merchantId, storeId, mapOf("q" to search))}").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SaleSummaryItem(
                        id = o.optLong("id"),
                        invoiceNumber = o.optString("invoice_number"),
                        merchantName = o.optString("merchant_name"),
                        storeName = o.optString("store_name"),
                        customerName = o.optString("customer_name"),
                        cashierName = o.optString("cashier_name"),
                        totalAmountCents = o.optLong("total_amount_cents"),
                        paidAmountCents = o.optLong("paid_amount_cents"),
                        paymentMethod = o.optString("payment_method", "CASH"),
                        isVoided = o.optInt("is_voided", 0) == 1
                    )
                )
            }
        }
    }

    suspend fun fetchSaleLines(saleId: Long): List<SaleLineItem> {
        val arr = requestJson("GET", "/api/v1/sales/$saleId").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SaleLineItem(
                        productName = o.optString("product_name"),
                        quantity = o.optDouble("quantity", 0.0),
                        unitPriceCents = o.optLong("unit_price_cents"),
                        totalLinePriceCents = o.optLong("total_line_price_cents")
                    )
                )
            }
        }
    }

    suspend fun fetchPurchases(merchantId: Long?, storeId: Long?): List<PurchaseSummaryItem> {
        val arr = requestJson("GET", "/api/v1/purchases${queryString(merchantId, storeId)}").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    PurchaseSummaryItem(
                        id = o.optLong("id"),
                        invoiceNumber = o.optString("invoice_number"),
                        merchantName = o.optString("merchant_name"),
                        storeName = o.optString("store_name"),
                        supplierName = o.optString("supplier_name"),
                        totalAmountCents = o.optLong("total_amount_cents"),
                        paidAmountCents = o.optLong("paid_amount_cents"),
                        isVoided = o.optInt("is_voided", 0) == 1
                    )
                )
            }
        }
    }

    suspend fun fetchProducts(merchantId: Long?, storeId: Long?): List<ProductStockItem> {
        val arr = requestJson("GET", "/api/v1/products${queryString(merchantId, storeId)}").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    ProductStockItem(
                        id = o.optLong("id"),
                        barcode = o.optString("barcode"),
                        name = o.optString("name"),
                        storeName = o.optString("store_name"),
                        sellPriceCents = o.optLong("sell_price_cents"),
                        currentStock = o.optDouble("current_stock", 0.0),
                        minStock = o.optDouble("min_stock", 0.0)
                    )
                )
            }
        }
    }

    suspend fun fetchSubscriptions(): List<SubscriptionItem> {
        val arr = requestJson("GET", "/api/v1/subscriptions").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SubscriptionItem(
                        id = o.optLong("id"),
                        merchantName = o.optString("merchant_name"),
                        planCode = o.optString("plan_code"),
                        status = o.optString("status"),
                        maxStores = o.optInt("max_stores", 1),
                        maxDevices = o.optInt("max_devices", 1),
                        expiresAt = o.optString("expires_at")
                    )
                )
            }
        }
    }

    suspend fun renewSubscription(id: Long, extendDays: Int = 365) {
        requestJson(
            "PATCH",
            "/api/v1/subscriptions/$id",
            JSONObject().put("extend_days", extendDays).put("status", "ACTIVE")
        )
    }

    suspend fun fetchNotifications(merchantId: Long?): List<NotificationItem> {
        val arr = requestJson("GET", "/api/v1/notifications${queryString(merchantId, null)}").optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    NotificationItem(
                        id = o.optLong("id"),
                        category = o.optString("category"),
                        severity = o.optString("severity"),
                        title = o.optString("title"),
                        body = o.optString("body"),
                        createdAt = o.optString("created_at")
                    )
                )
            }
        }
    }
}

class MfaRequiredException(message: String) : IllegalStateException(message)
