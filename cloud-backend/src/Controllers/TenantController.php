<?php

declare(strict_types=1);

namespace RmPos\Cloud\Controllers;

use PDO;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Middleware\AuthMiddleware;
use RmPos\Cloud\Security\PasswordService;
use RmPos\Cloud\Services\AuditService;

/**
 * Multi-Tenant Management Controller: Merchants, Stores, Cloud Users & RBAC, and POS Devices.
 */
final class TenantController
{
    public static function listMerchants(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $pdo = Connection::get();

        $search = trim((string) ($_GET['q'] ?? ''));
        $status = trim((string) ($_GET['status'] ?? ''));
        $sql = "SELECT m.*,
                (SELECT COUNT(*) FROM stores s WHERE s.merchant_id = m.id) AS stores_count,
                (SELECT COUNT(*) FROM merchant_members mm WHERE mm.merchant_id = m.id) AS users_count,
                (SELECT COUNT(*) FROM devices d WHERE d.merchant_id = m.id AND d.status = 'ACTIVE') AS active_devices_count,
                (SELECT COALESCE(SUM(ps.total_amount_cents), 0) FROM pos_sales ps WHERE ps.merchant_id = m.id AND ps.is_voided = 0) AS total_sales_cents,
                (SELECT sub.plan_code FROM subscriptions sub WHERE sub.merchant_id = m.id ORDER BY sub.expires_at DESC LIMIT 1) AS plan_code,
                (SELECT sub.expires_at FROM subscriptions sub WHERE sub.merchant_id = m.id ORDER BY sub.expires_at DESC LIMIT 1) AS subscription_expires_at
                FROM merchants m WHERE 1=1";
        $params = [];
        if ($search !== '') {
            $sql .= ' AND (m.name LIKE ? OR m.code LIKE ? OR m.owner_email LIKE ?)';
            $like = "%{$search}%";
            $params = [$like, $like, $like];
        }
        if ($status !== '' && in_array($status, ['ACTIVE', 'SUSPENDED', 'TRIAL', 'ARCHIVED'], true)) {
            $sql .= ' AND m.status = ?';
            $params[] = $status;
        }
        $sql .= ' ORDER BY m.created_at DESC';
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        JsonResponse::send(['ok' => true, 'merchants' => $stmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function createMerchant(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $body = JsonResponse::readJsonBody();

        $name = trim((string) ($body['name'] ?? ''));
        $code = strtoupper(trim((string) ($body['code'] ?? 'M-' . strtoupper(substr(bin2hex(random_bytes(3)), 0, 6)))));
        $ownerEmail = strtolower(trim((string) ($body['owner_email'] ?? '')));
        $ownerName = trim((string) ($body['owner_name'] ?? $name));
        $ownerPassword = (string) ($body['owner_password'] ?? '');
        $currency = strtoupper(trim((string) ($body['default_currency'] ?? 'MAD')));
        $language = strtoupper(trim((string) ($body['default_language'] ?? 'AR')));
        $planCode = strtoupper(trim((string) ($body['plan_code'] ?? 'PRO')));
        $maxStores = max(1, (int) ($body['max_stores'] ?? 3));
        $maxDevices = max(1, (int) ($body['max_devices'] ?? 5));
        $maxUsers = max(1, (int) ($body['max_users'] ?? 10));
        $durationDays = max(7, (int) ($body['duration_days'] ?? 365));

        if ($name === '' || !filter_var($ownerEmail, FILTER_VALIDATE_EMAIL)) {
            JsonResponse::error('VALIDATION_ERROR', 'Merchant name and valid owner_email are required.', 400);
        }
        if ($ownerPassword !== '') {
            $pwErr = PasswordService::validateStrength($ownerPassword);
            if ($pwErr !== null) {
                JsonResponse::error('WEAK_PASSWORD', $pwErr, 400);
            }
        }

        $result = Connection::transaction(function (PDO $pdo) use (
            $name, $code, $ownerEmail, $ownerName, $ownerPassword, $currency, $language, $planCode, $maxStores, $maxDevices, $maxUsers, $durationDays, $body
        ): array {
            $mUuid = JsonResponse::uuidV4();
            $pdo->prepare(
                'INSERT INTO merchants (uuid, code, name, legal_name, owner_email, owner_phone, default_currency, default_language, status)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, "ACTIVE")'
            )->execute([
                $mUuid, $code, $name, trim((string) ($body['legal_name'] ?? '')),
                $ownerEmail, trim((string) ($body['owner_phone'] ?? '')),
                $currency, in_array($language, ['AR', 'FR', 'EN'], true) ? $language : 'AR',
            ]);
            $merchantId = (int) $pdo->lastInsertId();

            // Create initial default main store
            $storeUuid = JsonResponse::uuidV4();
            $storeName = trim((string) ($body['initial_store_name'] ?? ($name . ' - الرئيسي')));
            $pdo->prepare(
                'INSERT INTO stores (uuid, merchant_id, code, name, address, phone, currency, language, status)
                 VALUES (?, ?, "MAIN", ?, ?, ?, ?, ?, "ACTIVE")'
            )->execute([
                $storeUuid, $merchantId, $storeName,
                trim((string) ($body['address'] ?? '')),
                trim((string) ($body['owner_phone'] ?? '')),
                $currency, in_array($language, ['AR', 'FR', 'EN'], true) ? $language : 'AR',
            ]);
            $storeId = (int) $pdo->lastInsertId();

            // Create initial subscription
            $startsAt = gmdate('Y-m-d H:i:s');
            $expiresAt = gmdate('Y-m-d H:i:s', time() + ($durationDays * 86400));
            $pdo->prepare(
                'INSERT INTO subscriptions (uuid, merchant_id, plan_code, plan_name, max_stores, max_devices, max_users, starts_at, expires_at, status, currency)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, "ACTIVE", ?)'
            )->execute([
                JsonResponse::uuidV4(), $merchantId,
                in_array($planCode, ['STARTER', 'PRO', 'ENTERPRISE', 'CUSTOM'], true) ? $planCode : 'PRO',
                "RM.POS {$planCode}", $maxStores, $maxDevices, $maxUsers, $startsAt, $expiresAt, $currency,
            ]);

            // Create or link merchant owner user if password supplied
            $ownerUserId = null;
            if ($ownerPassword !== '') {
                $uStmt = $pdo->prepare('SELECT id FROM cloud_users WHERE email = ? LIMIT 1');
                $uStmt->execute([$ownerEmail]);
                $ownerUserId = $uStmt->fetchColumn() ?: null;
                if ($ownerUserId === null) {
                    $pdo->prepare(
                        "INSERT INTO cloud_users (uuid, email, full_name, phone, password_hash, platform_role, status)
                         VALUES (?, ?, ?, ?, ?, 'TENANT_USER', 'ACTIVE')"
                    )->execute([
                        JsonResponse::uuidV4(), $ownerEmail, $ownerName,
                        trim((string) ($body['owner_phone'] ?? '')),
                        PasswordService::hash($ownerPassword),
                    ]);
                    $ownerUserId = (int) $pdo->lastInsertId();
                }
                $pdo->prepare(
                    "INSERT IGNORE INTO merchant_members (merchant_id, cloud_user_id, role_code, status)
                     VALUES (?, ?, 'MERCHANT_OWNER', 'ACTIVE')"
                )->execute([$merchantId, (int) $ownerUserId]);
                $pdo->prepare(
                    "INSERT IGNORE INTO store_members (merchant_id, store_id, cloud_user_id, role_code, status)
                     VALUES (?, ?, ?, 'MERCHANT_OWNER', 'ACTIVE')"
                )->execute([$merchantId, $storeId, (int) $ownerUserId]);
            }

            return ['merchant_id' => $merchantId, 'merchant_uuid' => $mUuid, 'store_id' => $storeId, 'owner_user_id' => $ownerUserId];
        });

        AuditService::log('MERCHANT_CREATE', 'MERCHANT', (string) $result['merchant_id'], "Created merchant {$name} ({$code})", $user, $result['merchant_id'], $result['store_id'], true);
        JsonResponse::send(['ok' => true] + $result, 201);
    }

    public static function updateMerchantStatus(int $merchantId): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $body = JsonResponse::readJsonBody();
        $status = strtoupper(trim((string) ($body['status'] ?? '')));
        if (!in_array($status, ['ACTIVE', 'SUSPENDED', 'TRIAL', 'ARCHIVED'], true)) {
            JsonResponse::error('INVALID_STATUS', 'Status must be ACTIVE, SUSPENDED, TRIAL, or ARCHIVED.', 400);
        }
        $reason = trim((string) ($body['reason'] ?? ''));
        $pdo = Connection::get();
        $pdo->prepare('UPDATE merchants SET status = ?, suspension_reason = ? WHERE id = ?')
            ->execute([$status, $reason !== '' ? $reason : null, $merchantId]);

        AuditService::log('MERCHANT_STATUS_CHANGE', 'MERCHANT', (string) $merchantId, "Changed merchant status to {$status}: {$reason}", $user, $merchantId, null, true);
        JsonResponse::send(['ok' => true, 'merchant_id' => $merchantId, 'status' => $status]);
    }

    public static function listStores(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) && $_GET['merchant_id'] !== '' ? (int) $_GET['merchant_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'inventory.view', $reqMerchant, null, false);
        $pdo = Connection::get();

        $sql = "SELECT s.*, m.name AS merchant_name,
                (SELECT COUNT(*) FROM pos_products p WHERE p.store_id = s.id AND p.deleted_at IS NULL) AS products_count,
                (SELECT COUNT(*) FROM pos_products p WHERE p.store_id = s.id AND p.current_stock <= p.min_stock AND p.deleted_at IS NULL) AS low_stock_count,
                (SELECT COALESCE(SUM(ps.total_amount_cents), 0) FROM pos_sales ps WHERE ps.store_id = s.id AND ps.is_voided = 0) AS total_sales_cents,
                (SELECT COALESCE(SUM(pp.total_amount_cents), 0) FROM pos_purchases pp WHERE pp.store_id = s.id AND pp.is_voided = 0) AS total_purchases_cents,
                (SELECT COUNT(*) FROM devices d WHERE d.store_id = s.id AND d.status = 'ACTIVE') AS active_devices_count
                FROM stores s
                INNER JOIN merchants m ON m.id = s.merchant_id
                WHERE 1=1";
        $params = [];
        if ($scope['merchant_id'] !== null) {
            $sql .= ' AND s.merchant_id = ?';
            $params[] = $scope['merchant_id'];
        }
        $sql .= ' ORDER BY s.id DESC';
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        JsonResponse::send(['ok' => true, 'stores' => $stmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function createStore(): never
    {
        $user = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $reqMerchant = isset($body['merchant_id']) ? (int) $body['merchant_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'stores.manage', $reqMerchant, null, true);
        $merchantId = (int) $scope['merchant_id'];

        $name = trim((string) ($body['name'] ?? ''));
        $code = strtoupper(trim((string) ($body['code'] ?? 'ST-' . random_int(100, 999))));
        if ($name === '') {
            JsonResponse::error('VALIDATION_ERROR', 'Store name is required.', 400);
        }

        $pdo = Connection::get();
        $subStmt = $pdo->prepare("SELECT max_stores FROM subscriptions WHERE merchant_id = ? AND status IN ('ACTIVE','TRIAL','GRACE') ORDER BY expires_at DESC LIMIT 1");
        $subStmt->execute([$merchantId]);
        $maxStores = (int) ($subStmt->fetchColumn() ?: 1);
        $curStmt = $pdo->prepare("SELECT COUNT(*) FROM stores WHERE merchant_id = ? AND status != 'CLOSED'");
        $curStmt->execute([$merchantId]);
        if (empty($user['is_platform_admin']) && (int) $curStmt->fetchColumn() >= $maxStores) {
            JsonResponse::error('STORE_QUOTA_EXCEEDED', "Subscription allows at most {$maxStores} stores.", 403);
        }

        $uuid = JsonResponse::uuidV4();
        $pdo->prepare(
            'INSERT INTO stores (uuid, merchant_id, code, name, address, phone, tax_number, currency, language, status)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, "ACTIVE")'
        )->execute([
            $uuid, $merchantId, $code, $name,
            trim((string) ($body['address'] ?? '')),
            trim((string) ($body['phone'] ?? '')),
            trim((string) ($body['tax_number'] ?? '')),
            strtoupper(trim((string) ($body['currency'] ?? 'MAD'))),
            strtoupper(trim((string) ($body['language'] ?? 'AR'))),
        ]);
        $storeId = (int) $pdo->lastInsertId();

        AuditService::log('STORE_CREATE', 'STORE', (string) $storeId, "Created store {$name} ({$code})", $user, $merchantId, $storeId, false);
        JsonResponse::send(['ok' => true, 'store_id' => $storeId, 'uuid' => $uuid], 201);
    }

    public static function listUsers(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) && $_GET['merchant_id'] !== '' ? (int) $_GET['merchant_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'users.manage', $reqMerchant, null, false);
        $pdo = Connection::get();

        if ($scope['merchant_id'] === null && !empty($user['is_platform_admin'])) {
            $rows = $pdo->query(
                "SELECT u.id, u.uuid, u.email, u.full_name, u.phone, u.platform_role, u.status, u.mfa_enabled, u.last_login_at, u.last_activity_at,
                 GROUP_CONCAT(DISTINCT CONCAT(m.name, ':', mm.role_code) SEPARATOR ', ') AS memberships
                 FROM cloud_users u
                 LEFT JOIN merchant_members mm ON mm.cloud_user_id = u.id
                 LEFT JOIN merchants m ON m.id = mm.merchant_id
                 GROUP BY u.id ORDER BY u.id DESC"
            )->fetchAll(PDO::FETCH_ASSOC);
        } else {
            $stmt = $pdo->prepare(
                "SELECT u.id, u.uuid, u.email, u.full_name, u.phone, mm.role_code, mm.custom_permissions_json, u.status, u.last_login_at, u.last_activity_at
                 FROM merchant_members mm
                 INNER JOIN cloud_users u ON u.id = mm.cloud_user_id
                 WHERE mm.merchant_id = ? ORDER BY u.id DESC"
            );
            $stmt->execute([$scope['merchant_id']]);
            $rows = $stmt->fetchAll(PDO::FETCH_ASSOC);
        }
        JsonResponse::send(['ok' => true, 'users' => $rows]);
    }

    public static function createUser(): never
    {
        $actor = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $reqMerchant = isset($body['merchant_id']) ? (int) $body['merchant_id'] : null;
        $roleCode = strtoupper(trim((string) ($body['role_code'] ?? 'CASHIER')));

        if (in_array($roleCode, ['PLATFORM_OWNER', 'PLATFORM_ADMIN'], true)) {
            AuthMiddleware::requirePlatformAdmin($actor);
            $merchantId = null;
        } else {
            $scope = AuthMiddleware::requirePermission($actor, 'users.manage', $reqMerchant, null, true);
            $merchantId = (int) $scope['merchant_id'];
        }

        $email = strtolower(trim((string) ($body['email'] ?? '')));
        $fullName = trim((string) ($body['full_name'] ?? ''));
        $password = (string) ($body['password'] ?? '');
        if (!filter_var($email, FILTER_VALIDATE_EMAIL) || $fullName === '') {
            JsonResponse::error('VALIDATION_ERROR', 'Valid email and full_name are required.', 400);
        }
        $pwErr = PasswordService::validateStrength($password);
        if ($pwErr !== null) {
            JsonResponse::error('WEAK_PASSWORD', $pwErr, 400);
        }

        $storeId = isset($body['store_id']) && (int) $body['store_id'] > 0 ? (int) $body['store_id'] : null;
        $customPerms = isset($body['custom_permissions']) && is_array($body['custom_permissions'])
            ? json_encode($body['custom_permissions'])
            : null;

        $newUserId = Connection::transaction(function (PDO $pdo) use ($email, $fullName, $password, $roleCode, $merchantId, $storeId, $customPerms, $body): int {
            $platformRole = in_array($roleCode, ['PLATFORM_OWNER', 'PLATFORM_ADMIN'], true) ? $roleCode : 'TENANT_USER';
            $pdo->prepare(
                'INSERT INTO cloud_users (uuid, email, full_name, phone, password_hash, platform_role, status)
                 VALUES (?, ?, ?, ?, ?, ?, "ACTIVE")'
            )->execute([
                JsonResponse::uuidV4(), $email, $fullName,
                trim((string) ($body['phone'] ?? '')),
                PasswordService::hash($password), $platformRole,
            ]);
            $uid = (int) $pdo->lastInsertId();

            if ($merchantId !== null) {
                $pdo->prepare(
                    'INSERT INTO merchant_members (merchant_id, cloud_user_id, role_code, custom_permissions_json, status)
                     VALUES (?, ?, ?, ?, "ACTIVE")'
                )->execute([$merchantId, $uid, $roleCode, $customPerms]);
                if ($storeId !== null) {
                    $stChk = $pdo->prepare('SELECT id FROM stores WHERE id = ? AND merchant_id = ? LIMIT 1');
                    $stChk->execute([$storeId, $merchantId]);
                    if (!$stChk->fetchColumn()) {
                        JsonResponse::error('TENANT_ISOLATION_DENIED', 'Selected store does not belong to this merchant.', 403);
                    }
                    $pdo->prepare(
                        'INSERT INTO store_members (merchant_id, store_id, cloud_user_id, role_code, custom_permissions_json, status)
                         VALUES (?, ?, ?, ?, ?, "ACTIVE")'
                    )->execute([$merchantId, $storeId, $uid, $roleCode, $customPerms]);
                }
            }
            return $uid;
        });

        AuditService::log('CLOUD_USER_CREATE', 'CLOUD_USER', (string) $newUserId, "Created user {$email} with role {$roleCode}", $actor, $merchantId, $storeId, true);
        JsonResponse::send(['ok' => true, 'user_id' => $newUserId], 201);
    }

    public static function updateUserStatus(int $targetUserId): never
    {
        $actor = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $status = strtoupper(trim((string) ($body['status'] ?? '')));
        if (!in_array($status, ['ACTIVE', 'SUSPENDED', 'LOCKED'], true)) {
            JsonResponse::error('INVALID_STATUS', 'Status must be ACTIVE, SUSPENDED, or LOCKED.', 400);
        }
        $pdo = Connection::get();
        if (empty($actor['is_platform_admin'])) {
            $scope = AuthMiddleware::requirePermission($actor, 'users.manage', null, null, true);
            $chk = $pdo->prepare('SELECT 1 FROM merchant_members WHERE merchant_id = ? AND cloud_user_id = ?');
            $chk->execute([$scope['merchant_id'], $targetUserId]);
            if (!$chk->fetchColumn()) {
                JsonResponse::error('TENANT_ISOLATION_DENIED', 'Cannot modify users outside your merchant.', 403);
            }
        }
        $pdo->prepare('UPDATE cloud_users SET status = ? WHERE id = ?')->execute([$status, $targetUserId]);
        if ($status !== 'ACTIVE') {
            $pdo->prepare('UPDATE refresh_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE cloud_user_id = ? AND revoked_at IS NULL')->execute([$targetUserId]);
        }
        AuditService::log('CLOUD_USER_STATUS', 'CLOUD_USER', (string) $targetUserId, "Changed cloud user status to {$status}", $actor, null, null, true);
        JsonResponse::send(['ok' => true, 'user_id' => $targetUserId, 'status' => $status]);
    }

    public static function listDevices(): never
    {
        $user = AuthMiddleware::authenticate();
        $reqMerchant = isset($_GET['merchant_id']) && $_GET['merchant_id'] !== '' ? (int) $_GET['merchant_id'] : null;
        $scope = AuthMiddleware::requirePermission($user, 'devices.manage', $reqMerchant, null, false);
        $pdo = Connection::get();

        $sql = "SELECT d.*, m.name AS merchant_name, s.name AS store_name, u.full_name AS user_name
                FROM devices d
                INNER JOIN merchants m ON m.id = d.merchant_id
                INNER JOIN stores s ON s.id = d.store_id
                LEFT JOIN cloud_users u ON u.id = d.cloud_user_id
                WHERE 1=1";
        $params = [];
        if ($scope['merchant_id'] !== null) {
            $sql .= ' AND d.merchant_id = ?';
            $params[] = $scope['merchant_id'];
        }
        $sql .= ' ORDER BY d.last_seen_at DESC, d.id DESC';
        $stmt = $pdo->prepare($sql);
        $stmt->execute($params);
        JsonResponse::send(['ok' => true, 'devices' => $stmt->fetchAll(PDO::FETCH_ASSOC)]);
    }

    public static function updateDeviceStatus(int $deviceId): never
    {
        $user = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $status = strtoupper(trim((string) ($body['status'] ?? '')));
        if (!in_array($status, ['ACTIVE', 'SUSPENDED', 'REVOKED'], true)) {
            JsonResponse::error('INVALID_STATUS', 'Device status must be ACTIVE, SUSPENDED, or REVOKED.', 400);
        }
        $pdo = Connection::get();
        $dStmt = $pdo->prepare('SELECT merchant_id, store_id, device_hardware_id FROM devices WHERE id = ? LIMIT 1');
        $dStmt->execute([$deviceId]);
        $dev = $dStmt->fetch(PDO::FETCH_ASSOC);
        if (!$dev) {
            JsonResponse::error('NOT_FOUND', 'Device not found.', 404);
        }
        AuthMiddleware::requirePermission($user, 'devices.manage', (int) $dev['merchant_id'], (int) $dev['store_id'], true);
        $pdo->prepare('UPDATE devices SET status = ? WHERE id = ?')->execute([$status, $deviceId]);
        AuditService::log('DEVICE_STATUS_CHANGE', 'DEVICE', (string) $dev['device_hardware_id'], "Set device status to {$status}", $user, (int) $dev['merchant_id'], (int) $dev['store_id'], true);
        JsonResponse::send(['ok' => true, 'device_id' => $deviceId, 'status' => $status]);
    }
}
