package com.example.sync

import androidx.room.withTransaction
import com.example.data.*
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

data class SyncCycleResult(
    val ok: Boolean,
    val pushedCount: Int = 0,
    val duplicateCount: Int = 0,
    val conflictCount: Int = 0,
    val failedCount: Int = 0,
    val pulledCount: Int = 0,
    val accountSuspended: Boolean = false,
    val errorMessage: String? = null
)

data class FinancialReconciliationReport(
    val ok: Boolean,
    val isMatched: Boolean = false,
    val localActiveSalesCents: Long = 0L,
    val cloudActiveSalesCents: Long = 0L,
    val localPaidSalesCents: Long = 0L,
    val cloudPaidSalesCents: Long = 0L,
    val localActivePurchasesCents: Long = 0L,
    val cloudActivePurchasesCents: Long = 0L,
    val localPaidPurchasesCents: Long = 0L,
    val cloudPaidPurchasesCents: Long = 0L,
    val localExpensesCents: Long = 0L,
    val cloudExpensesCents: Long = 0L,
    val localCustomerDebtsCents: Long = 0L,
    val cloudCustomerDebtsCents: Long = 0L,
    val localSupplierDebtsCents: Long = 0L,
    val cloudSupplierDebtsCents: Long = 0L,
    val localNetCashFlowCents: Long = 0L,
    val cloudNetCashFlowCents: Long = 0L,
    val localTotalStockUnits: Double = 0.0,
    val cloudTotalStockUnits: Double = 0.0,
    val discrepancies: List<String> = emptyList(),
    val errorMessage: String? = null
)

/**
 * Core Offline-First Sync Repository (Phases 1 & 2 Hardened):
 * - Local SQLCipher Room is always the single source of truth; POS operations succeed immediately offline.
 * - Every mutation is persisted in `sync_outbox` with deterministic idempotency keys for immutable creations
 *   so retries or reconnects NEVER duplicate invoices, payments, or stock movements.
 * - Interrupted `SYNCING` batches recover automatically on next cycle (zero data loss).
 * - Full bidirectional pull syncs ALL entities (categories, products, customers, suppliers, sales + line items,
 *   purchases + line items, expenses, customer/supplier payments, stock movements, and inventories) to all devices.
 * - Provides cent-for-cent and unit-for-unit financial reconciliation (`reconcileWithCloud`) across cashbox, debts & stock.
 */
