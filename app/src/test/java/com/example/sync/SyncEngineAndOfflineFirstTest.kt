package com.example.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncEngineAndOfflineFirstTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sessionStore: CloudSessionStore

    private val managerUser = UserEntity(
        id = 1L,
        username = "Admin",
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
                accessToken = "test-jwt-token",
                refreshToken = "test-refresh-token",
                userEmail = "owner@shop.ma",
                activeMerchantId = "10",
                activeMerchantName = "Atlas Market",
                activeStoreId = "101",
                activeStoreName = "Main Branch"
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
        sessionStore.clearAuthKeepServerUrl()
    }

    @Test
    fun `offline POS sale enqueues outbox survives network failure and deduplicates on retry`() = runBlocking {
        var simulateOffline = true
        val receivedIdempotencyKeys = mutableListOf<String>()
        val pushedEntityTypes = mutableSetOf<String>()

        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                if (simulateOffline) {
                    return CloudPushResponse(ok = false, httpCode = 0, errorCode = "NETWORK_ERROR", errorMessage = "Offline")
                }
                val results = operations.map { op ->
                    pushedEntityTypes.add(op.entityType)
                    val alreadySeen = op.idempotencyKey in receivedIdempotencyKeys
                    receivedIdempotencyKeys.add(op.idempotencyKey)
                    CloudPushItemResult(
                        operationUuid = op.operationUuid,
                        idempotencyKey = op.idempotencyKey,
                        status = if (alreadySeen) "DUPLICATE_IGNORED" else "APPLIED",
                        serverSequence = 100L
                    )
                }
                return CloudPushResponse(ok = true, serverTimeMs = 1760000005000L, latestSequence = 100L, results = results)
            }

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = true, nextCursor = sinceSequence)

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncManager = SyncManager(context, db, sessionStore, fakeTransport)
        val repo = PosRepository(db.appDao(), db, onLocalMutation = syncManager::onLocalEntityCommitted)

        // 1. Create product & sale while completely offline
        repo.saveCategory(CategoryEntity(id = 1, name = "بقالة"))
        repo.saveProduct(
            ProductEntity(
                id = 1,
                barcode = "6110001",
                name = "سكر 1كغ",
                categoryId = 1,
                categoryName = "بقالة",
                unit = "كغ",
                purchasePrice = 500,
                sellPrice = 700,
                currentStock = 50.0,
                minStock = 5.0
            )
        )
        val savedSale = repo.recordSaleInvoice(
            sale = SaleEntity(
                invoiceNumber = "0001",
                timestamp = 1760000000000L,
                cashierName = "Admin",
                customerName = "عميل نقدي",
                totalAmount = 1400,
                discountAmount = 0L,
                discountType = "VALUE",
                paidAmount = 1400,
                changeAmount = 0L,
                paymentMethod = "CASH"
            ),
            items = listOf(
                SaleItemEntity(
                    saleId = 0,
                    productId = 1,
                    productName = "سكر 1كغ",
                    quantity = 2.0,
                    unitPrice = 700,
                    totalLinePrice = 1400,
                    unitCost = 500
                )
            ),
            currentUser = managerUser
        )
        assertTrue("Local offline sale must succeed immediately", savedSale.id > 0L)
        assertTrue("Outbox must contain pending operations", db.syncDao().getUnsyncedOutboxCount() >= 4)

        // 2. First sync attempt while offline fails safely with exponential backoff
        val failedAttempt = syncManager.syncRepository.pushPendingOutbox("DEV-TEST-01", nowMs = 1000L)
        assertFalse(failedAttempt.ok)
        assertTrue(failedAttempt.failedCount >= 4)

        // 3. Reconnect and retry: all queued operations sync cleanly (including STOCK_MOVEMENT)
        simulateOffline = false
        syncManager.syncRepository.retryFailedOperations(nowMs = 2000L)
        val successAttempt = syncManager.syncRepository.pushPendingOutbox("DEV-TEST-01", nowMs = 2000L)
        assertTrue(successAttempt.ok)
        assertTrue(successAttempt.pushedCount >= 4)
        assertEquals(0, db.syncDao().getUnsyncedOutboxCount())
        assertTrue("Sale must be pushed", "SALE" in pushedEntityTypes)
        assertTrue("Product stock update must be pushed", "PRODUCT" in pushedEntityTypes)
        assertTrue("Stock movement must be pushed", "STOCK_MOVEMENT" in pushedEntityTypes)

        // 4. Re-enqueuing deterministic CREATE for the same SALE produces the exact same idempotency key and is blocked locally
        syncManager.syncRepository.enqueueLocalMutation(
            entityType = "SALE",
            localId = savedSale.id,
            action = "CREATE",
            payloadJson = """{"invoice_number":"0001","total_amount":1400}"""
        )
        assertEquals("Duplicate CREATE for same sale must not create duplicate outbox row", 0, db.syncDao().getUnsyncedOutboxCount())
    }

    @Test
    fun `stale SYNCING outbox rows recover after crash without data loss`() = runBlocking {
        val pushedOps = mutableListOf<String>()
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                val results = operations.map { op ->
                    pushedOps.add(op.operationUuid)
                    CloudPushItemResult(op.operationUuid, op.idempotencyKey, "APPLIED", 200L)
                }
                return CloudPushResponse(ok = true, serverTimeMs = 1760000090000L, latestSequence = 200L, results = results)
            }

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = true, nextCursor = sinceSequence)

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        syncRepo.enqueueLocalMutation("EXPENSE", 99L, "UPSERT", """{"title":"Electricité","amount":8500}""")
        val stuckOp = db.syncDao().getReadyOutboxBatch(
            merchantId = "10",
            storeId = "101",
            nowMs = Long.MAX_VALUE,
            limit = 10
        ).first()
        // Simulate process crash while operation was marked SYNCING
        db.syncDao().updateOutboxStatusBatch(listOf(stuckOp.id), "SYNCING", updatedAt = 1000L)
        assertEquals(
            0,
            db.syncDao().getReadyOutboxBatch(merchantId = "10", storeId = "101", nowMs = Long.MAX_VALUE, limit = 10).size
        )

        // Next sync run must automatically recover stale SYNCING rows and push them cleanly
        val res = syncRepo.pushPendingOutbox("DEV-CRASH-RECOVERY", nowMs = 5000L)
        assertTrue(res.ok)
        assertEquals(1, res.pushedCount)
        assertEquals(listOf(stuckOp.operationUuid), pushedOps)
        assertEquals(0, db.syncDao().getUnsyncedOutboxCount())
    }

    @Test
    fun `financial invoice collision records accounting conflict instead of silent Last-Write-Wins`() = runBlocking {
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                val results = operations.map { op ->
                    CloudPushItemResult(
                        operationUuid = op.operationUuid,
                        idempotencyKey = op.idempotencyKey,
                        status = "CONFLICT",
                        serverSequence = 55L,
                        conflictCode = "INVOICE_NUMBER_COLLISION",
                        conflictReason = "Invoice 0010 already exists on server with different UUID",
                        serverPayloadJson = """{"existing_uuid":"server-uuid-999"}"""
                    )
                }
                return CloudPushResponse(ok = true, serverTimeMs = 1760000010000L, latestSequence = 55L, results = results)
            }

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = true, nextCursor = sinceSequence)

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        syncRepo.enqueueLocalMutation("SALE", 10L, "CREATE", """{"invoice_number":"0010","total_amount":2500}""")
        val res = syncRepo.pushPendingOutbox("DEV-02")

        assertEquals(1, res.conflictCount)
        val openConflicts = db.syncDao().getOpenConflictsList()
        assertEquals(1, openConflicts.size)
        assertEquals("INVOICE_NUMBER_COLLISION", openConflicts[0].conflictCode)
        assertEquals("SALE", openConflicts[0].entityType)
        assertEquals(
            SyncConflictResolver.ConflictDecision.RECORD_CONFLICT_MANUAL_ACCOUNTING,
            SyncConflictResolver.decide("SALE", "INVOICE_NUMBER_COLLISION")
        )
    }

    @Test
    fun `paginated pull applies products sales with items purchases with items expenses payments stock movements and inventories`() = runBlocking {
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>) =
                CloudPushResponse(ok = true)

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int): CloudPullResponse {
                return if (sinceSequence == 0L) {
                    val page1 = JSONObject().apply {
                        put("categories", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-cat-1")
                            put("name", "مشروبات سحابية")
                        }))
                        put("products", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-prod-1")
                            put("barcode", "6119999")
                            put("name", "شاي أخضر سحابي")
                            put("sell_price_cents", 1800L)
                            put("purchase_price_cents", 1200L)
                            put("current_stock", 40.0)
                            put("min_stock", 5.0)
                            put("version", 2)
                            put("updated_at_ms", 1760000020000L)
                        }))
                        put("customers", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-cust-1")
                            put("name", "عميل فرع 2")
                            put("phone", "0622334455")
                            put("balance_cents", 1500L)
                        }))
                        put("suppliers", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-sup-1")
                            put("name", "مورد فرع 2")
                            put("phone", "0655667788")
                            put("debt_balance_cents", 3000L)
                        }))
                    }
                    CloudPullResponse(ok = true, nextCursor = 50L, hasMore = true, deltasJson = page1)
                } else {
                    val page2 = JSONObject().apply {
                        put("sales", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-sale-1")
                            put("invoice_number", "BR2-0001")
                            put("timestamp_ms", 1760000030000L)
                            put("cashier_name", "Cashier2")
                            put("customer_name", "عميل فرع 2")
                            put("total_amount_cents", 3600L)
                            put("paid_amount_cents", 3600L)
                            put("payment_method", "CASH")
                            put("is_voided", 0)
                            put("items", JSONArray().put(JSONObject().apply {
                                put("product_name", "شاي أخضر سحابي")
                                put("quantity", 2.0)
                                put("unit_price_cents", 1800L)
                                put("total_line_price_cents", 3600L)
                                put("unit_cost_cents", 1200L)
                            }))
                        }))
                        put("purchases", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-pur-1")
                            put("invoice_number", "PUR-BR2-01")
                            put("timestamp_ms", 1760000031000L)
                            put("supplier_name", "مورد فرع 2")
                            put("total_amount_cents", 12000L)
                            put("paid_amount_cents", 9000L)
                            put("is_voided", 0)
                            put("items", JSONArray().put(JSONObject().apply {
                                put("product_name", "شاي أخضر سحابي")
                                put("quantity", 10.0)
                                put("unit_price_cents", 1200L)
                            }))
                        }))
                        put("expenses", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-exp-1")
                            put("title", "فاتورة ماء")
                            put("amount_cents", 4500L)
                            put("timestamp_ms", 1760000032000L)
                            put("category", "فواتير")
                        }))
                        put("customer_payments", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-cpay-1")
                            put("customer_name", "عميل فرع 2")
                            put("amount_cents", 500L)
                            put("payment_method", "CASH")
                            put("timestamp_ms", 1760000033000L)
                            put("cashier_name", "Cashier2")
                        }))
                        put("supplier_payments", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-spay-1")
                            put("supplier_name", "مورد فرع 2")
                            put("amount_cents", 1000L)
                            put("payment_method", "CASH")
                            put("timestamp_ms", 1760000034000L)
                            put("cashier_name", "Manager")
                        }))
                        put("stock_movements", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-sm-1")
                            put("product_name", "شاي أخضر سحابي")
                            put("type", "SALE")
                            put("quantity", -2.0)
                            put("timestamp_ms", 1760000035000L)
                            put("notes", "مزامنة فرع 2")
                        }))
                        put("inventories", JSONArray().put(JSONObject().apply {
                            put("uuid", "cloud-inv-1")
                            put("reference", "INV-2026-001")
                            put("title", "جرد شهري")
                            put("type", "GENERAL")
                            put("status", "COMPLETED")
                            put("created_at_ms", 1760000036000L)
                            put("updated_at_ms", 1760000036000L)
                        }))
                    }
                    CloudPullResponse(ok = true, nextCursor = 99L, hasMore = false, deltasJson = page2)
                }
            }

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        val pull = syncRepo.pullRemoteDeltas("DEV-03")
        assertTrue(pull.ok)
        assertEquals(11, pull.pulledCount)
        assertEquals(99L, db.syncDao().getCursor("10", "101")?.lastServerSequence)

        // Verify all 11 pulled entity streams exist locally
        assertEquals("شاي أخضر سحابي", db.appDao().getProductByBarcode("6119999")?.name)
        val pulledSale = db.appDao().getSaleByInvoiceNumber("BR2-0001")
        assertNotNull("Remote sale must be materialized locally", pulledSale)
        assertEquals(1, db.appDao().getSaleItems(pulledSale!!.id).size)
        assertEquals(1, db.appDao().getAllPurchasesList().size)
        assertEquals(1, db.appDao().getPurchaseItems(db.appDao().getAllPurchasesList().first().id).size)
        assertEquals(1, db.appDao().getAllExpensesList().size)
        assertEquals(1, db.appDao().getAllCustomerPaymentsList().size)
        assertEquals(1, db.appDao().getAllSupplierPaymentsList().size)
        assertEquals(1, db.appDao().getAllStockMovementsList().size)
        assertEquals(1, db.stocktakingDao().getAllInventoriesList().size)
    }

    @Test
    fun `suspended merchant response marks session suspended and preserves local outbox`() = runBlocking {
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>) =
                CloudPushResponse(ok = false, httpCode = 403, errorCode = "MERCHANT_SUSPENDED", errorMessage = "Merchant suspended")

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = false, httpCode = 403, errorCode = "MERCHANT_SUSPENDED")

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = false)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        syncRepo.enqueueLocalMutation("EXPENSE", 1L, "UPSERT", """{"title":"Rent","amount":50000}""")
        val res = syncRepo.pushPendingOutbox("DEV-04")
        assertFalse(res.ok)
        assertTrue(res.accountSuspended)
        assertTrue(sessionStore.load().isAccountSuspended)
        assertEquals(1, db.syncDao().getUnsyncedOutboxCount())
    }
}
