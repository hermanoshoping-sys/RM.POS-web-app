<?php

declare(strict_types=1);

namespace RmPos\Cloud\Http;

/**
 * Standardized JSON HTTP response & safe request body parser.
 */
final class JsonResponse
{
    /** @param array<string, mixed> $data */
    public static function send(array $data, int $status = 200): never
    {
        http_response_code($status);
        header('Content-Type: application/json; charset=utf-8');
        header('X-Content-Type-Options: nosniff');
        header('Cache-Control: no-store');
        echo json_encode($data, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
        exit;
    }

    public static function error(string $code, string $message, int $status = 400, array $details = []): never
    {
        $payload = [
            'ok' => false,
            'error' => $code,
            'message' => $message,
        ];
        if ($details !== []) {
            $payload['details'] = $details;
        }
        self::send($payload, $status);
    }

    /** @return array<string, mixed> */
    public static function readJsonBody(int $maxBytes = 5_242_880): array
    {
        $raw = file_get_contents('php://input');
        if ($raw === false || trim($raw) === '') {
            return [];
        }
        if (strlen($raw) > $maxBytes) {
            self::error('PAYLOAD_TOO_LARGE', 'Request payload exceeds maximum allowed size.', 413);
        }
        $decoded = json_decode($raw, true);
        if (!is_array($decoded)) {
            self::error('INVALID_JSON', 'Request body must be valid JSON.', 400);
        }
        return $decoded;
    }

    public static function uuidV4(): string
    {
        $bytes = random_bytes(16);
        $bytes[6] = chr((ord($bytes[6]) & 0x0f) | 0x40);
        $bytes[8] = chr((ord($bytes[8]) & 0x3f) | 0x80);
        return vsprintf('%s%s-%s-%s-%s-%s%s%s', str_split(bin2hex($bytes), 4));
    }

    public static function nowMs(): int
    {
        return (int) round(microtime(true) * 1000);
    }
}
