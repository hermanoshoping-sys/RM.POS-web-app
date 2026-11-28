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

        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                if (simulateOffline) {
                    return CloudPushResponse(ok = false, httpCode = 0, errorCode = "NETWORK_ERROR", errorMessage = "Offline")
                }
                val results = operations.map { op ->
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
            )
        )
        assertTrue("Local offline sale must succeed immediately", savedSale.id > 0L)
        assertTrue("Outbox must contain pending operations", db.syncDao().getUnsyncedOutboxCount() >= 3)

        // 2. First sync attempt while offline fails safely with exponential backoff
        val failedAttempt = syncManager.syncRepository.pushPendingOutbox("DEV-TEST-01", nowMs = 1000L)
        assertFalse(failedAttempt.ok)
        assertTrue(failedAttempt.failedCount >= 3)

        // 3. Reconnect and retry: all queued operations sync cleanly
        simulateOffline = false
        syncManager.syncRepository.retryFailedOperations(nowMs = 2000L)
        val successAttempt = syncManager.syncRepository.pushPendingOutbox("DEV-TEST-01", nowMs = 2000L)
        assertTrue(successAttempt.ok)
        assertTrue(successAttempt.pushedCount >= 3)
        assertEquals(0, db.syncDao().getUnsyncedOutboxCount())

        // 4. Re-enqueuing with the exact same idempotencyKey is blocked locally
        val firstKey = receivedIdempotencyKeys.first()
        syncManager.syncRepository.enqueueLocalMutation(
            entityType = "SALE",
            localId = savedSale.id,
            action = "CREATE",
            payloadJson = "{}",
            idempotencyKeyOverride = firstKey
        )
        assertEquals("Duplicate idempotency key must not create duplicate outbox row", 0, db.syncDao().getUnsyncedOutboxCount())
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
    fun `pull deltas applies remote products idempotently and advances sync cursor`() = runBlocking {
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>) =
                CloudPushResponse(ok = true)

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int): CloudPullResponse {
                val prodRow = JSONObject().apply {
                    put("uuid", "cloud-prod-uuid-1")
                    put("barcode", "6119999")
                    put("name", "شاي أخضر سحابي")
                    put("sell_price_cents", 1800L)
                    put("purchase_price_cents", 1200L)
                    put("current_stock", 40.0)
                    put("min_stock", 5.0)
                    put("version", 2)
                    put("updated_at_ms", 1760000020000L)
                }
                val deltas = JSONObject().put("products", JSONArray().put(prodRow))
                return CloudPullResponse(ok = true, nextCursor = 77L, deltasJson = deltas)
            }

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        val pull = syncRepo.pullRemoteDeltas("DEV-03")
        assertTrue(pull.ok)
        assertEquals(1, pull.pulledCount)

        val pulledProduct = db.appDao().getProductByBarcode("6119999")
        assertNotNull(pulledProduct)
        assertEquals("شاي أخضر سحابي", pulledProduct!!.name)
        assertEquals(1800L, pulledProduct.sellPrice)
        assertEquals(77L, db.syncDao().getCursor("10", "101")?.lastServerSequence)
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
