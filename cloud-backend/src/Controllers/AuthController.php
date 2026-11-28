<?php

declare(strict_types=1);

namespace RmPos\Cloud\Controllers;

use PDO;
use RmPos\Cloud\Config\Env;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Middleware\AuthMiddleware;
use RmPos\Cloud\Security\JwtService;
use RmPos\Cloud\Security\PasswordService;
use RmPos\Cloud\Security\RateLimiter;
use RmPos\Cloud\Security\TotpService;
use RmPos\Cloud\Services\AuditService;

/**
 * Cloud Authentication Controller:
 * - First-run atomic Platform Owner claim (locks itself immediately once a Platform Owner exists)
 * - Email + Password + optional TOTP MFA login with brute-force lockout & device registration
 * - Rotating Refresh Tokens with token-family reuse revocation
 */
final class AuthController
{
    public static function bootstrapStatus(): never
    {
        $pdo = Connection::get();
        $count = (int) $pdo->query("SELECT COUNT(*) FROM cloud_users WHERE platform_role = 'PLATFORM_OWNER'")->fetchColumn();
        JsonResponse::send(['ok' => true, 'needs_bootstrap' => $count === 0]);
    }

    public static function bootstrapOwner(): never
    {
        $body = JsonResponse::readJsonBody();
        $email = strtolower(trim((string) ($body['email'] ?? '')));
        $fullName = trim((string) ($body['full_name'] ?? 'Platform Owner'));
        $password = (string) ($body['password'] ?? '');

        if (!filter_var($email, FILTER_VALIDATE_EMAIL)) {
            JsonResponse::error('INVALID_EMAIL', 'A valid email address is required.', 400);
        }
        $pwErr = PasswordService::validateStrength($password);
        if ($pwErr !== null) {
            JsonResponse::error('WEAK_PASSWORD', $pwErr, 400);
        }

        $created = Connection::transaction(function (PDO $pdo) use ($email, $fullName, $password): array {
            $count = (int) $pdo->query("SELECT COUNT(*) FROM cloud_users WHERE platform_role = 'PLATFORM_OWNER' FOR UPDATE")->fetchColumn();
            if ($count > 0) {
                JsonResponse::error('ALREADY_BOOTSTRAPPED', 'Platform Owner account is already configured.', 409);
            }
            $uuid = JsonResponse::uuidV4();
            $hash = PasswordService::hash($password);
            $stmt = $pdo->prepare(
                "INSERT INTO cloud_users (uuid, email, full_name, password_hash, platform_role, status)
                 VALUES (?, ?, ?, ?, 'PLATFORM_OWNER', 'ACTIVE')"
            );
            $stmt->execute([$uuid, $email, $fullName, $hash]);
            $userId = (int) $pdo->lastInsertId();
            return ['id' => $userId, 'uuid' => $uuid, 'email' => $email, 'full_name' => $fullName, 'platform_role' => 'PLATFORM_OWNER'];
        });

        AuditService::log('PLATFORM_OWNER_BOOTSTRAP', 'CLOUD_USER', (string) $created['id'], "Initial Platform Owner claimed: {$email}", $created, null, null, true);
        JsonResponse::send(['ok' => true, 'user' => $created], 201);
    }

