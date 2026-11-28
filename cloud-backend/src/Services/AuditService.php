<?php

declare(strict_types=1);

namespace RmPos\Cloud\Services;

use RmPos\Cloud\Database\Connection;
use RmPos\Cloud\Http\JsonResponse;

/**
 * Append-only immutable Platform Audit Log and Operational Notification service.
 */
final class AuditService
{
    public static function log(
        string $actionType,
        string $entityType,
        string $entityId,
        string $details,
        ?array $actor = null,
        ?int $merchantId = null,
        ?int $storeId = null,
        bool $isCritical = false
    ): void {
        $pdo = Connection::get();
        $stmt = $pdo->prepare(
            'INSERT INTO platform_audit_logs
             (merchant_id, store_id, actor_user_id, actor_email, actor_role, device_hardware_id, action_type, entity_type, entity_id, details, ip_address, is_critical)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
        );
        $stmt->execute([
            $merchantId,
            $storeId,
            isset($actor['id']) ? (int) $actor['id'] : null,
            (string) ($actor['email'] ?? 'SYSTEM'),
            (string) ($actor['platform_role'] ?? 'SYSTEM'),
            (string) ($actor['device_hardware_id'] ?? ''),
            $actionType,
            $entityType,
            $entityId,
            $details,
            (string) ($_SERVER['REMOTE_ADDR'] ?? ''),
            $isCritical ? 1 : 0,
        ]);
    }

    public static function notify(
        string $type,
        string $severity,
        string $title,
        string $message,
        ?int $merchantId = null,
        ?int $storeId = null,
        array $metadata = []
    ): void {
        $pdo = Connection::get();
        $stmt = $pdo->prepare(
            'INSERT INTO notifications (uuid, merchant_id, store_id, type, severity, title, message, metadata_json)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?)'
        );
        $stmt->execute([
            JsonResponse::uuidV4(),
            $merchantId,
            $storeId,
            $type,
            $severity,
            $title,
            $message,
            $metadata !== [] ? json_encode($metadata, JSON_UNESCAPED_UNICODE) : null,
        ]);
    }
}
