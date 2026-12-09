package com.example.sync

/**
 * Accounting-Safe Sync Conflict Policy & Resolver.
 *
 * CRITICAL ACCOUNTING RULE:
 * Financial ledgers (SALE, PURCHASE, CUSTOMER_PAYMENT, SUPPLIER_PAYMENT, STOCK_MOVEMENT, EXPENSE)
 * MUST NEVER use silent Last-Write-Wins (LWW). Any divergence or invoice-number collision is
 * preserved as an explicit [SyncConflictEntity] so accountants/managers can inspect and resolve it
 * through re-numbering or explicit accounting adjustments without losing audit history.
 */
object SyncConflictResolver {

    val IMMUTABLE_FINANCIAL_ENTITIES: Set<String> = setOf(
        "SALE",
        "PURCHASE",
        "CUSTOMER_PAYMENT",
        "SUPPLIER_PAYMENT",
        "STOCK_MOVEMENT",
        "EXPENSE"
    )

    enum class ConflictDecision {
        RECORD_CONFLICT_MANUAL_ACCOUNTING,
        ACCEPT_SERVER_CATALOG_STATE,
        RETRY_WITH_FRESH_VERSION
    }

    fun isFinancialLedger(entityType: String): Boolean {
        return entityType.uppercase() in IMMUTABLE_FINANCIAL_ENTITIES
    }

    /**
     * Determines how to handle a server-reported conflict without ever silently dropping financial data.
     */
    fun decide(
        entityType: String,
        conflictCode: String
    ): ConflictDecision {
        val normalizedType = entityType.uppercase()
        val normalizedCode = conflictCode.uppercase()

        if (isFinancialLedger(normalizedType)) {
            // Never apply silent Last-Write-Wins on invoices, payments, or stock movements.
            return ConflictDecision.RECORD_CONFLICT_MANUAL_ACCOUNTING
        }

        if (normalizedCode == "INVOICE_NUMBER_COLLISION") {
            return ConflictDecision.RECORD_CONFLICT_MANUAL_ACCOUNTING
        }

        // Catalog entities (PRODUCT/CATEGORY/CUSTOMER/SUPPLIER) with version mismatch are also recorded
        // for visibility instead of blind overwrite so price/stock edits are never silently discarded.
        return ConflictDecision.RECORD_CONFLICT_MANUAL_ACCOUNTING
    }

    fun buildConflictRecord(
        op: SyncOutboxEntity,
        result: CloudPushItemResult,
        nowMs: Long = System.currentTimeMillis()
    ): SyncConflictEntity {
        val code = result.conflictCode?.takeIf { it.isNotBlank() } ?: "SYNC_CONFLICT"
        val reason = when (code) {
            "INVOICE_NUMBER_COLLISION" ->
                "تعارض رقم فاتورة بين جهازين (${op.entityType}) — يُمنع الاستبدال التلقائي للحفاظ على السجل المحاسبي."
            "POSTED_INVOICE_IMMUTABLE" ->
                "الفاتورة المرحلة محمية ضد التعديل المباشر (${op.entityType}) — يرجى استخدام عملية إلغاء أو إرجاع أو تسوية مستقلة."
            "PRODUCT_VERSION_MISMATCH" ->
                "تعارض إصدار منتج (${op.entityUuid}) — تم تعديل المنتج من جهاز آخر."
            else ->
                result.conflictReason ?: "تعارض مزامنة يتطلب مراجعة محاسبية."
        }
        return SyncConflictEntity(
            operationUuid = op.operationUuid,
            entityType = op.entityType,
            entityUuid = op.entityUuid,
            localId = op.localId,
            conflictCode = code,
            conflictReason = reason,
            localPayloadJson = op.payloadJson,
            serverPayloadJson = result.serverPayloadJson,
            status = "OPEN",
            createdAt = nowMs
        )
    }

    /**
     * Exponential backoff schedule (30s -> 60s -> 2m -> 5m -> 15m -> 30m cap) for transient network errors.
     */
    fun computeNextRetryTimestamp(retryCount: Int, nowMs: Long = System.currentTimeMillis()): Long {
        val delaySeconds = when {
            retryCount <= 0 -> 30L
            retryCount == 1 -> 60L
            retryCount == 2 -> 120L
            retryCount == 3 -> 300L
            retryCount == 4 -> 900L
            else -> 1800L
        }
        return nowMs + delaySeconds * 1000L
    }
}