    public static function login(): never
    {
        $ip = (string) ($_SERVER['REMOTE_ADDR'] ?? 'unknown');
        if (!RateLimiter::checkAndIncrement("auth_login:{$ip}", Env::getInt('RATE_LIMIT_AUTH_PER_MIN', 10), 60)) {
            JsonResponse::error('RATE_LIMITED', 'Too many login attempts. Please retry in a minute.', 429);
        }

        $body = JsonResponse::readJsonBody();
        $email = strtolower(trim((string) ($body['email'] ?? '')));
        $password = (string) ($body['password'] ?? '');
        $mfaCode = trim((string) ($body['mfa_code'] ?? ''));
        $deviceId = strtoupper(trim((string) ($body['device_id'] ?? '')));
        $deviceName = trim((string) ($body['device_name'] ?? 'POS Terminal'));
        $platform = strtoupper(trim((string) ($body['platform'] ?? 'WEB')));
        $appVersion = trim((string) ($body['app_version'] ?? ''));

        if (!in_array($platform, ['ANDROID_POS', 'ANDROID_MANAGER', 'WEB'], true)) {
            $platform = 'WEB';
        }

        $pdo = Connection::get();
        $stmt = $pdo->prepare('SELECT * FROM cloud_users WHERE email = ? LIMIT 1');
        $stmt->execute([$email]);
        $user = $stmt->fetch(PDO::FETCH_ASSOC);

        if (!$user) {
            JsonResponse::error('INVALID_CREDENTIALS', 'Invalid email or password.', 401);
        }
        if ($user['status'] !== 'ACTIVE') {
            JsonResponse::error('ACCOUNT_SUSPENDED', 'Account is suspended or locked.', 403);
        }
        if (!empty($user['locked_until']) && strtotime((string) $user['locked_until']) > time()) {
            JsonResponse::error('ACCOUNT_LOCKED', 'Account temporarily locked after repeated failed attempts.', 429);
        }

        if (!PasswordService::verify($password, (string) $user['password_hash'])) {
            $attempts = (int) $user['failed_login_attempts'] + 1;
            $lockUntil = $attempts >= 5 ? gmdate('Y-m-d H:i:s', time() + 900) : null;
            $pdo->prepare('UPDATE cloud_users SET failed_login_attempts = ?, locked_until = ? WHERE id = ?')
                ->execute([$attempts, $lockUntil, (int) $user['id']]);
            AuditService::log('CLOUD_LOGIN_FAILED', 'AUTH', $email, "Failed cloud login attempt #{$attempts}", null, null, null, $attempts >= 5);
            JsonResponse::error('INVALID_CREDENTIALS', 'Invalid email or password.', 401);
        }

        if ((int) $user['mfa_enabled'] === 1) {
            if ($mfaCode === '') {
                JsonResponse::send(['ok' => false, 'mfa_required' => true, 'error' => 'MFA_REQUIRED', 'message' => 'Enter 6-digit TOTP authenticator code.'], 401);
            }
            $secret = TotpService::decryptSecret((string) $user['mfa_secret_enc']);
            if (!TotpService::verifyCode($secret, $mfaCode)) {
                AuditService::log('MFA_FAILED', 'AUTH', $email, 'Invalid TOTP MFA code', $user, null, null, true);
                JsonResponse::error('INVALID_MFA', 'Invalid authenticator code.', 401);
            }
        }

        // Load user's accessible merchants & stores
        $memberships = self::loadUserMemberships($pdo, (int) $user['id'], (string) $user['platform_role']);
        $activeMerchantId = isset($body['merchant_id']) ? (int) $body['merchant_id'] : ($memberships[0]['merchant_id'] ?? null);
        $activeStoreId = isset($body['store_id']) ? (int) $body['store_id'] : ($memberships[0]['stores'][0]['id'] ?? null);

        // Enforce merchant membership for non-platform users
        if (!in_array($user['platform_role'], ['PLATFORM_OWNER', 'PLATFORM_ADMIN'], true)) {
            $allowedMerchantIds = array_column($memberships, 'merchant_id');
            if ($activeMerchantId === null || !in_array($activeMerchantId, $allowedMerchantIds, true)) {
                JsonResponse::error('NO_ACTIVE_MERCHANT', 'User has no active merchant assignment.', 403);
            }
        }

        // Register/update POS device & enforce subscription device limit
        if ($platform === 'ANDROID_POS' && $deviceId !== '' && $activeMerchantId !== null && $activeStoreId !== null) {
            self::registerOrValidateDevice($pdo, $activeMerchantId, $activeStoreId, (int) $user['id'], $deviceId, $deviceName, $platform, $appVersion);
        }

        $pdo->prepare('UPDATE cloud_users SET failed_login_attempts = 0, locked_until = NULL, last_login_at = CURRENT_TIMESTAMP, last_activity_at = CURRENT_TIMESTAMP WHERE id = ?')
            ->execute([(int) $user['id']]);

        $tokens = self::issueSessionTokens($pdo, $user, $activeMerchantId, $activeStoreId, $deviceId, $ip);
        AuditService::log('CLOUD_LOGIN_SUCCESS', 'AUTH', (string) $user['id'], "Cloud login ({$platform}) for {$email}", $user, $activeMerchantId, $activeStoreId, false);

        JsonResponse::send([
            'ok' => true,
            'access_token' => $tokens['access_token'],
            'refresh_token' => $tokens['refresh_token'],
            'expires_in' => Env::getInt('JWT_ACCESS_TTL_SECONDS', 900),
            'user' => [
                'id' => (int) $user['id'],
                'uuid' => $user['uuid'],
                'email' => $user['email'],
                'full_name' => $user['full_name'],
                'platform_role' => $user['platform_role'],
                'mfa_enabled' => (bool) $user['mfa_enabled'],
            ],
            'active_merchant_id' => $activeMerchantId,
            'active_store_id' => $activeStoreId,
            'memberships' => $memberships,
        ]);
    }