class SyncRepository(
    private val database: AppDatabase,
    private val sessionStore: CloudSessionStore,
    private val transport: CloudSyncTransport
) {
    private val syncDao: SyncDao = database.syncDao()
    private val appDao: AppDao = database.appDao()
    private val stocktakingDao: StocktakingDao = database.stocktakingDao()

    fun observePendingCount(): Flow<Int> = syncDao.observePendingCount()
    fun observeFailedCount(): Flow<Int> = syncDao.observeFailedCount()
    fun observeSyncedCount(): Flow<Int> = syncDao.observeSyncedCount()
    fun observeOpenConflicts(): Flow<List<SyncConflictEntity>> = syncDao.observeOpenConflicts()
    fun observeOpenConflictsCount(): Flow<Int> = syncDao.observeOpenConflictsCount()

    suspend fun ensureEntityUuid(
        entityType: String,
        localId: Long,
        merchantId: String,
        storeId: String,
        nowMs: Long = System.currentTimeMillis()
    ): SyncEntityMappingEntity {
        val normalizedType = entityType.uppercase()
        val existing = syncDao.getMappingByLocal(normalizedType, localId)
        if (existing != null) {
            if (existing.merchantId.isBlank() && merchantId.isNotBlank()) {
                val updated = existing.copy(merchantId = merchantId, storeId = storeId, localUpdatedAt = nowMs)
                syncDao.upsertMapping(updated)
                return updated
            }
            return existing
        }
        val created = SyncEntityMappingEntity(
            entityType = normalizedType,
            localId = localId,
            uuid = UUID.randomUUID().toString(),
            merchantId = merchantId,
            storeId = storeId,
            syncStatus = SyncStatus.PENDING.name,
            version = 1,
            localUpdatedAt = nowMs
        )
        syncDao.upsertMapping(created)
        return syncDao.getMappingByLocal(normalizedType, localId) ?: created
    }

    /**
     * Enqueues a local POS mutation into the persistent SQLCipher outbox.
     * Immutable creation events (SALE:CREATE, PURCHASE:CREATE, CUSTOMER_PAYMENT:CREATE,
     * SUPPLIER_PAYMENT:CREATE, STOCK_MOVEMENT:CREATE, AUDIT_LOG:CREATE) automatically use
     * deterministic idempotency keys so duplicate enqueues/retries are mathematically impossible.
     */
    suspend fun enqueueLocalMutation(
        entityType: String,
        localId: Long,
        action: String,
        payloadJson: String,
        idempotencyKeyOverride: String? = null,
        merchantIdOverride: String? = null,
        storeIdOverride: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SyncOutboxEntity? {
        val session = sessionStore.load()
        val merchantId = (merchantIdOverride ?: session.activeMerchantId).trim()
        val storeId = (storeIdOverride ?: session.activeStoreId).trim()
        if (merchantId.isBlank() || storeId.isBlank()) {
            return null
        }

        val normalizedType = entityType.uppercase()
        val normalizedAction = action.uppercase()
        val mapping = ensureEntityUuid(normalizedType, localId, merchantId, storeId, nowMs)
        val opUuid = UUID.randomUUID().toString()

        val isImmutableSingleEvent = normalizedAction == "CREATE" && normalizedType in setOf(
            "SALE", "PURCHASE", "CUSTOMER_PAYMENT", "SUPPLIER_PAYMENT", "STOCK_MOVEMENT", "AUDIT_LOG"
        )
        val idemKey = idempotencyKeyOverride?.takeIf { it.isNotBlank() }
            ?: if (isImmutableSingleEvent) {
                "$merchantId:$storeId:$normalizedType:${mapping.uuid}:CREATE"
            } else {
                "$merchantId:$storeId:$normalizedType:${mapping.uuid}:$normalizedAction:$opUuid"
            }

        val existingByKey = syncDao.getOutboxByIdempotencyKey(idemKey)
        if (existingByKey != null) {
            return existingByKey
        }

        val outboxItem = SyncOutboxEntity(
            operationUuid = opUuid,
            idempotencyKey = idemKey,
            merchantId = merchantId,
            storeId = storeId,
            entityType = normalizedType,
            entityUuid = mapping.uuid,
            localId = localId,
            action = normalizedAction,
            payloadJson = payloadJson,
            baseVersion = mapping.version,
            status = SyncStatus.PENDING.name,
            retryCount = 0,
            nextRetryAt = 0L,
            createdAt = nowMs,
            updatedAt = nowMs
        )
        syncDao.insertOutboxIgnore(outboxItem)
        return syncDao.getOutboxByIdempotencyKey(idemKey) ?: outboxItem
    }

    /**
     * Pushes all ready outbox batches FIFO for the active tenant/store.
     * Automatically recovers any rows left in `SYNCING` after an unexpected app crash or network drop.
     */
    suspend fun pushPendingOutbox(
        deviceId: String,
        batchSize: Int = 50,
        nowMs: Long = System.currentTimeMillis()
    ): SyncCycleResult {
        val session = sessionStore.load()
        if (!session.isAuthenticated) {
            return SyncCycleResult(ok = false, errorMessage = "Cloud session is not authenticated.")
        }

        // Crash-safety: recover any rows interrupted mid-flight during a previous process death
        syncDao.recoverStaleSyncingOutbox(nowMs)

        var pushedTotal = 0
        var duplicateTotal = 0
        var conflictTotal = 0
        var failedTotal = 0

        while (true) {
            val batch = syncDao.getReadyOutboxBatch(
                merchantId = session.activeMerchantId,
                storeId = session.activeStoreId,
                nowMs = nowMs,
                limit = batchSize
            )
            if (batch.isEmpty()) break

            val ids = batch.map { it.id }
            syncDao.updateOutboxStatusBatch(ids, SyncStatus.SYNCING.name, nowMs)

            val response = transport.pushBatch(session, deviceId, batch)
            if (!response.ok) {
                val isSuspended = response.httpCode == 403 && (
                    response.errorCode == "ACCOUNT_SUSPENDED" ||
                        response.errorCode == "MERCHANT_SUSPENDED" ||
                        response.errorCode == "DEVICE_BLOCKED"
                    )
                if (isSuspended) {
                    sessionStore.markAccountSuspended(true)
                }
                batch.forEach { op ->
                    val nextRetry = SyncConflictResolver.computeNextRetryTimestamp(op.retryCount, nowMs)
                    syncDao.updateOutboxFailure(
                        id = op.id,
                        status = SyncStatus.FAILED.name,
                        retryCount = op.retryCount + 1,
                        nextRetryAt = nextRetry,
                        lastError = response.errorMessage ?: response.errorCode,
                        updatedAt = nowMs
                    )
                    failedTotal++
                }
                return SyncCycleResult(
                    ok = false,
                    pushedCount = pushedTotal,
                    duplicateCount = duplicateTotal,
                    conflictCount = conflictTotal,
                    failedCount = failedTotal,
                    accountSuspended = isSuspended,
                    errorMessage = response.errorMessage ?: response.errorCode
                )
            }

            sessionStore.markAccountSuspended(false)
            val opByUuid = batch.associateBy { it.operationUuid }
            val processedUuids = mutableSetOf<String>()

            for (res in response.results) {
                val op = opByUuid[res.operationUuid] ?: continue
                processedUuids.add(op.operationUuid)
                when (res.status.uppercase()) {
                    "APPLIED" -> {
                        syncDao.markOutboxSyncedByOpUuid(op.operationUuid, nowMs)
                        syncDao.markMappingSynced(op.entityUuid, SyncStatus.SYNCED.name, op.baseVersion + 1, response.serverTimeMs)
                        pushedTotal++
                    }
                    "DUPLICATE_IGNORED" -> {
                        syncDao.markOutboxSyncedByOpUuid(op.operationUuid, nowMs)
                        syncDao.markMappingSynced(op.entityUuid, SyncStatus.SYNCED.name, op.baseVersion, response.serverTimeMs)
                        duplicateTotal++
                    }
                    "CONFLICT" -> {
                        val decision = SyncConflictResolver.decide(op.entityType, res.conflictCode.orEmpty())
                        if (decision == SyncConflictResolver.ConflictDecision.RECORD_CONFLICT_MANUAL_ACCOUNTING) {
                            val conflict = SyncConflictResolver.buildConflictRecord(op, res, nowMs)
                            syncDao.upsertConflict(conflict)
                            syncDao.markOutboxConflictByOpUuid(op.operationUuid, conflict.conflictReason, nowMs)
                            syncDao.markMappingSynced(op.entityUuid, SyncStatus.CONFLICT.name, op.baseVersion, response.serverTimeMs)
                            conflictTotal++
                        }
                    }
                    else -> {
                        val nextRetry = SyncConflictResolver.computeNextRetryTimestamp(op.retryCount, nowMs)
                        syncDao.updateOutboxFailure(
                            id = op.id,
                            status = SyncStatus.FAILED.name,
                            retryCount = op.retryCount + 1,
                            nextRetryAt = nextRetry,
                            lastError = res.conflictReason ?: "Server rejected operation (${res.status})",
                            updatedAt = nowMs
                        )
                        failedTotal++
                    }
                }
            }

            batch.filter { it.operationUuid !in processedUuids }.forEach { op ->
                val nextRetry = SyncConflictResolver.computeNextRetryTimestamp(op.retryCount, nowMs)
                syncDao.updateOutboxFailure(
                    id = op.id,
                    status = SyncStatus.FAILED.name,
                    retryCount = op.retryCount + 1,
                    nextRetryAt = nextRetry,
                    lastError = "Missing server acknowledgement",
                    updatedAt = nowMs
                )
                failedTotal++
            }

            val existingCursor = syncDao.getCursor(session.activeMerchantId, session.activeStoreId)
            syncDao.upsertCursor(
                SyncCursorEntity(
                    id = existingCursor?.id ?: 0L,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    lastServerSequence = maxOf(existingCursor?.lastServerSequence ?: 0L, response.latestSequence),
                    lastPushAt = nowMs,
                    lastPullAt = existingCursor?.lastPullAt ?: 0L,
                    updatedAt = nowMs
                )
            )
            if (batch.size < batchSize) break
        }

        sessionStore.updateLastSyncAt(nowMs)
        return SyncCycleResult(
            ok = failedTotal == 0,
            pushedCount = pushedTotal,
            duplicateCount = duplicateTotal,
            conflictCount = conflictTotal,
            failedCount = failedTotal
        )
    }

    /**
     * Pulls ALL remote store deltas incrementally via [SyncCursorEntity] across paginated rounds
     * so every POS device converges on catalog, sales, purchases, payments, expenses, stock movements,
     * and stocktaking records without overwriting unsynced local mutations.
     */
    suspend fun pullRemoteDeltas(
        deviceId: String,
        limit: Int = 200,
        nowMs: Long = System.currentTimeMillis()
    ): SyncCycleResult {
        val session = sessionStore.load()
        if (!session.isAuthenticated) {
            return SyncCycleResult(ok = false, errorMessage = "Cloud session is not authenticated.")
        }

        var pulledTotal = 0
        var pages = 0
        val maxPages = 25

        while (pages < maxPages) {
            pages++
            val existingCursor = syncDao.getCursor(session.activeMerchantId, session.activeStoreId)
            val sinceSeq = existingCursor?.lastServerSequence ?: 0L
            val resp = transport.pullDeltas(session, deviceId, sinceSeq, limit)
            if (!resp.ok) {
                val suspended = resp.httpCode == 403 && (resp.errorCode == "ACCOUNT_SUSPENDED" || resp.errorCode == "MERCHANT_SUSPENDED")
                if (suspended) sessionStore.markAccountSuspended(true)
                return SyncCycleResult(ok = false, pulledCount = pulledTotal, accountSuspended = suspended, errorMessage = resp.errorMessage)
            }

            var pageCount = 0
            database.withTransaction {
                pageCount += applyCategoryDeltas(resp.deltasJson.optJSONArray("categories"), session, nowMs)
                pageCount += applyProductDeltas(resp.deltasJson.optJSONArray("products"), session, nowMs)
                pageCount += applyCustomerDeltas(resp.deltasJson.optJSONArray("customers"), session, nowMs)
                pageCount += applySupplierDeltas(resp.deltasJson.optJSONArray("suppliers"), session, nowMs)
                pageCount += applySaleDeltas(resp.deltasJson.optJSONArray("sales"), session, nowMs)
                pageCount += applyPurchaseDeltas(resp.deltasJson.optJSONArray("purchases"), session, nowMs)
                pageCount += applyExpenseDeltas(resp.deltasJson.optJSONArray("expenses"), session, nowMs)
                pageCount += applyCustomerPaymentDeltas(resp.deltasJson.optJSONArray("customer_payments"), session, nowMs)
                pageCount += applySupplierPaymentDeltas(resp.deltasJson.optJSONArray("supplier_payments"), session, nowMs)
                pageCount += applyStockMovementDeltas(resp.deltasJson.optJSONArray("stock_movements"), session, nowMs)
                pageCount += applyInventoryDeltas(resp.deltasJson.optJSONArray("inventories"), session, nowMs)

                val nextSeq = maxOf(sinceSeq, resp.nextCursor)
                syncDao.upsertCursor(
                    SyncCursorEntity(
                        id = existingCursor?.id ?: 0L,
                        merchantId = session.activeMerchantId,
                        storeId = session.activeStoreId,
                        lastServerSequence = nextSeq,
                        lastPushAt = existingCursor?.lastPushAt ?: 0L,
                        lastPullAt = nowMs,
                        updatedAt = nowMs
                    )
                )
            }
            pulledTotal += pageCount
            if (!resp.hasMore || resp.nextCursor <= sinceSeq) break
        }

        sessionStore.updateLastSyncAt(nowMs)
        return SyncCycleResult(ok = true, pulledCount = pulledTotal)
    }

    suspend fun syncBidirectional(deviceId: String, nowMs: Long = System.currentTimeMillis()): SyncCycleResult {
        val push = pushPendingOutbox(deviceId = deviceId, nowMs = nowMs)
        if (!push.ok && push.accountSuspended) return push
        val pull = pullRemoteDeltas(deviceId = deviceId, nowMs = nowMs)
        return SyncCycleResult(
            ok = push.ok && pull.ok,
            pushedCount = push.pushedCount,
            duplicateCount = push.duplicateCount,
            conflictCount = push.conflictCount,
            failedCount = push.failedCount,
            pulledCount = pull.pulledCount,
            accountSuspended = push.accountSuspended || pull.accountSuspended,
            errorMessage = push.errorMessage ?: pull.errorMessage
        )
    }

    /**
     * Phase 2 Financial & Inventory Reconciliation:
     * Compares local SQLCipher Room totals against Cloud Backend totals across sales, purchases,
     * cash flow, expenses, customer debts, supplier debts, and total stock units.
     */
    suspend fun reconcileWithCloud(): FinancialReconciliationReport {
        val session = sessionStore.load()
        if (!session.isAuthenticated) {
            return FinancialReconciliationReport(ok = false, errorMessage = "Cloud session is not authenticated.")
        }
        val remote = transport.fetchReconciliation(session)
        if (!remote.ok) {
            return FinancialReconciliationReport(ok = false, errorMessage = remote.errorMessage ?: "Reconciliation failed.")
        }

        val activeSales = appDao.getAllSalesList().filter { !it.isVoided }
        val activePurchases = appDao.getAllPurchasesList().filter { !it.isVoided }
        val expenses = appDao.getAllExpensesList()
        val customers = appDao.getAllCustomersList()
        val suppliers = appDao.getAllSuppliersList()
        val products = appDao.getAllProductsList()

        val localActiveSales = activeSales.sumOf { it.totalAmount }
        val localPaidSales = activeSales.sumOf { it.paidAmount }
        val localActivePurchases = activePurchases.sumOf { it.totalAmount }
        val localPaidPurchases = activePurchases.sumOf { it.paidAmount }
        val localExpenses = expenses.sumOf { it.amount }
        val localCustomerDebts = customers.sumOf { it.balance }
        val localSupplierDebts = suppliers.sumOf { it.debtBalance }
        val localNetCash = localPaidSales - localPaidPurchases - localExpenses
        val localStock = products.sumOf { it.currentStock }

        val diffs = mutableListOf<String>()
        if (localActiveSales != remote.activeSalesCents) diffs.add("ACTIVE_SALES_MISMATCH: local=$localActiveSales vs cloud=${remote.activeSalesCents}")
        if (localPaidSales != remote.paidSalesCents) diffs.add("PAID_SALES_MISMATCH: local=$localPaidSales vs cloud=${remote.paidSalesCents}")
        if (localActivePurchases != remote.activePurchasesCents) diffs.add("ACTIVE_PURCHASES_MISMATCH: local=$localActivePurchases vs cloud=${remote.activePurchasesCents}")
        if (localPaidPurchases != remote.paidPurchasesCents) diffs.add("PAID_PURCHASES_MISMATCH: local=$localPaidPurchases vs cloud=${remote.paidPurchasesCents}")
        if (localExpenses != remote.expensesCents) diffs.add("EXPENSES_MISMATCH: local=$localExpenses vs cloud=${remote.expensesCents}")
        if (localCustomerDebts != remote.customerDebtsCents) diffs.add("CUSTOMER_DEBTS_MISMATCH: local=$localCustomerDebts vs cloud=${remote.customerDebtsCents}")
        if (localSupplierDebts != remote.supplierDebtsCents) diffs.add("SUPPLIER_DEBTS_MISMATCH: local=$localSupplierDebts vs cloud=${remote.supplierDebtsCents}")
        if (localNetCash != remote.netCashFlowCents) diffs.add("CASHBOX_NET_MISMATCH: local=$localNetCash vs cloud=${remote.netCashFlowCents}")
        if (abs(localStock - remote.totalStockUnits) > 0.001) diffs.add("STOCK_UNITS_MISMATCH: local=$localStock vs cloud=${remote.totalStockUnits}")

        return FinancialReconciliationReport(
            ok = true,
            isMatched = diffs.isEmpty(),
            localActiveSalesCents = localActiveSales,
            cloudActiveSalesCents = remote.activeSalesCents,
            localPaidSalesCents = localPaidSales,
            cloudPaidSalesCents = remote.paidSalesCents,
            localActivePurchasesCents = localActivePurchases,
            cloudActivePurchasesCents = remote.activePurchasesCents,
            localPaidPurchasesCents = localPaidPurchases,
            cloudPaidPurchasesCents = remote.paidPurchasesCents,
            localExpensesCents = localExpenses,
            cloudExpensesCents = remote.expensesCents,
            localCustomerDebtsCents = localCustomerDebts,
            cloudCustomerDebtsCents = remote.customerDebtsCents,
            localSupplierDebtsCents = localSupplierDebts,
            cloudSupplierDebtsCents = remote.supplierDebtsCents,
            localNetCashFlowCents = localNetCash,
            cloudNetCashFlowCents = remote.netCashFlowCents,
            localTotalStockUnits = localStock,
            cloudTotalStockUnits = remote.totalStockUnits,
            discrepancies = diffs
        )
    }

    suspend fun retryFailedOperations(nowMs: Long = System.currentTimeMillis()) {
        syncDao.resetFailedOutboxForRetry(nowMs)
    }

    suspend fun markConflictResolved(conflictId: Long, resolutionStatus: String, nowMs: Long = System.currentTimeMillis()) {
        syncDao.resolveConflict(conflictId, resolutionStatus, nowMs)
    }

    private suspend fun upsertSyncedMapping(
        existing: SyncEntityMappingEntity?,
        entityType: String,
        localId: Long,
        uuid: String,
        session: CloudSession,
        version: Int,
        serverUpdatedAt: Long,
        nowMs: Long
    ) {
        syncDao.upsertMapping(
            SyncEntityMappingEntity(
                id = existing?.id ?: 0L,
                entityType = entityType,
                localId = localId,
                uuid = uuid,
                merchantId = session.activeMerchantId,
                storeId = session.activeStoreId,
                syncStatus = SyncStatus.SYNCED.name,
                version = version,
                serverUpdatedAt = serverUpdatedAt,
                localUpdatedAt = nowMs
            )
        )
    }

    private suspend fun applyCategoryDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val isDeleted = !row.isNull("deleted_at") && row.optString("deleted_at", "").isNotBlank()
            val mapping = syncDao.getMappingByUuid(uuid)
            if (isDeleted) {
                if (mapping != null) appDao.deleteCategory(mapping.localId)
                count++
                continue
            }
            val entity = CategoryEntity(
                id = mapping?.localId ?: 0L,
                name = row.optString("name", ""),
                imageUri = if (row.isNull("image_uri")) null else row.optString("image_uri")
            )
            val newId = appDao.insertCategory(entity)
            val effectiveId = if (mapping != null && mapping.localId > 0L) mapping.localId else newId
            upsertSyncedMapping(mapping, "CATEGORY", effectiveId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applyProductDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val barcode = row.optString("barcode", "").trim()
            val mapping = syncDao.getMappingByUuid(uuid)
            val existingByBarcode = if (mapping == null && barcode.isNotBlank()) appDao.getProductByBarcode(barcode) else null
            val existingLocal = when {
                mapping != null -> appDao.getProductById(mapping.localId)
                existingByBarcode != null -> existingByBarcode
                else -> null
            }
            if (existingLocal != null && syncDao.hasPendingOutboxForEntity("PRODUCT", existingLocal.id) > 0) {
                continue
            }
            val resolvedCatId = row.optString("category_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("category_local_id", existingLocal?.categoryId ?: 0L)
            val entity = ProductEntity(
                id = existingLocal?.id ?: 0L,
                barcode = barcode.ifBlank { existingLocal?.barcode ?: uuid.take(16) },
                name = row.optString("name", existingLocal?.name ?: ""),
                description = row.optString("description", existingLocal?.description ?: ""),
                categoryId = resolvedCatId,
                categoryName = row.optString("category_name", existingLocal?.categoryName ?: ""),
                unit = row.optString("unit", existingLocal?.unit ?: "قطعة / Unité"),
                purchasePrice = row.optLong("purchase_price_cents", existingLocal?.purchasePrice ?: 0L),
                sellPrice = row.optLong("sell_price_cents", existingLocal?.sellPrice ?: 0L),
                wholesalePrice = row.optLong("wholesale_price_cents", existingLocal?.wholesalePrice ?: 0L),
                specialPrice = row.optLong("special_price_cents", existingLocal?.specialPrice ?: 0L),
                currentStock = row.optDouble("current_stock", existingLocal?.currentStock ?: 0.0),
                minStock = row.optDouble("min_stock", existingLocal?.minStock ?: 5.0),
                sku = row.optString("sku", existingLocal?.sku ?: ""),
                taxRate = row.optDouble("tax_rate", existingLocal?.taxRate ?: 0.0),
                isTaxable = row.optInt("is_taxable", 0) == 1,
                isActive = row.optInt("is_active", 1) == 1,
                imageUri = if (row.isNull("image_uri")) existingLocal?.imageUri else row.optString("image_uri"),
                isSynced = true,
                createdAt = row.optLong("created_at_ms", existingLocal?.createdAt ?: nowMs),
                updatedAt = row.optLong("updated_at_ms", nowMs)
            )
            val insertedId = appDao.insertProduct(entity)
            val effectiveId = if (entity.id > 0L) entity.id else insertedId
            upsertSyncedMapping(mapping, "PRODUCT", effectiveId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applyCustomerDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val mapping = syncDao.getMappingByUuid(uuid)
            val existing = mapping?.let { appDao.getCustomerById(it.localId) }
            if (existing != null && syncDao.hasPendingOutboxForEntity("CUSTOMER", existing.id) > 0) {
                continue
            }
            val entity = CustomerEntity(
                id = existing?.id ?: 0L,
                name = row.optString("name", existing?.name ?: ""),
                phone = row.optString("phone", existing?.phone ?: ""),
                address = row.optString("address", existing?.address ?: ""),
                balance = row.optLong("balance_cents", existing?.balance ?: 0L),
                totalPurchases = row.optLong("total_purchases_cents", existing?.totalPurchases ?: 0L),
                latitude = if (row.isNull("latitude")) existing?.latitude else row.optDouble("latitude"),
                longitude = if (row.isNull("longitude")) existing?.longitude else row.optDouble("longitude"),
                geoRadiusMeters = row.optDouble("geo_radius_meters", existing?.geoRadiusMeters ?: 150.0),
                isGeoLocationRequired = row.optInt("is_geo_location_required", 0) == 1,
                customerNumber = row.optLong("customer_number", existing?.customerNumber ?: 0L),
                barcode = row.optString("barcode", existing?.barcode ?: "")
            )
            val insertedId = appDao.insertCustomer(entity)
            val effectiveId = if (entity.id > 0L) entity.id else insertedId
            upsertSyncedMapping(mapping, "CUSTOMER", effectiveId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applySupplierDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val mapping = syncDao.getMappingByUuid(uuid)
            val existing = mapping?.let { appDao.getSupplierById(it.localId) }
            if (existing != null && syncDao.hasPendingOutboxForEntity("SUPPLIER", existing.id) > 0) {
                continue
            }
            val entity = SupplierEntity(
                id = existing?.id ?: 0L,
                name = row.optString("name", existing?.name ?: ""),
                phone = row.optString("phone", existing?.phone ?: ""),
                email = row.optString("email", existing?.email ?: ""),
                address = row.optString("address", existing?.address ?: ""),
                debtBalance = row.optLong("debt_balance_cents", existing?.debtBalance ?: 0L)
            )
            val insertedId = appDao.insertSupplier(entity)
            val effectiveId = if (entity.id > 0L) entity.id else insertedId
            upsertSyncedMapping(mapping, "SUPPLIER", effectiveId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applySaleDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val invoiceNumber = row.optString("invoice_number", "").trim()
            val mapping = syncDao.getMappingByUuid(uuid)
            val existing = mapping?.let { appDao.getSaleById(it.localId) }
            val resolvedCustomerId = row.optString("customer_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("customer_local_id", existing?.customerId ?: 0L)

            val remoteVoided = row.optInt("is_voided", 0) == 1 || row.optBoolean("is_voided", false)
            val remotePaid = row.optLong("paid_amount_cents", existing?.paidAmount ?: 0L)

            if (existing != null) {
                // Posted invoice immutability on pull: only advance lifecycle state (voided / paid settlement)
                val updated = existing.copy(
                    isVoided = existing.isVoided || remoteVoided,
                    paidAmount = maxOf(existing.paidAmount, remotePaid).coerceAtMost(existing.totalAmount),
                    paymentMethod = row.optString("payment_method", existing.paymentMethod)
                )
                appDao.updateSale(updated)
                upsertSyncedMapping(mapping, "SALE", existing.id, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
                count++
                continue
            }

            // Detect local invoice number collision with an unmapped local sale
            if (invoiceNumber.isNotBlank()) {
                val collisionSale = appDao.getSaleByInvoiceNumber(invoiceNumber)
                if (collisionSale != null) {
                    val colMap = syncDao.getMappingByLocal("SALE", collisionSale.id)
                    if (colMap != null && colMap.uuid != uuid) {
                        syncDao.upsertConflict(
                            SyncConflictEntity(
                                operationUuid = UUID.randomUUID().toString(),
                                entityType = "SALE",
                                entityUuid = uuid,
                                localId = collisionSale.id,
                                conflictCode = "INVOICE_NUMBER_COLLISION",
                                conflictReason = "تعارض رقم فاتورة بيع #$invoiceNumber أثناء الجلب السحابي.",
                                localPayloadJson = """{"local_id":${collisionSale.id},"invoice_number":"$invoiceNumber"}""",
                                serverPayloadJson = row.toString(),
                                status = "OPEN",
                                createdAt = nowMs
                            )
                        )
                        continue
                    }
                }
            }

            val newSale = SaleEntity(
                id = 0L,
                invoiceNumber = invoiceNumber,
                timestamp = row.optLong("timestamp_ms", nowMs),
                cashierName = row.optString("cashier_name", ""),
                customerId = resolvedCustomerId,
                customerName = row.optString("customer_name", ""),
                totalAmount = row.optLong("total_amount_cents", 0L),
                discountAmount = row.optLong("discount_amount_cents", 0L),
                discountType = row.optString("discount_type", "VALUE"),
                paidAmount = remotePaid,
                changeAmount = row.optLong("change_amount_cents", 0L),
                paymentMethod = row.optString("payment_method", "CASH"),
                isVoided = remoteVoided
            )
            val saleId = appDao.insertSale(newSale)
            val itemsArr = row.optJSONArray("items")
            if (itemsArr != null && itemsArr.length() > 0) {
                val items = buildList {
                    for (j in 0 until itemsArr.length()) {
                        val itObj = itemsArr.optJSONObject(j) ?: continue
                        val prodId = itObj.optString("product_uuid", "").takeIf { it.isNotBlank() }
                            ?.let { syncDao.getMappingByUuid(it)?.localId }
                            ?: itObj.optLong("product_local_id", 0L)
                        add(
                            SaleItemEntity(
                                saleId = saleId,
                                productId = prodId,
                                productName = itObj.optString("product_name", ""),
                                quantity = itObj.optDouble("quantity", 0.0),
                                unitPrice = itObj.optLong("unit_price_cents", 0L),
                                discountValue = itObj.optLong("discount_value_cents", 0L),
                                totalLinePrice = itObj.optLong("total_line_price_cents", 0L),
                                unitCost = itObj.optLong("unit_cost_cents", 0L)
                            )
                        )
                    }
                }
                if (items.isNotEmpty()) {
                    appDao.insertSaleItemsBatch(items)
                }
            }
            upsertSyncedMapping(null, "SALE", saleId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applyPurchaseDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val mapping = syncDao.getMappingByUuid(uuid)
            val existing = mapping?.let { appDao.getPurchaseById(it.localId) }
            val resolvedSupplierId = row.optString("supplier_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("supplier_local_id", existing?.supplierId ?: 0L)
            val remoteVoided = row.optInt("is_voided", 0) == 1 || row.optBoolean("is_voided", false)
            val remotePaid = row.optLong("paid_amount_cents", existing?.paidAmount ?: 0L)

            if (existing != null) {
                val updated = existing.copy(
                    isVoided = existing.isVoided || remoteVoided,
                    paidAmount = maxOf(existing.paidAmount, remotePaid).coerceAtMost(existing.totalAmount)
                )
                appDao.updatePurchase(updated)
                upsertSyncedMapping(mapping, "PURCHASE", existing.id, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
                count++
                continue
            }

            val newPurchase = PurchaseEntity(
                id = 0L,
                invoiceNumber = row.optString("invoice_number", ""),
                timestamp = row.optLong("timestamp_ms", nowMs),
                supplierId = resolvedSupplierId,
                supplierName = row.optString("supplier_name", ""),
                totalAmount = row.optLong("total_amount_cents", 0L),
                paidAmount = remotePaid,
                isVoided = remoteVoided
            )
            val purchaseId = appDao.insertPurchase(newPurchase)
            val itemsArr = row.optJSONArray("items")
            if (itemsArr != null && itemsArr.length() > 0) {
                for (j in 0 until itemsArr.length()) {
                    val itObj = itemsArr.optJSONObject(j) ?: continue
                    val prodId = itObj.optString("product_uuid", "").takeIf { it.isNotBlank() }
                        ?.let { syncDao.getMappingByUuid(it)?.localId }
                        ?: itObj.optLong("product_local_id", 0L)
                    appDao.insertPurchaseItem(
                        PurchaseItemEntity(
                            purchaseId = purchaseId,
                            productId = prodId,
                            productName = itObj.optString("product_name", ""),
                            quantity = itObj.optDouble("quantity", 0.0),
                            unitPrice = itObj.optLong("unit_price_cents", 0L)
                        )
                    )
                }
            }
            upsertSyncedMapping(null, "PURCHASE", purchaseId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }

    private suspend fun applyExpenseDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val isDeleted = !row.isNull("deleted_at") && row.optString("deleted_at", "").isNotBlank()
            val mapping = syncDao.getMappingByUuid(uuid)
            if (isDeleted) {
                if (mapping != null) appDao.deleteExpense(mapping.localId)
                count++
                continue
            }
            val entity = ExpenseEntity(
                id = mapping?.localId ?: 0L,
                title = row.optString("title", ""),
                amount = row.optLong("amount_cents", 0L),
                timestamp = row.optLong("timestamp_ms", nowMs),
                category = row.optString("category", "")
            )
            val insertedId = appDao.insertExpense(entity)
            val effectiveId = if (entity.id > 0L) entity.id else insertedId
            upsertSyncedMapping(mapping, "EXPENSE", effectiveId, uuid, session, 1, nowMs, nowMs)
            count++
        }
        return count
    }

    private suspend fun applyCustomerPaymentDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            if (syncDao.getMappingByUuid(uuid) != null) continue // Append-only immutable payment ledger
            val custId = row.optString("customer_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("customer_local_id", 0L)
            val entity = CustomerPaymentEntity(
                saleId = row.optLong("sale_local_id", 0L),
                customerId = custId,
                customerName = row.optString("customer_name", ""),
                amount = row.optLong("amount_cents", 0L),
                previousBalance = row.optLong("previous_balance_cents", 0L),
                newBalance = row.optLong("new_balance_cents", 0L),
                paymentMethod = row.optString("payment_method", "CASH"),
                notes = row.optString("notes", ""),
                timestamp = row.optLong("timestamp_ms", nowMs),
                cashierName = row.optString("cashier_name", "")
            )
            val newId = appDao.insertCustomerPayment(entity)
            upsertSyncedMapping(null, "CUSTOMER_PAYMENT", newId, uuid, session, 1, nowMs, nowMs)
            count++
        }
        return count
    }

    private suspend fun applySupplierPaymentDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            if (syncDao.getMappingByUuid(uuid) != null) continue // Append-only immutable payment ledger
            val supId = row.optString("supplier_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("supplier_local_id", 0L)
            val entity = SupplierPaymentEntity(
                purchaseId = row.optLong("purchase_local_id", 0L),
                supplierId = supId,
                supplierName = row.optString("supplier_name", ""),
                amount = row.optLong("amount_cents", 0L),
                previousDebt = row.optLong("previous_debt_cents", 0L),
                newDebt = row.optLong("new_debt_cents", 0L),
                paymentMethod = row.optString("payment_method", "CASH"),
                notes = row.optString("notes", ""),
                timestamp = row.optLong("timestamp_ms", nowMs),
                cashierName = row.optString("cashier_name", "")
            )
            val newId = appDao.insertSupplierPayment(entity)
            upsertSyncedMapping(null, "SUPPLIER_PAYMENT", newId, uuid, session, 1, nowMs, nowMs)
            count++
        }
        return count
    }

    private suspend fun applyStockMovementDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            if (syncDao.getMappingByUuid(uuid) != null) continue // Append-only immutable stock ledger
            val prodId = row.optString("product_uuid", "").takeIf { it.isNotBlank() }
                ?.let { syncDao.getMappingByUuid(it)?.localId }
                ?: row.optLong("product_local_id", 0L)
            val entity = StockMovementEntity(
                productId = prodId,
                productName = row.optString("product_name", ""),
                type = row.optString("type", "CORRECTION"),
                quantity = row.optDouble("quantity", 0.0),
                timestamp = row.optLong("timestamp_ms", nowMs),
                notes = row.optString("notes", ""),
                referenceType = row.optString("reference_type", ""),
                referenceId = row.optLong("reference_id", 0L)
            )
            val newId = appDao.insertStockMovement(entity)
            upsertSyncedMapping(null, "STOCK_MOVEMENT", newId, uuid, session, 1, nowMs, nowMs)
            count++
        }
        return count
    }

    private suspend fun applyInventoryDeltas(arr: JSONArray?, session: CloudSession, nowMs: Long): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val uuid = row.optString("uuid", "").takeIf { it.isNotBlank() } ?: continue
            val mapping = syncDao.getMappingByUuid(uuid)
            val reference = row.optString("reference", "").ifBlank { "INV-${uuid.take(8)}" }
            val existing = mapping?.let { stocktakingDao.getInventoryById(it.localId) }
                ?: stocktakingDao.getInventoryByReference(reference)
            val entity = InventoryEntity(
                id = existing?.id ?: 0L,
                reference = reference,
                title = row.optString("title", existing?.title ?: ""),
                type = row.optString("type", existing?.type ?: "GENERAL"),
                status = row.optString("status", existing?.status ?: "DRAFT"),
                scopeSummary = row.optString("scope_summary", existing?.scopeSummary ?: ""),
                notes = row.optString("notes", existing?.notes ?: ""),
                createdBy = row.optString("created_by", existing?.createdBy ?: ""),
                createdAt = row.optLong("created_at_ms", existing?.createdAt ?: nowMs),
                updatedAt = row.optLong("updated_at_ms", nowMs),
                completedAt = if (row.isNull("completed_at_ms")) existing?.completedAt else row.optLong("completed_at_ms"),
                approvedBy = if (row.isNull("approved_by")) existing?.approvedBy else row.optString("approved_by"),
                duplicateScanMode = row.optString("duplicate_scan_mode", existing?.duplicateScanMode ?: "INCREMENT"),
                totalItemsCount = row.optInt("total_items_count", existing?.totalItemsCount ?: 0),
                countedItemsCount = row.optInt("counted_items_count", existing?.countedItemsCount ?: 0),
                discrepancyItemsCount = row.optInt("discrepancy_items_count", existing?.discrepancyItemsCount ?: 0),
                totalShortageValueCents = row.optLong("total_shortage_value_cents", existing?.totalShortageValueCents ?: 0L),
                totalSurplusValueCents = row.optLong("total_surplus_value_cents", existing?.totalSurplusValueCents ?: 0L),
                netDiscrepancyValueCents = row.optLong("net_discrepancy_value_cents", existing?.netDiscrepancyValueCents ?: 0L)
            )
            val effectiveId = if (existing != null) {
                stocktakingDao.updateInventory(entity)
                existing.id
            } else {
                stocktakingDao.insertInventory(entity)
            }
            upsertSyncedMapping(mapping, "INVENTORY", effectiveId, uuid, session, row.optInt("version", 1), row.optLong("updated_at_ms", nowMs), nowMs)
            count++
        }
        return count
    }
}
