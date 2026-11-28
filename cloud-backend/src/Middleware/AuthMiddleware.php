<?php

declare(strict_types=1);

namespace RmPos\Cloud\Middleware;

use PDO;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Security\JwtService;

/**
 * Server-side Authentication, RBAC Permission Check, and Strict Multi-Tenant Isolation.
 * Never trusts client-supplied merchant_id or store_id without verifying DB membership.
 */
final class AuthMiddleware
{
    /** @return array<string, mixed> Authenticated user context */
    public static function authenticate(): array
    {
        $header = $_SERVER['HTTP_AUTHORIZATION'] ?? '';
        if ($header === '' && function_exists('apache_request_headers')) {
            $headers = apache_request_headers();
            $header = $headers['Authorization'] ?? $headers['authorization'] ?? '';
        }
        if (!preg_match('/^Bearer\s+(.+)$/i', trim($header), $m)) {
            JsonResponse::error('UNAUTHORIZED', 'Missing or malformed Bearer token.', 401);
        }

        $claims = JwtService::verifyAccessToken($m[1]);
        if ($claims === null || empty($claims['sub'])) {
            JsonResponse::error('TOKEN_INVALID', 'Access token is invalid or expired.', 401);
        }

        $pdo = Connection::get();
        $stmt = $pdo->prepare('SELECT id, uuid, email, full_name, platform_role, status, mfa_enabled FROM cloud_users WHERE id = ? LIMIT 1');
        $stmt->execute([(int) $claims['sub']]);
        $user = $stmt->fetch(PDO::FETCH_ASSOC);

        if (!$user) {
            JsonResponse::error('UNAUTHORIZED', 'User account not found.', 401);
        }
        if ($user['status'] !== 'ACTIVE') {
            JsonResponse::error('ACCOUNT_SUSPENDED', 'This cloud account is suspended or locked.', 403);
        }

        $pdo->prepare('UPDATE cloud_users SET last_activity_at = CURRENT_TIMESTAMP WHERE id = ?')->execute([(int) $user['id']]);

        $user['is_platform_admin'] = in_array($user['platform_role'], ['PLATFORM_OWNER', 'PLATFORM_ADMIN'], true);
        $user['token_merchant_id'] = isset($claims['merchant_id']) ? (int) $claims['merchant_id'] : null;
        $user['token_store_id'] = isset($claims['store_id']) ? (int) $claims['store_id'] : null;
        $user['device_hardware_id'] = (string) ($claims['device_id'] ?? '');
        return $user;
    }

    public static function requirePlatformAdmin(array $user): void
    {
        if (empty($user['is_platform_admin'])) {
            JsonResponse::error('FORBIDDEN', 'Platform Owner or Platform Admin access required.', 403);
        }
    }

