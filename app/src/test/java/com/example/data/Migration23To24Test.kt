package com.example.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.sync.SyncCursorEntity
import com.example.sync.SyncEntityMappingEntity
import com.example.sync.SyncOutboxEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Migration23To24Test {

    private fun resolveSchemaJsonFile(version: Int): File {
        val candidates = listOf(
            File("schemas/com.example.data.AppDatabase/$version.json"),
            File("app/schemas/com.example.data.AppDatabase/$version.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Exported Room schema JSON for version $version not found")
    }

    private fun createV23DatabaseFromSchema(
        context: Context,
        dbName: String,
        seedData: (SupportSQLiteDatabase) -> Unit
    ) {
        context.deleteDatabase(dbName)
        val schemaJson = JSONObject(resolveSchemaJsonFile(23).readText(Charsets.UTF_8))
        val dbObj = schemaJson.getJSONObject("database")
        val entities = dbObj.getJSONArray("entities")
        val setupQueries = dbObj.optJSONArray("setupQueries")

        val factory = FrameworkSQLiteOpenHelperFactory()
        val config = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(23) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("PRAGMA foreign_keys=OFF")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val tableName = entity.getString("tableName")
                        val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                        db.execSQL(createSql)
                        val indices = entity.optJSONArray("indices")
                        if (indices != null) {
                            for (j in 0 until indices.length()) {
                                val indexSql = indices.getJSONObject(j)
                                    .getString("createSql")
                                    .replace("\${TABLE_NAME}", tableName)
                                db.execSQL(indexSql)
                            }
                        }
                    }
                    if (setupQueries != null) {
                        for (i in 0 until setupQueries.length()) {
                            db.execSQL(setupQueries.getString(i))
                        }
                    }
                    seedData(db)
                    db.execSQL("PRAGMA foreign_keys=ON")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        factory.create(config).writableDatabase.close()
    }

    @Test
    fun `migration 23 to 24 preserves all existing POS records creates sync tables and is idempotent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val schema24File = resolveSchemaJsonFile(24)
        assertTrue("Exported schema 24.json must exist and be non-empty", schema24File.exists() && schema24File.length() > 0L)
        assertEquals(24, JSONObject(schema24File.readText(Charsets.UTF_8)).getJSONObject("database").getInt("version"))

        val dbName = "migration_dedicated_v23_to_v24.db"
        createV23DatabaseFromSchema(context, dbName) { db ->
            db.execSQL("INSERT INTO `categories` (`id`, `name`, `imageUri`) VALUES (1, 'مشروبات', NULL)")
            db.execSQL(
                "INSERT INTO `products` (`id`, `barcode`, `name`, `description`, `categoryId`, `categoryName`, `unit`, `purchasePrice`, `sellPrice`, `wholesalePrice`, `specialPrice`, `currentStock`, `minStock`, `sku`, `taxRate`, `isTaxable`, `isActive`, `imageUri`, `isSynced`, `createdAt`, `updatedAt`) " +
                    "VALUES (55, '6112400', 'ماء معدني', '', 1, 'مشروبات', 'قنينة', 200, 350, 300, 320, 120.0, 10.0, 'SKU-24', 0.0, 0, 1, NULL, 0, 1760000000000, 1760000000000)"
            )
            db.execSQL(
                "INSERT INTO `sales` (`id`, `invoiceNumber`, `timestamp`, `cashierName`, `customerId`, `customerName`, `totalAmount`, `discountAmount`, `discountType`, `paidAmount`, `changeAmount`, `paymentMethod`, `isVoided`) " +
                    "VALUES (7, '0007', 1760000001000, 'admin', 0, 'عميل نقدي', 1400, 0, 'VALUE', 1400, 0, 'CASH', 0)"
            )
        }

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_23_24)
            .allowMainThreadQueries()
            .build()

        try {
            runBlocking {
                // 1. Existing v23 data survives intact
                val product = migratedDb.appDao().getProductById(55L)
                assertNotNull(product)
                assertEquals("ماء معدني", product!!.name)
                assertEquals(350L, product.sellPrice)

                val sale = migratedDb.appDao().getSaleById(7L)
                assertNotNull(sale)
                assertEquals("0007", sale!!.invoiceNumber)
                assertEquals(1400L, sale.totalAmount)

                // 2. All 4 new v24 sync tables operate properly
                val syncDao = migratedDb.syncDao()
                syncDao.upsertMapping(
                    SyncEntityMappingEntity(
                        entityType = "SALE",
                        localId = 7L,
                        uuid = "sale-uuid-0007",
                        merchantId = "1",
                        storeId = "2"
                    )
                )
                assertEquals("sale-uuid-0007", syncDao.getMappingByLocal("SALE", 7L)?.uuid)

                syncDao.insertOutboxIgnore(
                    SyncOutboxEntity(
                        operationUuid = "op-1",
                        idempotencyKey = "idem-1",
                        merchantId = "1",
                        storeId = "2",
                        entityType = "SALE",
                        entityUuid = "sale-uuid-0007",
                        localId = 7L,
                        action = "CREATE",
                        payloadJson = """{"invoice_number":"0007"}"""
                    )
                )
                // Duplicate idempotencyKey must be ignored cleanly
                syncDao.insertOutboxIgnore(
                    SyncOutboxEntity(
                        operationUuid = "op-2",
                        idempotencyKey = "idem-1",
                        merchantId = "1",
                        storeId = "2",
                        entityType = "SALE",
                        entityUuid = "sale-uuid-0007",
                        localId = 7L,
                        action = "CREATE",
                        payloadJson = """{"invoice_number":"0007"}"""
                    )
                )
                assertEquals(1, syncDao.getUnsyncedOutboxCount())

                syncDao.upsertCursor(SyncCursorEntity(merchantId = "1", storeId = "2", lastServerSequence = 42L))
                assertEquals(42L, syncDao.getCursor("1", "2")?.lastServerSequence)

                // 3. Unique constraint on sync_entity_mappings(uuid) enforced at SQLite level
                var constraintThrown = false
                try {
                    migratedDb.openHelper.writableDatabase.execSQL(
                        "INSERT INTO sync_entity_mappings (entityType, localId, uuid, merchantId, storeId, syncStatus, version, serverUpdatedAt, localUpdatedAt, isDeleted) " +
                            "VALUES ('SALE', 99, 'sale-uuid-0007', '1', '2', 'PENDING', 1, 0, 1000, 0)"
                    )
                } catch (_: SQLiteConstraintException) {
                    constraintThrown = true
                }
                assertTrue("Unique index on sync_entity_mappings.uuid must be enforced", constraintThrown)

                // 4. Migration idempotency check
                AppDatabase.MIGRATION_23_24.migrate(migratedDb.openHelper.writableDatabase)
            }
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