    public static function refresh(): never
    {
        $body = JsonResponse::readJsonBody();
        $rawRefresh = trim((string) ($body['refresh_token'] ?? ''));
        if ($rawRefresh === '') {
            JsonResponse::error('MISSING_REFRESH_TOKEN', 'refresh_token is required.', 400);
        }
        $hash = JwtService::hashRefreshToken($rawRefresh);
        $pdo = Connection::get();

        $stmt = $pdo->prepare('SELECT * FROM refresh_tokens WHERE token_hash = ? LIMIT 1');
        $stmt->execute([$hash]);
        $row = $stmt->fetch(PDO::FETCH_ASSOC);

        if (!$row) {
            JsonResponse::error('INVALID_REFRESH_TOKEN', 'Refresh token not recognized.', 401);
        }
        if ($row['revoked_at'] !== null) {
            // Reuse detected: revoke entire token family immediately!
            $pdo->prepare('UPDATE refresh_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE family_id = ? AND revoked_at IS NULL')
                ->execute([$row['family_id']]);
            AuditService::log('REFRESH_TOKEN_REUSE_DETECTED', 'AUTH', (string) $row['cloud_user_id'], 'Revoked token family due to reuse detection', null, null, null, true);
            JsonResponse::error('REFRESH_TOKEN_REUSED', 'Session revoked for security. Please sign in again.', 401);
        }
        if (strtotime((string) $row['expires_at']) <= time()) {
            JsonResponse::error('REFRESH_TOKEN_EXPIRED', 'Refresh token expired. Please sign in again.', 401);
        }

        $uStmt = $pdo->prepare('SELECT * FROM cloud_users WHERE id = ? LIMIT 1');
        $uStmt->execute([(int) $row['cloud_user_id']]);
        $user = $uStmt->fetch(PDO::FETCH_ASSOC);
        if (!$user || $user['status'] !== 'ACTIVE') {
            JsonResponse::error('ACCOUNT_SUSPENDED', 'Account is no longer active.', 403);
        }

        $memberships = self::loadUserMemberships($pdo, (int) $user['id'], (string) $user['platform_role']);
        $merchantId = isset($body['merchant_id']) ? (int) $body['merchant_id'] : ($memberships[0]['merchant_id'] ?? null);
        $storeId = isset($body['store_id']) ? (int) $body['store_id'] : ($memberships[0]['stores'][0]['id'] ?? null);

        $newRaw = JwtService::generateOpaqueRefreshToken();
        $newHash = JwtService::hashRefreshToken($newRaw);
        $ttlDays = Env::getInt('REFRESH_TOKEN_TTL_DAYS', 30);
        $expiresAt = gmdate('Y-m-d H:i:s', time() + ($ttlDays * 86400));

        Connection::transaction(function (PDO $tx) use ($row, $newHash, $expiresAt): void {
            $tx->prepare('UPDATE refresh_tokens SET revoked_at = CURRENT_TIMESTAMP, replaced_by_hash = ? WHERE id = ?')
                ->execute([$newHash, (int) $row['id']]);
            $tx->prepare(
                'INSERT INTO refresh_tokens (cloud_user_id, family_id, token_hash, device_hardware_id, expires_at, created_ip)
                 VALUES (?, ?, ?, ?, ?, ?)'
            )->execute([
                (int) $row['cloud_user_id'],
                $row['family_id'],
                $newHash,
                $row['device_hardware_id'],
                $expiresAt,
                (string) ($_SERVER['REMOTE_ADDR'] ?? ''),
            ]);
        });

        $accessToken = JwtService::issueAccessToken([
            'sub' => (int) $user['id'],
            'email' => $user['email'],
            'role' => $user['platform_role'],
            'merchant_id' => $merchantId,
            'store_id' => $storeId,
            'device_id' => $row['device_hardware_id'],
        ]);

        JsonResponse::send([
            'ok' => true,
            'access_token' => $accessToken,
            'refresh_token' => $newRaw,
            'expires_in' => Env::getInt('JWT_ACCESS_TTL_SECONDS', 900),
            'active_merchant_id' => $merchantId,
            'active_store_id' => $storeId,
        ]);
    }

