<?php

declare(strict_types=1);

require_once dirname(__DIR__) . '/src/bootstrap.php';

use RmPos\Cloud\Config\Env;
use RmPos\Cloud\Controllers\AuthController;
use RmPos\Cloud\Controllers\CommerceController;
use RmPos\Cloud\Controllers\LicenseController;
use RmPos\Cloud\Controllers\SyncController;
use RmPos\Cloud\Controllers\TenantController;
use RmPos\Cloud\Http\JsonResponse;
use RmPos\Cloud\Security\RateLimiter;

// Strict CORS Allowlist (NEVER wildcard '*' on authenticated endpoints)
$origin = $_SERVER['HTTP_ORIGIN'] ?? '';
$allowedOrigins = array_filter(array_map('trim', explode(',', Env::get('CORS_ALLOWED_ORIGINS', ''))));
if ($origin !== '' && in_array($origin, $allowedOrigins, true)) {
    header("Access-Control-Allow-Origin: {$origin}");
    header('Vary: Origin');
    header('Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS');
    header('Access-Control-Allow-Headers: Authorization, Content-Type, X-Device-Id, X-Requested-With');
}
header('X-Content-Type-Options: nosniff');
header('Referrer-Policy: no-referrer');

if (($_SERVER['REQUEST_METHOD'] ?? 'GET') === 'OPTIONS') {
    http_response_code(204);
    exit;
}

$method = strtoupper($_SERVER['REQUEST_METHOD'] ?? 'GET');
$uriPath = parse_url($_SERVER['REQUEST_URI'] ?? '/', PHP_URL_PATH) ?: '/';
$path = rtrim($uriPath, '/') ?: '/';

// Health check
if ($method === 'GET' && ($path === '/health' || $path === '/api/v1/health')) {
    JsonResponse::send(['ok' => true, 'service' => 'RM.POS Cloud API', 'version' => '1.0.0', 'server_time_ms' => JsonResponse::nowMs()]);
}

try {
    // Global IP rate limit
    $ip = (string) ($_SERVER['REMOTE_ADDR'] ?? 'unknown');
    if (!RateLimiter::checkAndIncrement("api_global:{$ip}", Env::getInt('RATE_LIMIT_API_PER_MIN', 120), 60)) {
        JsonResponse::error('RATE_LIMITED', 'API rate limit exceeded.', 429);
    }

    // --- AUTH ---
    if ($method === 'GET' && $path === '/api/v1/auth/bootstrap-status') AuthController::bootstrapStatus();
    if ($method === 'POST' && $path === '/api/v1/auth/bootstrap-owner') AuthController::bootstrapOwner();
    if ($method === 'POST' && $path === '/api/v1/auth/login') AuthController::login();
    if ($method === 'POST' && $path === '/api/v1/auth/refresh') AuthController::refresh();
    if ($method === 'POST' && $path === '/api/v1/auth/logout') AuthController::logout();
    if ($method === 'GET' && $path === '/api/v1/auth/me') AuthController::me();
    if ($method === 'POST' && $path === '/api/v1/auth/mfa/setup') AuthController::setupMfa();

    // --- TENANTS: MERCHANTS, STORES, USERS, DEVICES ---
    if ($method === 'GET' && $path === '/api/v1/merchants') TenantController::listMerchants();
    if ($method === 'POST' && $path === '/api/v1/merchants') TenantController::createMerchant();
    if ($method === 'PATCH' && preg_match('#^/api/v1/merchants/(\d+)/status$#', $path, $m)) TenantController::updateMerchantStatus((int) $m[1]);

    if ($method === 'GET' && $path === '/api/v1/stores') TenantController::listStores();
    if ($method === 'POST' && $path === '/api/v1/stores') TenantController::createStore();

    if ($method === 'GET' && $path === '/api/v1/users') TenantController::listUsers();
    if ($method === 'POST' && $path === '/api/v1/users') TenantController::createUser();
    if ($method === 'PATCH' && preg_match('#^/api/v1/users/(\d+)/status$#', $path, $m)) TenantController::updateUserStatus((int) $m[1]);

    if ($method === 'GET' && $path === '/api/v1/devices') TenantController::listDevices();
    if ($method === 'PATCH' && preg_match('#^/api/v1/devices/(\d+)/status$#', $path, $m)) TenantController::updateDeviceStatus((int) $m[1]);

    // --- OFFLINE-FIRST BIDIRECTIONAL SYNC ---
    if ($method === 'POST' && $path === '/api/v1/sync/push') SyncController::push();
    if ($method === 'GET' && $path === '/api/v1/sync/pull') SyncController::pull();
    if ($method === 'GET' && $path === '/api/v1/sync/migration-summary') SyncController::verifyMigrationSummary();
    if ($method === 'GET' && $path === '/api/v1/sync/reconcile') SyncController::reconcile();

    // --- COMMERCE, DASHBOARD, FINANCE, AUDIT, NOTIFICATIONS, SETTINGS ---
    if ($method === 'GET' && $path === '/api/v1/dashboard') CommerceController::dashboard();
    if ($method === 'GET' && $path === '/api/v1/sales') CommerceController::listSales();
    if ($method === 'GET' && preg_match('#^/api/v1/sales/(\d+)$#', $path, $m)) CommerceController::saleDetail((int) $m[1]);
    if ($method === 'GET' && $path === '/api/v1/purchases') CommerceController::listPurchases();
    if ($method === 'GET' && $path === '/api/v1/products') CommerceController::listProducts();
    if ($method === 'GET' && $path === '/api/v1/finance') CommerceController::financeOverview();
    if ($method === 'GET' && $path === '/api/v1/audit-logs') CommerceController::auditLogs();
    if ($method === 'GET' && $path === '/api/v1/notifications') CommerceController::notifications();
    if ($method === 'GET' && $path === '/api/v1/settings') CommerceController::getPlatformSettings();
    if ($method === 'PUT' && $path === '/api/v1/settings') CommerceController::updatePlatformSettings();

    // --- SUBSCRIPTIONS & ECDSA LICENSES ---
    if ($method === 'GET' && $path === '/api/v1/subscriptions') LicenseController::listSubscriptions();
    if ($method === 'PATCH' && preg_match('#^/api/v1/subscriptions/(\d+)$#', $path, $m)) LicenseController::renewOrUpdateSubscription((int) $m[1]);
    if ($method === 'POST' && $path === '/api/v1/licenses/issue') LicenseController::issueSignedToken();
    if ($method === 'POST' && ($path === '/api/v1/licenses/verify' || $path === '/verify')) LicenseController::verifyOnline();

    JsonResponse::error('NOT_FOUND', "Endpoint {$method} {$path} not found.", 404);
} catch (\Throwable $e) {
    $isDev = Env::get('APP_ENV', 'production') !== 'production';
    JsonResponse::error(
        'SERVER_ERROR',
        $isDev ? $e->getMessage() : 'An unexpected server error occurred.',
        500
    );
}
