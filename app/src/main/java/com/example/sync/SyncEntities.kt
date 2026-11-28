package com.example.sync

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Sync lifecycle state for entities and outbox operations.
 */
enum class SyncStatus {
    PENDING,
    SYNCING,
    SYNCED,
    FAILED,
    CONFLICT
}

/**
 * Stable UUID & multi-tenant cloud mapping for every local Room record without altering
 * existing entity schemas or breaking legacy backups/migrations.
 */
@Entity(
    tableName = "sync_entity_mappings",
    indices = [
        Index(value = ["entityType", "localId"], unique = true),
        Index(value = ["uuid"], unique = true),
        Index(value = ["syncStatus"]),
        Index(value = ["merchantId", "storeId"])
    ]
)
data class SyncEntityMappingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val entityType: String,
    val localId: Long,
    val uuid: String,
    val merchantId: String = "",
    val storeId: String = "",
    val syncStatus: String = SyncStatus.PENDING.name,
    val version: Int = 1,
    val serverUpdatedAt: Long = 0L,
    val localUpdatedAt: Long = System.currentTimeMillis(),
    val isDeleted: Boolean = false
)

/**
 * Durable Offline-First outbox queue persisted inside SQLCipher Room.
 * Guarantees idempotent delivery across app restarts, retries, and network outages.
 */
@Entity(
    tableName = "sync_outbox",
    indices = [
        Index(value = ["operationUuid"], unique = true),
        Index(value = ["idempotencyKey"], unique = true),
        Index(value = ["status", "nextRetryAt"]),
        Index(value = ["entityType", "entityUuid"])
    ]
)
data class SyncOutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val operationUuid: String,
    val idempotencyKey: String,
    val merchantId: String,
    val storeId: String,
    val entityType: String,
    val entityUuid: String,
    val localId: Long,
    val action: String, // UPSERT, VOID, DELETE, MIGRATION_UPSERT
    val payloadJson: String,
    val baseVersion: Int = 0,
    val status: String = SyncStatus.PENDING.name,
    val retryCount: Int = 0,
    val nextRetryAt: Long = 0L,
    val lastError: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Tracks incremental pull cursor per (merchantId, storeId) so delta sync resumes cleanly.
 */
@Entity(
    tableName = "sync_cursors",
    indices = [
        Index(value = ["merchantId", "storeId"], unique = true)
    ]
)
data class SyncCursorEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val merchantId: String,
    val storeId: String,
    val lastServerSequence: Long = 0L,
    val lastPushAt: Long = 0L,
    val lastPullAt: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Accounting-safe conflict log. Financial ledgers (SALE, PURCHASE, PAYMENTS, STOCK_MOVEMENT)
 * are never overwritten by silent Last-Write-Wins; they are recorded here for explicit resolution.
 */
@Entity(
    tableName = "sync_conflicts",
    indices = [
        Index(value = ["operationUuid"], unique = true),
        Index(value = ["status", "createdAt"])
    ]
)
data class SyncConflictEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val operationUuid: String,
    val entityType: String,
    val entityUuid: String,
    val localId: Long,
    val conflictCode: String,
    val conflictReason: String,
    val localPayloadJson: String,
    val serverPayloadJson: String?,
    val status: String = "OPEN", // OPEN, RESOLVED_KEEP_SERVER, RESOLVED_RENUMBER, RESOLVED_ADJUSTMENT
    val resolvedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis()
)
