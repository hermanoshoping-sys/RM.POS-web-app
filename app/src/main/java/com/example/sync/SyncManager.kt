package com.example.sync

import android.content.Context
import android.os.Build
import com.example.BuildConfig
import com.example.data.*
import com.example.security.LicenseSecurityManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class CloudSyncUiState(
    val session: CloudSession = CloudSession(),
    val status: SyncStatus = SyncStatus.SYNCED,
    val isSyncing: Boolean = false,
    val pendingCount: Int = 0,
    val failedCount: Int = 0,
    val syncedCount: Int = 0,
    val openConflictsCount: Int = 0,
    val lastMessage: String? = null,
    val lastError: String? = null,
    val mfaRequired: Boolean = false
)

/**
 * Coordinates RM.POS Cloud authentication, multi-store switching, automatic outbox queueing
 * from local POS repository writes, manual/background sync, and legacy data migration.
 */
class SyncManager(
    private val context: Context,
    private val database: AppDatabase,
    val sessionStore: CloudSessionStore = CloudSessionStore(context),
    val transport: CloudSyncTransport = RetrofitCloudSyncTransport(sessionStore)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val syncRepository = SyncRepository(database, sessionStore, transport)
    val legacyMigrationManager = LegacyCloudMigrationManager(context, database, syncRepository, sessionStore, transport)

    private val _session = MutableStateFlow(sessionStore.load())
    private val _isSyncing = MutableStateFlow(false)
    private val _lastMessage = MutableStateFlow<String?>(null)
    private val _lastError = MutableStateFlow<String?>(null)
    private val _mfaRequired = MutableStateFlow(false)

    val openConflicts: StateFlow<List<SyncConflictEntity>> = syncRepository.observeOpenConflicts()
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

    val migrationProgress: StateFlow<LegacyMigrationProgress> = legacyMigrationManager.progress

    val uiState: StateFlow<CloudSyncUiState> = combine(
        _session,
        _isSyncing,
        syncRepository.observePendingCount(),
        syncRepository.observeFailedCount(),
        syncRepository.observeSyncedCount(),
        syncRepository.observeOpenConflictsCount(),
        _lastMessage,
        _lastError,
        _mfaRequired
    ) { values ->
        val sess = values[0] as CloudSession
        val syncing = values[1] as Boolean
        val pending = values[2] as Int
        val failed = values[3] as Int
        val synced = values[4] as Int
        val conflicts = values[5] as Int
        val msg = values[6] as String?
        val err = values[7] as String?
        val mfa = values[8] as Boolean

        val overallStatus = when {
            syncing -> SyncStatus.SYNCING
            conflicts > 0 -> SyncStatus.CONFLICT
            failed > 0 -> SyncStatus.FAILED
            pending > 0 -> SyncStatus.PENDING
            else -> SyncStatus.SYNCED
        }
        CloudSyncUiState(
            session = sess,
            status = overallStatus,
            isSyncing = syncing,
            pendingCount = pending,
            failedCount = failed,
            syncedCount = synced,
            openConflictsCount = conflicts,
            lastMessage = msg,
            lastError = err,
            mfaRequired = mfa
        )
    }.stateIn(scope, SharingStarted.Eagerly, CloudSyncUiState(session = sessionStore.load()))

    fun isAutoSyncReady(): Boolean {
        val sess = sessionStore.load()
        return sess.isAuthenticated && sess.autoSyncEnabled && !sess.isAccountSuspended
    }

    fun schedulePeriodicSync() {
        runCatching { SyncWorker.schedulePeriodic(context) }
    }

    suspend fun login(
        serverUrl: String,
        email: String,
        password: String,
        mfaCode: String? = null
    ): CloudLoginResponse {
        val cleanUrl = CloudSessionStore.normalizeBaseUrl(serverUrl)
        val deviceId = LicenseSecurityManager.getDeviceId(context)
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "RM.POS Terminal" }
        val response = transport.login(
            baseUrl = cleanUrl,
            email = email,
            password = password,
            mfaCode = mfaCode,
            deviceId = deviceId,
            deviceName = deviceName,
            appVersion = BuildConfig.VERSION_NAME
        )
        if (!response.ok) {
            _mfaRequired.value = response.mfaRequired
            _lastError.value = response.errorMessage ?: response.errorCode
            return response
        }

        val activeMerchant = response.memberships.firstOrNull { it.merchantId == response.activeMerchantId }
            ?: response.memberships.firstOrNull()
        val activeStore = activeMerchant?.stores?.firstOrNull { it.storeId == response.activeStoreId }
            ?: activeMerchant?.stores?.firstOrNull()

        val newSession = CloudSession(
            serverUrl = cleanUrl,
            accessToken = response.accessToken,
            refreshToken = response.refreshToken,
            userEmail = response.userEmail,
            userFullName = response.userFullName,
            platformRole = response.platformRole,
            activeMerchantId = activeMerchant?.merchantId ?: response.activeMerchantId,
            activeMerchantName = activeMerchant?.merchantName.orEmpty(),
            activeStoreId = activeStore?.storeId ?: response.activeStoreId,
            activeStoreName = activeStore?.storeName.orEmpty(),
            memberships = response.memberships,
            autoSyncEnabled = true,
            lastSyncAt = sessionStore.load().lastSyncAt,
            lastMigrationCompletedAt = sessionStore.load().lastMigrationCompletedAt,
            isAccountSuspended = false
        )
        sessionStore.saveSession(newSession)
        _session.value = newSession
        _mfaRequired.value = false
        _lastError.value = null
        _lastMessage.value = "تم ربط الجهاز بالحساب السحابي بنجاح"
        schedulePeriodicSync()
        return response
    }

    suspend fun logout() {
        val current = sessionStore.load()
        transport.logout(current)
        sessionStore.clearAuthKeepServerUrl()
        _session.value = sessionStore.load()
        _mfaRequired.value = false
        _lastError.value = null
        _lastMessage.value = "تم تسجيل الخروج من الحساب السحابي (البيانات المحلية محفوظة)"
    }

    fun switchActiveStore(merchantId: String, storeId: String) {
        val current = sessionStore.load()
        val merchant = current.memberships.firstOrNull { it.merchantId == merchantId } ?: return
        val store = merchant.stores.firstOrNull { it.storeId == storeId } ?: return
        sessionStore.updateActiveStore(merchant.merchantId, merchant.merchantName, store.storeId, store.storeName)
        _session.value = sessionStore.load()
        _lastMessage.value = "تم التبديل إلى المتجر: ${store.storeName}"
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        sessionStore.setAutoSyncEnabled(enabled)
        _session.value = sessionStore.load()
        if (enabled) schedulePeriodicSync()
    }

    suspend fun performBackgroundSync(deviceId: String): SyncCycleResult {
        if (_isSyncing.value) return SyncCycleResult(ok = true)
        _isSyncing.value = true
        return try {
            val result = syncRepository.syncBidirectional(deviceId)
            _session.value = sessionStore.load()
            if (result.ok) {
                _lastError.value = null
                _lastMessage.value = "مزامنة مكتملة (رفع: ${result.pushedCount} | استلام: ${result.pulledCount})"
            } else {
                _lastError.value = result.errorMessage ?: "تعذرت المزامنة مؤقتاً"
            }
            result
        } finally {
            _isSyncing.value = false
        }
    }

    suspend fun syncNow(): SyncCycleResult {
        syncRepository.retryFailedOperations()
        val deviceId = LicenseSecurityManager.getDeviceId(context)
        return performBackgroundSync(deviceId)
    }

    suspend fun runLegacyMigration(): LegacyMigrationProgress {
        val deviceId = LicenseSecurityManager.getDeviceId(context)
        val result = legacyMigrationManager.runFullLegacyMigration(deviceId)
        _session.value = sessionStore.load()
        return result
    }

    suspend fun resolveConflict(conflictId: Long, resolutionStatus: String) {
        syncRepository.markConflictResolved(conflictId, resolutionStatus)
    }

    /**
     * Hook invoked by [PosRepository] immediately after local Room commits succeed.
     * Enqueues into SQLCipher `sync_outbox` and schedules WorkManager if connected.
     */
    suspend fun onLocalEntityCommitted(entityType: String, localId: Long, action: String) {
        val sess = sessionStore.load()
        if (!sess.isConfigured) return
        val dao = database.appDao()
        val mId = sess.activeMerchantId
        val sId = sess.activeStoreId
        val payloadJson = when (entityType.uppercase()) {
            "CATEGORY" -> dao.getAllCategoriesList().firstOrNull { it.id == localId }
                ?.let { SyncPayloadCodec.encodeCategory(it) } ?: """{"local_id":$localId}"""
            "PRODUCT" -> dao.getProductById(localId)?.let { prod ->
                val catUuid = if (prod.categoryId > 0L) database.syncDao().getMappingByLocal("CATEGORY", prod.categoryId)?.uuid else null
                val curVer = database.syncDao().getMappingByLocal("PRODUCT", prod.id)?.version ?: 0
                SyncPayloadCodec.encodeProduct(prod, catUuid, curVer)
            } ?: """{"local_id":$localId}"""
            "CUSTOMER" -> dao.getCustomerById(localId)?.let { SyncPayloadCodec.encodeCustomer(it) } ?: """{"local_id":$localId}"""
            "SUPPLIER" -> dao.getSupplierById(localId)?.let { SyncPayloadCodec.encodeSupplier(it) } ?: """{"local_id":$localId}"""
            "SALE" -> dao.getSaleById(localId)?.let { sale ->
                val items = dao.getSaleItems(localId)
                val custUuid = if (sale.customerId > 0L) database.syncDao().getMappingByLocal("CUSTOMER", sale.customerId)?.uuid else null
                val prodUuids = items.mapNotNull { it.productId }.distinct().associateWith { pid ->
                    syncRepository.ensureEntityUuid("PRODUCT", pid, mId, sId).uuid
                }
                SyncPayloadCodec.encodeSale(sale, items, custUuid, prodUuids)
            } ?: """{"local_id":$localId}"""
            "PURCHASE" -> dao.getPurchaseById(localId)?.let { pur ->
                val items = dao.getPurchaseItems(localId)
                val supUuid = if (pur.supplierId > 0L) database.syncDao().getMappingByLocal("SUPPLIER", pur.supplierId)?.uuid else null
                val prodUuids = items.mapNotNull { it.productId }.distinct().associateWith { pid ->
                    syncRepository.ensureEntityUuid("PRODUCT", pid, mId, sId).uuid
                }
                SyncPayloadCodec.encodePurchase(pur, items, supUuid, prodUuids)
            } ?: """{"local_id":$localId}"""
            "EXPENSE" -> dao.getAllExpensesList().firstOrNull { it.id == localId }
                ?.let { SyncPayloadCodec.encodeExpense(it) } ?: """{"local_id":$localId}"""
            "CUSTOMER_PAYMENT" -> dao.getAllCustomerPaymentsList().firstOrNull { it.id == localId }?.let { cp ->
                val custUuid = if (cp.customerId > 0L) database.syncDao().getMappingByLocal("CUSTOMER", cp.customerId)?.uuid else null
                SyncPayloadCodec.encodeCustomerPayment(cp, custUuid)
            } ?: """{"local_id":$localId}"""
            "SUPPLIER_PAYMENT" -> dao.getAllSupplierPaymentsList().firstOrNull { it.id == localId }?.let { sp ->
                val supUuid = if (sp.supplierId > 0L) database.syncDao().getMappingByLocal("SUPPLIER", sp.supplierId)?.uuid else null
                SyncPayloadCodec.encodeSupplierPayment(sp, supUuid)
            } ?: """{"local_id":$localId}"""
            "STOCK_MOVEMENT" -> dao.getAllStockMovementsList().firstOrNull { it.id == localId }?.let { sm ->
                val prodUuid = if (sm.productId > 0L) database.syncDao().getMappingByLocal("PRODUCT", sm.productId)?.uuid else null
                SyncPayloadCodec.encodeStockMovement(sm, prodUuid)
            } ?: """{"local_id":$localId}"""
            "INVENTORY" -> database.stocktakingDao().getAllInventoriesList().firstOrNull { it.id == localId }
                ?.let { SyncPayloadCodec.encodeInventory(it) } ?: """{"local_id":$localId}"""
            "SETTINGS" -> dao.getSettings()?.let { SyncPayloadCodec.encodeSettings(it) } ?: "{}"
            "AUDIT_LOG" -> dao.getAllAuditLogsList().firstOrNull { it.id == localId }
                ?.let { SyncPayloadCodec.encodeAuditLog(it) } ?: """{"local_id":$localId}"""
            else -> return
        }

        syncRepository.enqueueLocalMutation(
            entityType = entityType,
            localId = localId,
            action = action,
            payloadJson = payloadJson
        )
        if (sess.isAuthenticated && sess.autoSyncEnabled && !sess.isAccountSuspended) {
            scope.launch {
                runCatching { SyncWorker.enqueueImmediate(context) }
            }
        }
    }
}
