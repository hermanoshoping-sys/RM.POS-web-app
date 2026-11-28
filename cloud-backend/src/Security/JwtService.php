<?php

declare(strict_types=1);

namespace RmPos\Cloud\Security;

use RmPos\Cloud\Config\Env;

/**
 * HS256 short-lived Access Token issuer/verifier and opaque Refresh Token generator.
 */
final class JwtService
{
    private static ?string $ephemeralFallbackSecret = null;

    private static function secret(): string
    {
        $configured = Env::get('JWT_ACCESS_SECRET', '');
        if ($configured !== '') {
            return $configured;
        }
        if (self::$ephemeralFallbackSecret === null) {
            self::$ephemeralFallbackSecret = bin2hex(random_bytes(32));
        }
        return self::$ephemeralFallbackSecret;
    }

    /** @param array<string, mixed> $claims */
    public static function issueAccessToken(array $claims, ?int $ttlSeconds = null): string
    {
        $now = time();
        $ttl = $ttlSeconds ?? Env::getInt('JWT_ACCESS_TTL_SECONDS', 900);
        $header = ['alg' => 'HS256', 'typ' => 'JWT'];
        $payload = array_merge($claims, [
            'iat' => $now,
            'exp' => $now + $ttl,
            'jti' => bin2hex(random_bytes(12)),
        ]);

        $h64 = self::b64UrlEncode((string) json_encode($header, JSON_UNESCAPED_SLASHES));
        $p64 = self::b64UrlEncode((string) json_encode($payload, JSON_UNESCAPED_SLASHES));
        $sig = hash_hmac('sha256', "{$h64}.{$p64}", self::secret(), true);
        return "{$h64}.{$p64}." . self::b64UrlEncode($sig);
    }

    /** @return array<string, mixed>|null */
    public static function verifyAccessToken(string $token): ?array
    {
        $parts = explode('.', trim($token));
        if (count($parts) !== 3) {
            return null;
        }
        [$h64, $p64, $s64] = $parts;
        $header = json_decode(self::b64UrlDecode($h64), true);
        if (!is_array($header) || ($header['alg'] ?? '') !== 'HS256') {
            return null;
        }
        $expectedSig = hash_hmac('sha256', "{$h64}.{$p64}", self::secret(), true);
        $actualSig = self::b64UrlDecode($s64);
        if (!hash_equals($expectedSig, $actualSig)) {
            return null;
        }
        $payload = json_decode(self::b64UrlDecode($p64), true);
        if (!is_array($payload)) {
            return null;
        }
        $exp = (int) ($payload['exp'] ?? 0);
        if ($exp <= time()) {
            return null;
        }
        return $payload;
    }

    public static function generateOpaqueRefreshToken(): string
    {
        return rtrim(strtr(base64_encode(random_bytes(48)), '+/', '-_'), '=');
    }

    public static function hashRefreshToken(string $rawToken): string
    {
        return hash('sha256', $rawToken);
    }

    private static function b64UrlEncode(string $data): string
    {
        return rtrim(strtr(base64_encode($data), '+/', '-_'), '=');
    }

    private static function b64UrlDecode(string $data): string
    {
        $pad = (4 - (strlen($data) % 4)) % 4;
        $decoded = base64_decode(strtr($data . str_repeat('=', $pad), '-_', '+/'), true);
        return $decoded === false ? '' : $decoded;
    }
}
