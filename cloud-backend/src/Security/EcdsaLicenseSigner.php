<?php

declare(strict_types=1);

namespace RmPos\Cloud\Security;

use RmPos\Cloud\Config\Env;

/**
 * Cryptographic ECDSA P-256 (SHA256withECDSA) License Token Signer & Verifier.
 * Produces tokens 100% compatible with Android `LicenseSecurityManager.kt` (`k2026-v2`):
 *   `<base64(compactPayloadJson)>.<base64(asn1DerSignature)>`
 * Private key is read ONLY from an external server path outside webroot (`LICENSE_PRIVATE_KEY_PATH`).
 */
final class EcdsaLicenseSigner
{
    public static function signPayload(array $payload, ?string $privateKeyPem = null): string
    {
        $pem = $privateKeyPem ?? self::loadPrivateKeyPem();
        $key = openssl_pkey_get_private($pem);
        if ($key === false) {
            throw new \RuntimeException('Failed to load ECDSA P-256 private key for license signing.');
        }

        $payloadJson = json_encode($payload, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE);
        if ($payloadJson === false) {
            throw new \RuntimeException('Failed to encode license payload JSON.');
        }

        $derSignature = '';
        $ok = openssl_sign($payloadJson, $derSignature, $key, OPENSSL_ALGO_SHA256);
        if (!$ok) {
            throw new \RuntimeException('OpenSSL ECDSA signing failed.');
        }

        return base64_encode($payloadJson) . '.' . base64_encode($derSignature);
    }

    public static function verifyToken(string $token, string $publicKeyPem): ?array
    {
        $parts = explode('.', trim($token));
        if (count($parts) !== 2) {
            return null;
        }
        $payloadBytes = base64_decode($parts[0], true);
        $sigBytes = base64_decode($parts[1], true);
        if ($payloadBytes === false || $sigBytes === false) {
            return null;
        }
        $pubKey = openssl_pkey_get_public($publicKeyPem);
        if ($pubKey === false) {
            return null;
        }
        if (openssl_verify($payloadBytes, $sigBytes, $pubKey, OPENSSL_ALGO_SHA256) !== 1) {
            return null;
        }
        $decoded = json_decode($payloadBytes, true);
        return is_array($decoded) ? $decoded : null;
    }

    public static function signActivationToken(
        string $deviceId,
        string $licenseType,
        int $expiresAtMs,
        int $graceUntilMs,
        ?string $kid = null,
        ?string $privateKeyPem = null,
        ?int $issuedAtMs = null
    ): string {
        $cleanDevice = strtoupper(trim($deviceId));
        if (!preg_match('/^[0-9A-F]{16}$/', $cleanDevice)) {
            throw new \InvalidArgumentException('device_id must be a 16-character uppercase hex string.');
        }
        $nowMs = $issuedAtMs ?? (int) round(microtime(true) * 1000);
        $effectiveGrace = min($expiresAtMs, max($nowMs + 86_400_000, $graceUntilMs));
        return self::signPayload([
            'kid' => $kid ?? Env::get('LICENSE_KEY_ID', 'k2026-v2'),
            'device_id' => $cleanDevice,
            'type' => strtoupper(trim($licenseType)) ?: 'PRO',
            'issued_at' => $nowMs,
            'expires' => $expiresAtMs,
            'grace_until' => $effectiveGrace,
        ], $privateKeyPem);
    }

    public static function signRevocationToken(
        string $deviceId,
        string $reason,
        ?string $kid = null,
        ?string $privateKeyPem = null
    ): string {
        $cleanDevice = strtoupper(trim($deviceId));
        $nowMs = (int) round(microtime(true) * 1000);
        return self::signPayload([
            'kid' => $kid ?? Env::get('LICENSE_KEY_ID', 'k2026-v2'),
            'action' => 'REVOKE',
            'device_id' => $cleanDevice,
            'revoked_at' => $nowMs,
            'issued_at' => $nowMs,
            'expires' => $nowMs + (7 * 86_400_000),
            'reason' => $reason,
        ], $privateKeyPem);
    }

    public static function signClockResetToken(
        string $deviceId,
        ?string $kid = null,
        ?string $privateKeyPem = null
    ): string {
        $cleanDevice = strtoupper(trim($deviceId));
        $nowMs = (int) round(microtime(true) * 1000);
        return self::signPayload([
            'kid' => $kid ?? Env::get('LICENSE_KEY_ID', 'k2026-v2'),
            'action' => 'CLOCK_RESET',
            'device_id' => $cleanDevice,
            'reset_time' => $nowMs,
            'issued_at' => $nowMs,
            'expires' => $nowMs + (24 * 3_600_000),
        ], $privateKeyPem);
    }

    private static function loadPrivateKeyPem(): string
    {
        $path = Env::requireNonEmpty('LICENSE_PRIVATE_KEY_PATH');
        if (!is_file($path) || !is_readable($path)) {
            throw new \RuntimeException('ECDSA private key file is unreadable at configured LICENSE_PRIVATE_KEY_PATH.');
        }
        $pem = file_get_contents($path);
        if ($pem === false || trim($pem) === '') {
            throw new \RuntimeException('ECDSA private key file is empty.');
        }
        return $pem;
    }
}
