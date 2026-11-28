<?php

declare(strict_types=1);

namespace RmPos\Cloud\Security;

use RmPos\Cloud\Config\Env;

/**
 * RFC 6238 TOTP MFA service for Platform Owner / Platform Admin accounts,
 * with AES-256-GCM encryption at rest for stored TOTP secrets.
 */
final class TotpService
{
    private const BASE32_ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';

    public static function generateSecret(int $length = 32): string
    {
        $secret = '';
        for ($i = 0; $i < $length; $i++) {
            $secret .= self::BASE32_ALPHABET[random_int(0, 31)];
        }
        return $secret;
    }

    public static function buildOtpAuthUri(string $email, string $secret, string $issuer = 'RM.POS Cloud'): string
    {
        $label = rawurlencode($issuer . ':' . $email);
        return sprintf(
            'otpauth://totp/%s?secret=%s&issuer=%s&digits=6&period=30',
            $label,
            rawurlencode($secret),
            rawurlencode($issuer)
        );
    }

    public static function verifyCode(string $base32Secret, string $code, int $window = 1, ?int $timestamp = null): bool
    {
        $cleanCode = preg_replace('/\D+/', '', $code) ?? '';
        if (strlen($cleanCode) !== 6) {
            return false;
        }
        $now = $timestamp ?? time();
        $counter = intdiv($now, 30);
        for ($offset = -$window; $offset <= $window; $offset++) {
            $expected = self::generateCodeAtCounter($base32Secret, $counter + $offset);
            if (hash_equals($expected, $cleanCode)) {
                return true;
            }
        }
        return false;
    }

    public static function generateCodeAtCounter(string $base32Secret, int $counter): string
    {
        $key = self::base32Decode($base32Secret);
        $binCounter = pack('N*', 0) . pack('N*', $counter);
        $hash = hash_hmac('sha1', $binCounter, $key, true);
        $offset = ord(substr($hash, -1)) & 0x0F;
        $truncated = (
            ((ord($hash[$offset]) & 0x7F) << 24) |
            ((ord($hash[$offset + 1]) & 0xFF) << 16) |
            ((ord($hash[$offset + 2]) & 0xFF) << 8) |
            (ord($hash[$offset + 3]) & 0xFF)
        );
        return str_pad((string) ($truncated % 1_000_000), 6, '0', STR_PAD_LEFT);
    }

    public static function encryptSecret(string $secret): string
    {
        $keyMaterial = hash('sha256', Env::get('MFA_ENCRYPTION_KEY', Env::get('JWT_ACCESS_SECRET', 'rmpos-mfa-dev')), true);
        $iv = random_bytes(12);
        $tag = '';
        $cipher = openssl_encrypt($secret, 'aes-256-gcm', $keyMaterial, OPENSSL_RAW_DATA, $iv, $tag);
        if ($cipher === false) {
            throw new \RuntimeException('Unable to encrypt MFA secret.');
        }
        return base64_encode($iv . $tag . $cipher);
    }

    public static function decryptSecret(string $encrypted): string
    {
        $raw = base64_decode($encrypted, true);
        if ($raw === false || strlen($raw) < 29) {
            throw new \RuntimeException('Invalid encrypted MFA secret.');
        }
        $iv = substr($raw, 0, 12);
        $tag = substr($raw, 12, 16);
        $cipher = substr($raw, 28);
        $keyMaterial = hash('sha256', Env::get('MFA_ENCRYPTION_KEY', Env::get('JWT_ACCESS_SECRET', 'rmpos-mfa-dev')), true);
        $plain = openssl_decrypt($cipher, 'aes-256-gcm', $keyMaterial, OPENSSL_RAW_DATA, $iv, $tag);
        if ($plain === false) {
            throw new \RuntimeException('Failed to decrypt MFA secret.');
        }
        return $plain;
    }

    private static function base32Decode(string $input): string
    {
        $clean = strtoupper(preg_replace('/[^A-Z2-7]/', '', $input) ?? '');
        $buffer = 0;
        $bitsLeft = 0;
        $output = '';
        $len = strlen($clean);
        for ($i = 0; $i < $len; $i++) {
            $val = strpos(self::BASE32_ALPHABET, $clean[$i]);
            if ($val === false) {
                continue;
            }
            $buffer = ($buffer << 5) | $val;
            $bitsLeft += 5;
            if ($bitsLeft >= 8) {
                $bitsLeft -= 8;
                $output .= chr(($buffer >> $bitsLeft) & 0xFF);
            }
        }
        return $output;
    }
}
