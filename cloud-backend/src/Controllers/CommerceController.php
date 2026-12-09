<?php

declare(strict_types=1);

namespace RmPos\Cloud\Controllers;

use PDO;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Middleware\AuthMiddleware;
use RmPos\Cloud\Services\AuditService;

/**
 * Commerce, Analytics, Finance, Reports, Audit Logs, Notifications & Settings Controller
 * powering both RM.POS Admin Web and RM.POS Manager Android.
 */
final class CommerceController
{
    private static function scopeFilters(array $user, string $permission): array
    {
        $reqM = isset($_GET['merchant_id']) && $_GET['merchant_id'] !== '' ? (int) $_GET['merchant_id'] : null;
        $reqS = isset($_GET['store_id']) && $_GET['store_id'] !== '' ? (int) $_GET['store_id'] : null;
        return AuthMiddleware::requirePermission($user, $permission, $reqM, $reqS, false);
    }

    public static function dashboard(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'reports.view');
        $pdo = Connection::get();

        $mFilter = $scope['merchant_id'] !== null ? ' AND merchant_id = ?' : '';
        $sFilter = $scope['store_id'] !== null ? ' AND store_id = ?' : '';
        $params = array_values(array_filter([$scope['merchant_id'], $scope['store_id']], fn ($v) => $v !== null));

        $queryOne = function (string $sql, array $p) use ($pdo): int {
            $st = $pdo->prepare($sql);
            $st->execute($p);
            return (int) ($st->fetchColumn() ?: 0);
        };

        $totalMerchants = $scope['merchant_id'] !== null ? 1 : (int) $pdo->query('SELECT COUNT(*) FROM merchants')->fetchColumn();
        $totalStores = $queryOne("SELECT COUNT(*) FROM stores WHERE 1=1{$mFilter}", $scope['merchant_id'] !== null ? [$scope['merchant_id']] : []);
        $totalUsers = $scope['merchant_id'] !== null
            ? $queryOne('SELECT COUNT(*) FROM merchant_members WHERE merchant_id = ?', [$scope['merchant_id']])
            : (int) $pdo->query('SELECT COUNT(*) FROM cloud_users')->fetchColumn();
        $activeDevices = $queryOne("SELECT COUNT(*) FROM devices WHERE status = 'ACTIVE'{$mFilter}{$sFilter}", $params);

        $totalSalesCents = $queryOne("SELECT COALESCE(SUM(total_amount_cents), 0) FROM pos_sales WHERE is_voided = 0{$mFilter}{$sFilter}", $params);
        $totalPurchasesCents = $queryOne("SELECT COALESCE(SUM(total_amount_cents), 0) FROM pos_purchases WHERE is_voided = 0{$mFilter}{$sFilter}", $params);
        $totalExpensesCents = $queryOne("SELECT COALESCE(SUM(amount_cents), 0) FROM pos_expenses WHERE deleted_at IS NULL{$mFilter}{$sFilter}", $params);
        $customerDebtsCents = $queryOne("SELECT COALESCE(SUM(balance_cents), 0) FROM pos_customers WHERE deleted_at IS NULL{$mFilter}{$sFilter}", $params);
        $supplierDebtsCents = $queryOne("SELECT COALESCE(SUM(debt_balance_cents), 0) FROM pos_suppliers WHERE deleted_at IS NULL{$mFilter}{$sFilter}", $params);

        $profitSql = "SELECT COALESCE(SUM(si.total_line_price_cents - ROUND(si.quantity * si.unit_cost_cents)), 0)
                      FROM pos_sale_items si
                      INNER JOIN pos_sales s ON s.id = si.sale_id
                      WHERE s.is_voided = 0" .
                      ($scope['merchant_id'] !== null ? ' AND s.merchant_id = ?' : '') .
                      ($scope['store_id'] !== null ? ' AND s.store_id = ?' : '');
        $grossProfitCents = $queryOne($profitSql, $params);

        // Daily series (last 30 days)
        $dailyStmt = $pdo->prepare(
            "SELECT DATE(FROM_UNIXTIME(timestamp_ms / 1000)) AS bucket,
                    COALESCE(SUM(total_amount_cents), 0) AS sales_cents,
                    COUNT(*) AS invoice_count
             FROM pos_sales
             WHERE is_voided = 0 AND timestamp_ms >= ?{$mFilter}{$sFilter}
             GROUP BY bucket ORDER BY bucket ASC"
        );
        $dailyStmt->execute(array_merge([(time() - 30 * 86400) * 1000], $params));
        $dailySeries = $dailyStmt->fetchAll(PDO::FETCH_ASSOC);

