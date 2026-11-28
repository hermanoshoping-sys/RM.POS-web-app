<?php

declare(strict_types=1);

namespace RmPos\Cloud\Security;

/**
 * Cloud password hashing using Argon2id (with bcrypt fallback if PHP lacks Argon2id).
 * Enforces minimum strength aligned with RM.POS PasswordPolicy (>= 8 chars).
 */
final class PasswordService
{
    public const MIN_LENGTH = 8;

    public static function validateStrength(string $password): ?string
    {
        if (mb_strlen($password) < self::MIN_LENGTH) {
            return 'Password must be at least 8 characters long.';
        }
        if (preg_match('/^(.)\1+$/', $password) === 1) {
            return 'Password cannot consist of repeated identical characters.';
        }
        $weak = ['12345678', 'password', 'admin123', 'qwerty123', '00000000', '11111111'];
        if (in_array(strtolower($password), $weak, true)) {
            return 'Password is too common. Choose a stronger password.';
        }
        return null;
    }

    public static function hash(string $plain): string
    {
        if (defined('PASSWORD_ARGON2ID')) {
            return password_hash($plain, PASSWORD_ARGON2ID, [
                'memory_cost' => 65536,
                'time_cost' => 3,
                'threads' => 1,
            ]);
        }
        return password_hash($plain, PASSWORD_BCRYPT, ['cost' => 12]);
    }

    public static function verify(string $plain, string $hash): bool
    {
        if ($plain === '' || $hash === '') {
            return false;
        }
        return password_verify($plain, $hash);
    }

    public static function needsRehash(string $hash): bool
    {
        if (defined('PASSWORD_ARGON2ID')) {
            return password_needs_rehash($hash, PASSWORD_ARGON2ID);
        }
        return password_needs_rehash($hash, PASSWORD_BCRYPT, ['cost' => 12]);
    }
}
