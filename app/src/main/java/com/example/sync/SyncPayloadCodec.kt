package com.example.sync

import com.example.data.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Serializes local Room entities into the exact JSON payloads consumed by
 * `cloud-backend/src/Controllers/SyncController.php`, preserving integer-cent Long values
 * and excluding local password hashes or encryption secrets.
 */
object SyncPayloadCodec {

    fun encodeCategory(c: CategoryEntity, nowMs: Long = System.currentTimeMillis()): String = JSONObject().apply {
        put("local_id", c.id)
        put("name", c.name)
        put("image_uri", c.imageUri ?: JSONObject.NULL)
        put("updated_at_ms", nowMs)
    }.toString()

    fun encodeProduct(p: ProductEntity, categoryUuid: String?, baseVersion: Int = 0): String = JSONObject().apply {
        put("local_id", p.id)
        put("barcode", p.barcode)
        put("name", p.name)
        put("description", p.description)
        put("category_uuid", categoryUuid ?: JSONObject.NULL)
        put("category_id", p.categoryId)
        put("category_name", p.categoryName)
        put("unit", p.unit)
        put("purchase_price", p.purchasePrice)
        put("sell_price", p.sellPrice)
        put("wholesale_price", p.wholesalePrice)
        put("special_price", p.specialPrice)
        put("current_stock", p.currentStock)
        put("min_stock", p.minStock)
        put("sku", p.sku)
        put("tax_rate", p.taxRate)
        put("is_taxable", p.isTaxable)
        put("is_active", p.isActive)
        put("image_uri", p.imageUri ?: JSONObject.NULL)
        put("created_at", p.createdAt)
        put("updated_at", p.updatedAt)
        if (baseVersion > 0) put("base_version", baseVersion)
    }.toString()

    fun encodeCustomer(c: CustomerEntity, nowMs: Long = System.currentTimeMillis()): String = JSONObject().apply {
        put("local_id", c.id)
        put("name", c.name)
        put("phone", c.phone)
        put("address", c.address)
        put("balance", c.balance)
        put("total_purchases", c.totalPurchases)
        put("latitude", c.latitude ?: JSONObject.NULL)
        put("longitude", c.longitude ?: JSONObject.NULL)
        put("geo_radius_meters", c.geoRadiusMeters)
        put("is_geo_location_required", c.isGeoLocationRequired)
        put("customer_number", c.customerNumber)
        put("barcode", c.barcode)
        put("updated_at_ms", nowMs)
    }.toString()

    fun encodeSupplier(s: SupplierEntity, nowMs: Long = System.currentTimeMillis()): String = JSONObject().apply {
        put("local_id", s.id)
        put("name", s.name)
        put("phone", s.phone)
        put("email", s.email)
        put("address", s.address)
        put("debt_balance", s.debtBalance)
        put("updated_at_ms", nowMs)
    }.toString()

    fun encodeSale(
        sale: SaleEntity,
        items: List<SaleItemEntity>,
        customerUuid: String?,
        productUuidMap: Map<Long, String>
    ): String = JSONObject().apply {
        put("local_id", sale.id)
        put("invoice_number", sale.invoiceNumber)
        put("timestamp", sale.timestamp)
        put("cashier_name", sale.cashierName)
        put("customer_uuid", customerUuid ?: JSONObject.NULL)
        put("customer_id", sale.customerId)
        put("customer_name", sale.customerName)
        put("total_amount", sale.totalAmount)
        put("discount_amount", sale.discountAmount)
        put("discount_type", sale.discountType)
        put("paid_amount", sale.paidAmount)
        put("change_amount", sale.changeAmount)
        put("payment_method", sale.paymentMethod)
        put("is_voided", sale.isVoided)
        val arr = JSONArray()
        items.forEach { it ->
            arr.put(
                JSONObject().apply {
                    put("product_uuid", productUuidMap[it.productId] ?: JSONObject.NULL)
                    put("product_id", it.productId)
                    put("product_name", it.productName)
                    put("quantity", it.quantity)
                    put("unit_price", it.unitPrice)
                    put("discount_value", it.discountValue)
                    put("total_line_price", it.totalLinePrice)
                    put("unit_cost", it.unitCost)
                }
            )
        }
        put("items", arr)
    }.toString()

