# تقرير تدقيق البنية الحالية لمشروع RM.POS (المرحلة 1)

تم فحص جميع ملفات مشروع **RM.POS** الفعلية على القرص قبل بدء التطوير إلى منصة SaaS متعددة التجار والمحلات.

## 1. الهوية وإعدادات البناء (`app/build.gradle.kts`, `gradle/libs.versions.toml`)
- **اسم التطبيق**: `RM.POS` | **الإصدار**: `1.3.3` (`versionCode = 7`)
- **معرّف الحزمة (`applicationId`)**: `com.aistudio.rmpos.x7m4qp.rerxcg` (ثابت لحماية `ANDROID_ID` وتراخيص الأجهزة) | **`namespace`**: `com.example`
- **بيئة Android**: `minSdk = 24`, `compileSdk = 36.1`, `targetSdk = 36`, Java 11, Kotlin `2.2.10`, AGP `9.1.1`, KSP `2.3.6`
- **الاعتماديات المثبتة فعلياً**:
  - Jetpack Compose BOM `2024.09.00`, Material 3, Navigation Compose `2.8.9`, Activity Compose `1.10.1`, Lifecycle `2.8.7`
  - Room `2.7.0` (`room-runtime`, `room-ktx`, `room-compiler`, `room-testing`) + SQLCipher `4.20.0` (AES-256)
  - WorkManager `2.10.0` (`StockMonitorWorker`)
  - Vico `1.15.0`, Coil `2.7.0`, Play Services Code Scanner `16.1.0`
  - **مكتبات الشبكة المتوفرة في `libs.versions.toml` (كانت معلّقة وجاهزة للتفعيل)**: `retrofit 2.12.0`, `converter-moshi 2.12.0`, `okhttp 4.10.0`, `logging-interceptor 4.10.0`, `moshi-kotlin 1.15.2`
  - اختبارات: JUnit 4, Robolectric `4.16.1`, Roborazzi `1.59.0`, Coroutines Test `1.10.2`

## 2. قاعدة البيانات المحلية الحالية (`AppDatabase` v23 — Room + SQLCipher)
- **المخططات المُصدَّرة في `app/schemas/com.example.data.AppDatabase/`**: `8`, `14`, `15`, `16`, `17`, `18`, `20`, `22`, `23`
- **سلسلة الهجرات المحفوظة**: `MIGRATION_7_8` حتى `MIGRATION_22_23` (بدون `fallbackToDestructiveMigration()`، ومع نسخ احتياطي كامل مع ملفات `-wal`/`-shm` قبل كل هجرة)
- **وحدة تخزين المبالغ المالية**: جميع المبالغ في الجداول تُخزَّن كأعداد صحيحة بالسنت (`Long` cents) لتجنّب أخطاء الفاصلة العائمة.
- **الجداول الفعلية (26 جدولاً)**:
  1. `users` (`UserEntity`): `id`, `username` (UNIQUE), `passwordHash`, `role` (`MANAGER`/`CASHIER`), 15 صلاحية تفصيلية (`canSell`, `canPurchase`, `canReports`, `canModifyPrice`, `canDeleteInvoice`, `canManageUsers`, `canEditInvoice`, `canManageInventory`, `canManageClients`, `canEditCustomers`, `canManageSuppliers`, `canManageExpenses`, `canManagePayments`, `canManageSettings`, `enforceCustomerGeoLocation`)
  2. `categories` (`CategoryEntity`): `id`, `name`, `imageUri`
  3. `products` (`ProductEntity`): `id`, `barcode` (UNIQUE), `name`, `description`, `categoryId`, `categoryName`, `unit`, `purchasePrice`, `sellPrice`, `wholesalePrice`, `specialPrice` (جميعها بالسنت), `currentStock`, `minStock`, `sku`, `taxRate`, `isTaxable`, `isActive`, `imageUri`, `isSynced`, `createdAt`, `updatedAt`
  4. `customers` (`CustomerEntity`): `id`, `name`, `phone`, `address`, `balance`, `totalPurchases`, `latitude`, `longitude`, `geoRadiusMeters`, `isGeoLocationRequired`, `customerNumber`, `barcode`
  5. `customer_sequences` (`CustomerSequenceEntity`)
  6. `invoice_sequences` (`InvoiceSequenceEntity`)
  7. `suppliers` (`SupplierEntity`): `id`, `name`, `phone`, `email`, `address`, `debtBalance`
  8. `purchases` (`PurchaseEntity`): `id`, `timestamp`, `supplierId`, `supplierName`, `totalAmount`, `paidAmount`, `isVoided`, `invoiceNumber`
  9. `purchase_items` (`PurchaseItemEntity`): FK `purchaseId -> purchases(id) CASCADE`, `productId`, `productName`, `quantity`, `unitPrice`
  10. `sales` (`SaleEntity`): `id`, `invoiceNumber` (UNIQUE), `timestamp`, `cashierName`, `customerId`, `customerName`, `totalAmount`, `discountAmount`, `discountType`, `paidAmount`, `changeAmount`, `paymentMethod`, `isVoided`
  11. `sale_items` (`SaleItemEntity`): FK `saleId -> sales(id) CASCADE`, `productId`, `productName`, `quantity`, `unitPrice`, `discountValue`, `totalLinePrice`, `unitCost`
  12. `stock_movements` (`StockMovementEntity`): `id`, `productId`, `productName`, `type`, `quantity`, `timestamp`, `notes`, `referenceType`, `referenceId`
  13. `expenses` (`ExpenseEntity`): `id`, `title`, `amount`, `timestamp`, `category`
  14. `global_settings` (`GlobalSettingsEntity`): بيانات المتجر، الطابعة، تصميم الفاتورة، اللغة (`AR`/`FR`/`EN`)، `allowNegativeStock`, `currency`
  15. `orders` & 16. `order_items`
  17. `transactions` & 18. `transaction_items`
  19. `cart_items` (السلة الدائمة والمعلّقة)
  20. `customer_payments` (`CustomerPaymentEntity`): `saleId`, `customerId`, `amount`, `previousBalance`, `newBalance`, `paymentMethod`, `notes`, `timestamp`, `cashierName`
  21. `supplier_payments` (`SupplierPaymentEntity`): `purchaseId`, `supplierId`, `amount`, `previousDebt`, `newDebt`, `paymentMethod`, `notes`, `timestamp`, `cashierName`
  22. `audit_logs` (`AuditLogEntity`): `actionType`, `entityType`, `entityId`, `details`, `username`, `userRole`, `timestamp`, `isCritical`
  23. `inventories`, 24. `inventory_items`, 25. `inventory_adjustments` (UNIQUE `inventoryId, productId`), 26. `inventory_sequence`

