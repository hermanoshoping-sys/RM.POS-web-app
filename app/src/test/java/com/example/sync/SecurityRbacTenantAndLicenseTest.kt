package com.example.sync

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.data.*
import com.example.security.LicenseSecurityManager
import com.example.security.SecureTokenCipher
import com.example.security.TestLicenseTokenSigner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * Phase 3 & Phase 4 Verification Suite:
 * 1. Encrypted storage of access & refresh tokens at rest (AES-256-GCM) + transparent plaintext upgrade.
 * 2. Manager, Accountant, and Cashier RBAC enforcement.
 * 3. Strict multi-tenant isolation between Merchant A and Merchant B.
 * 4. ECDSA P-256 (k2026-v2) licensing integrity.
 * 5. applicationId backward compatibility with previous RM.POS release.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityRbacTenantAndLicenseTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        context.getSharedPreferences("rmpos_cloud_sync_session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `cloud session store encrypts tokens at rest and auto migrates legacy plaintext`() {
        val store = CloudSessionStore(context)
        val rawAccess = "eyJhbGciOiJIUzI1NiJ9.super-secret-access-token"
        val rawRefresh = "rmpos-refresh-secret-987654321"

        store.saveSession(
            CloudSession(
                serverUrl = "https://cloud.rmpos.ma",
                accessToken = rawAccess,
                refreshToken = rawRefresh,
                userEmail = "owner@atlas.ma",
                activeMerchantId = "1",
                activeStoreId = "10"
            )
        )

        val rawPrefs = context.getSharedPreferences("rmpos_cloud_sync_session", Context.MODE_PRIVATE)
        val storedAccess = rawPrefs.getString("access_token", "").orEmpty()
        val storedRefresh = rawPrefs.getString("refresh_token", "").orEmpty()

        assertTrue("Access token must be encrypted with enc_v1 prefix", SecureTokenCipher.isEncrypted(storedAccess))
        assertTrue("Refresh token must be encrypted with enc_v1 prefix", SecureTokenCipher.isEncrypted(storedRefresh))
        assertFalse("Raw SharedPreferences must never contain plaintext access token", storedAccess.contains("super-secret"))
        assertFalse("Raw SharedPreferences must never contain plaintext refresh token", storedRefresh.contains("987654321"))

        val loaded = store.load()
        assertEquals(rawAccess, loaded.accessToken)
        assertEquals(rawRefresh, loaded.refreshToken)

        // Simulate legacy plaintext upgrade on load()
        rawPrefs.edit()
            .putString("access_token", "legacy-plain-jwt")
            .putString("refresh_token", "legacy-plain-refresh")
            .commit()
        val upgraded = store.load()
        assertEquals("legacy-plain-jwt", upgraded.accessToken)
        assertEquals("legacy-plain-refresh", upgraded.refreshToken)
        assertTrue(
            "Legacy plaintext access token must be re-encrypted on read",
            SecureTokenCipher.isEncrypted(rawPrefs.getString("access_token", ""))
        )
    }

    @Test
    fun `manager accountant and cashier roles enforce least privilege access`() = runBlocking {
        val repo = PosRepository(db.appDao(), db)
        val manager = UserEntity(id = 1, username = "mgr", passwordHash = "h", role = UserRole.MANAGER)
        val accountant = UserEntity(
            id = 2,
            username = "acc",
            passwordHash = "h",
            role = UserRole.CASHIER,
            canSell = false,
            canPurchase = false,
            canReports = true,
            canDeleteInvoice = false,
            canManageUsers = false,
            canManageExpenses = true,
            canManagePayments = true
        )
        val cashier = UserEntity(
            id = 3,
            username = "cash",
            passwordHash = "h",
            role = UserRole.CASHIER,
            canSell = true,
            canPurchase = false,
            canReports = false,
            canDeleteInvoice = false,
            canManageUsers = false
        )

        // Capability matrix assertions
        assertTrue(manager.hasSellAccess() && manager.hasPurchaseAccess() && manager.hasDeleteInvoiceAccess() && manager.hasReportsAccess())
        assertTrue(accountant.hasReportsAccess() && !accountant.hasSellAccess() && !accountant.hasDeleteInvoiceAccess() && !accountant.hasUsersAccess())
        assertTrue(cashier.hasSellAccess() && !cashier.hasPurchaseAccess() && !cashier.hasDeleteInvoiceAccess() && !cashier.hasReportsAccess())

        val prodId = db.appDao().insertProduct(
            ProductEntity(
                barcode = "RBAC-1", name = "ماء", categoryId = 0L, unit = "قنينة",
                purchasePrice = 200L, sellPrice = 400L, currentStock = 20.0, minStock = 2.0
            )
        )
        val saleEntity = SaleEntity(
            invoiceNumber = "RB-01", timestamp = 1760000000000L, cashierName = "cash",
            totalAmount = 400L, discountAmount = 0L, discountType = "VALUE",
            paidAmount = 400L, changeAmount = 0L, paymentMethod = "CASH"
        )
        val saleItems = listOf(SaleItemEntity(saleId = 0L, productId = prodId, productName = "ماء", quantity = 1.0, unitPrice = 400L, totalLinePrice = 400L))

        // Accountant cannot create POS sale
        try {
            repo.recordSaleInvoice(saleEntity, saleItems, currentUser = accountant)
            fail("Accountant without canSell must not record sales")
        } catch (_: SecurityException) {
            // Expected
        }

        // Cashier can create POS sale but cannot delete it
        val createdSale = repo.recordSaleInvoice(saleEntity, saleItems, currentUser = cashier)
        try {
            repo.deleteSaleInvoice(createdSale.id, currentUser = cashier)
            fail("Cashier without canDeleteInvoice must not delete sales")
        } catch (_: SecurityException) {
            // Expected
        }

        // Cashier cannot record purchase invoice
        val supId = db.appDao().insertSupplier(SupplierEntity(name = "مورد", phone = "0600"))
        try {
            repo.recordPurchaseInvoice(
                PurchaseEntity(timestamp = 1760000001000L, supplierId = supId, supplierName = "مورد", totalAmount = 200L, paidAmount = 200L),
                listOf(PurchaseItemEntity(purchaseId = 0L, productId = prodId, productName = "ماء", quantity = 1.0, unitPrice = 200L)),
                currentUser = cashier
            )
            fail("Cashier without canPurchase must not record purchases")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun `multi tenant sync state isolates merchant A from merchant B`() = runBlocking {
        val store = CloudSessionStore(context)
        val merchantAPushed = mutableListOf<String>()
        val merchantBPushed = mutableListOf<String>()

        val transport = object : CloudSyncTransport {
            override suspend fun login(baseUrl: String, email: String, password: String, mfaCode: String?, deviceId: String, deviceName: String, appVersion: String) =
                CloudLoginResponse(ok = true)

            override suspend fun pushBatch(session: CloudSession, deviceId: String, operations: List<SyncOutboxEntity>): CloudPushResponse {
                // Verify strict tenant scoping on every pushed operation
                operations.forEach { op ->
                    assertEquals("Outbox merchantId must match active session merchantId", session.activeMerchantId, op.merchantId)
                    assertEquals("Outbox storeId must match active session storeId", session.activeStoreId, op.storeId)
                    if (session.activeMerchantId == "MERCHANT-A") merchantAPushed.add(op.operationUuid)
                    if (session.activeMerchantId == "MERCHANT-B") merchantBPushed.add(op.operationUuid)
                }
                return CloudPushResponse(
                    ok = true,
                    latestSequence = 10L,
                    results = operations.map { CloudPushItemResult(it.operationUuid, it.idempotencyKey, "APPLIED", 10L) }
                )
            }

            override suspend fun pullDeltas(session: CloudSession, deviceId: String, sinceSequence: Long, limit: Int) =
                CloudPullResponse(ok = true, nextCursor = sinceSequence + 1)

            override suspend fun fetchMigrationSummary(session: CloudSession) = CloudMigrationSummaryResponse(ok = true)
            override suspend fun logout(session: CloudSession) {}
        }

        val syncRepo = SyncRepository(db, store, transport)

        // Enqueue operation for Merchant A
        store.saveSession(
            CloudSession(
                serverUrl = "https://cloud.rmpos.ma",
                accessToken = "tok-a",
                activeMerchantId = "MERCHANT-A",
                activeStoreId = "STORE-A1"
            )
        )
        syncRepo.enqueueLocalMutation("EXPENSE", 1L, "UPSERT", """{"title":"Merchant A Expense","amount":1000}""")

        // Switch active session to Merchant B and enqueue Merchant B operation
        store.saveSession(
            CloudSession(
                serverUrl = "https://cloud.rmpos.ma",
                accessToken = "tok-b",
                activeMerchantId = "MERCHANT-B",
                activeStoreId = "STORE-B1"
            )
        )
        syncRepo.enqueueLocalMutation("EXPENSE", 2L, "UPSERT", """{"title":"Merchant B Expense","amount":2000}""")

        // Pushing while authenticated as Merchant B MUST ONLY push Merchant B's operations
        val pushB = syncRepo.pushPendingOutbox("DEV-ISO")
        assertTrue(pushB.ok)
        assertEquals(1, merchantBPushed.size)
        assertEquals(0, merchantAPushed.size)
        assertEquals("Merchant A outbox row must remain untouched until Merchant A authenticates", 1, db.syncDao().getUnsyncedOutboxCount())

        // Cursors are isolated per (merchantId, storeId)
        syncRepo.pullRemoteDeltas("DEV-ISO")
        assertNotNull(db.syncDao().getCursor("MERCHANT-B", "STORE-B1"))
        assertNull(db.syncDao().getCursor("MERCHANT-A", "STORE-A1"))
    }

    @Test
    fun `ecdsa p256 k2026 v2 licensing remains intact and rejects tampered tokens`() {
        assertEquals("k2026-v2", LicenseSecurityManager.DEFAULT_KEY_ID)
        assertTrue(LicenseSecurityManager.TRUSTED_PUBLIC_KEYS.containsKey("k2026-v2"))

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val privB64 = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP)
        val pubB64 = Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)
        val keyRing = mapOf("k2026-v2" to pubB64)

        val now = 1_795_000_000_000L
        val deviceId = "RM-POS-DEV-9988"
        val validToken = TestLicenseTokenSigner.generateSignedToken(
            deviceId = deviceId,
            licenseType = "PRO",
            expiryTimestamp = now + 180L * 86_400_000L,
            privateKeyBase64 = privB64,
            keyId = "k2026-v2",
            issuedAt = now,
            graceUntilTimestamp = now + 30L * 86_400_000L
        )

        val validResult = LicenseSecurityManager.verifyLicenseToken(
            tokenString = validToken,
            currentDeviceId = deviceId,
            nowMillis = now,
            publicKeys = keyRing
        )
        assertTrue("Valid ECDSA P-256 license token must verify", validResult.isValid)

        val wrongDeviceResult = LicenseSecurityManager.verifyLicenseToken(
            tokenString = validToken,
            currentDeviceId = "OTHER-DEVICE-1234",
            nowMillis = now,
            publicKeys = keyRing
        )
        assertFalse("License token bound to another device must fail", wrongDeviceResult.isValid)

        val tamperedToken = validToken.dropLast(4) + "AAAA"
        val tamperedResult = LicenseSecurityManager.verifyLicenseToken(
            tokenString = tamperedToken,
            currentDeviceId = deviceId,
            nowMillis = now,
            publicKeys = keyRing
        )
        assertFalse("Tampered ECDSA P-256 signature must fail", tamperedResult.isValid)
    }

    @Test
    fun `applicationId remains compatible with previous RM POS release`() {
        assertEquals("com.aistudio.rmpos.x7m4qp.rerxcg", BuildConfig.APPLICATION_ID)
    }
}
