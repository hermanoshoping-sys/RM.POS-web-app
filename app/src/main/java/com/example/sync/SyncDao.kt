package com.example.sync

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncDao {
    // --- Entity UUID Mappings ---
    @Query("SELECT * FROM sync_entity_mappings WHERE entityType = :entityType AND localId = :localId LIMIT 1")
    suspend fun getMappingByLocal(entityType: String, localId: Long): SyncEntityMappingEntity?

    @Query("SELECT * FROM sync_entity_mappings WHERE uuid = :uuid LIMIT 1")
    suspend fun getMappingByUuid(uuid: String): SyncEntityMappingEntity?

    @Query("SELECT * FROM sync_entity_mappings WHERE entityType = :entityType")
    suspend fun getMappingsForEntityType(entityType: String): List<SyncEntityMappingEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMapping(mapping: SyncEntityMappingEntity): Long

    @Query("UPDATE sync_entity_mappings SET syncStatus = :status, version = :version, serverUpdatedAt = :serverUpdatedAt WHERE uuid = :uuid")
    suspend fun markMappingSynced(uuid: String, status: String, version: Int, serverUpdatedAt: Long)

    // --- Outbox Queue ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOutboxIgnore(item: SyncOutboxEntity): Long

    @Query("SELECT * FROM sync_outbox WHERE idempotencyKey = :idempotencyKey LIMIT 1")
    suspend fun getOutboxByIdempotencyKey(idempotencyKey: String): SyncOutboxEntity?

    @Query(
        "SELECT * FROM sync_outbox " +
            "WHERE merchantId = :merchantId AND storeId = :storeId " +
            "AND status IN ('PENDING', 'FAILED') AND nextRetryAt <= :nowMs " +
            "ORDER BY createdAt ASC, id ASC LIMIT :limit"
    )
    suspend fun getReadyOutboxBatch(
        merchantId: String,
        storeId: String,
        nowMs: Long,
        limit: Int = 50
    ): List<SyncOutboxEntity>

    @Query("UPDATE sync_outbox SET status = :status, updatedAt = :updatedAt WHERE id IN (:ids)")
    suspend fun updateOutboxStatusBatch(ids: List<Long>, status: String, updatedAt: Long)

    @Query(
        "UPDATE sync_outbox SET status = :status, retryCount = :retryCount, " +
            "nextRetryAt = :nextRetryAt, lastError = :lastError, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateOutboxFailure(
        id: Long,
        status: String,
        retryCount: Int,
        nextRetryAt: Long,
        lastError: String?,
        updatedAt: Long
    )

    @Query("UPDATE sync_outbox SET status = 'SYNCED', lastError = NULL, updatedAt = :updatedAt WHERE operationUuid = :operationUuid")
    suspend fun markOutboxSyncedByOpUuid(operationUuid: String, updatedAt: Long)

    @Query("UPDATE sync_outbox SET status = 'CONFLICT', lastError = :reason, updatedAt = :updatedAt WHERE operationUuid = :operationUuid")
    suspend fun markOutboxConflictByOpUuid(operationUuid: String, reason: String, updatedAt: Long)

    @Query("UPDATE sync_outbox SET status = 'PENDING', nextRetryAt = 0, updatedAt = :updatedAt WHERE status = 'FAILED'")
    suspend fun resetFailedOutboxForRetry(updatedAt: Long)

    @Query("UPDATE sync_outbox SET status = 'PENDING', nextRetryAt = 0, updatedAt = :updatedAt WHERE status = 'SYNCING'")
    suspend fun recoverStaleSyncingOutbox(updatedAt: Long)

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE entityType = :entityType AND localId = :localId AND status IN ('PENDING', 'FAILED', 'SYNCING')")
    suspend fun hasPendingOutboxForEntity(entityType: String, localId: Long): Int

    @Query("SELECT COUNT(*) FROM sync_entity_mappings WHERE entityType = :entityType AND localId = :localId AND syncStatus = 'SYNCED'")
    suspend fun isEntitySynced(entityType: String, localId: Long): Int

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE status IN ('PENDING', 'SYNCING')")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE status = 'FAILED'")
    fun observeFailedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE status = 'SYNCED'")
    fun observeSyncedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE status IN ('PENDING', 'FAILED', 'SYNCING')")
    suspend fun getUnsyncedOutboxCount(): Int

    @Query("SELECT * FROM sync_outbox ORDER BY id DESC LIMIT :limit")
    suspend fun getRecentOutbox(limit: Int = 100): List<SyncOutboxEntity>

    // --- Cursors ---
    @Query("SELECT * FROM sync_cursors WHERE merchantId = :merchantId AND storeId = :storeId LIMIT 1")
    suspend fun getCursor(merchantId: String, storeId: String): SyncCursorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCursor(cursor: SyncCursorEntity): Long

    // --- Conflicts ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConflict(conflict: SyncConflictEntity): Long

    @Query("SELECT * FROM sync_conflicts WHERE status = 'OPEN' ORDER BY createdAt DESC")
    fun observeOpenConflicts(): Flow<List<SyncConflictEntity>>

    @Query("SELECT COUNT(*) FROM sync_conflicts WHERE status = 'OPEN'")
    fun observeOpenConflictsCount(): Flow<Int>

    @Query("SELECT * FROM sync_conflicts WHERE status = 'OPEN' ORDER BY createdAt DESC")
    suspend fun getOpenConflictsList(): List<SyncConflictEntity>

    @Query("UPDATE sync_conflicts SET status = :status, resolvedAt = :resolvedAt WHERE id = :id")
    suspend fun resolveConflict(id: Long, status: String, resolvedAt: Long)
}
