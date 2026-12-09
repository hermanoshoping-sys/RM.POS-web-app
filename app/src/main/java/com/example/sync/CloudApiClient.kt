package com.example.sync

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CloudLoginResponse(
    val ok: Boolean,
    val mfaRequired: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val accessToken: String = "",
    val refreshToken: String = "",
    val userEmail: String = "",
    val userFullName: String = "",
    val platformRole: String = "",
    val activeMerchantId: String = "",
    val activeStoreId: String = "",
    val memberships: List<CloudMerchantMembership> = emptyList()
)

data class CloudPushItemResult(
    val operationUuid: String,
    val idempotencyKey: String,
    val status: String, // APPLIED, DUPLICATE_IGNORED, CONFLICT, REJECTED
    val serverSequence: Long = 0L,
    val conflictCode: String? = null,
    val conflictReason: String? = null,
    val serverPayloadJson: String? = null
)

data class CloudPushResponse(
    val ok: Boolean,
    val httpCode: Int = 200,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val serverTimeMs: Long = 0L,
    val latestSequence: Long = 0L,
    val results: List<CloudPushItemResult> = emptyList()
)

data class CloudPullResponse(
    val ok: Boolean,
    val httpCode: Int = 200,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val nextCursor: Long = 0L,
    val hasMore: Boolean = false,
    val deltasJson: JSONObject = JSONObject()
)

data class CloudMigrationSummaryResponse(
    val ok: Boolean,
    val counts: Map<String, Int> = emptyMap(),
    val activeSalesCents: Long = 0L,
    val paidSalesCents: Long = 0L,
    val activePurchasesCents: Long = 0L,
    val paidPurchasesCents: Long = 0L,
    val expensesCents: Long = 0L,
    val customerDebtsCents: Long = 0L,
    val supplierDebtsCents: Long = 0L,
    val netCashFlowCents: Long = 0L,
    val totalStockUnits: Double = 0.0,
    val errorMessage: String? = null
)

/**
 * Transport contract allowing deterministic offline/JVM unit testing without a live socket.
 */
interface CloudSyncTransport {
    suspend fun login(
        baseUrl: String,
        email: String,
        password: String,
        mfaCode: String?,
        deviceId: String,
        deviceName: String,
        appVersion: String
    ): CloudLoginResponse

    suspend fun pushBatch(
        session: CloudSession,
        deviceId: String,
        operations: List<SyncOutboxEntity>
    ): CloudPushResponse

    suspend fun pullDeltas(
        session: CloudSession,
        deviceId: String,
        sinceSequence: Long,
        limit: Int = 200
    ): CloudPullResponse

    suspend fun fetchMigrationSummary(session: CloudSession): CloudMigrationSummaryResponse

    suspend fun fetchReconciliation(session: CloudSession): CloudMigrationSummaryResponse =
        fetchMigrationSummary(session)

    suspend fun logout(session: CloudSession)
}

internal interface RmPosCloudRetrofitApi {
    @POST("api/v1/auth/login")
    suspend fun login(@Body body: okhttp3.RequestBody): Response<ResponseBody>

    @POST("api/v1/auth/refresh")
    suspend fun refresh(@Body body: okhttp3.RequestBody): Response<ResponseBody>

    @POST("api/v1/auth/logout")
    suspend fun logout(
        @Header("Authorization") bearer: String,
        @Body body: okhttp3.RequestBody
    ): Response<ResponseBody>

    @POST("api/v1/sync/push")
    suspend fun push(
        @Header("Authorization") bearer: String,
        @Body body: okhttp3.RequestBody
    ): Response<ResponseBody>

    @GET("api/v1/sync/pull")
    suspend fun pull(
        @Header("Authorization") bearer: String,
        @Query("merchant_id") merchantId: String,
        @Query("store_id") storeId: String,
        @Query("since") since: Long,
        @Query("limit") limit: Int,
        @Query("device_id") deviceId: String
    ): Response<ResponseBody>

    @GET("api/v1/sync/migration-summary")
    suspend fun migrationSummary(
        @Header("Authorization") bearer: String,
        @Query("merchant_id") merchantId: String,
        @Query("store_id") storeId: String
    ): Response<ResponseBody>