    /**
     * Resolves and strictly validates tenant scope (merchant_id, optional store_id) and required permission.
     *
     * @return array{merchant_id: int|null, store_id: int|null, role_code: string}
     */
    public static function requirePermission(
        array $user,
        string $permissionCode,
        ?int $requestedMerchantId = null,
        ?int $requestedStoreId = null,
        bool $requireConcreteTenant = false
    ): array {
        $pdo = Connection::get();

        // Platform Owner / Admin can inspect any merchant/store or global scope
        if (!empty($user['is_platform_admin'])) {
            if ($requireConcreteTenant && $requestedMerchantId === null) {
                JsonResponse::error('MERCHANT_REQUIRED', 'merchant_id is required for this operation.', 400);
            }
            return [
                'merchant_id' => $requestedMerchantId,
                'store_id' => $requestedStoreId,
                'role_code' => (string) $user['platform_role'],
            ];
        }

        // Non-platform users MUST be bound to a merchant they actually belong to
        $merchantId = $requestedMerchantId ?? $user['token_merchant_id'];
        if ($merchantId === null || $merchantId <= 0) {
            JsonResponse::error('TENANT_REQUIRED', 'No active merchant membership associated with this session.', 403);
        }

        // Verify merchant is active (not suspended)
        $mStmt = $pdo->prepare('SELECT status FROM merchants WHERE id = ? LIMIT 1');
        $mStmt->execute([$merchantId]);
        $merchant = $mStmt->fetch(PDO::FETCH_ASSOC);
        if (!$merchant || !in_array($merchant['status'], ['ACTIVE', 'TRIAL'], true)) {
            JsonResponse::error('MERCHANT_SUSPENDED', 'Merchant account is suspended or inactive.', 403);
        }

        // Check merchant-level membership first
        $mmStmt = $pdo->prepare(
            'SELECT role_code, custom_permissions_json, status FROM merchant_members WHERE merchant_id = ? AND cloud_user_id = ? LIMIT 1'
        );
        $mmStmt->execute([$merchantId, (int) $user['id']]);
        $mm = $mmStmt->fetch(PDO::FETCH_ASSOC);

        $storeId = $requestedStoreId ?? $user['token_store_id'];
        $sm = null;
        if ($storeId !== null && $storeId > 0) {
            // Confirm store belongs to this merchant (prevents cross-tenant store ID spoofing!)
            $stCheck = $pdo->prepare('SELECT id, status FROM stores WHERE id = ? AND merchant_id = ? LIMIT 1');
            $stCheck->execute([$storeId, $merchantId]);
            $storeRow = $stCheck->fetch(PDO::FETCH_ASSOC);
            if (!$storeRow || $storeRow['status'] !== 'ACTIVE') {
                JsonResponse::error('STORE_FORBIDDEN', 'Store does not belong to this merchant or is inactive.', 403);
            }

            $smStmt = $pdo->prepare(
                'SELECT role_code, custom_permissions_json, status FROM store_members WHERE merchant_id = ? AND store_id = ? AND cloud_user_id = ? LIMIT 1'
            );
            $smStmt->execute([$merchantId, $storeId, (int) $user['id']]);
            $sm = $smStmt->fetch(PDO::FETCH_ASSOC);
        }

        $effectiveMembership = null;
        if ($mm && $mm['status'] === 'ACTIVE') {
            $effectiveMembership = $mm;
        }
        if ($sm && $sm['status'] === 'ACTIVE' && ($effectiveMembership === null || $effectiveMembership['role_code'] !== 'MERCHANT_OWNER')) {
            $effectiveMembership = $sm;
        }

        if ($effectiveMembership === null) {
            JsonResponse::error('TENANT_ISOLATION_DENIED', 'Access denied: user has no active membership for this merchant/store.', 403);
        }

        $roleCode = (string) $effectiveMembership['role_code'];
        if (!self::hasPermission($pdo, $roleCode, $effectiveMembership['custom_permissions_json'] ?? null, $permissionCode)) {
            JsonResponse::error('PERMISSION_DENIED', "Missing required permission: {$permissionCode}", 403);
        }

        return [
            'merchant_id' => $merchantId,
            'store_id' => $storeId,
            'role_code' => $roleCode,
        ];
    }

    public static function hasPermission(PDO $pdo, string $roleCode, ?string $customJson, string $permissionCode): bool
    {
        if ($customJson !== null && $customJson !== '') {
            $overrides = json_decode($customJson, true);
            if (is_array($overrides) && array_key_exists($permissionCode, $overrides)) {
                return (bool) $overrides[$permissionCode];
            }
        }
        $stmt = $pdo->prepare(
            'SELECT 1 FROM role_permissions rp
             INNER JOIN roles r ON r.id = rp.role_id
             INNER JOIN permissions p ON p.id = rp.permission_id
             WHERE r.code = ? AND p.code = ? LIMIT 1'
        );
        $stmt->execute([$roleCode, $permissionCode]);
        return (bool) $stmt->fetchColumn();
    }
}
