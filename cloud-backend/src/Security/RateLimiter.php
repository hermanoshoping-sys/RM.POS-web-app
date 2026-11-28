<?php

declare(strict_types=1);

namespace RmPos\Cloud\Security;

use PDO;
use RmPos\Cloud\Database\Connection;

/**
 * Database-backed sliding window rate limiter safe for shared hosting (Hostinger) and VPS.
 */
final class RateLimiter
{
    public static function checkAndIncrement(string $bucketKey, int $maxRequests, int $windowSeconds = 60): bool
    {
        $pdo = Connection::get();
        $now = time();
        $windowStart = $now - ($now % $windowSeconds);
        $hashKey = hash('sha256', $bucketKey);

        $stmt = $pdo->prepare('SELECT window_start_sec, request_count FROM rate_limits WHERE bucket_key = ?');
        $stmt->execute([$hashKey]);
        $row = $stmt->fetch(PDO::FETCH_ASSOC);

        if (!$row || (int) $row['window_start_sec'] < $windowStart) {
            $upsert = $pdo->prepare(
                'INSERT INTO rate_limits (bucket_key, window_start_sec, request_count) VALUES (?, ?, 1)
                 ON DUPLICATE KEY UPDATE window_start_sec = VALUES(window_start_sec), request_count = 1'
            );
            $upsert->execute([$hashKey, $windowStart]);
            return true;
        }

        if ((int) $row['request_count'] >= $maxRequests) {
            return false;
        }

        $upd = $pdo->prepare('UPDATE rate_limits SET request_count = request_count + 1 WHERE bucket_key = ?');
        $upd->execute([$hashKey]);
        return true;
    }
}
