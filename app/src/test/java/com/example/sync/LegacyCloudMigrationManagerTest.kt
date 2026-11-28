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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LegacyCloudMigrationManagerTest {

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
                accessToken = "migration-jwt",
                refreshToken = "migration-refresh",
                userEmail = "merchant@rmpos.ma",
                activeMerchantId = "2",
                activeStoreId = "20"
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
        sessionStore.clearAuthKeepServerUrl()
    }

    @Test
    fun `legacy migration creates backup uploads all entities resumably verifies cent totals and preserves local data`() = runBlocking {
        val dao = db.appDao()
        dao.insertSettings(GlobalSettingsEntity(id = 1, shopName = "متجر النور القديم", currency = "MAD"))
        dao.insertCategory(CategoryEntity(id = 1, name = "مواد غذائية"))
        dao.insertProduct(
            ProductEntity(
                id = 10, barcode = "6118888", name = "زيت نباتي", categoryId = 1,
                categoryName = "مواد غذائية", unit = "لتر", purchasePrice = 1500, sellPrice = 1850,
                currentStock = 25.0, minStock = 5.0
            )
        )
        dao.insertCustomer(CustomerEntity(id = 3, name = "عميل قديم", phone = "0611111111", balance = 4500))
        dao.insertSale(
            SaleEntity(
                id = 100, invoiceNumber = "0042", timestamp = 1750000000000L,
                cashierName = "Admin", customerId = 3, customerName = "عميل قديم",
                totalAmount = 3700, discountAmount = 0L, discountType = "VALUE",
                paidAmount = 3700, changeAmount = 0L, paymentMethod = "CASH", isVoided = false
            )
        )
        dao.insertSaleItemsBatch(
            listOf(
                SaleItemEntity(
                    saleId = 100, productId = 10, productName = "زيت نباتي",
                    quantity = 2.0, unitPrice = 1850, totalLinePrice = 3700, unitCost = 1500
                )
            )
        )
        dao.insertExpense(ExpenseEntity(id = 5, title = "كهرباء", amount = 12000, timestamp = 1750000005000L, category = "فواتير"))

        val uploadedKeys = mutableSetOf<String>()
        val fakeTransport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                val results = operations.map { op ->
                    val dup = !uploadedKeys.add(op.idempotencyKey)
                    CloudPushItemResult(
                        operationUuid = op.operationUuid,
                        idempotencyKey = op.idempotencyKey,
                        status = if (dup) "DUPLICATE_IGNORED" else "APPLIED",
                        serverSequence = uploadedKeys.size.toLong()
                    )
                }
                return CloudPushResponse(ok = true, serverTimeMs = 1760000100000L, latestSequence = uploadedKeys.size.toLong(), results = results)
            }

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = true)

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(
                ok = true,
                counts = mapOf("sales" to 1, "products" to 1, "expenses" to 1),
                activeSalesCents = 3700L,
                activePurchasesCents = 0L,
                expensesCents = 12000L
            )

            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, sessionStore, fakeTransport)
        val migrationManager = LegacyCloudMigrationManager(context, db, syncRepo, sessionStore, fakeTransport)

        val result1 = migrationManager.runFullLegacyMigration("DEV-MIGRATE-01", nowMs = 1760000100000L)
        assertEquals("COMPLETED", result1.stage)
        assertTrue("Migration cent verification must succeed", result1.verifiedWithCloud)
        assertNotNull("Safety backup file path must be recorded", result1.backupFilePath)
        assertTrue("Pre-migration backup file must exist on disk", File(result1.backupFilePath!!).exists())

        // Local Room data MUST remain 100% untouched
        assertEquals("0042", dao.getSaleById(100L)?.invoiceNumber)
        assertEquals(3700L, dao.getSaleById(100L)?.totalAmount)
        assertEquals("زيت نباتي", dao.getProductById(10L)?.name)

        // Running migration a second time (resumability check) MUST NOT enqueue duplicates
        val uploadedCountBefore = uploadedKeys.size
        val result2 = migrationManager.runFullLegacyMigration("DEV-MIGRATE-01", nowMs = 1760000200000L)
        assertEquals("COMPLETED", result2.stage)
        assertEquals("Resuming/re-running migration must not create duplicate operations", uploadedCountBefore, uploadedKeys.size)
    }
}