    public static function logout(): never
    {
        $user = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $pdo = Connection::get();
        $rawRefresh = trim((string) ($body['refresh_token'] ?? ''));
        if ($rawRefresh !== '') {
            $hash = JwtService::hashRefreshToken($rawRefresh);
            $pdo->prepare('UPDATE refresh_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE token_hash = ? AND cloud_user_id = ?')
                ->execute([$hash, (int) $user['id']]);
        } else {
            $pdo->prepare('UPDATE refresh_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE cloud_user_id = ? AND revoked_at IS NULL')
                ->execute([(int) $user['id']]);
        }
        AuditService::log('CLOUD_LOGOUT', 'AUTH', (string) $user['id'], 'Cloud session revoked', $user);
        JsonResponse::send(['ok' => true]);
    }

    public static function me(): never
    {
        $user = AuthMiddleware::authenticate();
        $pdo = Connection::get();
        $memberships = self::loadUserMemberships($pdo, (int) $user['id'], (string) $user['platform_role']);
        JsonResponse::send([
            'ok' => true,
            'user' => [
                'id' => (int) $user['id'],
                'uuid' => $user['uuid'],
                'email' => $user['email'],
                'full_name' => $user['full_name'],
                'platform_role' => $user['platform_role'],
                'mfa_enabled' => (bool) $user['mfa_enabled'],
            ],
            'memberships' => $memberships,
        ]);
    }

    public static function setupMfa(): never
    {
        $user = AuthMiddleware::authenticate();
        $body = JsonResponse::readJsonBody();
        $pdo = Connection::get();

        if (!empty($body['verify_code']) && !empty($body['secret'])) {
            $secret = strtoupper(trim((string) $body['secret']));
            if (!TotpService::verifyCode($secret, (string) $body['verify_code'])) {
                JsonResponse::error('INVALID_MFA_CODE', 'Provided TOTP code does not match secret.', 400);
            }
            $enc = TotpService::encryptSecret($secret);
            $pdo->prepare('UPDATE cloud_users SET mfa_enabled = 1, mfa_secret_enc = ? WHERE id = ?')
                ->execute([$enc, (int) $user['id']]);
            AuditService::log('MFA_ENABLED', 'CLOUD_USER', (string) $user['id'], 'Enabled TOTP MFA', $user, null, null, true);
            JsonResponse::send(['ok' => true, 'mfa_enabled' => true]);
        }

        $secret = TotpService::generateSecret();
        JsonResponse::send([
            'ok' => true,
            'secret' => $secret,
            'otpauth_uri' => TotpService::buildOtpAuthUri((string) $user['email'], $secret),
        ]);
    }

    private static function issueSessionTokens(PDO $pdo, array $user, ?int $merchantId, ?int $storeId, string $deviceId, string $ip): array
    {
        $access = JwtService::issueAccessToken([
            'sub' => (int) $user['id'],
            'email' => $user['email'],
            'role' => $user['platform_role'],
            'merchant_id' => $merchantId,
            'store_id' => $storeId,
            'device_id' => $deviceId,
        ]);
        $refreshRaw = JwtService::generateOpaqueRefreshToken();
        $refreshHash = JwtService::hashRefreshToken($refreshRaw);
        $ttlDays = Env::getInt('REFRESH_TOKEN_TTL_DAYS', 30);
        $expiresAt = gmdate('Y-m-d H:i:s', time() + ($ttlDays * 86400));

        $pdo->prepare(
            'INSERT INTO refresh_tokens (cloud_user_id, family_id, token_hash, device_hardware_id, expires_at, created_ip)
             VALUES (?, ?, ?, ?, ?, ?)'
        )->execute([(int) $user['id'], JsonResponse::uuidV4(), $refreshHash, $deviceId, $expiresAt, $ip]);

        return ['access_token' => $access, 'refresh_token' => $refreshRaw];
    }