        // Monthly series (last 12 months)
        $monthlyStmt = $pdo->prepare(
            "SELECT DATE_FORMAT(FROM_UNIXTIME(timestamp_ms / 1000), '%Y-%m') AS bucket,
                    COALESCE(SUM(total_amount_cents), 0) AS sales_cents,
                    COUNT(*) AS invoice_count
             FROM pos_sales
             WHERE is_voided = 0 AND timestamp_ms >= ?{$mFilter}{$sFilter}
             GROUP BY bucket ORDER BY bucket ASC"
        );
        $monthlyStmt->execute(array_merge([(time() - 365 * 86400) * 1000], $params));
        $monthlySeries = $monthlyStmt->fetchAll(PDO::FETCH_ASSOC);

        // Merchant performance comparison (for Platform Admin)
        $merchantComparison = [];
        if (!empty($user['is_platform_admin'])) {
            $merchantComparison = $pdo->query(
                "SELECT m.id, m.name, m.status,
                        COUNT(DISTINCT s.id) AS stores_count,
                        COALESCE(SUM(CASE WHEN ps.is_voided = 0 THEN ps.total_amount_cents ELSE 0 END), 0) AS sales_cents,
                        COUNT(DISTINCT CASE WHEN ps.is_voided = 0 THEN ps.id END) AS invoices_count
                 FROM merchants m
                 LEFT JOIN stores s ON s.merchant_id = m.id
                 LEFT JOIN pos_sales ps ON ps.merchant_id = m.id
                 GROUP BY m.id ORDER BY sales_cents DESC LIMIT 15"
            )->fetchAll(PDO::FETCH_ASSOC);
        }