    fun encodePurchase(
        purchase: PurchaseEntity,
        items: List<PurchaseItemEntity>,
        supplierUuid: String?,
        productUuidMap: Map<Long, String>
    ): String = JSONObject().apply {
        put("local_id", purchase.id)
        put("invoice_number", purchase.invoiceNumber)
        put("timestamp", purchase.timestamp)
        put("supplier_uuid", supplierUuid ?: JSONObject.NULL)
        put("supplier_id", purchase.supplierId)
        put("supplier_name", purchase.supplierName)
        put("total_amount", purchase.totalAmount)
        put("paid_amount", purchase.paidAmount)
        put("is_voided", purchase.isVoided)
        val arr = JSONArray()
        items.forEach { it ->
            arr.put(
                JSONObject().apply {
                    put("product_uuid", productUuidMap[it.productId] ?: JSONObject.NULL)
                    put("product_id", it.productId)
                    put("product_name", it.productName)
                    put("quantity", it.quantity)
                    put("unit_price", it.unitPrice)
                }
            )
        }
        put("items", arr)
    }.toString()

    fun encodeStockMovement(m: StockMovementEntity, productUuid: String?): String = JSONObject().apply {
        put("local_id", m.id)
        put("product_uuid", productUuid ?: JSONObject.NULL)
        put("product_id", m.productId)
        put("product_name", m.productName)
        put("type", m.type)
        put("quantity", m.quantity)
        put("timestamp", m.timestamp)
        put("notes", m.notes)
        put("reference_type", m.referenceType)
        put("reference_id", m.referenceId)
    }.toString()

    fun encodeExpense(e: ExpenseEntity): String = JSONObject().apply {
        put("local_id", e.id)
        put("title", e.title)
        put("amount", e.amount)
        put("timestamp", e.timestamp)
        put("category", e.category)
    }.toString()

    fun encodeCustomerPayment(p: CustomerPaymentEntity, customerUuid: String?): String = JSONObject().apply {
        put("local_id", p.id)
        put("customer_uuid", customerUuid ?: JSONObject.NULL)
        put("customer_id", p.customerId)
        put("customer_name", p.customerName)
        put("amount", p.amount)
        put("previous_balance", p.previousBalance)
        put("new_balance", p.newBalance)
        put("payment_method", p.paymentMethod)
        put("notes", p.notes)
        put("timestamp", p.timestamp)
        put("cashier_name", p.cashierName)
        put("sale_id", p.saleId)
    }.toString()

    fun encodeSupplierPayment(p: SupplierPaymentEntity, supplierUuid: String?): String = JSONObject().apply {
        put("local_id", p.id)
        put("supplier_uuid", supplierUuid ?: JSONObject.NULL)
        put("supplier_id", p.supplierId)
        put("supplier_name", p.supplierName)
        put("amount", p.amount)
        put("previous_debt", p.previousDebt)
        put("new_debt", p.newDebt)
        put("payment_method", p.paymentMethod)
        put("notes", p.notes)
        put("timestamp", p.timestamp)
        put("cashier_name", p.cashierName)
        put("purchase_id", p.purchaseId)
    }.toString()

    fun encodeInventory(inv: InventoryEntity): String = JSONObject().apply {
        put("local_id", inv.id)
        put("reference", inv.reference)
        put("title", inv.title)
        put("type", inv.type)
        put("status", inv.status)
        put("scope_summary", inv.scopeSummary)
        put("notes", inv.notes)
        put("created_by", inv.createdBy)
        put("created_at", inv.createdAt)
        put("updated_at", inv.updatedAt)
        put("completed_at", inv.completedAt ?: JSONObject.NULL)
        put("approved_by", inv.approvedBy ?: JSONObject.NULL)
        put("duplicate_scan_mode", inv.duplicateScanMode)
        put("total_items_count", inv.totalItemsCount)
        put("counted_items_count", inv.countedItemsCount)
        put("discrepancy_items_count", inv.discrepancyItemsCount)
        put("total_shortage_value_cents", inv.totalShortageValueCents)
        put("total_surplus_value_cents", inv.totalSurplusValueCents)
        put("net_discrepancy_value_cents", inv.netDiscrepancyValueCents)
    }.toString()

    fun encodeSettings(s: GlobalSettingsEntity): String = JSONObject().apply {
        put("shop_name", s.shopName)
        put("shop_address", s.shopAddress)
        put("shop_phone", s.shopPhone)
        put("tax_number", s.taxNumber)
        put("receipt_header", s.receiptHeader)
        put("receipt_footer", s.receiptFooter)
        put("language", s.language)
        put("currency", s.currency)
        put("allow_negative_stock", s.allowNegativeStock)
    }.toString()

    fun encodeAuditLog(a: AuditLogEntity): String = JSONObject().apply {
        put("local_id", a.id)
        put("action_type", a.actionType)
        put("entity_type", a.entityType)
        put("entity_id", a.entityId)
        put("details", a.details)
        put("username", a.username)
        put("user_role", a.userRole)
        put("timestamp", a.timestamp)
        put("is_critical", a.isCritical)
    }.toString()
}
