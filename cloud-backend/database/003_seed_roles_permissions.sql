-- ============================================================================
-- RM.POS SaaS Cloud Backend — Migration 003: Seed 6 RBAC Roles & Permissions
-- ============================================================================

INSERT IGNORE INTO roles (code, name_ar, name_fr, name_en, scope, is_system) VALUES
('PLATFORM_OWNER', 'مالك المنصة', 'Propriétaire Plateforme', 'Platform Owner', 'PLATFORM', 1),
('PLATFORM_ADMIN', 'مدير المنصة', 'Administrateur Plateforme', 'Platform Admin', 'PLATFORM', 1),
('MERCHANT_OWNER', 'صاحب المتجر / التاجر', 'Propriétaire Commerçant', 'Merchant Owner', 'MERCHANT', 1),
('STORE_MANAGER',  'مدير المحل', 'Gérant Magasin', 'Store Manager', 'STORE', 1),
('ACCOUNTANT',     'محاسب', 'Comptable', 'Accountant', 'STORE', 1),
('CASHIER',        'بائع / أمين الصندوق', 'Caissier', 'Cashier', 'STORE', 1);

INSERT IGNORE INTO permissions (code, category, description_en) VALUES
('platform.dashboard.view',   'PLATFORM', 'View global platform KPIs and analytics'),
('platform.merchants.manage', 'PLATFORM', 'Create, edit, suspend, and inspect merchants'),
('platform.licenses.manage',  'PLATFORM', 'Manage subscriptions and issue/revoke ECDSA licenses'),
('platform.settings.manage',  'PLATFORM', 'Manage global platform settings'),
('platform.audit.view',       'PLATFORM', 'View global immutable platform audit logs'),
('stores.manage',             'TENANT',   'Create and configure stores/branches'),
('users.manage',              'TENANT',   'Create users and assign roles/permissions'),
('devices.manage',            'TENANT',   'Inspect, suspend, and unlink POS devices'),
('sales.create',              'POS',      'Create sales invoices and sync POS orders'),
('sales.view',                'POS',      'View sales invoices and details'),
('sales.edit_void',           'POS',      'Edit, void, delete, or refund sales invoices'),
('purchases.manage',          'POS',      'Create, edit, and view purchase invoices'),
('inventory.manage',          'POS',      'Manage products, categories, stock movements, and stocktaking'),
('inventory.view',            'POS',      'View products and store inventory levels'),
('finance.manage',            'FINANCE',  'Manage expenses, cashboxes, customer/supplier payments'),
('finance.view',              'FINANCE',  'View financial ledgers, debts, and profits'),
('reports.view',              'REPORTS',  'View and export business & accounting reports'),
('sync.execute',              'SYNC',     'Push and pull offline-first sync operations'),
('notifications.view',        'SYSTEM',   'View and acknowledge operational notifications');

-- PLATFORM_OWNER & PLATFORM_ADMIN: all permissions
INSERT IGNORE INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r CROSS JOIN permissions p
WHERE r.code IN ('PLATFORM_OWNER', 'PLATFORM_ADMIN');

-- MERCHANT_OWNER: all tenant, POS, finance, reports, sync, notifications
INSERT IGNORE INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p
WHERE r.code = 'MERCHANT_OWNER'
  AND p.code NOT LIKE 'platform.%';

-- STORE_MANAGER: store operations, staff in store, sales, purchases, inventory, finance, reports, sync
INSERT IGNORE INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p
WHERE r.code = 'STORE_MANAGER'
  AND p.code IN (
    'devices.manage','sales.create','sales.view','sales.edit_void',
    'purchases.manage','inventory.manage','inventory.view',
    'finance.manage','finance.view','reports.view','sync.execute','notifications.view'
  );

-- ACCOUNTANT: view sales/purchases/inventory, manage finance & reports
INSERT IGNORE INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p
WHERE r.code = 'ACCOUNTANT'
  AND p.code IN (
    'sales.view','inventory.view','finance.manage','finance.view','reports.view','notifications.view'
  );

-- CASHIER: create & view sales, view inventory, execute sync
INSERT IGNORE INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p
WHERE r.code = 'CASHIER'
  AND p.code IN ('sales.create','sales.view','inventory.view','sync.execute');

-- Default Platform Settings
INSERT IGNORE INTO platform_settings (setting_key, setting_value) VALUES
('default_currency', 'MAD'),
('default_language', 'AR'),
('default_tax_rate', '0.0'),
('default_offline_grace_days', '30'),
('require_mfa_for_platform_admins', '1'),
('sync_outage_alert_hours', '24'),
('large_sale_alert_cents', '500000');