    @GET("api/v1/sync/reconcile")
    suspend fun reconcile(
        @Header("Authorization") bearer: String,
        @Query("merchant_id") merchantId: String,
        @Query("store_id") storeId: String
    ): Response<ResponseBody>
}

/**
 * Production Retrofit + OkHttp client for RM.POS Cloud SaaS Backend.
 * Enforces HTTPS (with localhost allowed only in debug builds) and automatic refresh token rotation on 401.
 */
class RetrofitCloudSyncTransport(
    private val sessionStore: CloudSessionStore
) : CloudSyncTransport {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun buildApi(baseUrl: String): RmPosCloudRetrofitApi {
        val clean = CloudSessionStore.normalizeBaseUrl(baseUrl)
        validateBaseUrl(clean)
        val normalizedWithSlash = "$clean/"
        return Retrofit.Builder()
            .baseUrl(normalizedWithSlash)
            .client(okHttpClient)
            .build()
            .create(RmPosCloudRetrofitApi::class.java)
    }

    private fun validateBaseUrl(url: String) {
        val lower = url.lowercase()
        val isHttps = lower.startsWith("https://")
        val isDebugLocal = BuildConfig.DEBUG && (
            lower.startsWith("http://10.0.2.2") ||
                lower.startsWith("http://127.0.0.1") ||
                lower.startsWith("http://localhost")
            )
        if (!isHttps && !isDebugLocal) {
            throw IllegalArgumentException("HTTPS is required for Cloud Sync API URL.")
        }
    }

    override suspend fun login(
        baseUrl: String,
        email: String,
        password: String,
        mfaCode: String?,
        deviceId: String,
        deviceName: String,
        appVersion: String
    ): CloudLoginResponse = withContext(Dispatchers.IO) {
        try {
            val api = buildApi(baseUrl)
            val bodyJson = JSONObject().apply {
                put("email", email.trim())
                put("password", password)
                if (!mfaCode.isNullOrBlank()) put("mfa_code", mfaCode.trim())
                put("device_id", deviceId)
                put("device_name", deviceName)
                put("platform", "ANDROID_POS")
                put("app_version", appVersion)
            }
            val resp = api.login(bodyJson.toString().toRequestBody(jsonMediaType))
            val raw = resp.body()?.string() ?: resp.errorBody()?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                return@withContext CloudLoginResponse(
                    ok = false,
                    mfaRequired = json.optBoolean("mfa_required", false),
                    errorCode = json.optString("error", "HTTP_${resp.code()}"),
                    errorMessage = json.optString("message", "Authentication failed (${resp.code()})")
                )
            }
            val userObj = json.optJSONObject("user") ?: JSONObject()
            val membershipsArr = json.optJSONArray("memberships")
            CloudLoginResponse(
                ok = true,
                accessToken = json.optString("access_token", ""),
                refreshToken = json.optString("refresh_token", ""),
                userEmail = userObj.optString("email", email),
                userFullName = userObj.optString("full_name", ""),
                platformRole = userObj.optString("platform_role", ""),
                activeMerchantId = json.opt("active_merchant_id")?.toString().orEmpty(),
                activeStoreId = json.opt("active_store_id")?.toString().orEmpty(),
                memberships = CloudSessionStore.parseMemberships(membershipsArr?.toString())
            )
        } catch (t: Throwable) {
            CloudLoginResponse(ok = false, errorCode = "NETWORK_ERROR", errorMessage = t.message ?: "Network error")
        }
    }

    override suspend fun pushBatch(
        session: CloudSession,
        deviceId: String,
        operations: List<SyncOutboxEntity>
    ): CloudPushResponse = withContext(Dispatchers.IO) {
        val activeSession = session
        try {
            val api = buildApi(activeSession.serverUrl)
            val opsArray = JSONArray()
            operations.forEach { op ->
                val payloadObj = runCatching { JSONObject(op.payloadJson) }.getOrDefault(JSONObject())
                opsArray.put(
                    JSONObject().apply {
                        put("operation_uuid", op.operationUuid)
                        put("idempotency_key", op.idempotencyKey)
                        put("entity_type", op.entityType)
                        put("entity_uuid", op.entityUuid)
                        put("action", op.action)
                        put("payload", payloadObj)
                    }
                )
            }
            val bodyStr = JSONObject().apply {
                put("merchant_id", activeSession.activeMerchantId.toLongOrNull() ?: activeSession.activeMerchantId)
                put("store_id", activeSession.activeStoreId.toLongOrNull() ?: activeSession.activeStoreId)
                put("device_id", deviceId)
                put("operations", opsArray)
            }.toString()

            var resp = api.push("Bearer ${activeSession.accessToken}", bodyStr.toRequestBody(jsonMediaType))
            if (resp.code() == 401 && refreshTokens(api, activeSession)) {
                val refreshed = sessionStore.load()
                resp = api.push("Bearer ${refreshed.accessToken}", bodyStr.toRequestBody(jsonMediaType))
            }

            val raw = resp.body()?.string() ?: resp.errorBody()?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                return@withContext CloudPushResponse(
                    ok = false,
                    httpCode = resp.code(),
                    errorCode = json.optString("error", "HTTP_${resp.code()}"),
                    errorMessage = json.optString("message", "Push failed (${resp.code()})")
                )
            }

            val resultsArr = json.optJSONArray("results") ?: JSONArray()
            val parsedResults = buildList {
                for (i in 0 until resultsArr.length()) {
                    val item = resultsArr.optJSONObject(i) ?: continue
                    val conflictObj = item.optJSONObject("conflict")
                    add(
                        CloudPushItemResult(
                            operationUuid = item.optString("operation_uuid", ""),
                            idempotencyKey = item.optString("idempotency_key", ""),
                            status = item.optString("status", "REJECTED"),
                            serverSequence = item.optLong("server_sequence", 0L),
                            conflictCode = conflictObj?.optString("reason", "SYNC_CONFLICT"),
                            conflictReason = conflictObj?.toString(),
                            serverPayloadJson = conflictObj?.toString()
                        )
                    )
                }
            }
            CloudPushResponse(
                ok = true,
                httpCode = resp.code(),
                serverTimeMs = json.optLong("server_time_ms", System.currentTimeMillis()),
                latestSequence = json.optLong("latest_sequence", 0L),
                results = parsedResults
            )
        } catch (t: Throwable) {
            CloudPushResponse(ok = false, httpCode = 0, errorCode = "NETWORK_ERROR", errorMessage = t.message ?: "Network error")
        }
    }

    override suspend fun pullDeltas(
        session: CloudSession,
        deviceId: String,
        sinceSequence: Long,
        limit: Int
    ): CloudPullResponse = withContext(Dispatchers.IO) {
        try {
            val api = buildApi(session.serverUrl)
            var resp = api.pull("Bearer ${session.accessToken}", session.activeMerchantId, session.activeStoreId, sinceSequence, limit, deviceId)
            if (resp.code() == 401 && refreshTokens(api, session)) {
                val refreshed = sessionStore.load()
                resp = api.pull("Bearer ${refreshed.accessToken}", refreshed.activeMerchantId, refreshed.activeStoreId, sinceSequence, limit, deviceId)
            }
            val raw = resp.body()?.string() ?: resp.errorBody()?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                return@withContext CloudPullResponse(
                    ok = false,
                    httpCode = resp.code(),
                    errorCode = json.optString("error", "HTTP_${resp.code()}"),
                    errorMessage = json.optString("message", "Pull failed (${resp.code()})")
                )
            }
            CloudPullResponse(
                ok = true,
                httpCode = resp.code(),
                nextCursor = json.optLong("next_cursor", sinceSequence),
                hasMore = json.optBoolean("has_more", false),
                deltasJson = json.optJSONObject("deltas") ?: JSONObject()
            )
        } catch (t: Throwable) {
            CloudPullResponse(ok = false, httpCode = 0, errorCode = "NETWORK_ERROR", errorMessage = t.message ?: "Network error")
        }
    }

    private fun parseFinancialSummaryResponse(resp: Response<ResponseBody>): CloudMigrationSummaryResponse {
        val raw = resp.body()?.string() ?: resp.errorBody()?.string().orEmpty()
        val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
            return CloudMigrationSummaryResponse(
                ok = false,
                errorMessage = json.optString("message", "Verification failed (${resp.code()})")
            )
        }
        val countsObj = json.optJSONObject("counts") ?: JSONObject()
        val counts = mutableMapOf<String, Int>()
        val keys = countsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            counts[k] = countsObj.optInt(k, 0)
        }
        val totalsObj = json.optJSONObject("totals_cents") ?: JSONObject()
        val invObj = json.optJSONObject("inventory") ?: JSONObject()
        return CloudMigrationSummaryResponse(
            ok = true,
            counts = counts,
            activeSalesCents = totalsObj.optLong("active_sales_cents", 0L),
            paidSalesCents = totalsObj.optLong("paid_sales_cents", 0L),
            activePurchasesCents = totalsObj.optLong("active_purchases_cents", 0L),
            paidPurchasesCents = totalsObj.optLong("paid_purchases_cents", 0L),
            expensesCents = totalsObj.optLong("expenses_cents", 0L),
            customerDebtsCents = totalsObj.optLong("customer_debts_cents", 0L),
            supplierDebtsCents = totalsObj.optLong("supplier_debts_cents", 0L),
            netCashFlowCents = totalsObj.optLong("net_cash_flow_cents", 0L),
            totalStockUnits = invObj.optDouble("total_stock_units", 0.0)
        )
    }

    override suspend fun fetchMigrationSummary(session: CloudSession): CloudMigrationSummaryResponse = withContext(Dispatchers.IO) {
        try {
            val api = buildApi(session.serverUrl)
            var resp = api.migrationSummary("Bearer ${session.accessToken}", session.activeMerchantId, session.activeStoreId)
            if (resp.code() == 401 && refreshTokens(api, session)) {
                val refreshed = sessionStore.load()
                resp = api.migrationSummary("Bearer ${refreshed.accessToken}", refreshed.activeMerchantId, refreshed.activeStoreId)
            }
            parseFinancialSummaryResponse(resp)
        } catch (t: Throwable) {
            CloudMigrationSummaryResponse(ok = false, errorMessage = t.message ?: "Network error")
        }
    }

    override suspend fun fetchReconciliation(session: CloudSession): CloudMigrationSummaryResponse = withContext(Dispatchers.IO) {
        try {
            val api = buildApi(session.serverUrl)
            var resp = api.reconcile("Bearer ${session.accessToken}", session.activeMerchantId, session.activeStoreId)
            if (resp.code() == 401 && refreshTokens(api, session)) {
                val refreshed = sessionStore.load()
                resp = api.reconcile("Bearer ${refreshed.accessToken}", refreshed.activeMerchantId, refreshed.activeStoreId)
            }
            parseFinancialSummaryResponse(resp)
        } catch (t: Throwable) {
            CloudMigrationSummaryResponse(ok = false, errorMessage = t.message ?: "Network error")
        }
    }

    override suspend fun logout(session: CloudSession) {
        withContext(Dispatchers.IO) {
            runCatching {
                if (session.serverUrl.isNotBlank() && session.refreshToken.isNotBlank()) {
                    val api = buildApi(session.serverUrl)
                    val body = JSONObject().put("refresh_token", session.refreshToken).toString()
                    api.logout("Bearer ${session.accessToken}", body.toRequestBody(jsonMediaType))
                }
            }
        }
    }

    private suspend fun refreshTokens(api: RmPosCloudRetrofitApi, session: CloudSession): Boolean {
        if (session.refreshToken.isBlank()) return false
        return try {
            val body = JSONObject().put("refresh_token", session.refreshToken).toString()
            val resp = api.refresh(body.toRequestBody(jsonMediaType))
            val raw = resp.body()?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            if (resp.isSuccessful && json.optBoolean("ok", false)) {
                val newAccess = json.optString("access_token", "")
                val newRefresh = json.optString("refresh_token", "")
                if (newAccess.isNotBlank() && newRefresh.isNotBlank()) {
                    sessionStore.updateTokens(newAccess, newRefresh)
                    return true
                }
            }
            false
        } catch (_: IOException) {
            false
        }
    }
}