    /** @return array<int, array<string, mixed>> */
    public static function loadUserMemberships(PDO $pdo, int $userId, string $platformRole): array
    {
        if (in_array($platformRole, ['PLATFORM_OWNER', 'PLATFORM_ADMIN'], true)) {
            $merchants = $pdo->query("SELECT id, uuid, code, name, status, default_currency FROM merchants ORDER BY id ASC")->fetchAll(PDO::FETCH_ASSOC);
            $result = [];
            $sStmt = $pdo->prepare('SELECT id, uuid, code, name, status, currency FROM stores WHERE merchant_id = ? ORDER BY id ASC');
            foreach ($merchants as $m) {
                $sStmt->execute([(int) $m['id']]);
                $result[] = [
                    'merchant_id' => (int) $m['id'],
                    'merchant_uuid' => $m['uuid'],
                    'merchant_name' => $m['name'],
                    'role_code' => $platformRole,
                    'stores' => $sStmt->fetchAll(PDO::FETCH_ASSOC),
                ];
            }
            return $result;
        }

        $stmt = $pdo->prepare(
            "SELECT m.id AS merchant_id, m.uuid AS merchant_uuid, m.name AS merchant_name, mm.role_code
             FROM merchant_members mm
             INNER JOIN merchants m ON m.id = mm.merchant_id
             WHERE mm.cloud_user_id = ? AND mm.status = 'ACTIVE' AND m.status IN ('ACTIVE', 'TRIAL')"
        );
        $stmt->execute([$userId]);
        $rows = $stmt->fetchAll(PDO::FETCH_ASSOC);
        $result = [];
        foreach ($rows as $row) {
            $mId = (int) $row['merchant_id'];
            if ($row['role_code'] === 'MERCHANT_OWNER') {
                $st = $pdo->prepare("SELECT id, uuid, code, name, status, currency FROM stores WHERE merchant_id = ? AND status = 'ACTIVE' ORDER BY id ASC");
                $st->execute([$mId]);
            } else {
                $st = $pdo->prepare(
                    "SELECT s.id, s.uuid, s.code, s.name, s.status, s.currency, sm.role_code
                     FROM store_members sm INNER JOIN stores s ON s.id = sm.store_id
                     WHERE sm.merchant_id = ? AND sm.cloud_user_id = ? AND sm.status = 'ACTIVE' AND s.status = 'ACTIVE'"
                );
                $st->execute([$mId, $userId]);
            }
            $result[] = [
                'merchant_id' => $mId,
                'merchant_uuid' => $row['merchant_uuid'],
                'merchant_name' => $row['merchant_name'],
                'role_code' => $row['role_code'],
                'stores' => $st->fetchAll(PDO::FETCH_ASSOC),
            ];
        }
        return $result;
    }

    private static function registerOrValidateDevice(
        PDO $pdo,
        int $merchantId,
        int $storeId,
        int $userId,
        string $deviceId,
        string $deviceName,
        string $platform,
        string $appVersion
    ): void {
        $stmt = $pdo->prepare('SELECT id, status FROM devices WHERE merchant_id = ? AND device_hardware_id = ? LIMIT 1');
        $stmt->execute([$merchantId, $deviceId]);
        $existing = $stmt->fetch(PDO::FETCH_ASSOC);
        if ($existing) {
            if ($existing['status'] !== 'ACTIVE') {
                JsonResponse::error('DEVICE_REVOKED', 'This POS device has been suspended or unlinked by an administrator.', 403);
            }
            $pdo->prepare('UPDATE devices SET store_id = ?, cloud_user_id = ?, device_name = ?, app_version = ?, last_seen_at = CURRENT_TIMESTAMP WHERE id = ?')
                ->execute([$storeId, $userId, $deviceName, $appVersion, (int) $existing['id']]);
            return;
        }

        // Enforce active subscription device quota
        $subStmt = $pdo->prepare("SELECT max_devices FROM subscriptions WHERE merchant_id = ? AND status IN ('ACTIVE','TRIAL','GRACE') ORDER BY expires_at DESC LIMIT 1");
        $subStmt->execute([$merchantId]);
        $maxDevices = (int) ($subStmt->fetchColumn() ?: 2);
        $cntStmt = $pdo->prepare("SELECT COUNT(*) FROM devices WHERE merchant_id = ? AND status = 'ACTIVE'");
        $cntStmt->execute([$merchantId]);
        if ((int) $cntStmt->fetchColumn() >= $maxDevices) {
            JsonResponse::error('DEVICE_QUOTA_EXCEEDED', "Subscription allows at most {$maxDevices} active POS devices.", 403);
        }

        $pdo->prepare(
            'INSERT INTO devices (uuid, merchant_id, store_id, cloud_user_id, device_hardware_id, device_name, platform, app_version, status, last_seen_at)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, "ACTIVE", CURRENT_TIMESTAMP)'
        )->execute([JsonResponse::uuidV4(), $merchantId, $storeId, $userId, $deviceId, $deviceName, $platform, $appVersion]);
    }
}