        JsonResponse::send([
            'ok' => true,
            'kpis' => [
                'total_merchants' => $totalMerchants,
                'total_stores' => $totalStores,
                'total_users' => $totalUsers,
                'active_devices' => $activeDevices,
                'total_sales_cents' => $totalSalesCents,
                'total_purchases_cents' => $totalPurchasesCents,
                'gross_profit_cents' => $grossProfitCents,
                'net_profit_cents' => $grossProfitCents - $totalExpensesCents,
                'total_expenses_cents' => $totalExpensesCents,
                'customer_debts_cents' => $customerDebtsCents,
                'supplier_debts_cents' => $supplierDebtsCents,
            ],
            'charts' => [
                'daily' => $dailySeries,
                'monthly' => $monthlySeries,
            ],
            'merchant_comparison' => $merchantComparison,
        ]);
    }

    public static function listSales(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'sales.view');
        $pdo = Connection::get();

        $sql = "SELECT ps.*, m.name AS merchant_name, st.name AS store_name
                FROM pos_sales ps
                INNER JOIN merchants m ON m.id = ps.merchant_id
                INNER JOIN stores st ON st.id = ps.store_id
                WHERE 1=1";
        $params = [];
        if ($scope['merchant_id'] !== null) {
            $sql .= ' AND ps.merchant_id = ?';
            $params[] = $scope['merchant_id'];
        }
        if ($scope['store_id'] !== null) {
            $sql .= ' AND ps.store_id = ?';
            $params[] = $scope['store_id'];
        }
        if (!empty($_GET['cashier'])) {
            $sql .= ' AND ps.cashier_name LIKE ?';
            $params[] = '%' . trim((string) $_GET['cashier']) . '%';
        }
        if (!empty($_GET['q'])) {
            $q = '%' . trim((string) $_GET['q']) . '%';
            $sql .= ' AND (ps.invoice_number LIKE ? OR ps.customer_name LIKE ? OR ps.cashier_name LIKE ?)';
            array_push($params, $q, $q, $q);
        }
        if (!empty($_GET['from_ms'])) {
            $sql .= ' AND ps.timestamp_ms >= ?';
            $params[] = (int) $_GET['from_ms'];
        }
        if (!empty($_GET['to_ms'])) {
            $sql .= ' AND ps.timestamp_ms <= ?';
            $params[] = (int) $_GET['to_ms'];
        }
        $limit = min(200, max(1, (int) ($_GET['limit'] ?? 100)));
        $sql .= " ORDER BY ps.timestamp_ms DESC LIMIT {$limit}";
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        JsonResponse::send(['ok' => true, 'sales' => $stmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function saleDetail(int $saleId): never
    {
        $user = AuthMiddleware::authenticate();
        $pdo = Connection::get();
        $stmt = $pdo->prepare('SELECT ps.*, m.name AS merchant_name, st.name AS store_name FROM pos_sales ps INNER JOIN merchants m ON m.id = ps.merchant_id INNER JOIN stores st ON st.id = ps.store_id WHERE ps.id = ? LIMIT 1');
        $stmt->execute([$saleId]);
        $sale = $stmt->fetch(PDO::FETCH_ASSOC);
        if (!$sale) {
            JsonResponse::error('NOT_FOUND', 'Sale invoice not found.', 404);
        }
        AuthMiddleware::requirePermission($user, 'sales.view', (int) $sale['merchant_id'], (int) $sale['store_id'], true);

        $itStmt = $pdo->prepare('SELECT * FROM pos_sale_items WHERE sale_id = ? ORDER BY id ASC');
        $itStmt->execute([$saleId]);
        JsonResponse::send(['ok' => true, 'sale' => $sale, 'items' => $itStmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function listPurchases(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'finance.view');
        $pdo = Connection::get();

        $sql = "SELECT pp.*, m.name AS merchant_name, st.name AS store_name
                FROM pos_purchases pp
                INNER JOIN merchants m ON m.id = pp.merchant_id
                INNER JOIN stores st ON st.id = pp.store_id
                WHERE 1=1";
        $params = [];
        if ($scope['merchant_id'] !== null) {
            $sql .= ' AND pp.merchant_id = ?';
            $params[] = $scope['merchant_id'];
        }
        if ($scope['store_id'] !== null) {
            $sql .= ' AND pp.store_id = ?';
            $params[] = $scope['store_id'];
        }
        $sql .= ' ORDER BY pp.timestamp_ms DESC LIMIT 150';
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        $rows = $stmt->fetchAll(PDO::FETCH_ASSOC);
        JsonResponse::send(['ok' => true, 'items' => $rows, 'purchases' => $rows]);
    }

    public static function listProducts(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'inventory.view');
        $pdo = Connection::get();

        $sql = "SELECT p.*, m.name AS merchant_name, st.name AS store_name
                FROM pos_products p
                INNER JOIN merchants m ON m.id = p.merchant_id
                INNER JOIN stores st ON st.id = p.store_id
                WHERE p.deleted_at IS NULL";
        $params = [];
        if ($scope['merchant_id'] !== null) {
            $sql .= ' AND p.merchant_id = ?';
            $params[] = $scope['merchant_id'];
        }
        if ($scope['store_id'] !== null) {
            $sql .= ' AND p.store_id = ?';
            $params[] = $scope['store_id'];
        }
        if (!empty($_GET['low_stock_only'])) {
            $sql .= ' AND p.current_stock <= p.min_stock';
        }
        if (!empty($_GET['q'])) {
            $q = '%' . trim((string) $_GET['q']) . '%';
            $sql .= ' AND (p.name LIKE ? OR p.barcode LIKE ? OR p.sku LIKE ?)';
            array_push($params, $q, $q, $q);
        }
        $sql .= ' ORDER BY p.updated_at_ms DESC LIMIT 250';
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        JsonResponse::send(['ok' => true, 'products' => $stmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function financeOverview(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'finance.view');
        $pdo = Connection::get();

        $mFilter = $scope['merchant_id'] !== null ? ' AND merchant_id = ?' : '';
        $sFilter = $scope['store_id'] !== null ? ' AND store_id = ?' : '';
        $params = array_values(array_filter([$scope['merchant_id'], $scope['store_id']], fn ($v) => $v !== null));

        $exp = $pdo->prepare("SELECT * FROM pos_expenses WHERE deleted_at IS NULL{$mFilter}{$sFilter} ORDER BY timestamp_ms DESC LIMIT 100");
        $exp->execute($params);
        $cp = $pdo->prepare("SELECT * FROM pos_customer_payments WHERE 1=1{$mFilter}{$sFilter} ORDER BY timestamp_ms DESC LIMIT 100");
        $cp->execute($params);
        $sp = $pdo->prepare("SELECT * FROM pos_supplier_payments WHERE 1=1{$mFilter}{$sFilter} ORDER BY timestamp_ms DESC LIMIT 100");
        $sp->execute($params);
        $custDebts = $pdo->prepare("SELECT id, uuid, name, phone, balance_cents, total_purchases_cents FROM pos_customers WHERE balance_cents > 0 AND deleted_at IS NULL{$mFilter}{$sFilter} ORDER BY balance_cents DESC LIMIT 100");
        $custDebts->execute($params);
        $supDebts = $pdo->prepare("SELECT id, uuid, name, phone, debt_balance_cents FROM pos_suppliers WHERE debt_balance_cents > 0 AND deleted_at IS NULL{$mFilter}{$sFilter} ORDER BY debt_balance_cents DESC LIMIT 100");
        $supDebts->execute($params);

        JsonResponse::send([
            'ok' => true,
            'expenses' => $exp->fetchAll(PDO::FETCH_ASSOC),
            'customer_payments' => $cp->fetchAll(PDO::FETCH_ASSOC),
            'supplier_payments' => $sp->fetchAll(PDO::FETCH_ASSOC),
            'customer_debts' => $custDebts->fetchAll(PDO::FETCH_ASSOC),
            'supplier_debts' => $supDebts->fetchAll(PDO::FETCH_ASSOC),
        ]);
    }

    public static function auditLogs(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'reports.view');
        $pdo = Connection::get();

        if ($scope['merchant_id'] === null && !empty($user['is_platform_admin'])) {
            $platformLogs = $pdo->query('SELECT * FROM platform_audit_logs ORDER BY created_at DESC LIMIT 150')->fetchAll(PDO::FETCH_ASSOC);
            $storeLogs = $pdo->query('SELECT * FROM pos_audit_logs ORDER BY timestamp_ms DESC LIMIT 150')->fetchAll(PDO::FETCH_ASSOC);
        } else {
            $pStmt = $pdo->prepare('SELECT * FROM platform_audit_logs WHERE merchant_id = ? ORDER BY created_at DESC LIMIT 150');
            $pStmt->execute([$scope['merchant_id']]);
            $platformLogs = $pStmt->fetchAll(PDO::FETCH_ASSOC);

            $sStmt = $pdo->prepare('SELECT * FROM pos_audit_logs WHERE merchant_id = ? ORDER BY timestamp_ms DESC LIMIT 150');
            $sStmt->execute([$scope['merchant_id']]);
            $storeLogs = $sStmt->fetchAll(PDO::FETCH_ASSOC);
        }
        JsonResponse::send(['ok' => true, 'platform_logs' => $platformLogs, 'store_logs' => $storeLogs]);
    }

    public static function notifications(): never
    {
        $user = AuthMiddleware::authenticate();
        $scope = self::scopeFilters($user, 'notifications.view');
        $pdo = Connection::get();
        if ($scope['merchant_id'] === null && !empty($user['is_platform_admin'])) {
            $rows = $pdo->query('SELECT * FROM notifications ORDER BY created_at DESC LIMIT 100')->fetchAll(PDO::FETCH_ASSOC);
        } else {
            $stmt = $pdo->prepare('SELECT * FROM notifications WHERE merchant_id = ? ORDER BY created_at DESC LIMIT 100');
            $stmt->execute([$scope['merchant_id']]);
            $rows = $stmt->fetchAll(PDO::FETCH_ASSOC);
        }
        JsonResponse::send(['ok' => true, 'notifications' => $rows]);
    }

    public static function getPlatformSettings(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $pdo = Connection::get();
        $rows = $pdo->query('SELECT setting_key, setting_value, updated_at FROM platform_settings ORDER BY setting_key ASC')->fetchAll(PDO::FETCH_ASSOC);
        $map = [];
        foreach ($rows as $r) {
            $map[$r['setting_key']] = $r['setting_value'];
        }
        JsonResponse::send(['ok' => true, 'settings' => $map]);
    }

    public static function updatePlatformSettings(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $body = JsonResponse::readJsonBody();
        $allowed = ['default_currency', 'default_language', 'default_tax_rate', 'default_offline_grace_days', 'require_mfa_for_platform_admins', 'sync_outage_alert_hours', 'large_sale_alert_cents'];
        $pdo = Connection::get();
        $stmt = $pdo->prepare(
            'INSERT INTO platform_settings (setting_key, setting_value, updated_by_user_id) VALUES (?, ?, ?)
             ON DUPLICATE KEY UPDATE setting_value = VALUES(setting_value), updated_by_user_id = VALUES(updated_by_user_id)'
        );
        foreach ($allowed as $key) {
            if (array_key_exists($key, $body)) {
                $stmt->execute([$key, (string) $body[$key], (int) $user['id']]);
            }
        }
        AuditService::log('PLATFORM_SETTINGS_UPDATE', 'SETTINGS', 'GLOBAL', 'Updated platform settings', $user, null, null, true);
        JsonResponse::send(['ok' => true]);
    }
}
