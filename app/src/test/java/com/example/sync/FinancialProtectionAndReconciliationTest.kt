package com.example.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 Verification Suite:
 * 1. Posted/synced sale and purchase invoices reject direct financial edits and hard deletions.
 * 2. Independent VOID, RETURN, and SETTLE accounting operations succeed and emit distinct sync events.
 * 3. Device-to-cloud financial reconciliation verifies exact cashbox, debts, and stock parity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FinancialProtectionAndReconciliationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sessionStore: CloudSessionStore

    private val managerUser = UserEntity(
        id = 1L,
        username = "Manager",
        passwordHash = "hash",
        role = UserRole.MANAGER
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sessionStore = CloudSessionStore(context)
        sessionStore.saveSession(
            CloudSession(
                serverUrl = "https://api.rmpos.test",
                accessToken = "fin-jwt-token",
                refreshToken = "fin-refresh-token",
                userEmail = "manager@shop.ma",
                activeMerchantId = "22",
                activeStoreId = "202"
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
        sessionStore.clearAuthKeepServerUrl()
    }

    private fun buildAcceptingTransport(
        pushedActions: MutableList<Pair<String, String>>,
        reconcileSupplier: () -> CloudMigrationSummaryResponse = { CloudMigrationSummaryResponse(ok = true) }
    ) = object : CloudSyncTransport {
        override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
            CloudLoginResponse(ok = true)

        override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
            val results = operations.map { op ->
                pushedActions.add(op.entityType to op.action)
                CloudPushItemResult(op.operationUuid, op.idempotencyKey, "APPLIED", 500L)
            }
            return CloudPushResponse(ok = true, serverTimeMs = 1760000500000L, latestSequence = 500L, results = results)
        }

        override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
            CloudPullResponse(ok = true, nextCursor = sinceSequence)

        override suspend fun fetchMigrationSummary(session: CloudSession) = reconcileSupplier()
        override suspend fun fetchReconciliation(session: CloudSession) = reconcileSupplier()
        override suspend fun logout(session: CloudSession) {}
    }

    @Test
    fun `posted sale invoice blocks direct edit and delete while allowing independent settle return and void`() = runBlocking {
        val pushedActions = mutableListOf<Pair<String, String>>()
        val transport = buildAcceptingTransport(pushedActions)
        val syncManager = SyncManager(context, db, sessionStore, transport)
        val repo = PosRepository(db.appDao(), db, onLocalMutation = syncManager::onLocalEntityCommitted)

        val prodId = db.appDao().insertProduct(
            ProductEntity(
                barcode = "FIN-SALE-1",
                name = "قهوة مطحونة",
                categoryId = 0L,
                unit = "علبة",
                purchasePrice = 1000L,
                sellPrice = 2000L,
                currentStock = 20.0,
                minStock = 2.0
            )
        )
        val customerId = repo.saveCustomer(CustomerEntity(name = "زبون آجل", phone = "0601010101"))

        val sale = repo.recordSaleInvoice(
            sale = SaleEntity(
                invoiceNumber = "F-1001",
                timestamp = 1760000100000L,
                cashierName = "Manager",
                customerId = customerId,
                customerName = "زبون آجل",
                totalAmount = 4000L,
                discountAmount = 0L,
                discountType = "VALUE",
                paidAmount = 1000L,
                changeAmount = 0L,
                paymentMethod = "CREDIT"
            ),
            items = listOf(
                SaleItemEntity(
                    saleId = 0L,
                    productId = prodId,
                    productName = "قهوة مطحونة",
                    quantity = 2.0,
                    unitPrice = 2000L,
                    totalLinePrice = 4000L,
                    unitCost = 1000L
                )
            ),
            currentUser = managerUser
        )

        // Post/sync the invoice to cloud
        val push1 = syncManager.syncRepository.pushPendingOutbox("DEV-FIN-1")
        assertTrue(push1.ok)
        assertTrue(db.syncDao().isEntitySynced("SALE", sale.id) > 0)

        // 1. Direct edit on posted sale MUST fail
        try {
            repo.updateSaleInvoice(sale.copy(totalAmount = 1000L), emptyList())
            fail("Posted sale invoice must reject direct updateSaleInvoice")
        } catch (_: IllegalStateException) {
            // Expected financial protection
        }

        // 2. Direct delete on posted sale MUST fail
        try {
            repo.deleteSaleInvoice(sale.id, currentUser = managerUser)
            fail("Posted sale invoice must reject direct deleteSaleInvoice")
        } catch (_: IllegalStateException) {
            // Expected financial protection
        }

        // 3. Independent SETTLE, RETURN, and VOID operations MUST succeed and enqueue dedicated actions
        pushedActions.clear()
        val settlement = repo.settleSaleInvoice(sale.id, amountCents = 1500L, paymentMethod = "CASH", cashierName = "Manager")
        assertEquals(1500L, settlement.amount)

        repo.recordCustomerReturn(
            saleId = sale.id,
            productId = prodId,
            productName = "قهوة مطحونة",
            quantity = 1.0,
            refundAmount = 20.0,
            isCreditRefund = true,
            customerId = customerId
        )

        repo.voidSaleInvoice(sale.id)
        assertTrue(db.appDao().getSaleById(sale.id)!!.isVoided)

        val push2 = syncManager.syncRepository.pushPendingOutbox("DEV-FIN-1")
        assertTrue(push2.ok)
        assertTrue("SETTLE must be synced independently", ("SALE" to "SETTLE") in pushedActions)
        assertTrue("CUSTOMER_PAYMENT must be synced independently", ("CUSTOMER_PAYMENT" to "CREATE") in pushedActions)
        assertTrue("RETURN must be synced independently", ("SALE" to "RETURN") in pushedActions)
        assertTrue("VOID must be synced independently", ("SALE" to "VOID") in pushedActions)
    }

    @Test
    fun `posted purchase invoice blocks direct edit and delete while allowing independent settle return and void`() = runBlocking {
        val pushedActions = mutableListOf<Pair<String, String>>()
        val transport = buildAcceptingTransport(pushedActions)
        val syncManager = SyncManager(context, db, sessionStore, transport)
        val repo = PosRepository(db.appDao(), db, onLocalMutation = syncManager::onLocalEntityCommitted)

        val prodId = db.appDao().insertProduct(
            ProductEntity(
                barcode = "FIN-PUR-1",
                name = "دقيق ممتاز",
                categoryId = 0L,
                unit = "كيس",
                purchasePrice = 5000L,
                sellPrice = 6500L,
                currentStock = 10.0,
                minStock = 2.0
            )
        )
        val supplierId = repo.saveSupplier(SupplierEntity(name = "مورد رئيسي", phone = "0602020202"))

        val purchaseId = repo.recordPurchaseInvoice(
            purchase = PurchaseEntity(
                timestamp = 1760000200000L,
                supplierId = supplierId,
                supplierName = "مورد رئيسي",
                totalAmount = 10000L,
                paidAmount = 4000L,
                invoiceNumber = "PUR-501"
            ),
            items = listOf(
                PurchaseItemEntity(
                    purchaseId = 0L,
                    productId = prodId,
                    productName = "دقيق ممتاز",
                    quantity = 2.0,
                    unitPrice = 5000L
                )
            ),
            currentUser = managerUser
        )

        val push1 = syncManager.syncRepository.pushPendingOutbox("DEV-FIN-2")
        assertTrue(push1.ok)
        assertTrue(db.syncDao().isEntitySynced("PURCHASE", purchaseId) > 0)

        val storedPurchase = db.appDao().getPurchaseById(purchaseId)!!
        try {
            repo.updatePurchaseInvoice(storedPurchase.copy(totalAmount = 1000L), emptyList())
            fail("Posted purchase invoice must reject direct updatePurchaseInvoice")
        } catch (_: IllegalStateException) {
            // Expected
        }

        try {
            repo.deletePurchaseInvoice(purchaseId, currentUser = managerUser)
            fail("Posted purchase invoice must reject direct deletePurchaseInvoice")
        } catch (_: IllegalStateException) {
            // Expected
        }

        pushedActions.clear()
        repo.settlePurchaseInvoice(purchaseId, amountCents = 2000L, paymentMethod = "CASH", cashierName = "Manager")
        repo.recordSupplierReturn(purchaseId, prodId, "دقيق ممتاز", 1.0, 50.0, supplierId)
        repo.voidPurchaseInvoice(purchaseId)
        assertTrue(db.appDao().getPurchaseById(purchaseId)!!.isVoided)

        val push2 = syncManager.syncRepository.pushPendingOutbox("DEV-FIN-2")
        assertTrue(push2.ok)
        assertTrue(("PURCHASE" to "SETTLE") in pushedActions)
        assertTrue(("SUPPLIER_PAYMENT" to "CREATE") in pushedActions)
        assertTrue(("PURCHASE" to "RETURN") in pushedActions)
        assertTrue(("PURCHASE" to "VOID") in pushedActions)
    }

    @Test
    fun `reconcileWithCloud confirms exact parity and flags cash debt or stock drift`() = runBlocking {
        val dao = db.appDao()
        dao.insertProduct(
            ProductEntity(
                id = 1L, barcode = "REC-1", name = "زيت", categoryId = 0L, unit = "لتر",
                purchasePrice = 1000L, sellPrice = 1500L, currentStock = 12.0, minStock = 2.0
            )
        )
        dao.insertCustomer(CustomerEntity(id = 1L, name = "زبون 1", phone = "0611", balance = 2500L))
        dao.insertSupplier(SupplierEntity(id = 1L, name = "مورد 1", phone = "0622", debtBalance = 1800L))
        dao.insertSale(
            SaleEntity(
                id = 1L, invoiceNumber = "R-01", timestamp = 1760000300000L, cashierName = "Manager",
                customerId = 1L, customerName = "زبون 1", totalAmount = 6000L, discountAmount = 0L,
                discountType = "VALUE", paidAmount = 3500L, changeAmount = 0L, paymentMethod = "CREDIT"
            )
        )
        dao.insertPurchase(
            PurchaseEntity(
                id = 1L, timestamp = 1760000301000L, supplierId = 1L, supplierName = "مورد 1",
                totalAmount = 3000L, paidAmount = 1200L, invoiceNumber = "PR-01"
            )
        )
        dao.insertExpense(
            ExpenseEntity(id = 1L, title = "نقل", amount = 500L, timestamp = 1760000302000L, category = "نقل")
        )
        // Net cash flow = 3500 - 1200 - 500 = 1800

        var cloudSummary = CloudMigrationSummaryResponse(
            ok = true,
            activeSalesCents = 6000L,
            paidSalesCents = 3500L,
            activePurchasesCents = 3000L,
            paidPurchasesCents = 1200L,
            expensesCents = 500L,
            customerDebtsCents = 2500L,
            supplierDebtsCents = 1800L,
            netCashFlowCents = 1800L,
            totalStockUnits = 12.0
        )

        val transport = buildAcceptingTransport(mutableListOf()) { cloudSummary }
        val syncRepo = SyncRepository(db, sessionStore, transport)

        val matched = syncRepo.reconcileWithCloud()
        assertTrue("Exact ledger parity must pass reconciliation", matched.ok)
        assertTrue(matched.isFullyMatched)
        assertTrue(matched.discrepancies.isEmpty())
        assertEquals(1800L, matched.localNetCashFlowCents)

        // Introduce a 100 cent customer debt drift & 1 unit stock drift on cloud
        cloudSummary = cloudSummary.copy(customerDebtsCents = 2400L, totalStockUnits = 11.0)
        val drifted = syncRepo.reconcileWithCloud()
        assertTrue(drifted.ok)
        assertFalse("Drift in debts or stock must be detected", drifted.isFullyMatched)
        assertEquals(2, drifted.discrepancies.size)
    }
}
