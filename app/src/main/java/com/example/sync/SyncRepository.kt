package com.example.sync

import androidx.room.withTransaction
import com.example.data.*
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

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

/**
 * Core Offline-First Sync Repository.
 * - Local SQLCipher Room is always the single source of truth; POS operations succeed immediately offline.
 * - Every mutation is persisted in `sync_outbox` with a unique `operationUuid` and `idempotencyKey`.
 * - Push batches are processed FIFO with exponential backoff and strict no-LWW financial conflict recording.
 * - Pull uses incremental `SyncCursorEntity` and upserts remote deltas without re-enqueuing loops.
 */
class SyncRepository(
    private val database: AppDatabase,
    private val sessionStore: CloudSessionStore,
    private val transport: CloudSyncTransport
) {
    private val syncDao: SyncDao = database.syncDao()
    private val appDao: AppDao = database.appDao()

    fun observePendingCount(): Flow<Int> = syncDao.observePendingCount()
    fun observeFailedCount(): Flow<Int> = syncDao.observeFailedCount()
    fun observeSyncedCount(): Flow<Int> = syncDao.observeSyncedCount()
    fun observeOpenConflicts(): Flow<List<SyncConflictEntity>> = syncDao.observeOpenConflicts()
    fun observeOpenConflictsCount(): Flow<Int> = syncDao.observeOpenConflictsCount()

    /**
     * Returns or creates a stable UUID for a local Room record so every sync/migration
     * reference points to the exact same cloud UUID across retries.
     */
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
     * Works 100% offline. If cloud session is not yet linked to a merchant/store, skips silently.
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
        val mapping = ensureEntityUuid(normalizedType, localId, merchantId, storeId, nowMs)
        val opUuid = UUID.randomUUID().toString()
        val idemKey = idempotencyKeyOverride?.takeIf { it.isNotBlank() }
            ?: "$merchantId:$storeId:$normalizedType:${mapping.uuid}:${action.uppercase()}:$opUuid"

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
            action = action.uppercase(),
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
     * Pushes all ready outbox batches for the active tenant/store.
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

            // Safety: any op omitted by server response returns to FAILED with backoff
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
     * Pulls remote store deltas incrementally via [SyncCursorEntity] and applies catalog/party updates
     * safely into Room without overwriting local unsynced financial ledgers.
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

        val existingCursor = syncDao.getCursor(session.activeMerchantId, session.activeStoreId)
        val sinceSeq = existingCursor?.lastServerSequence ?: 0L
        val resp = transport.pullDeltas(session, deviceId, sinceSeq, limit)
        if (!resp.ok) {
            val suspended = resp.httpCode == 403 && (resp.errorCode == "ACCOUNT_SUSPENDED" || resp.errorCode == "MERCHANT_SUSPENDED")
            if (suspended) sessionStore.markAccountSuspended(true)
            return SyncCycleResult(ok = false, accountSuspended = suspended, errorMessage = resp.errorMessage)
        }

        var pulledCount = 0
        database.withTransaction {
            pulledCount += applyCategoryDeltas(resp.deltasJson.optJSONArray("categories"), session, nowMs)
            pulledCount += applyProductDeltas(resp.deltasJson.optJSONArray("products"), session, nowMs)
            pulledCount += applyCustomerDeltas(resp.deltasJson.optJSONArray("customers"), session, nowMs)
            pulledCount += applySupplierDeltas(resp.deltasJson.optJSONArray("suppliers"), session, nowMs)

            syncDao.upsertCursor(
                SyncCursorEntity(
                    id = existingCursor?.id ?: 0L,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    lastServerSequence = maxOf(sinceSeq, resp.nextCursor),
                    lastPushAt = existingCursor?.lastPushAt ?: 0L,
                    lastPullAt = nowMs,
                    updatedAt = nowMs
                )
            )
        }

        sessionStore.updateLastSyncAt(nowMs)
        return SyncCycleResult(ok = true, pulledCount = pulledCount)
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

    suspend fun retryFailedOperations(nowMs: Long = System.currentTimeMillis()) {
        syncDao.resetFailedOutboxForRetry(nowMs)
    }

    suspend fun markConflictResolved(conflictId: Long, resolutionStatus: String, nowMs: Long = System.currentTimeMillis()) {
        syncDao.resolveConflict(conflictId, resolutionStatus, nowMs)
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
            syncDao.upsertMapping(
                SyncEntityMappingEntity(
                    id = mapping?.id ?: 0L,
                    entityType = "CATEGORY",
                    localId = effectiveId,
                    uuid = uuid,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    syncStatus = SyncStatus.SYNCED.name,
                    version = row.optInt("version", 1),
                    serverUpdatedAt = row.optLong("updated_at_ms", nowMs),
                    localUpdatedAt = nowMs
                )
            )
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
            val entity = ProductEntity(
                id = existingLocal?.id ?: 0L,
                barcode = barcode.ifBlank { existingLocal?.barcode ?: uuid.take(16) },
                name = row.optString("name", existingLocal?.name ?: ""),
                description = row.optString("description", existingLocal?.description ?: ""),
                categoryId = row.optLong("category_local_id", existingLocal?.categoryId ?: 0L),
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
            syncDao.upsertMapping(
                SyncEntityMappingEntity(
                    id = mapping?.id ?: 0L,
                    entityType = "PRODUCT",
                    localId = effectiveId,
                    uuid = uuid,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    syncStatus = SyncStatus.SYNCED.name,
                    version = row.optInt("version", 1),
                    serverUpdatedAt = row.optLong("updated_at_ms", nowMs),
                    localUpdatedAt = nowMs
                )
            )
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
            syncDao.upsertMapping(
                SyncEntityMappingEntity(
                    id = mapping?.id ?: 0L,
                    entityType = "CUSTOMER",
                    localId = effectiveId,
                    uuid = uuid,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    syncStatus = SyncStatus.SYNCED.name,
                    version = row.optInt("version", 1),
                    serverUpdatedAt = row.optLong("updated_at_ms", nowMs),
                    localUpdatedAt = nowMs
                )
            )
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
            syncDao.upsertMapping(
                SyncEntityMappingEntity(
                    id = mapping?.id ?: 0L,
                    entityType = "SUPPLIER",
                    localId = effectiveId,
                    uuid = uuid,
                    merchantId = session.activeMerchantId,
                    storeId = session.activeStoreId,
                    syncStatus = SyncStatus.SYNCED.name,
                    version = row.optInt("version", 1),
                    serverUpdatedAt = row.optLong("updated_at_ms", nowMs),
                    localUpdatedAt = nowMs
                )
            )
            count++
        }
        return count
    }
}
