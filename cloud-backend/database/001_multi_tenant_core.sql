-- ============================================================================
-- RM.POS SaaS Cloud Backend — Migration 001: Multi-Tenant Core, RBAC, Auth,
-- Subscriptions, ECDSA Licenses, Sync Control, Notifications & Audit Logs
-- Compatible with MySQL 8.0+ / MariaDB 10.6+ (Hostinger & VPS ready)
-- ============================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- 1. Merchants (Tenants)
CREATE TABLE IF NOT EXISTS merchants (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    code VARCHAR(40) NOT NULL UNIQUE,
    name VARCHAR(180) NOT NULL,
    legal_name VARCHAR(200) DEFAULT '',
    owner_email VARCHAR(190) NOT NULL,
    owner_phone VARCHAR(50) DEFAULT '',
    country_code CHAR(2) DEFAULT 'MA',
    default_currency VARCHAR(10) NOT NULL DEFAULT 'MAD',
    default_language ENUM('AR', 'FR', 'EN') NOT NULL DEFAULT 'AR',
    status ENUM('ACTIVE', 'SUSPENDED', 'TRIAL', 'ARCHIVED') NOT NULL DEFAULT 'ACTIVE',
    suspension_reason VARCHAR(255) DEFAULT NULL,
    last_activity_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_merchants_status (status),
    INDEX idx_merchants_last_activity (last_activity_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. Stores / Branches per Merchant
CREATE TABLE IF NOT EXISTS stores (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    merchant_id BIGINT UNSIGNED NOT NULL,
    code VARCHAR(40) NOT NULL,
    name VARCHAR(180) NOT NULL,
    address VARCHAR(255) DEFAULT '',
    phone VARCHAR(50) DEFAULT '',
    tax_number VARCHAR(80) DEFAULT '',
    currency VARCHAR(10) NOT NULL DEFAULT 'MAD',
    language ENUM('AR', 'FR', 'EN') NOT NULL DEFAULT 'AR',
    allow_negative_stock TINYINT(1) NOT NULL DEFAULT 0,
    status ENUM('ACTIVE', 'SUSPENDED', 'CLOSED') NOT NULL DEFAULT 'ACTIVE',
    last_sync_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_store_merchant_code (merchant_id, code),
    INDEX idx_stores_merchant (merchant_id),
    INDEX idx_stores_status (status),
    CONSTRAINT fk_stores_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. Cloud Users (Completely separate from local POS SQLite users)
CREATE TABLE IF NOT EXISTS cloud_users (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    email VARCHAR(190) NOT NULL UNIQUE,
    full_name VARCHAR(180) NOT NULL,
    phone VARCHAR(50) DEFAULT '',
    password_hash VARCHAR(255) NOT NULL,
    platform_role ENUM('PLATFORM_OWNER', 'PLATFORM_ADMIN', 'TENANT_USER') NOT NULL DEFAULT 'TENANT_USER',
    status ENUM('ACTIVE', 'SUSPENDED', 'LOCKED') NOT NULL DEFAULT 'ACTIVE',
    mfa_enabled TINYINT(1) NOT NULL DEFAULT 0,
    mfa_secret_enc VARCHAR(512) NULL,
    failed_login_attempts INT UNSIGNED NOT NULL DEFAULT 0,
    locked_until DATETIME NULL,
    last_login_at DATETIME NULL,
    last_activity_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_cloud_users_role (platform_role),
    INDEX idx_cloud_users_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. RBAC Roles & Granular Permissions
CREATE TABLE IF NOT EXISTS roles (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(40) NOT NULL UNIQUE,
    name_ar VARCHAR(100) NOT NULL,
    name_fr VARCHAR(100) NOT NULL,
    name_en VARCHAR(100) NOT NULL,
    scope ENUM('PLATFORM', 'MERCHANT', 'STORE') NOT NULL,
    is_system TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS permissions (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(80) NOT NULL UNIQUE,
    category VARCHAR(50) NOT NULL,
    description_en VARCHAR(200) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS role_permissions (
    role_id BIGINT UNSIGNED NOT NULL,
    permission_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (role_id, permission_id),
    CONSTRAINT fk_rp_role FOREIGN KEY (role_id) REFERENCES roles(id) ON DELETE CASCADE,
    CONSTRAINT fk_rp_perm FOREIGN KEY (permission_id) REFERENCES permissions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. Merchant Memberships (User <-> Merchant with Role & Custom Permission Overrides)
CREATE TABLE IF NOT EXISTS merchant_members (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    cloud_user_id BIGINT UNSIGNED NOT NULL,
    role_code VARCHAR(40) NOT NULL,
    custom_permissions_json JSON NULL,
    status ENUM('ACTIVE', 'SUSPENDED') NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_merchant_member (merchant_id, cloud_user_id),
    INDEX idx_mm_user (cloud_user_id),
    CONSTRAINT fk_mm_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_mm_user FOREIGN KEY (cloud_user_id) REFERENCES cloud_users(id) ON DELETE CASCADE,
    CONSTRAINT fk_mm_role FOREIGN KEY (role_code) REFERENCES roles(code) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 6. Store Memberships (User <-> Store with Store-level Role & Overrides)
CREATE TABLE IF NOT EXISTS store_members (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    cloud_user_id BIGINT UNSIGNED NOT NULL,
    role_code VARCHAR(40) NOT NULL,
    custom_permissions_json JSON NULL,
    status ENUM('ACTIVE', 'SUSPENDED') NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_store_member (store_id, cloud_user_id),
    INDEX idx_sm_merchant_user (merchant_id, cloud_user_id),
    CONSTRAINT fk_sm_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_sm_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE,
    CONSTRAINT fk_sm_user FOREIGN KEY (cloud_user_id) REFERENCES cloud_users(id) ON DELETE CASCADE,
    CONSTRAINT fk_sm_role FOREIGN KEY (role_code) REFERENCES roles(code) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 7. Registered POS Devices (bound to Merchant + Store + 16-hex hardware Device ID)
CREATE TABLE IF NOT EXISTS devices (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    cloud_user_id BIGINT UNSIGNED NULL,
    device_hardware_id VARCHAR(64) NOT NULL,
    device_name VARCHAR(150) NOT NULL,
    platform ENUM('ANDROID_POS', 'ANDROID_MANAGER', 'WEB') NOT NULL DEFAULT 'ANDROID_POS',
    app_version VARCHAR(40) DEFAULT '',
    status ENUM('ACTIVE', 'SUSPENDED', 'REVOKED') NOT NULL DEFAULT 'ACTIVE',
    last_seen_at DATETIME NULL,
    last_sync_at DATETIME NULL,
    last_sync_status ENUM('IDLE', 'SYNCING', 'SYNCED', 'FAILED', 'CONFLICT') NOT NULL DEFAULT 'IDLE',
    pending_outbox_count INT UNSIGNED NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_device_hw_merchant (merchant_id, device_hardware_id),
    INDEX idx_devices_store (store_id),
    INDEX idx_devices_status (status),
    CONSTRAINT fk_devices_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_devices_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE,
    CONSTRAINT fk_devices_user FOREIGN KEY (cloud_user_id) REFERENCES cloud_users(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 8. Refresh Tokens (Rotating, Revocable, Reuse-Detecting)
CREATE TABLE IF NOT EXISTS refresh_tokens (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    cloud_user_id BIGINT UNSIGNED NOT NULL,
    family_id CHAR(36) NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE,
    device_hardware_id VARCHAR(64) DEFAULT '',
    expires_at DATETIME NOT NULL,
    revoked_at DATETIME NULL,
    replaced_by_hash CHAR(64) NULL,
    created_ip VARCHAR(64) DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_rt_user (cloud_user_id),
    INDEX idx_rt_family (family_id),
    INDEX idx_rt_expires (expires_at),
    CONSTRAINT fk_rt_user FOREIGN KEY (cloud_user_id) REFERENCES cloud_users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 9. Subscriptions & Plans (Separated from RBAC and POS ledger data)
CREATE TABLE IF NOT EXISTS subscriptions (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    merchant_id BIGINT UNSIGNED NOT NULL,
    plan_code ENUM('STARTER', 'PRO', 'ENTERPRISE', 'CUSTOM') NOT NULL DEFAULT 'PRO',
    plan_name VARCHAR(120) NOT NULL DEFAULT 'RM.POS Pro',
    max_stores INT UNSIGNED NOT NULL DEFAULT 1,
    max_devices INT UNSIGNED NOT NULL DEFAULT 2,
    max_users INT UNSIGNED NOT NULL DEFAULT 5,
    offline_grace_days INT UNSIGNED NOT NULL DEFAULT 30,
    starts_at DATETIME NOT NULL,
    expires_at DATETIME NOT NULL,
    status ENUM('ACTIVE', 'TRIAL', 'GRACE', 'EXPIRED', 'SUSPENDED', 'REVOKED') NOT NULL DEFAULT 'ACTIVE',
    auto_renew TINYINT(1) NOT NULL DEFAULT 0,
    price_cents BIGINT NOT NULL DEFAULT 0,
    currency VARCHAR(10) NOT NULL DEFAULT 'MAD',
    notes TEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_sub_merchant (merchant_id),
    INDEX idx_sub_status_exp (status, expires_at),
    CONSTRAINT fk_sub_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS subscription_renewals (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    subscription_id BIGINT UNSIGNED NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    previous_expires_at DATETIME NULL,
    new_expires_at DATETIME NOT NULL,
    amount_cents BIGINT NOT NULL DEFAULT 0,
    currency VARCHAR(10) NOT NULL DEFAULT 'MAD',
    performed_by_user_id BIGINT UNSIGNED NULL,
    notes VARCHAR(255) DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_sr_sub (subscription_id),
    CONSTRAINT fk_sr_sub FOREIGN KEY (subscription_id) REFERENCES subscriptions(id) ON DELETE CASCADE,
    CONSTRAINT fk_sr_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 10. ECDSA P-256 License Tokens Registry (Compatible with LicenseSecurityManager.kt k2026-v2)
CREATE TABLE IF NOT EXISTS license_tokens (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    subscription_id BIGINT UNSIGNED NULL,
    merchant_id BIGINT UNSIGNED NULL,
    device_hardware_id VARCHAR(64) NOT NULL,
    key_id VARCHAR(40) NOT NULL DEFAULT 'k2026-v2',
    token_action ENUM('ACTIVATE', 'REVOKE', 'CLOCK_RESET', 'RECOVERY') NOT NULL DEFAULT 'ACTIVATE',
    license_type VARCHAR(40) NOT NULL DEFAULT 'PRO',
    issued_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    grace_until_ms BIGINT NULL,
    signed_token TEXT NOT NULL,
    revoked_at DATETIME NULL,
    revocation_reason VARCHAR(255) NULL,
    revocation_token TEXT NULL,
    created_by_user_id BIGINT UNSIGNED NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_lt_device (device_hardware_id),
    INDEX idx_lt_merchant (merchant_id),
    INDEX idx_lt_sub (subscription_id),
    CONSTRAINT fk_lt_sub FOREIGN KEY (subscription_id) REFERENCES subscriptions(id) ON DELETE SET NULL,
    CONSTRAINT fk_lt_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 11. Sync Operations (Idempotency Ledger preventing duplicate invoices & stock movements)
CREATE TABLE IF NOT EXISTS sync_operations (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    device_hardware_id VARCHAR(64) NOT NULL,
    operation_uuid CHAR(36) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    entity_type VARCHAR(60) NOT NULL,
    entity_uuid CHAR(36) NOT NULL,
    action ENUM('UPSERT', 'CREATE', 'UPDATE', 'VOID', 'DELETE', 'RETURN', 'SETTLE', 'APPROVE') NOT NULL,
    status ENUM('APPLIED', 'DUPLICATE_IGNORED', 'CONFLICT', 'REJECTED') NOT NULL DEFAULT 'APPLIED',
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    payload_hash CHAR(64) NOT NULL,
    conflict_details_json JSON NULL,
    processed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uq_sync_idempotency (merchant_id, store_id, idempotency_key),
    INDEX idx_sync_ops_seq (merchant_id, store_id, server_sequence),
    INDEX idx_sync_ops_entity (merchant_id, store_id, entity_type, entity_uuid),
    CONSTRAINT fk_sync_ops_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_sync_ops_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 12. Sync Cursors per Device / Stream
CREATE TABLE IF NOT EXISTS sync_cursors (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    device_hardware_id VARCHAR(64) NOT NULL,
    stream_name VARCHAR(60) NOT NULL DEFAULT 'ALL',
    last_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    last_pulled_at DATETIME NULL,
    last_pushed_at DATETIME NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_sync_cursor (merchant_id, store_id, device_hardware_id, stream_name),
    CONSTRAINT fk_sc_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_sc_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 13. Notifications (Sales, Purchases, Subscription Expiry, Sync Outage, Anomalies)
CREATE TABLE IF NOT EXISTS notifications (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL UNIQUE,
    merchant_id BIGINT UNSIGNED NULL,
    store_id BIGINT UNSIGNED NULL,
    target_user_id BIGINT UNSIGNED NULL,
    type ENUM('SALE', 'PURCHASE', 'SUBSCRIPTION_EXPIRING', 'SYNC_OUTAGE', 'ANOMALY', 'LOW_STOCK', 'SYSTEM') NOT NULL,
    severity ENUM('INFO', 'WARNING', 'CRITICAL') NOT NULL DEFAULT 'INFO',
    title VARCHAR(200) NOT NULL,
    message TEXT NOT NULL,
    metadata_json JSON NULL,
    is_read TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_notif_merchant (merchant_id, created_at),
    INDEX idx_notif_read (is_read, created_at),
    INDEX idx_notif_type (type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 14. Immutable Platform Audit Logs
CREATE TABLE IF NOT EXISTS platform_audit_logs (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NULL,
    store_id BIGINT UNSIGNED NULL,
    actor_user_id BIGINT UNSIGNED NULL,
    actor_email VARCHAR(190) DEFAULT '',
    actor_role VARCHAR(40) DEFAULT '',
    device_hardware_id VARCHAR(64) DEFAULT '',
    action_type VARCHAR(80) NOT NULL,
    entity_type VARCHAR(60) NOT NULL,
    entity_id VARCHAR(120) NOT NULL,
    details TEXT NOT NULL,
    ip_address VARCHAR(64) DEFAULT '',
    is_critical TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_pal_merchant_time (merchant_id, created_at),
    INDEX idx_pal_action (action_type),
    INDEX idx_pal_actor (actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 15. Platform Settings & API Rate Limits
CREATE TABLE IF NOT EXISTS platform_settings (
    setting_key VARCHAR(80) PRIMARY KEY,
    setting_value TEXT NOT NULL,
    updated_by_user_id BIGINT UNSIGNED NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS rate_limits (
    bucket_key VARCHAR(128) PRIMARY KEY,
    window_start_sec INT UNSIGNED NOT NULL,
    request_count INT UNSIGNED NOT NULL DEFAULT 1,
    INDEX idx_rl_window (window_start_sec)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SET FOREIGN_KEY_CHECKS = 1;
