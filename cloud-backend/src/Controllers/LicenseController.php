<?php

declare(strict_types=1);

namespace RmPos\Cloud\Controllers;

use PDO;
use RmPos\Cloud\Config\Env;
use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Middleware\AuthMiddleware;
use RmPos\Cloud\Security\EcdsaLicenseSigner;
use RmPos\Cloud\Services\AuditService;

/**
 * Subscriptions & Cryptographic ECDSA P-256 License Controller.
 * Preserves full backwards compatibility with Android `LicenseOnlineClient.kt` & `LicenseSecurityManager.kt` (`k2026-v2`).
 */
final class LicenseController
{
    public static function listSubscriptions(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $pdo = Connection::get();

        $rows = $pdo->query(
            "SELECT sub.*, m.name AS merchant_name, m.code AS merchant_code, m.status AS merchant_status,
             (SELECT COUNT(*) FROM stores s WHERE s.merchant_id = sub.merchant_id) AS current_stores,
             (SELECT COUNT(*) FROM devices d WHERE d.merchant_id = sub.merchant_id AND d.status = 'ACTIVE') AS current_devices,
             (SELECT COUNT(*) FROM merchant_members mm WHERE mm.merchant_id = sub.merchant_id) AS current_users
             FROM subscriptions sub
             INNER JOIN merchants m ON m.id = sub.merchant_id
             ORDER BY sub.expires_at ASC"
        )->fetchAll(PDO::FETCH_ASSOC);

        JsonResponse::send(['ok' => true, 'subscriptions' => $rows]);
    }

    public static function renewOrUpdateSubscription(int $subscriptionId): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $body = JsonResponse::readJsonBody();
        $pdo = Connection::get();

        $stmt = $pdo->prepare('SELECT * FROM subscriptions WHERE id = ? LIMIT 1');
        $stmt->execute([$subscriptionId]);
        $sub = $stmt->fetch(PDO::FETCH_ASSOC);
        if (!$sub) {
            JsonResponse::error('NOT_FOUND', 'Subscription not found.', 404);
        }

        $extendDays = max(0, (int) ($body['extend_days'] ?? 0));
        $baseTs = max(time(), strtotime((string) $sub['expires_at']));
        $newExpires = $extendDays > 0 ? gmdate('Y-m-d H:i:s', $baseTs + ($extendDays * 86400)) : (string) $sub['expires_at'];
        $status = strtoupper(trim((string) ($body['status'] ?? ($extendDays > 0 ? 'ACTIVE' : $sub['status']))));
        $planCode = strtoupper(trim((string) ($body['plan_code'] ?? $sub['plan_code'])));
        $maxStores = max(1, (int) ($body['max_stores'] ?? $sub['max_stores']));
        $maxDevices = max(1, (int) ($body['max_devices'] ?? $sub['max_devices']));
        $maxUsers = max(1, (int) ($body['max_users'] ?? $sub['max_users']));
        $graceDays = max(1, (int) ($body['offline_grace_days'] ?? $sub['offline_grace_days']));

        Connection::transaction(function (PDO $tx) use ($subscriptionId, $sub, $planCode, $maxStores, $maxDevices, $maxUsers, $graceDays, $newExpires, $status, $extendDays, $body, $user): void {
            $tx->prepare(
                'UPDATE subscriptions SET plan_code = ?, max_stores = ?, max_devices = ?, max_users = ?, offline_grace_days = ?, expires_at = ?, status = ? WHERE id = ?'
            )->execute([$planCode, $maxStores, $maxDevices, $maxUsers, $graceDays, $newExpires, $status, $subscriptionId]);

            if ($extendDays > 0) {
                $tx->prepare(
                    'INSERT INTO subscription_renewals (subscription_id, merchant_id, previous_expires_at, new_expires_at, amount_cents, currency, performed_by_user_id, notes)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?)'
                )->execute([
                    $subscriptionId, (int) $sub['merchant_id'], $sub['expires_at'], $newExpires,
                    (int) ($body['amount_cents'] ?? $sub['price_cents']), (string) $sub['currency'],
                    (int) $user['id'], trim((string) ($body['notes'] ?? "Extended by {$extendDays} days")),
                ]);
            }
        });

