package com.example.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.example.domain.DomainDatabaseConstraintException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Supermarket POS Repository implementing clean MVVM single-source of truth.
 * Delegates multi-step transactional workflows to domain-focused operation helpers
 * while preserving atomic database transactions and a stable public API.
 */
class PosRepository(
    private val appDao: AppDao,
    private val database: AppDatabase? = null,
    private val stocktakingDao: StocktakingDao? = database?.stocktakingDao(),
    private val onLocalMutation: (suspend (entityType: String, localId: Long, action: String) -> Unit)? = null
) {

    private suspend fun notifySyncMutation(entityType: String, localId: Long, action: String = "UPSERT") {
        if (localId <= 0L && entityType != "SETTINGS") return
        val hook = onLocalMutation ?: return
        runCatching { hook(entityType, localId, action) }
            .onFailure { logError("Sync outbox enqueue skipped for $entityType#$localId", it) }
    }

    private suspend fun notifyStockMovementsForReference(referenceType: String, referenceId: Long) {
        if (onLocalMutation == null || referenceId <= 0L) return
        val movements = appDao.getStockMovementsByReference(referenceType, referenceId)
        for (movement in movements) {
            notifySyncMutation("STOCK_MOVEMENT", movement.id, "CREATE")
        }
    }

    /**
     * Phase 2 Financial Protection:
     * Once a sale or purchase invoice has been posted/synced to the cloud ledger,
     * direct destructive edits or hard deletions are blocked.
     * Accounting corrections must go through independent VOID, RETURN, or SETTLE operations.
     */
    private suspend fun requireInvoiceNotPostedToCloud(entityType: String, localId: Long) {
        if (localId <= 0L) return
        val isSynced = database?.syncDao()?.isEntitySynced(entityType, localId) ?: 0
        if (isSynced > 0) {
            throw IllegalStateException(
                "لا يمكن تعديل أو حذف فاتورة مرحلة للسحابة مباشرة حفاظاً على السجل المالي؛ يرجى استخدام عملية الإلغاء أو الإرجاع أو التسوية المستقلة."
            )
        }
    }

    suspend fun <T> runInTransaction(block: suspend () -> T): T {
        return try {
            val db = database
            if (db != null) {
                db.withTransaction { block() }
            } else {
                block()
            }
        } catch (e: SQLiteConstraintException) {
            throw DomainDatabaseConstraintException(
                message = e.message ?: "Database constraint prevented saving changes",
                cause = e
            )
        }
    }

    private suspend fun getStoreCurrency(): String {
        return appDao.getSettings()?.currency?.trim()?.takeIf { it.isNotBlank() } ?: "MAD"
    }

    private val txRunner: suspend (suspend () -> Any?) -> Any? = { block -> runInTransaction { block() } }
    private val auditLogger: suspend (String, String, String, String, String, String, Boolean) -> Long =
        { actionType, entityType, entityId, details, username, userRole, isCritical ->
            recordAuditLog(actionType, entityType, entityId, details, username, userRole, isCritical)
        }

    private val catalogOps = RepositoryCatalogOperations(appDao, txRunner, ::getStoreCurrency, auditLogger, ::logError, stocktakingDao)
    private val partyFinanceOps = RepositoryPartyAndFinanceOperations(appDao, txRunner, ::getStoreCurrency, auditLogger)
    private val purchaseOps = RepositoryPurchaseOperations(appDao, txRunner, ::getStoreCurrency, auditLogger)
    private val salesOps = RepositorySalesOperations(appDao, txRunner, auditLogger, ::logError)
    private val salesSettlementOps = RepositorySalesSettlementOperations(appDao, txRunner, ::getStoreCurrency, auditLogger)
    private val stocktakingOps: RepositoryStocktakingOperations? = stocktakingDao?.let { dao ->
        RepositoryStocktakingOperations(appDao, dao, txRunner, ::getStoreCurrency, auditLogger)
    }

    private fun requireStocktakingOps(): RepositoryStocktakingOperations =
        stocktakingOps ?: throw IllegalStateException("StocktakingDao is not initialized for PosRepository")

    // Streams
    val categories: Flow<List<CategoryEntity>> = appDao.getAllCategories()
    val products: Flow<List<ProductEntity>> = appDao.getAllProducts()
    val lowStockProducts: Flow<List<ProductEntity>> = appDao.getLowStockProducts()
    val customers: Flow<List<CustomerEntity>> = appDao.getAllCustomers()
    val suppliers: Flow<List<SupplierEntity>> = appDao.getAllSuppliers()
    val sales: Flow<List<SaleEntity>> = appDao.getAllSales()
    val productSalesHistory: Flow<List<ProductSaleHistoryRecord>> = appDao.getAllProductSalesHistory()
    val purchases: Flow<List<PurchaseEntity>> = appDao.getAllPurchases()
    val purchaseItems: Flow<List<PurchaseItemEntity>> = appDao.getAllPurchaseItems()
    val expenses: Flow<List<ExpenseEntity>> = appDao.getAllExpenses()
    val stockMovements: Flow<List<StockMovementEntity>> = appDao.getAllStockMovements()
    val orders: Flow<List<OrderEntity>> = appDao.getAllOrders()
    val ordersWithItems: Flow<List<OrderWithItems>> = appDao.getAllOrdersWithItems()
    val transactions: Flow<List<TransactionEntity>> = appDao.getAllTransactions()
    val transactionsWithItems: Flow<List<TransactionWithItems>> = appDao.getAllTransactionsWithItems()
    val unsyncedTransactions: Flow<List<TransactionEntity>> = appDao.getUnsyncedTransactions()
    val activeCartItems: Flow<List<CartItemEntity>> = appDao.getCartItems("ACTIVE")
    val activeCartTotal: Flow<Double?> = appDao.getCartTotal("ACTIVE")
    val activeCartCount: Flow<Int> = appDao.getCartItemsCount("ACTIVE")
    val cartSessions: Flow<List<String>> = appDao.getAllCartSessions()
    val customerPayments: Flow<List<CustomerPaymentEntity>> = appDao.getAllCustomerPayments()
    val supplierPayments: Flow<List<SupplierPaymentEntity>> = appDao.getAllSupplierPayments()
    val auditLogs: Flow<List<AuditLogEntity>> = appDao.getAllAuditLogs()

    // Paging & Aggregated Streams
    fun getProductsPaged(limit: Int, offset: Int): Flow<List<ProductEntity>> = appDao.getProductsPaged(limit, offset)
    fun getProductsFilteredPaged(query: String, categoryId: Long?, limit: Int, offset: Int): Flow<List<ProductEntity>> =
        appDao.getProductsFilteredPaged(query.trim(), categoryId, limit, offset)
    fun getProductsFilteredCount(query: String, categoryId: Long?): Flow<Int> =
        appDao.getProductsFilteredCountFlow(query.trim(), categoryId)
    fun getProductsTotalCount(): Flow<Int> = appDao.getProductsTotalCountFlow()

    fun getCustomersFilteredPaged(query: String, limit: Int, offset: Int): Flow<List<CustomerEntity>> =
        appDao.getCustomersFilteredPaged(query.trim(), limit, offset)
    fun getCustomersFilteredCount(query: String): Flow<Int> =
        appDao.getCustomersFilteredCountFlow(query.trim())

    fun getSalesPaged(limit: Int, offset: Int): Flow<List<SaleEntity>> = appDao.getSalesPaged(limit, offset)
    fun getSalesFilteredPaged(query: String, statusFilter: String, seller: String, limit: Int, offset: Int): Flow<List<SaleEntity>> =
        appDao.getSalesFilteredPaged(query.trim(), statusFilter, seller, limit, offset)
    fun getSalesFilteredSummary(query: String, statusFilter: String, seller: String): Flow<SalesLedgerSqlSummary> =
        appDao.getSalesFilteredSummaryFlow(query.trim(), statusFilter, seller)
    fun getSalesCountBySeller(): Flow<List<SellerSalesCountRecord>> = appDao.getSalesCountBySellerFlow()

    fun getPurchasesPaged(limit: Int, offset: Int): Flow<List<PurchaseEntity>> = appDao.getPurchasesPaged(limit, offset)
    fun getPurchasesFilteredPaged(query: String, statusFilter: String, limit: Int, offset: Int): Flow<List<PurchaseEntity>> =
        appDao.getPurchasesFilteredPaged(query.trim(), statusFilter, limit, offset)
    fun getPurchasesFilteredSummary(query: String, statusFilter: String): Flow<PurchaseLedgerSqlSummary> =
        appDao.getPurchasesFilteredSummaryFlow(query.trim(), statusFilter)

    fun getCustomerPaymentsPaged(limit: Int, offset: Int): Flow<List<CustomerPaymentEntity>> =
        appDao.getCustomerPaymentsPaged(limit, offset)
    fun getSupplierPaymentsPaged(limit: Int, offset: Int): Flow<List<SupplierPaymentEntity>> =
        appDao.getSupplierPaymentsPaged(limit, offset)

    fun getRecentSales(limit: Int = 10): Flow<List<SaleEntity>> = appDao.getRecentSales(limit)
    fun getActiveSalesCount(): Flow<Int> = appDao.getActiveSalesCountFlow()
    fun getTotalSalesSum(): Flow<Double?> = appDao.getTotalSalesSumFlow()
    fun getSalesForCustomerPaged(customerId: Long, limit: Int = 20, offset: Int = 0): Flow<List<SaleEntity>> =
        appDao.getSalesForCustomerPaged(customerId, limit, offset)
    fun getSalesCountForCustomer(customerId: Long): Flow<Int> = appDao.getSalesCountForCustomerFlow(customerId)
    fun getSalesSumForCustomer(customerId: Long): Flow<Double?> = appDao.getSalesSumForCustomerFlow(customerId)

    fun getStockMovementsPaged(limit: Int, offset: Int): Flow<List<StockMovementEntity>> =
        appDao.getStockMovementsPaged(limit, offset)
    fun getRecentStockMovements(limit: Int = 50): Flow<List<StockMovementEntity>> =
        appDao.getRecentStockMovements(limit)
    fun getStockMovementsCount(): Flow<Int> = appDao.getStockMovementsCountFlow()
    fun getStockMovementsByReferenceTypePaged(refType: String, limit: Int, offset: Int): Flow<List<StockMovementEntity>> =
        appDao.getStockMovementsByReferenceTypePaged(refType, limit, offset)

    companion object {
        private const val TAG = "PosRepository"

        private fun logError(message: String, throwable: Throwable? = null) {
            if (com.example.BuildConfig.DEBUG) {
                android.util.Log.e(TAG, message, throwable)
            }
        }
    }

    data class ImportProductsResult(
        val totalRead: Int,
        val insertedCount: Int,
        val updatedCount: Int,
        val skippedCount: Int,
        val errors: List<String>
    )

    // --- SEEDING, RESET & USERS ---
    suspend fun verifyAndSeedDatabase() = catalogOps.verifyAndSeedDatabase()
    suspend fun wipeAllEntitiesData(currentUser: UserEntity? = null) = catalogOps.wipeAllEntitiesData(currentUser)

    val allUsers: Flow<List<UserEntity>> = appDao.getAllUsers()
    suspend fun getAllUsersList(): List<UserEntity> = appDao.getAllUsersList()
    suspend fun authenticate(username: String, pin: String, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): UserEntity? =
        catalogOps.authenticate(username, pin, ioDispatcher)
    suspend fun getUserByUsername(username: String): UserEntity? = appDao.getUserByUsername(username)
    suspend fun saveUser(user: UserEntity, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): Long =
        catalogOps.saveUser(user, ioDispatcher)
    suspend fun renameSellerReferences(oldUsername: String, newUsername: String) =
        catalogOps.renameSellerReferences(oldUsername, newUsername)
    suspend fun deleteUser(user: UserEntity) = appDao.deleteUser(user.id)

    // --- CATEGORIES & PRODUCTS ---
    suspend fun saveCategory(category: CategoryEntity): Long {
        val id = appDao.insertCategory(category)
        notifySyncMutation("CATEGORY", if (category.id > 0L) category.id else id, "UPSERT")
        return id
    }
    suspend fun updateCategoryImage(categoryId: Long, imageUri: String?) {
        appDao.updateCategoryImage(categoryId, imageUri)
        notifySyncMutation("CATEGORY", categoryId, "UPSERT")
    }
    suspend fun deleteCategory(category: CategoryEntity) = runInTransaction {
        appDao.clearProductsCategory(category.id)
        appDao.deleteCategory(category.id)
        notifySyncMutation("CATEGORY", category.id, "DELETE")
    }

    suspend fun getProductByBarcode(barcode: String): ProductEntity? = appDao.getProductByBarcode(barcode)
    suspend fun getProductById(id: Long): ProductEntity? = appDao.getProductById(id)
    suspend fun getProductsByIds(productIds: List<Long>): List<ProductEntity> = appDao.getProductsByIds(productIds)
    suspend fun updateProductImage(productId: Long, imageUri: String?) {
        appDao.updateProductImage(productId, imageUri)
        notifySyncMutation("PRODUCT", productId, "UPSERT")
    }
    suspend fun saveProduct(product: ProductEntity) {
        catalogOps.saveProduct(product)
        val savedId = if (product.id > 0L) product.id else appDao.getProductByBarcode(product.barcode)?.id ?: 0L
        if (savedId > 0L) notifySyncMutation("PRODUCT", savedId, "UPSERT")
    }
    suspend fun deleteProduct(product: ProductEntity) {
        appDao.deleteProduct(product.id)
        notifySyncMutation("PRODUCT", product.id, "DELETE")
    }
    suspend fun deleteProductsBatch(productIds: List<Long>): Int {
        val deleted = catalogOps.deleteProductsBatch(productIds)
        productIds.forEach { notifySyncMutation("PRODUCT", it, "DELETE") }
        return deleted
    }
    suspend fun importProductsFromExcel(
        rows: List<com.example.util.ProductExcelManager.ProductExcelRow>,
        updateExisting: Boolean
    ): ImportProductsResult = catalogOps.importProductsFromExcel(rows, updateExisting)

    // --- CUSTOMERS, SUPPLIERS & PAYMENTS ---
    suspend fun getCustomerById(id: Long): CustomerEntity? = appDao.getCustomerById(id)
    suspend fun getSupplierById(id: Long): SupplierEntity? = appDao.getSupplierById(id)
    suspend fun getCustomerByBarcode(barcode: String): CustomerEntity? = appDao.getCustomerByBarcode(barcode.trim())
    suspend fun getCustomerByNumber(number: Long): CustomerEntity? = appDao.getCustomerByNumber(number)
    suspend fun insertCustomerPayment(payment: CustomerPaymentEntity): Long {
        val id = appDao.insertCustomerPayment(payment)
        notifySyncMutation("CUSTOMER_PAYMENT", id, "CREATE")
        return id
    }
    suspend fun insertSupplierPayment(payment: SupplierPaymentEntity): Long {
        val id = appDao.insertSupplierPayment(payment)
        notifySyncMutation("SUPPLIER_PAYMENT", id, "CREATE")
        return id
    }
    suspend fun getNextCustomerNumber(): Long = partyFinanceOps.getNextCustomerNumber()
    fun generateCustomerBarcode(shopName: String, customerNumber: Long): String =
        partyFinanceOps.generateCustomerBarcode(shopName, customerNumber)
    suspend fun saveCustomer(customer: CustomerEntity): Long {
        val id = partyFinanceOps.saveCustomer(customer)
        notifySyncMutation("CUSTOMER", if (customer.id > 0L) customer.id else id, "UPSERT")
        return id
    }
    suspend fun deleteCustomer(customerId: Long): Pair<Boolean, String> {
        val res = partyFinanceOps.deleteCustomer(customerId)
        if (res.first) notifySyncMutation("CUSTOMER", customerId, "DELETE")
        return res
    }
    suspend fun deleteCustomersBatch(customerIds: List<Long>): Pair<Int, List<String>> =
        partyFinanceOps.deleteCustomersBatch(customerIds)
    suspend fun adjustCustomerBalance(customerId: Long, amount: Double) {
        appDao.adjustCustomerBalance(customerId, amount)
        notifySyncMutation("CUSTOMER", customerId, "UPSERT")
    }
    suspend fun saveSupplier(supplier: SupplierEntity): Long {
        val id = appDao.insertSupplier(supplier)
        notifySyncMutation("SUPPLIER", if (supplier.id > 0L) supplier.id else id, "UPSERT")
        return id
    }
    suspend fun deleteSupplier(supplierId: Long): Pair<Boolean, String> {
        val res = partyFinanceOps.deleteSupplier(supplierId)
        if (res.first) notifySyncMutation("SUPPLIER", supplierId, "DELETE")
        return res
    }

    suspend fun recordCustomerPayment(customerId: Long, amount: Double, paymentMethod: String, notes: String, cashierName: String): CustomerPaymentEntity? {
        val payment = partyFinanceOps.recordCustomerPayment(customerId, amount, paymentMethod, notes, cashierName)
        if (payment != null) {
            notifySyncMutation("CUSTOMER_PAYMENT", payment.id, "CREATE")
            notifySyncMutation("CUSTOMER", customerId, "UPSERT")
        }
        return payment
    }
    suspend fun deleteCustomerPayment(payment: CustomerPaymentEntity) {
        partyFinanceOps.deleteCustomerPayment(payment)
        notifySyncMutation("CUSTOMER", payment.customerId, "UPSERT")
    }
    suspend fun updateCustomerPayment(paymentId: Long, newAmount: Double, newPaymentMethod: String, newNotes: String) {
        partyFinanceOps.updateCustomerPayment(paymentId, newAmount, newPaymentMethod, newNotes)
        notifySyncMutation("CUSTOMER_PAYMENT", paymentId, "UPDATE")
    }
    suspend fun recordSupplierPayment(supplierId: Long, amount: Double, paymentMethod: String, notes: String, cashierName: String): SupplierPaymentEntity? {
        val payment = partyFinanceOps.recordSupplierPayment(supplierId, amount, paymentMethod, notes, cashierName)
        if (payment != null) {
            notifySyncMutation("SUPPLIER_PAYMENT", payment.id, "CREATE")
            notifySyncMutation("SUPPLIER", supplierId, "UPSERT")
        }
        return payment
    }
    suspend fun deleteSupplierPayment(payment: SupplierPaymentEntity) {
        partyFinanceOps.deleteSupplierPayment(payment)
        notifySyncMutation("SUPPLIER", payment.supplierId, "UPSERT")
    }
    suspend fun updateSupplierPayment(paymentId: Long, newAmount: Double, newPaymentMethod: String, newNotes: String) {
        partyFinanceOps.updateSupplierPayment(paymentId, newAmount, newPaymentMethod, newNotes)
        notifySyncMutation("SUPPLIER_PAYMENT", paymentId, "UPDATE")
    }

    // --- PURCHASES ---
    suspend fun getPurchaseById(id: Long): PurchaseEntity? = appDao.getPurchaseById(id)
    suspend fun getPurchaseItems(purchaseId: Long): List<PurchaseItemEntity> = appDao.getPurchaseItems(purchaseId)
    suspend fun recordPurchaseInvoice(purchase: PurchaseEntity, items: List<PurchaseItemEntity>, currentUser: UserEntity? = null): Long {
        val purchaseId = purchaseOps.recordPurchaseInvoice(purchase, items, currentUser)
        if (purchaseId > 0L) {
            notifySyncMutation("PURCHASE", purchaseId, "CREATE")
            items.map { it.productId }.distinct().forEach { notifySyncMutation("PRODUCT", it, "UPSERT") }
            notifyStockMovementsForReference("PURCHASE", purchaseId)
            if (purchase.supplierId > 0L) notifySyncMutation("SUPPLIER", purchase.supplierId, "UPSERT")
            appDao.getSupplierPaymentsByPurchaseId(purchaseId).forEach { pay ->
                notifySyncMutation("SUPPLIER_PAYMENT", pay.id, "CREATE")
            }
        }
        return purchaseId
    }
    suspend fun voidPurchaseInvoice(purchaseId: Long) {
        val existing = appDao.getPurchaseById(purchaseId)
        val items = appDao.getPurchaseItems(purchaseId)
        purchaseOps.voidPurchaseInvoice(purchaseId)
        notifySyncMutation("PURCHASE", purchaseId, "VOID")
        items.map { it.productId }.distinct().forEach { notifySyncMutation("PRODUCT", it, "UPSERT") }
        notifyStockMovementsForReference("PURCHASE", purchaseId)
        if ((existing?.supplierId ?: 0L) > 0L) notifySyncMutation("SUPPLIER", existing!!.supplierId, "UPSERT")
    }
    suspend fun updatePurchaseInvoice(updatedPurchase: PurchaseEntity, updatedItems: List<PurchaseItemEntity>, recordPaymentDelta: Boolean = false) {
        requireInvoiceNotPostedToCloud("PURCHASE", updatedPurchase.id)
        purchaseOps.updatePurchaseInvoice(updatedPurchase, updatedItems, recordPaymentDelta)
        notifySyncMutation("PURCHASE", updatedPurchase.id, "UPDATE")
    }
    suspend fun settlePurchaseInvoice(purchaseId: Long, amountCents: Long? = null, paymentMethod: String = "CASH", notes: String = "", cashierName: String = ""): SupplierPaymentEntity {
        val payment = purchaseOps.settlePurchaseInvoice(purchaseId, amountCents, paymentMethod, notes, cashierName)
        notifySyncMutation("PURCHASE", purchaseId, "SETTLE")
        notifySyncMutation("SUPPLIER_PAYMENT", payment.id, "CREATE")
        if (payment.supplierId > 0L) notifySyncMutation("SUPPLIER", payment.supplierId, "UPSERT")
        return payment
    }
    suspend fun deletePurchaseInvoice(purchaseId: Long, currentUser: UserEntity? = null) {
        requireInvoiceNotPostedToCloud("PURCHASE", purchaseId)
        purchaseOps.deletePurchaseInvoice(purchaseId, currentUser)
        notifySyncMutation("PURCHASE", purchaseId, "DELETE")
    }
    suspend fun recordSupplierReturn(purchaseId: Long, productId: Long, productName: String, quantity: Double, returnAmount: Double, supplierId: Long) {
        purchaseOps.recordSupplierReturn(purchaseId, productId, productName, quantity, returnAmount, supplierId)
        notifySyncMutation("PURCHASE", purchaseId, "RETURN")
        notifySyncMutation("PRODUCT", productId, "UPSERT")
        notifyStockMovementsForReference("PURCHASE_RETURN", purchaseId)
        if (supplierId > 0L) notifySyncMutation("SUPPLIER", supplierId, "UPSERT")
    }
    suspend fun updatePurchaseTimestamp(purchaseId: Long, newTimestamp: Long) {
        purchaseOps.updatePurchaseTimestamp(purchaseId, newTimestamp)
        notifySyncMutation("PURCHASE", purchaseId, "UPDATE")
    }
    suspend fun updatePurchaseInvoiceNumber(purchaseId: Long, newInvoiceNumber: String): Boolean {
        val ok = purchaseOps.updatePurchaseInvoiceNumber(purchaseId, newInvoiceNumber)
        if (ok) notifySyncMutation("PURCHASE", purchaseId, "UPDATE")
        return ok
    }
    suspend fun updatePurchaseSupplier(purchaseId: Long, newSupplierId: Long, newSupplierName: String) {
        purchaseOps.updatePurchaseSupplier(purchaseId, newSupplierId, newSupplierName)
        notifySyncMutation("PURCHASE", purchaseId, "UPDATE")
    }

    // --- SALES, ORDERS & SETTLEMENTS ---
    suspend fun getSaleById(saleId: Long): SaleEntity? = appDao.getSaleById(saleId)
    suspend fun getSaleItems(saleId: Long): List<SaleItemEntity> = appDao.getSaleItems(saleId)
    suspend fun recordSaleInvoice(sale: SaleEntity, items: List<SaleItemEntity>, currentUser: UserEntity? = null): SaleEntity {
        val saved = salesOps.recordSaleInvoice(sale, items, currentUser)
        notifySyncMutation("SALE", saved.id, "CREATE")
        items.map { it.productId }.distinct().forEach { notifySyncMutation("PRODUCT", it, "UPSERT") }
        notifyStockMovementsForReference("SALE", saved.id)
        if (saved.customerId > 0L) notifySyncMutation("CUSTOMER", saved.customerId, "UPSERT")
        appDao.getCustomerPaymentsBySaleId(saved.id).forEach { pay ->
            notifySyncMutation("CUSTOMER_PAYMENT", pay.id, "CREATE")
        }
        return saved
    }
    suspend fun createOrder(order: OrderEntity, items: List<OrderItemEntity>): OrderEntity = salesOps.createOrder(order, items)
    suspend fun getOrderById(orderId: Long): OrderEntity? = appDao.getOrderById(orderId)
    suspend fun getOrderByNumber(orderNumber: String): OrderEntity? = appDao.getOrderByNumber(orderNumber)
    fun getOrderWithItems(orderId: Long): Flow<OrderWithItems?> = appDao.getOrderWithItems(orderId)
    suspend fun getOrderItems(orderId: Long): List<OrderItemEntity> = appDao.getOrderItems(orderId)
    suspend fun voidOrder(orderId: Long) = salesOps.voidOrder(orderId)
    fun searchProducts(query: String): Flow<List<ProductEntity>> = appDao.searchProducts(query)
    fun getProductsByCategory(catId: Long): Flow<List<ProductEntity>> = appDao.getProductsByCategory(catId)

    suspend fun voidSaleInvoice(saleId: Long) {
        val existing = appDao.getSaleById(saleId)
        val items = appDao.getSaleItems(saleId)
        salesSettlementOps.voidSaleInvoice(saleId)
        notifySyncMutation("SALE", saleId, "VOID")
        items.map { it.productId }.distinct().forEach { notifySyncMutation("PRODUCT", it, "UPSERT") }
        notifyStockMovementsForReference("SALE", saleId)
        if ((existing?.customerId ?: 0L) > 0L) notifySyncMutation("CUSTOMER", existing!!.customerId, "UPSERT")
    }
    suspend fun updateSaleInvoice(updatedSale: SaleEntity, updatedItems: List<SaleItemEntity>, recordPaymentDelta: Boolean = false) {
        requireInvoiceNotPostedToCloud("SALE", updatedSale.id)
        salesSettlementOps.updateSaleInvoice(updatedSale, updatedItems, recordPaymentDelta)
        notifySyncMutation("SALE", updatedSale.id, "UPDATE")
    }
    suspend fun settleSaleInvoice(saleId: Long, amountCents: Long? = null, paymentMethod: String = "CASH", notes: String = "", cashierName: String = ""): CustomerPaymentEntity {
        val payment = salesSettlementOps.settleSaleInvoice(saleId, amountCents, paymentMethod, notes, cashierName)
        notifySyncMutation("SALE", saleId, "SETTLE")
        notifySyncMutation("CUSTOMER_PAYMENT", payment.id, "CREATE")
        if (payment.customerId > 0L) notifySyncMutation("CUSTOMER", payment.customerId, "UPSERT")
        return payment
    }
    suspend fun updateSaleTimestamp(saleId: Long, newTimestamp: Long) {
        salesSettlementOps.updateSaleTimestamp(saleId, newTimestamp)
        notifySyncMutation("SALE", saleId, "UPDATE")
    }
    suspend fun updateSaleInvoiceNumber(saleId: Long, newInvoiceNumber: String): Boolean {
        val ok = salesSettlementOps.updateSaleInvoiceNumber(saleId, newInvoiceNumber)
        if (ok) notifySyncMutation("SALE", saleId, "UPDATE")
        return ok
    }
    suspend fun updateSaleCustomer(saleId: Long, newCustomerId: Long, newCustomerName: String) {
        salesSettlementOps.updateSaleCustomer(saleId, newCustomerId, newCustomerName)
        notifySyncMutation("SALE", saleId, "UPDATE")
    }
    suspend fun deleteSaleInvoice(saleId: Long, currentUser: UserEntity? = null) {
        requireInvoiceNotPostedToCloud("SALE", saleId)
        salesSettlementOps.deleteSaleInvoice(saleId, currentUser)
        notifySyncMutation("SALE", saleId, "DELETE")
    }
    suspend fun getReturnedQuantitiesForSale(saleId: Long): Map<Long, Double> =
        salesSettlementOps.getReturnedQuantitiesForSale(saleId)
    suspend fun recordCustomerReturn(saleId: Long, productId: Long, productName: String, quantity: Double, refundAmount: Double? = null, isCreditRefund: Boolean, customerId: Long) {
        salesSettlementOps.recordCustomerReturn(saleId, productId, productName, quantity, refundAmount, isCreditRefund, customerId)
        notifySyncMutation("SALE", saleId, "RETURN")
        notifySyncMutation("PRODUCT", productId, "UPSERT")
        notifyStockMovementsForReference("SALE_RETURN", saleId)
        if (customerId > 0L) notifySyncMutation("CUSTOMER", customerId, "UPSERT")
    }

    // --- EXPENSES, SETTINGS & METRICS ---
    suspend fun saveExpense(expense: ExpenseEntity): Long {
        val id = appDao.insertExpense(expense)
        notifySyncMutation("EXPENSE", if (expense.id > 0L) expense.id else id, "UPSERT")
        return id
    }
    suspend fun deleteExpense(expense: ExpenseEntity) {
        appDao.deleteExpense(expense.id)
        notifySyncMutation("EXPENSE", expense.id, "DELETE")
    }
    suspend fun getSettings(): GlobalSettingsEntity = appDao.getSettings() ?: GlobalSettingsEntity()
    fun getSettingsFlow(): Flow<GlobalSettingsEntity> = appDao.getSettingsFlow().map { it ?: GlobalSettingsEntity() }
    suspend fun saveSettings(settings: GlobalSettingsEntity) {
        appDao.insertSettings(settings)
        notifySyncMutation("SETTINGS", 1L, "UPSERT")
    }
    suspend fun updateSettings(settings: GlobalSettingsEntity) {
        appDao.insertSettings(settings)
        notifySyncMutation("SETTINGS", 1L, "UPSERT")
    }

    fun getProfitSumForDay(start: Long, end: Long): Flow<Double?> = appDao.getProfitSumBetween(start, end)
    fun getSalesSumForDay(start: Long, end: Long): Flow<Double?> = appDao.getSalesSumBetween(start, end)
    fun getSalesCountForDay(start: Long, end: Long): Flow<Int?> = appDao.getSalesCountBetween(start, end)
    fun getCashSalesSumForDay(start: Long, end: Long): Flow<Double?> = appDao.getCashSalesSumBetween(start, end)
    fun getCardSalesSumForDay(start: Long, end: Long): Flow<Double?> = appDao.getCardSalesSumBetween(start, end)
    fun getExpensesSumForDay(start: Long, end: Long): Flow<Double?> = appDao.getExpensesSumBetween(start, end)
    fun getLowStockCountFlow(): Flow<Int?> = appDao.getLowStockCount()
    fun getTopProductsFlow(): Flow<List<TopProductRecord>> = appDao.getTopSellingProducts()

    // --- TRANSACTIONS & PERSISTENT CART ---
    suspend fun recordTransaction(transaction: TransactionEntity, items: List<TransactionItemEntity>): Long =
        salesOps.recordTransaction(transaction, items)
    suspend fun getTransactionById(txId: Long): TransactionEntity? = appDao.getTransactionById(txId)
    suspend fun getTransactionByNumber(txNumber: String): TransactionEntity? = appDao.getTransactionByNumber(txNumber)
    fun getTransactionWithItems(txId: Long): Flow<TransactionWithItems?> = appDao.getTransactionWithItems(txId)
    suspend fun getTransactionItems(txId: Long): List<TransactionItemEntity> = appDao.getTransactionItems(txId)
    suspend fun getUnsyncedTransactionsList(): List<TransactionEntity> = appDao.getUnsyncedTransactionsList()
    suspend fun markTransactionSynced(txId: Long) = appDao.markTransactionAsSynced(txId)
    suspend fun voidTransaction(txId: Long) = appDao.voidTransaction(txId)
    suspend fun deleteTransaction(txId: Long) = runInTransaction {
        appDao.deleteTransactionItems(txId)
        appDao.deleteTransaction(txId)
    }

    fun getCartItems(sessionId: String = "ACTIVE"): Flow<List<CartItemEntity>> = appDao.getCartItems(sessionId)
    suspend fun getCartItemsList(sessionId: String = "ACTIVE"): List<CartItemEntity> = appDao.getCartItemsList(sessionId)
    suspend fun addToPersistentCart(product: ProductEntity, quantity: Double = 1.0, customPrice: Double? = null, lineDiscount: Double = 0.0, sessionId: String = "ACTIVE") =
        salesOps.addToPersistentCart(product, quantity, customPrice, lineDiscount, sessionId)
    suspend fun updatePersistentCartQuantity(cartItemId: Long, quantity: Double, unitPrice: Double, lineDiscount: Double = 0.0) =
        salesOps.updatePersistentCartQuantity(cartItemId, quantity, unitPrice, lineDiscount)
    suspend fun removePersistentCartItem(cartItemId: Long) = appDao.deleteCartItem(cartItemId)
    suspend fun deleteCartItemByProduct(productId: Long, sessionId: String = "ACTIVE") = appDao.deleteCartItemByProduct(productId, sessionId)
    suspend fun getCartItemByProduct(productId: Long, sessionId: String = "ACTIVE"): CartItemEntity? = appDao.getCartItemByProduct(productId, sessionId)
    suspend fun clearPersistentCart(sessionId: String = "ACTIVE") = appDao.clearCart(sessionId)
    suspend fun holdActiveCart(heldSessionId: String) = appDao.transferCartSession(fromSessionId = "ACTIVE", toSessionId = heldSessionId)
    suspend fun restoreHeldCart(heldSessionId: String) {
        appDao.clearCart("ACTIVE")
        appDao.transferCartSession(fromSessionId = heldSessionId, toSessionId = "ACTIVE")
    }

    // --- AUDIT LOGGING ---
    suspend fun recordAuditLog(
        actionType: String,
        entityType: String,
        entityId: String,
        details: String,
        username: String = "Admin",
        userRole: String = "CASHIER",
        isCritical: Boolean = false
    ): Long = appDao.insertAuditLog(
        AuditLogEntity(
            actionType = actionType,
            entityType = entityType,
            entityId = entityId,
            details = details,
            username = username,
            userRole = userRole,
            timestamp = System.currentTimeMillis(),
            isCritical = isCritical
        )
    )

    fun getAllAuditLogs(): Flow<List<AuditLogEntity>> = appDao.getAllAuditLogs()
    fun getAuditLogsByAction(actionType: String): Flow<List<AuditLogEntity>> = appDao.getAuditLogsByAction(actionType)
    fun getAuditLogsBetween(start: Long, end: Long): Flow<List<AuditLogEntity>> = appDao.getAuditLogsBetween(start, end)

    // --- PHYSICAL INVENTORY / STOCKTAKING (INVENTAIRE) ---
    val allInventories: Flow<List<InventoryEntity>>
        get() = requireStocktakingOps().allInventories
    val activeInventories: Flow<List<InventoryEntity>>
        get() = requireStocktakingOps().activeInventories
    val completedInventories: Flow<List<InventoryEntity>>
        get() = requireStocktakingOps().completedInventories
    val allInventoryAdjustments: Flow<List<InventoryAdjustmentEntity>>
        get() = requireStocktakingOps().allAdjustments

    fun getInventoryByIdFlow(inventoryId: Long): Flow<InventoryEntity?> =
        requireStocktakingOps().getInventoryByIdFlow(inventoryId)

    fun getInventoryItemsFlow(inventoryId: Long): Flow<List<InventoryItemEntity>> =
        requireStocktakingOps().getItemsForInventoryFlow(inventoryId)

    fun getInventoryAdjustmentsFlow(inventoryId: Long): Flow<List<InventoryAdjustmentEntity>> =
        requireStocktakingOps().getAdjustmentsForInventoryFlow(inventoryId)

    fun getProductInventoryAdjustmentsFlow(productId: Long): Flow<List<InventoryAdjustmentEntity>> =
        requireStocktakingOps().getAdjustmentsForProductFlow(productId)

    fun getInventoryDashboardStatsFlow(): Flow<com.example.domain.stocktaking.InventoryDashboardStats> =
        requireStocktakingOps().getDashboardStatsFlow()

    fun getCategoryValuationsFlow(): Flow<List<com.example.domain.stocktaking.CategoryValuationRow>> =
        requireStocktakingOps().getCategoryValuationsFlow()

    fun getSupplierValuationsFlow(): Flow<List<com.example.domain.stocktaking.SupplierValuationRow>> =
        requireStocktakingOps().getSupplierValuationsFlow()

    fun getStockMonitoringFlow(
        slowMovingDays: Int = 30,
        nowMillis: Long = System.currentTimeMillis()
    ): Flow<List<com.example.domain.stocktaking.StockMonitoringItem>> =
        requireStocktakingOps().getStockMonitoringFlow(slowMovingDays, nowMillis)

    suspend fun createInventorySession(
        type: com.example.domain.stocktaking.InventoryType,
        title: String = "",
        notes: String = "",
        categoryIds: List<Long> = emptyList(),
        productIds: List<Long> = emptyList(),
        supplierIds: List<Long> = emptyList(),
        duplicateScanMode: com.example.domain.stocktaking.DuplicateScanMode = com.example.domain.stocktaking.DuplicateScanMode.INCREMENT,
        startImmediately: Boolean = true,
        currentUser: UserEntity? = null
    ): InventoryEntity = requireStocktakingOps().createInventorySession(
        type = type,
        title = title,
        notes = notes,
        categoryIds = categoryIds,
        productIds = productIds,
        supplierIds = supplierIds,
        duplicateScanMode = duplicateScanMode,
        startImmediately = startImmediately,
        currentUser = currentUser
    )

    suspend fun addProductToActiveInventory(
        inventoryId: Long,
        productId: Long,
        currentUser: UserEntity? = null
    ): InventoryItemEntity = requireStocktakingOps().addProductToActiveInventory(inventoryId, productId, currentUser)

    suspend fun updateInventorySessionStatus(
        inventoryId: Long,
        newStatus: com.example.domain.stocktaking.InventoryStatus,
        currentUser: UserEntity? = null
    ): InventoryEntity = requireStocktakingOps().updateSessionStatus(inventoryId, newStatus, currentUser)

    suspend fun updateInventoryDuplicateScanMode(
        inventoryId: Long,
        mode: com.example.domain.stocktaking.DuplicateScanMode,
        currentUser: UserEntity? = null
    ) = requireStocktakingOps().updateDuplicateScanMode(inventoryId, mode, currentUser)

    suspend fun updateInventoryNotes(
        inventoryId: Long,
        notes: String,
        currentUser: UserEntity? = null
    ) = requireStocktakingOps().updateInventoryNotes(inventoryId, notes, currentUser)

    suspend fun recordInventoryItemCount(
        inventoryId: Long,
        productId: Long,
        countedQuantity: Double,
        notes: String? = null,
        currentUser: UserEntity? = null
    ): InventoryItemEntity = requireStocktakingOps().recordItemCount(inventoryId, productId, countedQuantity, notes, currentUser)

    suspend fun clearInventoryItemCount(
        inventoryId: Long,
        productId: Long,
        currentUser: UserEntity? = null
    ): InventoryItemEntity = requireStocktakingOps().clearItemCount(inventoryId, productId, currentUser)

    suspend fun handleInventoryBarcodeScan(
        inventoryId: Long,
        rawBarcode: String,
        incrementBy: Double = 1.0,
        overrideMode: com.example.domain.stocktaking.DuplicateScanMode? = null,
        currentUser: UserEntity? = null
    ): com.example.domain.stocktaking.BarcodeScanOutcome =
        requireStocktakingOps().handleBarcodeScan(inventoryId, rawBarcode, incrementBy, overrideMode, currentUser)

    suspend fun buildInventoryApprovalPreview(inventoryId: Long): com.example.domain.stocktaking.InventoryApprovalPreview =
        requireStocktakingOps().buildApprovalPreview(inventoryId)

    suspend fun approveAndApplyInventory(
        inventoryId: Long,
        reason: String = "",
        currentUser: UserEntity?
    ): InventoryEntity {
        val approved = requireStocktakingOps().approveAndApplyInventory(inventoryId, reason, currentUser)
        notifySyncMutation("INVENTORY", approved.id, "APPROVE")
        stocktakingDao?.getAdjustmentsForInventoryList(approved.id)
            ?.map { it.productId }
            ?.distinct()
            ?.forEach { notifySyncMutation("PRODUCT", it, "UPSERT") }
        notifyStockMovementsForReference("INVENTORY", approved.id)
        return approved
    }

    suspend fun cancelInventorySession(
        inventoryId: Long,
        reason: String = "",
        currentUser: UserEntity?
    ): InventoryEntity = requireStocktakingOps().cancelInventorySession(inventoryId, reason, currentUser)

    suspend fun updateInventorySession(
        inventoryId: Long,
        title: String,
        notes: String,
        duplicateScanMode: com.example.domain.stocktaking.DuplicateScanMode? = null,
        currentUser: UserEntity? = null
    ): InventoryEntity = requireStocktakingOps().updateInventorySession(
        inventoryId = inventoryId,
        title = title,
        notes = notes,
        duplicateScanMode = duplicateScanMode,
        currentUser = currentUser
    )

    suspend fun deleteInventorySession(
        inventoryId: Long,
        revertStockAdjustments: Boolean = false,
        reason: String = "",
        currentUser: UserEntity?
    ): Int = requireStocktakingOps().deleteInventorySession(
        inventoryId = inventoryId,
        revertStockAdjustments = revertStockAdjustments,
        reason = reason,
        currentUser = currentUser
    )

    suspend fun getInventoryHistoricalComparison(inventoryId: Long): com.example.domain.stocktaking.InventoryComparisonSummary? =
        requireStocktakingOps().getHistoricalComparison(inventoryId)
}
