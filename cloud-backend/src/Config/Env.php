<?php

declare(strict_types=1);

namespace RmPos\Cloud\Config;

/**
 * Loads server-side environment variables from OS env or a local .env file outside public/.
 * Never exposes private secrets to clients.
 */
final class Env
{
    private static bool $loaded = false;
    /** @var array<string, string> */
    private static array $values = [];

    public static function load(?string $envFile = null): void
    {
        if (self::$loaded) {
            return;
        }
        $path = $envFile ?? dirname(__DIR__, 2) . '/.env';
        if (is_file($path) && is_readable($path)) {
            $lines = file($path, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
            if (is_array($lines)) {
                foreach ($lines as $line) {
                    $trimmed = trim($line);
                    if ($trimmed === '' || str_starts_with($trimmed, '#')) {
                        continue;
                    }
                    $eqPos = strpos($trimmed, '=');
                    if ($eqPos === false) {
                        continue;
                    }
                    $key = trim(substr($trimmed, 0, $eqPos));
                    $val = trim(substr($trimmed, $eqPos + 1));
                    if (
                        (str_starts_with($val, '"') && str_ends_with($val, '"')) ||
                        (str_starts_with($val, "'") && str_ends_with($val, "'"))
                    ) {
                        $val = substr($val, 1, -1);
                    }
                    self::$values[$key] = $val;
                }
            }
        }
        self::$loaded = true;
    }

    public static function get(string $key, string $default = ''): string
    {
        self::load();
        $envVal = getenv($key);
        if ($envVal !== false && $envVal !== '') {
            return (string) $envVal;
        }
        if (isset($_ENV[$key]) && $_ENV[$key] !== '') {
            return (string) $_ENV[$key];
        }
        return self::$values[$key] ?? $default;
    }

    public static function getInt(string $key, int $default): int
    {
        $val = self::get($key, '');
        return is_numeric($val) ? (int) $val : $default;
    }

    public static function requireNonEmpty(string $key): string
    {
        $val = self::get($key, '');
        if ($val === '') {
            throw new \RuntimeException("Required server environment variable '{$key}' is not configured.");
        }
        return $val;
    }
}