        AuditService::log('SUBSCRIPTION_UPDATE', 'SUBSCRIPTION', (string) $subscriptionId, "Updated subscription: status={$status}, plan={$planCode}, expires={$newExpires}", $user, (int) $sub['merchant_id'], null, true);
        JsonResponse::send(['ok' => true, 'subscription_id' => $subscriptionId, 'status' => $status, 'expires_at' => $newExpires]);
    }

    /**
     * Issues a new signed ECDSA P-256 activation token bound to a specific 16-hex device_id and merchant subscription.
     */
    public static function issueSignedToken(): never
    {
        $user = AuthMiddleware::authenticate();
        AuthMiddleware::requirePlatformAdmin($user);
        $body = JsonResponse::readJsonBody();

        $merchantId = (int) ($body['merchant_id'] ?? 0);
        $deviceId = strtoupper(trim((string) ($body['device_id'] ?? '')));
        if (!preg_match('/^[0-9A-F]{16}$/', $deviceId)) {
            JsonResponse::error('INVALID_DEVICE_ID', 'device_id must be a 16-character uppercase hex Device ID.', 400);
        }

        $pdo = Connection::get();
        $subStmt = $pdo->prepare('SELECT * FROM subscriptions WHERE merchant_id = ? ORDER BY expires_at DESC LIMIT 1');
        $subStmt->execute([$merchantId]);
        $sub = $subStmt->fetch(PDO::FETCH_ASSOC);

        $nowMs = JsonResponse::nowMs();
        $days = max(1, (int) ($body['days'] ?? 365));
        $graceDays = max(1, (int) ($body['grace_days'] ?? ($sub['offline_grace_days'] ?? 30)));
        $expiresAtMs = $sub ? (strtotime((string) $sub['expires_at']) * 1000) : ($nowMs + $days * 86_400_000);
        $graceUntilMs = min($expiresAtMs, $nowMs + ($graceDays * 86_400_000));
        $licenseType = (string) ($body['license_type'] ?? ($sub['plan_code'] ?? 'PRO'));

        $token = EcdsaLicenseSigner::signActivationToken($deviceId, $licenseType, $expiresAtMs, $graceUntilMs, null, null, $nowMs);
        $kid = Env::get('LICENSE_KEY_ID', 'k2026-v2');

        $pdo->prepare(
            'INSERT INTO license_tokens (subscription_id, merchant_id, device_hardware_id, key_id, token_action, license_type, issued_at_ms, expires_at_ms, grace_until_ms, signed_token, created_by_user_id)
             VALUES (?, ?, ?, ?, "ACTIVATE", ?, ?, ?, ?, ?, ?)'
        )->execute([
            $sub ? (int) $sub['id'] : null, $merchantId ?: null, $deviceId, $kid,
            $licenseType, $nowMs, $expiresAtMs, $graceUntilMs, $token, (int) $user['id'],
        ]);

        AuditService::log('LICENSE_TOKEN_ISSUED', 'LICENSE', $deviceId, "Issued ECDSA P-256 ({$kid}) token for {$deviceId}", $user, $merchantId ?: null, null, true);
        JsonResponse::send(['ok' => true, 'device_id' => $deviceId, 'kid' => $kid, 'signed_token' => $token, 'expires_at_ms' => $expiresAtMs, 'grace_until_ms' => $graceUntilMs], 201);
    }

    /**
     * Public online verification & grace renewal endpoint consumed directly by Android `LicenseOnlineClient.kt`.
     * Always responds with cryptographically signed ECDSA `signed_token` (on valid) or `revocation_token` (on revoked).
     */
    public static function verifyOnline(): never
    {
        $body = JsonResponse::readJsonBody();
        $deviceId = strtoupper(trim((string) ($body['device_id'] ?? '')));
        $nowMs = JsonResponse::nowMs();

        if (!preg_match('/^[0-9A-F]{16}$/', $deviceId)) {
            JsonResponse::error('INVALID_DEVICE_ID', 'Invalid device_id format.', 400);
        }

        $pdo = Connection::get();
        $stmt = $pdo->prepare(
            'SELECT lt.*, sub.status AS sub_status, sub.expires_at AS sub_expires_at, sub.offline_grace_days, sub.plan_code, m.status AS merchant_status
             FROM license_tokens lt
             LEFT JOIN subscriptions sub ON sub.id = lt.subscription_id
             LEFT JOIN merchants m ON m.id = lt.merchant_id
             WHERE lt.device_hardware_id = ? AND lt.token_action = "ACTIVATE"
             ORDER BY lt.id DESC LIMIT 1'
        );
        $stmt->execute([$deviceId]);
        $row = $stmt->fetch(PDO::FETCH_ASSOC);

        if (!$row) {
            JsonResponse::send(['valid' => false, 'server_time' => $nowMs, 'message' => 'Device license record not found on server.'], 404);
        }

        $isRevoked = $row['revoked_at'] !== null
            || ($row['sub_status'] ?? '') === 'REVOKED'
            || ($row['merchant_status'] ?? '') === 'SUSPENDED';

        if ($isRevoked) {
            $reason = (string) ($row['revocation_reason'] ?: 'Subscription revoked or merchant suspended.');
            $revToken = !empty($row['revocation_token'])
                ? (string) $row['revocation_token']
                : EcdsaLicenseSigner::signRevocationToken($deviceId, $reason);
            JsonResponse::send([
                'valid' => false,
                'server_time' => $nowMs,
                'message' => $reason,
                'revocation_token' => $revToken,
            ]);
        }

        $expiresMs = !empty($row['sub_expires_at'])
            ? strtotime((string) $row['sub_expires_at']) * 1000
            : (int) $row['expires_at_ms'];
        if ($expiresMs <= $nowMs) {
            JsonResponse::send([
                'valid' => false,
                'server_time' => $nowMs,
                'message' => 'Subscription expired.',
            ]);
        }

        $graceDays = max(1, (int) ($row['offline_grace_days'] ?? 30));
        $newGraceMs = min($expiresMs, $nowMs + ($graceDays * 86_400_000));
        $renewedToken = EcdsaLicenseSigner::signActivationToken(
            $deviceId,
            (string) ($row['plan_code'] ?? $row['license_type'] ?? 'PRO'),
            $expiresMs,
            $newGraceMs,
            null,
            null,
            $nowMs
        );

        JsonResponse::send([
            'valid' => true,
            'server_time' => $nowMs,
            'signed_token' => $renewedToken,
        ]);
    }
}