## 3. الأمان والتراخيص والنسخ الاحتياطي الحالي
- **نظام التراخيص (`LicenseSecurityManager` + `LicenseOnlineClient` + `LicenseClockGuard`)**:
  - يعتمد توقيع **ECDSA P-256 (`SHA256withECDSA`)** بالمفتاح العام المضمّن (`kid = k2026-v2` المطابق لـ `license_public_key.pem`).
  - الصيغة المعتمدة: `<base64(payloadJson)>.<base64(derSignature)>` مع إلزام `kid`, `device_id` (16 محرفاً سداسياً)، `issued_at`, `expires`, `grace_until`.
  - يدعم التحقق عبر الإنترنت (`POST` إلى `BuildConfig.LICENSE_SERVER_URL`) ويشترط `signed_token` للتجديد و`revocation_token` الموقّع (`action == "REVOKE"`) للإلغاء، مع حماية الساعة الرتيبة (`BOOT_COUNT` + `elapsedRealtime`).
- **التشفير والنسخ الاحتياطي**:
  - SQLCipher AES-256 للقاعدة المحلية + `DatabaseBackupManager` (نسخ JSON مشفّرة بـ AES-256-GCM / PBKDF2) + `ExternalSafBackupManager` للنسخ التلقائي عبر SAF.
- **حالة الخادم السحابي في المستودع قبل التطوير**:
  - لا توجد ملفات PHP أو MySQL في المستودع الحالي (توجد فقط أدوات `tools/license_generator.py` و`tools/license_panel.html`). لذلك يتم إنشاء `cloud-backend/` بلغة PHP 8.2+ / PDO / MySQL جاهز للنشر على **Hostinger** أو أي **VPS** ومتوافق 100% مع `LicenseOnlineClient.kt` ومع جميع الجداول الحقيقية في `Models.kt`.

## 4. خطة التطوير المحافظة على التوافق الكامل
1. **عدم تعديل أو كسر أي جدول قائم أو Constructor في `Models.kt`**: استخدام هجرة آمنة `MIGRATION_23_24` تضيف 4 جداول مزامنة مستقلة (`sync_entity_mappings`, `sync_outbox`, `sync_cursors`, `sync_conflicts`) بحيث يحتفظ كل سجل محلي بـ `UUID` ثابت وحالة مزامنة دون تعطيل أي استعلام أو اختبار قائم.
2. **الحفاظ على SQLCipher وRoom كمصدر محلي أول (Offline-First)** وتشفير كلمات المرور المحلية محلياً فقط دون إرسالها أبداً إلى الخادم.
3. **الحفاظ على ECDSA P-256 (`k2026-v2`)** وربطه بجدول `subscriptions` و`license_tokens` في الخادم السحابي.
