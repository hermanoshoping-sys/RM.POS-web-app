<?php

declare(strict_types=1);

namespace RmPos\Cloud\Controllers;

use PDO;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Middleware\AuthMiddleware;
use RmPos\Cloud\Services\AuditService;

/**
 * Bidirectional Offline-First Sync Controller:
 * - POST /api/v1/sync/push      : Atomic transaction per batch with idempotency_key deduplication,
 *                                 operation-level RBAC enforcement, strict posted-invoice immutability
 *                                 (NEVER silent LWW or financial tampering on posted invoices),
 *                                 and real-time notification emission.
 * - GET  /api/v1/sync/pull      : Cursor-based incremental delta feed for ALL store entities
 *                                 (including sale/purchase line items & stock movements) strictly
 *                                 scoped to merchant_id + store_id.
 * - GET  /api/v1/sync/migration-summary : Verifies post-migration counts, cent totals, debts & stock.
 * - GET  /api/v1/sync/reconcile : Financial & inventory reconciliation totals for device-vs-cloud checks.
 */
final class SyncController
{
    public static function push(): never
    {
        $user = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $reqMerchant = isset($body['merchant_id']) ? (int) $body['merchant_id'] : null;
        $reqStore = isset($body['store_id']) ? (int) $body['store_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'sync.execute', $reqMerchant, $reqStore, true);

        $merchantId = (int) $scope['merchant_id'];
        $storeId = (int) ($scope['store_id'] ?? 0);
        if ($storeId <= 0) {
            JsonResponse::error('STORE_REQUIRED', 'store_id is required for sync push.', 400);
        }

        $deviceId = strtoupper(trim((string) ($body['device_id'] ?? $user['device_hardware_id'] ?? 'UNKNOWN')));
        $operations = $body['operations'] ?? [];
        if (!is_array($operations)) {
            JsonResponse::error('INVALID_PAYLOAD', 'operations must be a JSON array.', 400);
        }

        $results = Connection::transaction(function (PDO $pdo) use ($user, $scope, $merchantId, $storeId, $deviceId, $operations): array {
            $applied = [];
            $maxSeq = self::nextSequence($pdo, $merchantId, $storeId);
            $roleCode = (string) ($scope['role_code'] ?? 'CASHIER');
            $customPermsJson = self::loadCustomPermissions($pdo, $user, $merchantId, $storeId);

            foreach ($operations as $op) {
                $opUuid = trim((string) ($op['operation_uuid'] ?? JsonResponse::uuidV4()));
                $idemKey = trim((string) ($op['idempotency_key'] ?? ''));
                $entityType = strtoupper(trim((string) ($op['entity_type'] ?? '')));
                $entityUuid = trim((string) ($op['entity_uuid'] ?? ''));
                $action = strtoupper(trim((string) ($op['action'] ?? 'UPSERT')));
                $payload = is_array($op['payload'] ?? null) ? $op['payload'] : [];

                if ($idemKey === '' || $entityType === '' || $entityUuid === '') {
                    $applied[] = ['operation_uuid' => $opUuid, 'status' => 'REJECTED', 'error' => 'Missing required sync identifiers'];
                    continue;
                }

                // 1. Strict idempotency check prevents duplicate invoices, payments, or stock movements on retry
                $dupStmt = $pdo->prepare(
                    'SELECT status, server_sequence FROM sync_operations WHERE merchant_id = ? AND store_id = ? AND idempotency_key = ? LIMIT 1'
                );
                $dupStmt->execute([$merchantId, $storeId, $idemKey]);
                $existingOp = $dupStmt->fetch(PDO::FETCH_ASSOC);
                if ($existingOp) {
                    $applied[] = [
                        'operation_uuid' => $opUuid,
                        'idempotency_key' => $idemKey,
                        'status' => 'DUPLICATE_IGNORED',
                        'server_sequence' => (int) $existingOp['server_sequence'],
                    ];
                    continue;
                }

                // 2. Operation-level RBAC check (Manager vs Accountant vs Cashier)
                if (empty($user['is_platform_admin'])) {
                    $requiredPerm = self::requiredPermissionForOperation($entityType, $action, $payload);
                    if ($requiredPerm !== null && !AuthMiddleware::hasPermission($pdo, $roleCode, $customPermsJson, $requiredPerm)) {
                        $applied[] = [
                            'operation_uuid' => $opUuid,
                            'idempotency_key' => $idemKey,
                            'status' => 'REJECTED',
                            'error' => "PERMISSION_DENIED: {$requiredPerm}",
                        ];
                        continue;
                    }
                }

                $maxSeq++;
                $outcome = self::applyEntityOperation($pdo, $merchantId, $storeId, $deviceId, $entityType, $entityUuid, $action, $payload, $maxSeq);
                $payloadHash = hash('sha256', (string) json_encode($payload, JSON_UNESCAPED_UNICODE));

                $pdo->prepare(
                    'INSERT INTO sync_operations
                     (merchant_id, store_id, device_hardware_id, operation_uuid, idempotency_key, entity_type, entity_uuid, action, status, server_sequence, payload_hash, conflict_details_json)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
                )->execute([
                    $merchantId, $storeId, $deviceId, $opUuid, $idemKey, $entityType, $entityUuid,
                    in_array($action, ['UPSERT', 'CREATE', 'UPDATE', 'VOID', 'DELETE', 'RETURN', 'SETTLE', 'APPROVE'], true) ? $action : 'UPSERT',
                    $outcome['status'],
                    $maxSeq,
                    $payloadHash,
                    isset($outcome['conflict']) ? json_encode($outcome['conflict'], JSON_UNESCAPED_UNICODE) : null,
                ]);

                $applied[] = [
                    'operation_uuid' => $opUuid,
                    'idempotency_key' => $idemKey,
                    'status' => $outcome['status'],
                    'server_sequence' => $maxSeq,
                    'conflict' => $outcome['conflict'] ?? null,
                ];
            }

            // Update store, merchant & device sync telemetry
            $pdo->prepare('UPDATE stores SET last_sync_at = CURRENT_TIMESTAMP WHERE id = ?')->execute([$storeId]);
            $pdo->prepare('UPDATE merchants SET last_activity_at = CURRENT_TIMESTAMP WHERE id = ?')->execute([$merchantId]);
            $pdo->prepare(
                'UPDATE devices SET last_seen_at = CURRENT_TIMESTAMP, last_sync_at = CURRENT_TIMESTAMP, last_sync_status = "SYNCED"
                 WHERE merchant_id = ? AND device_hardware_id = ?'
            )->execute([$merchantId, $deviceId]);

            return ['results' => $applied, 'latest_sequence' => $maxSeq];
        });

        JsonResponse::send([
            'ok' => true,
            'server_time_ms' => JsonResponse::nowMs(),
            'latest_sequence' => $results['latest_sequence'],
            'results' => $results['results'],
        ]);
    }

    public static function pull(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) ? (int) $_GET['merchant_id'] : null;
        $reqStore = isset($_GET['store_id']) ? (int) $_GET['store_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'sync.execute', $reqMerchant, $reqStore, true);

        $merchantId = (int) $scope['merchant_id'];
        $storeId = (int) ($scope['store_id'] ?? 0);
        if ($storeId <= 0) {
            JsonResponse::error('STORE_REQUIRED', 'store_id is required for sync pull.', 400);
        }

        $sinceSeq = max(0, (int) ($_GET['since'] ?? 0));
        $limit = min(500, max(1, (int) ($_GET['limit'] ?? 200)));
        $deviceId = strtoupper(trim((string) ($_GET['device_id'] ?? $user['device_hardware_id'] ?? '')));

        $pdo = Connection::get();

        $sales = self::fetchDeltas($pdo, 'pos_sales', $merchantId, $storeId, $sinceSeq, $limit);
        $sales = self::attachSaleItems($pdo, $sales);

        $purchases = self::fetchDeltas($pdo, 'pos_purchases', $merchantId, $storeId, $sinceSeq, $limit);
        $purchases = self::attachPurchaseItems($pdo, $purchases);

        $deltas = [
            'categories' => self::fetchDeltas($pdo, 'pos_categories', $merchantId, $storeId, $sinceSeq, $limit),
            'products' => self::fetchDeltas($pdo, 'pos_products', $merchantId, $storeId, $sinceSeq, $limit),
            'customers' => self::fetchDeltas($pdo, 'pos_customers', $merchantId, $storeId, $sinceSeq, $limit),
            'suppliers' => self::fetchDeltas($pdo, 'pos_suppliers', $merchantId, $storeId, $sinceSeq, $limit),
            'sales' => $sales,
            'purchases' => $purchases,
            'expenses' => self::fetchDeltas($pdo, 'pos_expenses', $merchantId, $storeId, $sinceSeq, $limit),
            'customer_payments' => self::fetchDeltas($pdo, 'pos_customer_payments', $merchantId, $storeId, $sinceSeq, $limit),
            'supplier_payments' => self::fetchDeltas($pdo, 'pos_supplier_payments', $merchantId, $storeId, $sinceSeq, $limit),
            'stock_movements' => self::fetchDeltas($pdo, 'pos_stock_movements', $merchantId, $storeId, $sinceSeq, $limit),
            'inventories' => self::fetchDeltas($pdo, 'pos_inventories', $merchantId, $storeId, $sinceSeq, $limit),
        ];

        $nextSeq = $sinceSeq;
        $hasMore = false;
        foreach ($deltas as $rows) {
            if (count($rows) >= $limit) {
                $hasMore = true;
            }
            foreach ($rows as $r) {
                $seq = (int) ($r['server_sequence'] ?? 0);
                if ($seq > $nextSeq) {
                    $nextSeq = $seq;
                }
            }
        }

        if ($deviceId !== '' && $storeId > 0) {
            $pdo->prepare(
                'INSERT INTO sync_cursors (merchant_id, store_id, device_hardware_id, stream_name, last_sequence, last_pulled_at)
                 VALUES (?, ?, ?, "ALL", ?, CURRENT_TIMESTAMP)
                 ON DUPLICATE KEY UPDATE last_sequence = GREATEST(last_sequence, VALUES(last_sequence)), last_pulled_at = CURRENT_TIMESTAMP'
            )->execute([$merchantId, $storeId, $deviceId, $nextSeq]);
        }

        JsonResponse::send([
            'ok' => true,
            'server_time_ms' => JsonResponse::nowMs(),
            'since' => $sinceSeq,
            'next_cursor' => $nextSeq,
            'has_more' => $hasMore,
            'deltas' => $deltas,
        ]);
    }

    /**
     * Verifies post-migration record counts and cent totals (including debts & stock) for legacy Room -> Cloud migration.
     */
    public static function verifyMigrationSummary(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) ? (int) $_GET['merchant_id'] : null;
        $reqStore = isset($_GET['store_id']) ? (int) $_GET['store_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'sync.execute', $reqMerchant, $reqStore, true);
        $pdo = Connection::get();
        $m = (int) $scope['merchant_id'];
        $s = (int) ($scope['store_id'] ?? 0);

        JsonResponse::send(['ok' => true] + self::computeStoreFinancialSnapshot($pdo, $m, $s));
    }

    /**
     * Dedicated financial & inventory reconciliation endpoint comparing cashbox, debts, sales,
     * purchases, expenses, and stock totals between any POS terminal and the cloud database.
     */
    public static function reconcile(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) ? (int) $_GET['merchant_id'] : null;
        $reqStore = isset($_GET['store_id']) ? (int) $_GET['store_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'sync.execute', $reqMerchant, $reqStore, true);
        $pdo = Connection::get();
        $m = (int) $scope['merchant_id'];
        $s = (int) ($scope['store_id'] ?? 0);

        JsonResponse::send([
            'ok' => true,
            'server_time_ms' => JsonResponse::nowMs(),
            'merchant_id' => $m,
            'store_id' => $s,
        ] + self::computeStoreFinancialSnapshot($pdo, $m, $s));
    }

    /** @return array<string, mixed> */
    private static function computeStoreFinancialSnapshot(PDO $pdo, int $m, int $s): array
    {
        $countOf = function (string $table) use ($pdo, $m, $s): int {
            $st = $pdo->prepare("SELECT COUNT(*) FROM {$table} WHERE merchant_id = ? AND store_id = ?");
            $st->execute([$m, $s]);
            return (int) $st->fetchColumn();
        };

        $salesStmt = $pdo->prepare(
            'SELECT COALESCE(SUM(total_amount_cents), 0) AS total_c, COALESCE(SUM(paid_amount_cents), 0) AS paid_c
             FROM pos_sales WHERE merchant_id = ? AND store_id = ? AND is_voided = 0'
        );
        $salesStmt->execute([$m, $s]);
        $salesRow = $salesStmt->fetch(PDO::FETCH_ASSOC) ?: ['total_c' => 0, 'paid_c' => 0];

        $purStmt = $pdo->prepare(
            'SELECT COALESCE(SUM(total_amount_cents), 0) AS total_c, COALESCE(SUM(paid_amount_cents), 0) AS paid_c
             FROM pos_purchases WHERE merchant_id = ? AND store_id = ? AND is_voided = 0'
        );
        $purStmt->execute([$m, $s]);
        $purRow = $purStmt->fetch(PDO::FETCH_ASSOC) ?: ['total_c' => 0, 'paid_c' => 0];

        $expStmt = $pdo->prepare('SELECT COALESCE(SUM(amount_cents), 0) FROM pos_expenses WHERE merchant_id = ? AND store_id = ? AND deleted_at IS NULL');
        $expStmt->execute([$m, $s]);
        $expensesCents = (int) $expStmt->fetchColumn();

        $custDebtStmt = $pdo->prepare('SELECT COALESCE(SUM(balance_cents), 0) FROM pos_customers WHERE merchant_id = ? AND store_id = ? AND deleted_at IS NULL');
        $custDebtStmt->execute([$m, $s]);
        $customerDebtsCents = (int) $custDebtStmt->fetchColumn();

        $supDebtStmt = $pdo->prepare('SELECT COALESCE(SUM(debt_balance_cents), 0) FROM pos_suppliers WHERE merchant_id = ? AND store_id = ? AND deleted_at IS NULL');
        $supDebtStmt->execute([$m, $s]);
        $supplierDebtsCents = (int) $supDebtStmt->fetchColumn();

        $stockStmt = $pdo->prepare('SELECT COALESCE(SUM(current_stock), 0) FROM pos_products WHERE merchant_id = ? AND store_id = ? AND deleted_at IS NULL');
        $stockStmt->execute([$m, $s]);
        $totalStockUnits = (float) $stockStmt->fetchColumn();

        $paidSales = (int) $salesRow['paid_c'];
        $paidPurchases = (int) $purRow['paid_c'];

        return [
            'counts' => [
                'categories' => $countOf('pos_categories'),
                'products' => $countOf('pos_products'),
                'customers' => $countOf('pos_customers'),
                'suppliers' => $countOf('pos_suppliers'),
                'sales' => $countOf('pos_sales'),
                'purchases' => $countOf('pos_purchases'),
                'stock_movements' => $countOf('pos_stock_movements'),
                'inventories' => $countOf('pos_inventories'),
                'expenses' => $countOf('pos_expenses'),
                'customer_payments' => $countOf('pos_customer_payments'),
                'supplier_payments' => $countOf('pos_supplier_payments'),
                'audit_logs' => $countOf('pos_audit_logs'),
            ],
            'totals_cents' => [
                'active_sales_cents' => (int) $salesRow['total_c'],
                'paid_sales_cents' => $paidSales,
                'active_purchases_cents' => (int) $purRow['total_c'],
                'paid_purchases_cents' => $paidPurchases,
                'expenses_cents' => $expensesCents,
                'customer_debts_cents' => $customerDebtsCents,
                'supplier_debts_cents' => $supplierDebtsCents,
                'net_cash_flow_cents' => $paidSales - $paidPurchases - $expensesCents,
            ],
            'inventory' => [
                'total_stock_units' => round($totalStockUnits, 4),
            ],
        ];
    }

    private static function requiredPermissionForOperation(string $entityType, string $action, array $payload): ?string
    {
        return match ($entityType) {
            'SALE' => match ($action) {
                'CREATE', 'UPSERT', 'SETTLE' => 'sales.create',
                'VOID', 'RETURN', 'UPDATE', 'DELETE' => 'sales.edit_void',
                default => 'sales.create',
            },
            'PURCHASE' => 'purchases.manage',
            'PRODUCT', 'CATEGORY', 'INVENTORY' => ($action === 'UPSERT' && isset($payload['from_sale'])) ? 'sales.create' : 'inventory.manage',
            'STOCK_MOVEMENT' => (strtoupper((string) ($payload['reference_type'] ?? '')) === 'SALE' && strtoupper((string) ($payload['type'] ?? '')) === 'SALE')
                ? 'sales.create'
                : 'inventory.manage',
            'CUSTOMER' => 'sales.create',
            'CUSTOMER_PAYMENT' => 'sales.create',
            'SUPPLIER' => 'purchases.manage',
            'SUPPLIER_PAYMENT', 'EXPENSE' => 'finance.manage',
            'SETTINGS' => 'stores.manage',
            'AUDIT_LOG' => 'sync.execute',
            default => 'sync.execute',
        };
    }

    private static function loadCustomPermissions(PDO $pdo, array $user, int $merchantId, int $storeId): ?string
    {
        $st = $pdo->prepare('SELECT custom_permissions_json FROM store_members WHERE merchant_id = ? AND store_id = ? AND cloud_user_id = ? AND status = "ACTIVE" LIMIT 1');
        $st->execute([$merchantId, $storeId, (int) $user['id']]);
        $val = $st->fetchColumn();
        if (is_string($val) && $val !== '') {
            return $val;
        }
        $mt = $pdo->prepare('SELECT custom_permissions_json FROM merchant_members WHERE merchant_id = ? AND cloud_user_id = ? AND status = "ACTIVE" LIMIT 1');
        $mt->execute([$merchantId, (int) $user['id']]);
        $mVal = $mt->fetchColumn();
        return is_string($mVal) && $mVal !== '' ? $mVal : null;
    }

    private static function nextSequence(PDO $pdo, int $merchantId, int $storeId): int
    {
        $stmt = $pdo->prepare('SELECT COALESCE(MAX(server_sequence), 0) FROM sync_operations WHERE merchant_id = ? AND store_id = ?');
        $stmt->execute([$merchantId, $storeId]);
        return (int) $stmt->fetchColumn();
    }

    /** @return array<int, array<string, mixed>> */
    private static function fetchDeltas(PDO $pdo, string $table, int $merchantId, int $storeId, int $sinceSeq, int $limit): array
    {
        $stmt = $pdo->prepare("SELECT * FROM {$table} WHERE merchant_id = ? AND store_id = ? AND server_sequence > ? ORDER BY server_sequence ASC LIMIT {$limit}");
        $stmt->execute([$merchantId, $storeId, $sinceSeq]);
        return $stmt->fetchAll(PDO::FETCH_ASSOC);
    }

    /**
     * @param array<int, array<string, mixed>> $sales
     * @return array<int, array<string, mixed>>
     */
    private static function attachSaleItems(PDO $pdo, array $sales): array
    {
        if (empty($sales)) {
            return [];
        }
        $ids = array_map(static fn (array $r): int => (int) $r['id'], $sales);
        $placeholders = implode(',', array_fill(0, count($ids), '?'));
        $stmt = $pdo->prepare("SELECT * FROM pos_sale_items WHERE sale_id IN ({$placeholders}) ORDER BY id ASC");
        $stmt->execute($ids);
        $grouped = [];
        foreach ($stmt->fetchAll(PDO::FETCH_ASSOC) as $it) {
            $grouped[(int) $it['sale_id']][] = $it;
        }
        foreach ($sales as &$sale) {
            $sale['items'] = $grouped[(int) $sale['id']] ?? [];
        }
        unset($sale);
        return $sales;
    }

    /**
     * @param array<int, array<string, mixed>> $purchases
     * @return array<int, array<string, mixed>>
     */
    private static function attachPurchaseItems(PDO $pdo, array $purchases): array
    {
        if (empty($purchases)) {
            return [];
        }
        $ids = array_map(static fn (array $r): int => (int) $r['id'], $purchases);
        $placeholders = implode(',', array_fill(0, count($ids), '?'));
        $stmt = $pdo->prepare("SELECT * FROM pos_purchase_items WHERE purchase_id IN ({$placeholders}) ORDER BY id ASC");
        $stmt->execute($ids);
        $grouped = [];
        foreach ($stmt->fetchAll(PDO::FETCH_ASSOC) as $it) {
            $grouped[(int) $it['purchase_id']][] = $it;
        }
        foreach ($purchases as &$pur) {
            $pur['items'] = $grouped[(int) $pur['id']] ?? [];
        }
        unset($pur);
        return $purchases;
    }

    private static function applyEntityOperation(
        PDO $pdo,
        int $merchantId,
        int $storeId,
        string $deviceId,
        string $entityType,
        string $entityUuid,
        string $action,
        array $p,
        int $seq
    ): array {
        $nowMs = JsonResponse::nowMs();

        return match ($entityType) {
            'CATEGORY' => self::syncCategory($pdo, $merchantId, $storeId, $entityUuid, $action, $p, $seq, $nowMs),
            'PRODUCT' => self::syncProduct($pdo, $merchantId, $storeId, $entityUuid, $action, $p, $seq, $nowMs),
            'CUSTOMER' => self::syncCustomer($pdo, $merchantId, $storeId, $entityUuid, $action, $p, $seq, $nowMs),
            'SUPPLIER' => self::syncSupplier($pdo, $merchantId, $storeId, $entityUuid, $action, $p, $seq, $nowMs),
            'SALE' => self::syncSale($pdo, $merchantId, $storeId, $deviceId, $entityUuid, $action, $p, $seq, $nowMs),
            'PURCHASE' => self::syncPurchase($pdo, $merchantId, $storeId, $deviceId, $entityUuid, $action, $p, $seq, $nowMs),
            'STOCK_MOVEMENT' => self::syncStockMovement($pdo, $merchantId, $storeId, $entityUuid, $p, $seq, $nowMs),
            'EXPENSE' => self::syncExpense($pdo, $merchantId, $storeId, $entityUuid, $action, $p, $seq, $nowMs),
            'CUSTOMER_PAYMENT' => self::syncCustomerPayment($pdo, $merchantId, $storeId, $entityUuid, $p, $seq, $nowMs),
            'SUPPLIER_PAYMENT' => self::syncSupplierPayment($pdo, $merchantId, $storeId, $entityUuid, $p, $seq, $nowMs),
            'INVENTORY' => self::syncInventory($pdo, $merchantId, $storeId, $entityUuid, $p, $seq, $nowMs),
            'SETTINGS' => self::syncSettings($pdo, $merchantId, $storeId, $p, $nowMs),
            'AUDIT_LOG' => self::syncAuditLog($pdo, $merchantId, $storeId, $entityUuid, $p, $seq, $nowMs),
            default => ['status' => 'REJECTED'],
        };
    }

    private static function syncCategory(PDO $pdo, int $m, int $s, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        if ($action === 'DELETE') {
            $pdo->prepare('UPDATE pos_categories SET deleted_at = CURRENT_TIMESTAMP, server_sequence = ?, updated_at_ms = ? WHERE merchant_id = ? AND store_id = ? AND uuid = ?')
                ->execute([$seq, $nowMs, $m, $s, $uuid]);
            return ['status' => 'APPLIED'];
        }
        $pdo->prepare(
            'INSERT INTO pos_categories (uuid, merchant_id, store_id, local_id, name, image_uri, version, server_sequence, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)
             ON DUPLICATE KEY UPDATE name = VALUES(name), image_uri = VALUES(image_uri), version = version + 1, server_sequence = VALUES(server_sequence), updated_at_ms = VALUES(updated_at_ms), deleted_at = NULL'
        )->execute([$uuid, $m, $s, $p['local_id'] ?? null, (string) ($p['name'] ?? ''), $p['image_uri'] ?? null, $seq, (int) ($p['updated_at_ms'] ?? $nowMs)]);
        return ['status' => 'APPLIED'];
    }

    private static function syncProduct(PDO $pdo, int $m, int $s, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        if ($action === 'DELETE') {
            $pdo->prepare('UPDATE pos_products SET deleted_at = CURRENT_TIMESTAMP, is_active = 0, server_sequence = ?, updated_at_ms = ? WHERE merchant_id = ? AND store_id = ? AND uuid = ?')
                ->execute([$seq, $nowMs, $m, $s, $uuid]);
            return ['status' => 'APPLIED'];
        }

        $baseVer = isset($p['base_version']) ? (int) $p['base_version'] : null;
        if ($baseVer !== null && $baseVer > 0) {
            $cur = $pdo->prepare('SELECT version, sell_price_cents, current_stock FROM pos_products WHERE merchant_id = ? AND store_id = ? AND uuid = ? LIMIT 1');
            $cur->execute([$m, $s, $uuid]);
            $existing = $cur->fetch(PDO::FETCH_ASSOC);
            if ($existing && (int) $existing['version'] > $baseVer) {
                return [
                    'status' => 'CONFLICT',
                    'conflict' => [
                        'reason' => 'PRODUCT_VERSION_MISMATCH',
                        'server_version' => (int) $existing['version'],
                        'server_sell_price_cents' => (int) $existing['sell_price_cents'],
                        'server_current_stock' => (float) $existing['current_stock'],
                    ],
                ];
            }
        }

        $stock = (float) ($p['current_stock'] ?? 0);
        $minStock = (float) ($p['min_stock'] ?? 0);
        $pdo->prepare(
            'INSERT INTO pos_products
             (uuid, merchant_id, store_id, local_id, barcode, name, description, category_uuid, category_local_id, category_name, unit,
              purchase_price_cents, sell_price_cents, wholesale_price_cents, special_price_cents, current_stock, min_stock,
              sku, tax_rate, is_taxable, is_active, image_uri, created_at_ms, updated_at_ms, version, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
             ON DUPLICATE KEY UPDATE
              barcode = VALUES(barcode), name = VALUES(name), description = VALUES(description),
              category_uuid = VALUES(category_uuid), category_local_id = VALUES(category_local_id), category_name = VALUES(category_name),
              unit = VALUES(unit), purchase_price_cents = VALUES(purchase_price_cents), sell_price_cents = VALUES(sell_price_cents),
              wholesale_price_cents = VALUES(wholesale_price_cents), special_price_cents = VALUES(special_price_cents),
              current_stock = VALUES(current_stock), min_stock = VALUES(min_stock), sku = VALUES(sku),
              tax_rate = VALUES(tax_rate), is_taxable = VALUES(is_taxable), is_active = VALUES(is_active),
              image_uri = VALUES(image_uri), updated_at_ms = VALUES(updated_at_ms), version = version + 1, server_sequence = VALUES(server_sequence), deleted_at = NULL'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null,
            (string) ($p['barcode'] ?? ''), (string) ($p['name'] ?? ''), (string) ($p['description'] ?? ''),
            $p['category_uuid'] ?? null, (int) ($p['category_id'] ?? 0), (string) ($p['category_name'] ?? ''),
            (string) ($p['unit'] ?? 'قطعة / Unité'),
            (int) ($p['purchase_price'] ?? 0), (int) ($p['sell_price'] ?? 0),
            (int) ($p['wholesale_price'] ?? 0), (int) ($p['special_price'] ?? 0),
            $stock, $minStock, (string) ($p['sku'] ?? ''), (float) ($p['tax_rate'] ?? 0),
            !empty($p['is_taxable']) ? 1 : 0, isset($p['is_active']) ? (!empty($p['is_active']) ? 1 : 0) : 1,
            $p['image_uri'] ?? null, (int) ($p['created_at'] ?? $nowMs), (int) ($p['updated_at'] ?? $nowMs), $seq,
        ]);

        if ($stock <= $minStock) {
            AuditService::notify('LOW_STOCK', 'WARNING', 'تنبيه مخزون منخفض / Low Stock', "المنتج {$p['name']} وصل إلى {$stock} (الحد الأدنى {$minStock})", $m, $s, ['product_uuid' => $uuid]);
        }
        return ['status' => 'APPLIED'];
    }

    private static function syncCustomer(PDO $pdo, int $m, int $s, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        if ($action === 'DELETE') {
            $pdo->prepare('UPDATE pos_customers SET deleted_at = CURRENT_TIMESTAMP, server_sequence = ?, updated_at_ms = ? WHERE merchant_id = ? AND store_id = ? AND uuid = ?')
                ->execute([$seq, $nowMs, $m, $s, $uuid]);
            return ['status' => 'APPLIED'];
        }
        $pdo->prepare(
            'INSERT INTO pos_customers
             (uuid, merchant_id, store_id, local_id, name, phone, address, balance_cents, total_purchases_cents,
              latitude, longitude, geo_radius_meters, is_geo_location_required, customer_number, barcode, version, server_sequence, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
             ON DUPLICATE KEY UPDATE
              name = VALUES(name), phone = VALUES(phone), address = VALUES(address),
              balance_cents = VALUES(balance_cents), total_purchases_cents = VALUES(total_purchases_cents),
              latitude = VALUES(latitude), longitude = VALUES(longitude), geo_radius_meters = VALUES(geo_radius_meters),
              is_geo_location_required = VALUES(is_geo_location_required), customer_number = VALUES(customer_number),
              barcode = VALUES(barcode), version = version + 1, server_sequence = VALUES(server_sequence), updated_at_ms = VALUES(updated_at_ms), deleted_at = NULL'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null,
            (string) ($p['name'] ?? ''), (string) ($p['phone'] ?? ''), (string) ($p['address'] ?? ''),
            (int) ($p['balance'] ?? 0), (int) ($p['total_purchases'] ?? 0),
            $p['latitude'] ?? null, $p['longitude'] ?? null, (float) ($p['geo_radius_meters'] ?? 150.0),
            !empty($p['is_geo_location_required']) ? 1 : 0, (int) ($p['customer_number'] ?? 0),
            (string) ($p['barcode'] ?? ''), $seq, (int) ($p['updated_at_ms'] ?? $nowMs),
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncSupplier(PDO $pdo, int $m, int $s, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        if ($action === 'DELETE') {
            $pdo->prepare('UPDATE pos_suppliers SET deleted_at = CURRENT_TIMESTAMP, server_sequence = ?, updated_at_ms = ? WHERE merchant_id = ? AND store_id = ? AND uuid = ?')
                ->execute([$seq, $nowMs, $m, $s, $uuid]);
            return ['status' => 'APPLIED'];
        }
        $pdo->prepare(
            'INSERT INTO pos_suppliers
             (uuid, merchant_id, store_id, local_id, name, phone, email, address, debt_balance_cents, version, server_sequence, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
             ON DUPLICATE KEY UPDATE
              name = VALUES(name), phone = VALUES(phone), email = VALUES(email), address = VALUES(address),
              debt_balance_cents = VALUES(debt_balance_cents), version = version + 1, server_sequence = VALUES(server_sequence), updated_at_ms = VALUES(updated_at_ms), deleted_at = NULL'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null,
            (string) ($p['name'] ?? ''), (string) ($p['phone'] ?? ''), (string) ($p['email'] ?? ''),
            (string) ($p['address'] ?? ''), (int) ($p['debt_balance'] ?? 0), $seq, (int) ($p['updated_at_ms'] ?? $nowMs),
        ]);
        return ['status' => 'APPLIED'];
    }

    /**
     * Financial Sale Sync (Phase 2 Immutability):
     * - Detects invoice_number collisions across distinct UUIDs -> CONFLICT (no silent LWW).
     * - Once posted, original total_amount_cents, discount_amount_cents, and line items are IMMUTABLE.
     * - Only independent lifecycle actions (VOID, SETTLE, RETURN) may update voided/paid status.
     */
    private static function syncSale(PDO $pdo, int $m, int $s, string $deviceId, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        $invoiceNumber = trim((string) ($p['invoice_number'] ?? ''));
        $checkInv = $pdo->prepare('SELECT id, uuid, total_amount_cents, discount_amount_cents, paid_amount_cents, is_voided FROM pos_sales WHERE merchant_id = ? AND store_id = ? AND invoice_number = ? LIMIT 1');
        $checkInv->execute([$m, $s, $invoiceNumber]);
        $byInv = $checkInv->fetch(PDO::FETCH_ASSOC);

        if ($byInv && $byInv['uuid'] !== $uuid) {
            return [
                'status' => 'CONFLICT',
                'conflict' => [
                    'reason' => 'INVOICE_NUMBER_COLLISION',
                    'invoice_number' => $invoiceNumber,
                    'existing_uuid' => $byInv['uuid'],
                    'incoming_uuid' => $uuid,
                ],
            ];
        }

        // Check if this UUID is already posted in the cloud ledger
        $existingStmt = $pdo->prepare('SELECT id, invoice_number, total_amount_cents, discount_amount_cents, paid_amount_cents, is_voided FROM pos_sales WHERE merchant_id = ? AND store_id = ? AND uuid = ? LIMIT 1');
        $existingStmt->execute([$m, $s, $uuid]);
        $existing = $existingStmt->fetch(PDO::FETCH_ASSOC);

        $totalCents = (int) ($p['total_amount'] ?? 0);
        $paidCents = (int) ($p['paid_amount'] ?? 0);
        $discountCents = (int) ($p['discount_amount'] ?? 0);
        $isVoided = !empty($p['is_voided']) || $action === 'VOID' ? 1 : 0;

        if ($existing) {
            if ($action === 'VOID') {
                if ((int) $existing['is_voided'] === 0) {
                    $pdo->prepare('UPDATE pos_sales SET is_voided = 1, version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                        ->execute([$seq, $nowMs, (int) $existing['id']]);
                    AuditService::notify('ANOMALY', 'WARNING', "إلغاء فاتورة بيع #{$existing['invoice_number']}", "تم إلغاء الفاتورة من الجهاز {$deviceId}", $m, $s, ['sale_uuid' => $uuid]);
                }
                return ['status' => 'APPLIED'];
            }

            if ($action === 'SETTLE') {
                if ((int) $existing['is_voided'] === 1) {
                    return [
                        'status' => 'CONFLICT',
                        'conflict' => ['reason' => 'POSTED_INVOICE_IMMUTABLE', 'detail' => 'Cannot settle a voided sale invoice.'],
                    ];
                }
                $newPaid = min((int) $existing['total_amount_cents'], max((int) $existing['paid_amount_cents'], $paidCents));
                $pdo->prepare('UPDATE pos_sales SET paid_amount_cents = ?, payment_method = ?, version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                    ->execute([$newPaid, (string) ($p['payment_method'] ?? 'CASH'), $seq, $nowMs, (int) $existing['id']]);
                return ['status' => 'APPLIED'];
            }

            if ($action === 'RETURN') {
                // Return is recorded as an independent stock movement / credit adjustment; original posted invoice remains intact
                $pdo->prepare('UPDATE pos_sales SET version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                    ->execute([$seq, $nowMs, (int) $existing['id']]);
                return ['status' => 'APPLIED'];
            }

            // Idempotent migration/replay with unchanged financial values
            if (
                in_array($action, ['CREATE', 'UPSERT'], true) &&
                (int) $existing['total_amount_cents'] === $totalCents &&
                (int) $existing['discount_amount_cents'] === $discountCents &&
                (int) $existing['is_voided'] === $isVoided
            ) {
                return ['status' => 'DUPLICATE_IGNORED'];
            }

            // Reject any direct financial tampering or deletion of an already-posted invoice
            return [
                'status' => 'CONFLICT',
                'conflict' => [
                    'reason' => 'POSTED_INVOICE_IMMUTABLE',
                    'invoice_number' => $existing['invoice_number'],
                    'server_total_cents' => (int) $existing['total_amount_cents'],
                    'incoming_total_cents' => $totalCents,
                    'detail' => 'Posted invoices cannot be directly altered or deleted; use independent VOID, RETURN, or SETTLE operations.',
                ],
            ];
        }

        // First-time insert of a new sale invoice + immutable line items
        $pdo->prepare(
            'INSERT INTO pos_sales
             (uuid, merchant_id, store_id, local_id, invoice_number, timestamp_ms, cashier_name, customer_uuid, customer_local_id,
              customer_name, total_amount_cents, discount_amount_cents, discount_type, paid_amount_cents, change_amount_cents,
              payment_method, is_voided, device_hardware_id, version, server_sequence, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, $invoiceNumber, (int) ($p['timestamp'] ?? $nowMs),
            (string) ($p['cashier_name'] ?? ''), $p['customer_uuid'] ?? null, (int) ($p['customer_id'] ?? 0),
            (string) ($p['customer_name'] ?? ''), $totalCents, $discountCents,
            (string) ($p['discount_type'] ?? 'VALUE'), $paidCents, (int) ($p['change_amount'] ?? 0),
            (string) ($p['payment_method'] ?? 'CASH'), $isVoided, $deviceId, $seq, $nowMs,
        ]);

        $saleId = (int) $pdo->lastInsertId();

        if (isset($p['items']) && is_array($p['items'])) {
            $insItem = $pdo->prepare(
                'INSERT INTO pos_sale_items
                 (merchant_id, store_id, sale_id, sale_uuid, product_uuid, product_local_id, product_name, quantity, unit_price_cents, discount_value_cents, total_line_price_cents, unit_cost_cents)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
            );
            foreach ($p['items'] as $it) {
                $insItem->execute([
                    $m, $s, $saleId, $uuid, $it['product_uuid'] ?? null, (int) ($it['product_id'] ?? 0),
                    (string) ($it['product_name'] ?? ''), (float) ($it['quantity'] ?? 0),
                    (int) ($it['unit_price'] ?? 0), (int) ($it['discount_value'] ?? 0),
                    (int) ($it['total_line_price'] ?? 0), (int) ($it['unit_cost'] ?? 0),
                ]);
            }
        }

        if ($action === 'CREATE' || $action === 'UPSERT') {
            $threshold = (int) ($pdo->query("SELECT setting_value FROM platform_settings WHERE setting_key = 'large_sale_alert_cents'")->fetchColumn() ?: 500000);
            if ($totalCents >= $threshold) {
                $amt = number_format($totalCents / 100, 2);
                AuditService::notify('SALE', 'INFO', "مبيعة جديدة #{$invoiceNumber}", "تمت مزامنة فاتورة بيع بمبلغ {$amt}", $m, $s, ['sale_uuid' => $uuid, 'total_cents' => $totalCents]);
            }
        }

        return ['status' => 'APPLIED'];
    }

    /**
     * Financial Purchase Sync (Phase 2 Immutability):
     * - Once posted, original total_amount_cents and purchase line items are IMMUTABLE.
     * - Only independent VOID, SETTLE, and RETURN actions may advance invoice lifecycle state.
     */
    private static function syncPurchase(PDO $pdo, int $m, int $s, string $deviceId, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        $existingStmt = $pdo->prepare('SELECT id, invoice_number, total_amount_cents, paid_amount_cents, is_voided FROM pos_purchases WHERE merchant_id = ? AND store_id = ? AND uuid = ? LIMIT 1');
        $existingStmt->execute([$m, $s, $uuid]);
        $existing = $existingStmt->fetch(PDO::FETCH_ASSOC);

        $totalCents = (int) ($p['total_amount'] ?? 0);
        $paidCents = (int) ($p['paid_amount'] ?? 0);
        $isVoided = !empty($p['is_voided']) || $action === 'VOID' ? 1 : 0;

        if ($existing) {
            if ($action === 'VOID') {
                if ((int) $existing['is_voided'] === 0) {
                    $pdo->prepare('UPDATE pos_purchases SET is_voided = 1, version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                        ->execute([$seq, $nowMs, (int) $existing['id']]);
                }
                return ['status' => 'APPLIED'];
            }

            if ($action === 'SETTLE') {
                if ((int) $existing['is_voided'] === 1) {
                    return [
                        'status' => 'CONFLICT',
                        'conflict' => ['reason' => 'POSTED_INVOICE_IMMUTABLE', 'detail' => 'Cannot settle a voided purchase invoice.'],
                    ];
                }
                $newPaid = min((int) $existing['total_amount_cents'], max((int) $existing['paid_amount_cents'], $paidCents));
                $pdo->prepare('UPDATE pos_purchases SET paid_amount_cents = ?, version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                    ->execute([$newPaid, $seq, $nowMs, (int) $existing['id']]);
                return ['status' => 'APPLIED'];
            }

            if ($action === 'RETURN') {
                $pdo->prepare('UPDATE pos_purchases SET version = version + 1, server_sequence = ?, updated_at_ms = ? WHERE id = ?')
                    ->execute([$seq, $nowMs, (int) $existing['id']]);
                return ['status' => 'APPLIED'];
            }

            if (
                in_array($action, ['CREATE', 'UPSERT'], true) &&
                (int) $existing['total_amount_cents'] === $totalCents &&
                (int) $existing['is_voided'] === $isVoided
            ) {
                return ['status' => 'DUPLICATE_IGNORED'];
            }

            return [
                'status' => 'CONFLICT',
                'conflict' => [
                    'reason' => 'POSTED_INVOICE_IMMUTABLE',
                    'invoice_number' => $existing['invoice_number'],
                    'server_total_cents' => (int) $existing['total_amount_cents'],
                    'incoming_total_cents' => $totalCents,
                    'detail' => 'Posted purchase invoices cannot be directly altered or deleted; use independent VOID, RETURN, or SETTLE operations.',
                ],
            ];
        }

        $pdo->prepare(
            'INSERT INTO pos_purchases
             (uuid, merchant_id, store_id, local_id, invoice_number, timestamp_ms, supplier_uuid, supplier_local_id,
              supplier_name, total_amount_cents, paid_amount_cents, is_voided, device_hardware_id, version, server_sequence, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, (string) ($p['invoice_number'] ?? ''),
            (int) ($p['timestamp'] ?? $nowMs), $p['supplier_uuid'] ?? null, (int) ($p['supplier_id'] ?? 0),
            (string) ($p['supplier_name'] ?? ''), $totalCents,
            $paidCents, $isVoided, $deviceId, $seq, $nowMs,
        ]);

        $purId = (int) $pdo->lastInsertId();

        if (isset($p['items']) && is_array($p['items'])) {
            $ins = $pdo->prepare(
                'INSERT INTO pos_purchase_items (merchant_id, store_id, purchase_id, purchase_uuid, product_uuid, product_local_id, product_name, quantity, unit_price_cents)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)'
            );
            foreach ($p['items'] as $it) {
                $ins->execute([
                    $m, $s, $purId, $uuid, $it['product_uuid'] ?? null, (int) ($it['product_id'] ?? 0),
                    (string) ($it['product_name'] ?? ''), (float) ($it['quantity'] ?? 0), (int) ($it['unit_price'] ?? 0),
                ]);
            }
        }
        return ['status' => 'APPLIED'];
    }

    private static function syncStockMovement(PDO $pdo, int $m, int $s, string $uuid, array $p, int $seq, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT IGNORE INTO pos_stock_movements
             (uuid, merchant_id, store_id, local_id, product_uuid, product_local_id, product_name, type, quantity, timestamp_ms, notes, reference_type, reference_id, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, $p['product_uuid'] ?? null, (int) ($p['product_id'] ?? 0),
            (string) ($p['product_name'] ?? ''), (string) ($p['type'] ?? 'CORRECTION'), (float) ($p['quantity'] ?? 0),
            (int) ($p['timestamp'] ?? $nowMs), (string) ($p['notes'] ?? ''),
            (string) ($p['reference_type'] ?? ''), (int) ($p['reference_id'] ?? 0), $seq,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncExpense(PDO $pdo, int $m, int $s, string $uuid, string $action, array $p, int $seq, int $nowMs): array
    {
        if ($action === 'DELETE') {
            $pdo->prepare('UPDATE pos_expenses SET deleted_at = CURRENT_TIMESTAMP, server_sequence = ? WHERE merchant_id = ? AND store_id = ? AND uuid = ?')
                ->execute([$seq, $m, $s, $uuid]);
            return ['status' => 'APPLIED'];
        }
        $pdo->prepare(
            'INSERT INTO pos_expenses (uuid, merchant_id, store_id, local_id, title, amount_cents, timestamp_ms, category, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
             ON DUPLICATE KEY UPDATE title = VALUES(title), amount_cents = VALUES(amount_cents), category = VALUES(category), server_sequence = VALUES(server_sequence), deleted_at = NULL'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, (string) ($p['title'] ?? ''),
            (int) ($p['amount'] ?? 0), (int) ($p['timestamp'] ?? $nowMs), (string) ($p['category'] ?? ''), $seq,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncCustomerPayment(PDO $pdo, int $m, int $s, string $uuid, array $p, int $seq, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT IGNORE INTO pos_customer_payments
             (uuid, merchant_id, store_id, local_id, customer_uuid, customer_local_id, customer_name, amount_cents, previous_balance_cents, new_balance_cents, payment_method, notes, timestamp_ms, cashier_name, sale_local_id, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, $p['customer_uuid'] ?? null, (int) ($p['customer_id'] ?? 0),
            (string) ($p['customer_name'] ?? ''), (int) ($p['amount'] ?? 0),
            (int) ($p['previous_balance'] ?? 0), (int) ($p['new_balance'] ?? 0),
            (string) ($p['payment_method'] ?? 'CASH'), (string) ($p['notes'] ?? ''),
            (int) ($p['timestamp'] ?? $nowMs), (string) ($p['cashier_name'] ?? ''),
            (int) ($p['sale_id'] ?? 0), $seq,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncSupplierPayment(PDO $pdo, int $m, int $s, string $uuid, array $p, int $seq, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT IGNORE INTO pos_supplier_payments
             (uuid, merchant_id, store_id, local_id, supplier_uuid, supplier_local_id, supplier_name, amount_cents, previous_debt_cents, new_debt_cents, payment_method, notes, timestamp_ms, cashier_name, purchase_local_id, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, $p['supplier_uuid'] ?? null, (int) ($p['supplier_id'] ?? 0),
            (string) ($p['supplier_name'] ?? ''), (int) ($p['amount'] ?? 0),
            (int) ($p['previous_debt'] ?? 0), (int) ($p['new_debt'] ?? 0),
            (string) ($p['payment_method'] ?? 'CASH'), (string) ($p['notes'] ?? ''),
            (int) ($p['timestamp'] ?? $nowMs), (string) ($p['cashier_name'] ?? ''),
            (int) ($p['purchase_id'] ?? 0), $seq,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncInventory(PDO $pdo, int $m, int $s, string $uuid, array $p, int $seq, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT INTO pos_inventories
             (uuid, merchant_id, store_id, local_id, reference, title, type, status, scope_summary, notes, created_by,
              created_at_ms, updated_at_ms, completed_at_ms, approved_by, duplicate_scan_mode, total_items_count,
              counted_items_count, discrepancy_items_count, total_shortage_value_cents, total_surplus_value_cents, net_discrepancy_value_cents, version, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
             ON DUPLICATE KEY UPDATE
              status = VALUES(status), notes = VALUES(notes), updated_at_ms = VALUES(updated_at_ms),
              completed_at_ms = VALUES(completed_at_ms), approved_by = VALUES(approved_by),
              total_items_count = VALUES(total_items_count), counted_items_count = VALUES(counted_items_count),
              discrepancy_items_count = VALUES(discrepancy_items_count), total_shortage_value_cents = VALUES(total_shortage_value_cents),
              total_surplus_value_cents = VALUES(total_surplus_value_cents), net_discrepancy_value_cents = VALUES(net_discrepancy_value_cents),
              version = version + 1, server_sequence = VALUES(server_sequence)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, (string) ($p['reference'] ?? ''), (string) ($p['title'] ?? ''),
            (string) ($p['type'] ?? 'GENERAL'), (string) ($p['status'] ?? 'DRAFT'), (string) ($p['scope_summary'] ?? ''),
            (string) ($p['notes'] ?? ''), (string) ($p['created_by'] ?? ''),
            (int) ($p['created_at'] ?? $nowMs), (int) ($p['updated_at'] ?? $nowMs),
            $p['completed_at'] ?? null, $p['approved_by'] ?? null, (string) ($p['duplicate_scan_mode'] ?? 'INCREMENT'),
            (int) ($p['total_items_count'] ?? 0), (int) ($p['counted_items_count'] ?? 0), (int) ($p['discrepancy_items_count'] ?? 0),
            (int) ($p['total_shortage_value_cents'] ?? 0), (int) ($p['total_surplus_value_cents'] ?? 0),
            (int) ($p['net_discrepancy_value_cents'] ?? 0), $seq,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncSettings(PDO $pdo, int $m, int $s, array $p, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT INTO pos_store_settings (store_id, merchant_id, shop_name, shop_address, shop_phone, tax_number, receipt_header, receipt_footer, language, currency, allow_negative_stock, settings_json, updated_at_ms)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
             ON DUPLICATE KEY UPDATE
              shop_name = VALUES(shop_name), shop_address = VALUES(shop_address), shop_phone = VALUES(shop_phone),
              tax_number = VALUES(tax_number), receipt_header = VALUES(receipt_header), receipt_footer = VALUES(receipt_footer),
              language = VALUES(language), currency = VALUES(currency), allow_negative_stock = VALUES(allow_negative_stock),
              settings_json = VALUES(settings_json), updated_at_ms = VALUES(updated_at_ms)'
        )->execute([
            $s, $m, (string) ($p['shop_name'] ?? ''), (string) ($p['shop_address'] ?? ''),
            (string) ($p['shop_phone'] ?? ''), (string) ($p['tax_number'] ?? ''),
            (string) ($p['receipt_header'] ?? ''), (string) ($p['receipt_footer'] ?? ''),
            (string) ($p['language'] ?? 'AR'), (string) ($p['currency'] ?? 'MAD'),
            !empty($p['allow_negative_stock']) ? 1 : 0, json_encode($p, JSON_UNESCAPED_UNICODE), $nowMs,
        ]);
        return ['status' => 'APPLIED'];
    }

    private static function syncAuditLog(PDO $pdo, int $m, int $s, string $uuid, array $p, int $seq, int $nowMs): array
    {
        $pdo->prepare(
            'INSERT IGNORE INTO pos_audit_logs (uuid, merchant_id, store_id, local_id, action_type, entity_type, entity_id, details, username, user_role, timestamp_ms, is_critical, server_sequence)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
        )->execute([
            $uuid, $m, $s, $p['local_id'] ?? null, (string) ($p['action_type'] ?? 'INFO'),
            (string) ($p['entity_type'] ?? 'SYSTEM'), (string) ($p['entity_id'] ?? ''),
            (string) ($p['details'] ?? ''), (string) ($p['username'] ?? ''),
            (string) ($p['user_role'] ?? 'CASHIER'), (int) ($p['timestamp'] ?? $nowMs),
            !empty($p['is_critical']) ? 1 : 0, $seq,
        ]);
        return ['status' => 'APPLIED'];
    }
}
