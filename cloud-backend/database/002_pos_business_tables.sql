-- ============================================================================
-- RM.POS SaaS Cloud Backend — Migration 002: POS Business Data Tables
-- Strictly mirrors real Room v23 entities in Models.kt & StocktakingModels.kt
-- All monetary amounts are stored in BIGINT integer cents (matching Room Long).
-- Every table is tenant-isolated with merchant_id + store_id + stable uuid.
-- ============================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- 1. Categories (mirrors CategoryEntity)
CREATE TABLE IF NOT EXISTS pos_categories (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    name VARCHAR(180) NOT NULL,
    image_uri TEXT NULL,
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at_ms BIGINT NOT NULL,
    deleted_at DATETIME NULL,
    UNIQUE KEY uq_cat_uuid (merchant_id, store_id, uuid),
    INDEX idx_cat_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_cat_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_cat_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. Products (mirrors ProductEntity)
CREATE TABLE IF NOT EXISTS pos_products (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    barcode VARCHAR(120) NOT NULL,
    name VARCHAR(220) NOT NULL,
    description TEXT NOT NULL,
    category_uuid CHAR(36) NULL,
    category_local_id BIGINT NOT NULL DEFAULT 0,
    category_name VARCHAR(180) NOT NULL DEFAULT '',
    unit VARCHAR(80) NOT NULL DEFAULT 'قطعة / Unité',
    purchase_price_cents BIGINT NOT NULL DEFAULT 0,
    sell_price_cents BIGINT NOT NULL DEFAULT 0,
    wholesale_price_cents BIGINT NOT NULL DEFAULT 0,
    special_price_cents BIGINT NOT NULL DEFAULT 0,
    current_stock DOUBLE NOT NULL DEFAULT 0,
    min_stock DOUBLE NOT NULL DEFAULT 0,
    sku VARCHAR(120) NOT NULL DEFAULT '',
    tax_rate DOUBLE NOT NULL DEFAULT 0,
    is_taxable TINYINT(1) NOT NULL DEFAULT 0,
    is_active TINYINT(1) NOT NULL DEFAULT 1,
    image_uri TEXT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    deleted_at DATETIME NULL,
    UNIQUE KEY uq_prod_uuid (merchant_id, store_id, uuid),
    INDEX idx_prod_barcode (merchant_id, store_id, barcode),
    INDEX idx_prod_low_stock (merchant_id, store_id, current_stock, min_stock),
    INDEX idx_prod_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_prod_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_prod_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. Customers (mirrors CustomerEntity)
CREATE TABLE IF NOT EXISTS pos_customers (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    name VARCHAR(200) NOT NULL,
    phone VARCHAR(60) NOT NULL DEFAULT '',
    address VARCHAR(255) NOT NULL DEFAULT '',
    balance_cents BIGINT NOT NULL DEFAULT 0,
    total_purchases_cents BIGINT NOT NULL DEFAULT 0,
    latitude DOUBLE NULL,
    longitude DOUBLE NULL,
    geo_radius_meters DOUBLE NOT NULL DEFAULT 150.0,
    is_geo_location_required TINYINT(1) NOT NULL DEFAULT 0,
    customer_number BIGINT NOT NULL DEFAULT 0,
    barcode VARCHAR(120) NOT NULL DEFAULT '',
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at_ms BIGINT NOT NULL,
    deleted_at DATETIME NULL,
    UNIQUE KEY uq_cust_uuid (merchant_id, store_id, uuid),
    INDEX idx_cust_balance (merchant_id, store_id, balance_cents),
    INDEX idx_cust_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_cust_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_cust_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. Suppliers (mirrors SupplierEntity)
CREATE TABLE IF NOT EXISTS pos_suppliers (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    name VARCHAR(200) NOT NULL,
    phone VARCHAR(60) NOT NULL DEFAULT '',
    email VARCHAR(190) NOT NULL DEFAULT '',
    address VARCHAR(255) NOT NULL DEFAULT '',
    debt_balance_cents BIGINT NOT NULL DEFAULT 0,
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at_ms BIGINT NOT NULL,
    deleted_at DATETIME NULL,
    UNIQUE KEY uq_sup_uuid (merchant_id, store_id, uuid),
    INDEX idx_sup_debt (merchant_id, store_id, debt_balance_cents),
    INDEX idx_sup_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_sup_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_sup_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. Sales (mirrors SaleEntity — financial ledger, never overwritten blindly by LWW)
CREATE TABLE IF NOT EXISTS pos_sales (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    invoice_number VARCHAR(80) NOT NULL,
    timestamp_ms BIGINT NOT NULL,
    cashier_name VARCHAR(150) NOT NULL DEFAULT '',
    customer_uuid CHAR(36) NULL,
    customer_local_id BIGINT NOT NULL DEFAULT 0,
    customer_name VARCHAR(200) NOT NULL DEFAULT '',
    total_amount_cents BIGINT NOT NULL DEFAULT 0,
    discount_amount_cents BIGINT NOT NULL DEFAULT 0,
    discount_type VARCHAR(20) NOT NULL DEFAULT 'VALUE',
    paid_amount_cents BIGINT NOT NULL DEFAULT 0,
    change_amount_cents BIGINT NOT NULL DEFAULT 0,
    payment_method VARCHAR(30) NOT NULL DEFAULT 'CASH',
    is_voided TINYINT(1) NOT NULL DEFAULT 0,
    device_hardware_id VARCHAR(64) DEFAULT '',
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at_ms BIGINT NOT NULL,
    UNIQUE KEY uq_sale_uuid (merchant_id, store_id, uuid),
    UNIQUE KEY uq_sale_invoice (merchant_id, store_id, invoice_number),
    INDEX idx_sales_time (merchant_id, store_id, timestamp_ms),
    INDEX idx_sales_cashier (merchant_id, store_id, cashier_name),
    INDEX idx_sales_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_sale_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_sale_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 6. Sale Items (mirrors SaleItemEntity including historical unitCost for exact profit)
CREATE TABLE IF NOT EXISTS pos_sale_items (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    sale_id BIGINT UNSIGNED NOT NULL,
    sale_uuid CHAR(36) NOT NULL,
    product_uuid CHAR(36) NULL,
    product_local_id BIGINT NOT NULL DEFAULT 0,
    product_name VARCHAR(220) NOT NULL,
    quantity DOUBLE NOT NULL,
    unit_price_cents BIGINT NOT NULL DEFAULT 0,
    discount_value_cents BIGINT NOT NULL DEFAULT 0,
    total_line_price_cents BIGINT NOT NULL DEFAULT 0,
    unit_cost_cents BIGINT NOT NULL DEFAULT 0,
    INDEX idx_si_sale (sale_id),
    INDEX idx_si_merchant_store (merchant_id, store_id),
    CONSTRAINT fk_pos_si_sale FOREIGN KEY (sale_id) REFERENCES pos_sales(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 7. Purchases (mirrors PurchaseEntity)
CREATE TABLE IF NOT EXISTS pos_purchases (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    invoice_number VARCHAR(80) NOT NULL DEFAULT '',
    timestamp_ms BIGINT NOT NULL,
    supplier_uuid CHAR(36) NULL,
    supplier_local_id BIGINT NOT NULL DEFAULT 0,
    supplier_name VARCHAR(200) NOT NULL DEFAULT '',
    total_amount_cents BIGINT NOT NULL DEFAULT 0,
    paid_amount_cents BIGINT NOT NULL DEFAULT 0,
    is_voided TINYINT(1) NOT NULL DEFAULT 0,
    device_hardware_id VARCHAR(64) DEFAULT '',
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at_ms BIGINT NOT NULL,
    UNIQUE KEY uq_purchase_uuid (merchant_id, store_id, uuid),
    INDEX idx_purchases_time (merchant_id, store_id, timestamp_ms),
    INDEX idx_purchases_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_pur_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_pur_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 8. Purchase Items (mirrors PurchaseItemEntity)
CREATE TABLE IF NOT EXISTS pos_purchase_items (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    purchase_id BIGINT UNSIGNED NOT NULL,
    purchase_uuid CHAR(36) NOT NULL,
    product_uuid CHAR(36) NULL,
    product_local_id BIGINT NOT NULL DEFAULT 0,
    product_name VARCHAR(220) NOT NULL,
    quantity DOUBLE NOT NULL,
    unit_price_cents BIGINT NOT NULL DEFAULT 0,
    INDEX idx_pi_purchase (purchase_id),
    INDEX idx_pi_merchant_store (merchant_id, store_id),
    CONSTRAINT fk_pos_pi_purchase FOREIGN KEY (purchase_id) REFERENCES pos_purchases(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 9. Stock Movements (mirrors StockMovementEntity — append-only accounting ledger)
CREATE TABLE IF NOT EXISTS pos_stock_movements (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    product_uuid CHAR(36) NULL,
    product_local_id BIGINT NOT NULL DEFAULT 0,
    product_name VARCHAR(220) NOT NULL,
    type VARCHAR(50) NOT NULL,
    quantity DOUBLE NOT NULL,
    timestamp_ms BIGINT NOT NULL,
    notes TEXT NOT NULL,
    reference_type VARCHAR(50) NOT NULL DEFAULT '',
    reference_id BIGINT NOT NULL DEFAULT 0,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_sm_uuid (merchant_id, store_id, uuid),
    INDEX idx_sm_time (merchant_id, store_id, timestamp_ms),
    INDEX idx_sm_seq (merchant_id, store_id, server_sequence),
    CONSTRAINT fk_pos_sm_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_sm_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 10. Inventories / Physical Stocktaking (mirrors InventoryEntity)
CREATE TABLE IF NOT EXISTS pos_inventories (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    reference VARCHAR(80) NOT NULL,
    title VARCHAR(200) NOT NULL DEFAULT '',
    type VARCHAR(40) NOT NULL DEFAULT 'GENERAL',
    status VARCHAR(30) NOT NULL DEFAULT 'DRAFT',
    scope_summary VARCHAR(255) NOT NULL DEFAULT '',
    notes TEXT NOT NULL,
    created_by VARCHAR(150) NOT NULL DEFAULT '',
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    completed_at_ms BIGINT NULL,
    approved_by VARCHAR(150) NULL,
    duplicate_scan_mode VARCHAR(30) NOT NULL DEFAULT 'INCREMENT',
    total_items_count INT NOT NULL DEFAULT 0,
    counted_items_count INT NOT NULL DEFAULT 0,
    discrepancy_items_count INT NOT NULL DEFAULT 0,
    total_shortage_value_cents BIGINT NOT NULL DEFAULT 0,
    total_surplus_value_cents BIGINT NOT NULL DEFAULT 0,
    net_discrepancy_value_cents BIGINT NOT NULL DEFAULT 0,
    version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_inv_uuid (merchant_id, store_id, uuid),
    UNIQUE KEY uq_inv_ref (merchant_id, store_id, reference),
    CONSTRAINT fk_pos_inv_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_inv_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 11. Inventory Items (mirrors InventoryItemEntity)
CREATE TABLE IF NOT EXISTS pos_inventory_items (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    inventory_id BIGINT UNSIGNED NOT NULL,
    inventory_uuid CHAR(36) NOT NULL,
    product_local_id BIGINT NOT NULL DEFAULT 0,
    product_name VARCHAR(220) NOT NULL,
    barcode VARCHAR(120) NOT NULL DEFAULT '',
    sku VARCHAR(120) NOT NULL DEFAULT '',
    category_local_id BIGINT NOT NULL DEFAULT 0,
    category_name VARCHAR(180) NOT NULL DEFAULT '',
    unit VARCHAR(80) NOT NULL DEFAULT '',
    expected_quantity DOUBLE NOT NULL DEFAULT 0,
    system_stock_at_count DOUBLE NULL,
    counted_quantity DOUBLE NULL,
    difference DOUBLE NOT NULL DEFAULT 0,
    unit_cost_cents BIGINT NOT NULL DEFAULT 0,
    unit_sell_price_cents BIGINT NOT NULL DEFAULT 0,
    discrepancy_value_cents BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(30) NOT NULL DEFAULT 'UNCOUNTED',
    notes TEXT NOT NULL,
    counted_at_ms BIGINT NULL,
    counted_by VARCHAR(150) NULL,
    updated_at_ms BIGINT NOT NULL,
    UNIQUE KEY uq_inv_item (inventory_id, product_local_id),
    CONSTRAINT fk_pos_ii_inv FOREIGN KEY (inventory_id) REFERENCES pos_inventories(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 12. Inventory Adjustments (mirrors InventoryAdjustmentEntity — immutable)
CREATE TABLE IF NOT EXISTS pos_inventory_adjustments (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    inventory_id BIGINT UNSIGNED NOT NULL,
    inventory_uuid CHAR(36) NOT NULL,
    product_local_id BIGINT NOT NULL DEFAULT 0,
    product_name VARCHAR(220) NOT NULL,
    barcode VARCHAR(120) NOT NULL DEFAULT '',
    unit VARCHAR(80) NOT NULL DEFAULT '',
    snapshot_expected_quantity DOUBLE NOT NULL DEFAULT 0,
    system_stock_at_count DOUBLE NOT NULL DEFAULT 0,
    counted_quantity DOUBLE NOT NULL DEFAULT 0,
    previous_quantity DOUBLE NOT NULL DEFAULT 0,
    adjusted_quantity DOUBLE NOT NULL DEFAULT 0,
    difference DOUBLE NOT NULL DEFAULT 0,
    concurrent_delta_after_count DOUBLE NOT NULL DEFAULT 0,
    unit_cost_cents BIGINT NOT NULL DEFAULT 0,
    financial_impact_cents BIGINT NOT NULL DEFAULT 0,
    reason TEXT NOT NULL,
    approved_by VARCHAR(150) NOT NULL DEFAULT '',
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY uq_inv_adj (inventory_id, product_local_id),
    UNIQUE KEY uq_inv_adj_uuid (merchant_id, store_id, uuid),
    CONSTRAINT fk_pos_ia_inv FOREIGN KEY (inventory_id) REFERENCES pos_inventories(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 13. Expenses (mirrors ExpenseEntity)
CREATE TABLE IF NOT EXISTS pos_expenses (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    title VARCHAR(220) NOT NULL,
    amount_cents BIGINT NOT NULL DEFAULT 0,
    timestamp_ms BIGINT NOT NULL,
    category VARCHAR(120) NOT NULL DEFAULT '',
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    deleted_at DATETIME NULL,
    UNIQUE KEY uq_exp_uuid (merchant_id, store_id, uuid),
    INDEX idx_exp_time (merchant_id, store_id, timestamp_ms),
    CONSTRAINT fk_pos_exp_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_exp_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 14. Customer Payments (mirrors CustomerPaymentEntity — append-only accounting ledger)
CREATE TABLE IF NOT EXISTS pos_customer_payments (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    customer_uuid CHAR(36) NULL,
    customer_local_id BIGINT NOT NULL DEFAULT 0,
    customer_name VARCHAR(200) NOT NULL,
    amount_cents BIGINT NOT NULL DEFAULT 0,
    previous_balance_cents BIGINT NOT NULL DEFAULT 0,
    new_balance_cents BIGINT NOT NULL DEFAULT 0,
    payment_method VARCHAR(30) NOT NULL DEFAULT 'CASH',
    notes TEXT NOT NULL,
    timestamp_ms BIGINT NOT NULL,
    cashier_name VARCHAR(150) NOT NULL DEFAULT '',
    sale_local_id BIGINT NOT NULL DEFAULT 0,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_cp_uuid (merchant_id, store_id, uuid),
    INDEX idx_cp_time (merchant_id, store_id, timestamp_ms),
    CONSTRAINT fk_pos_cp_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_cp_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 15. Supplier Payments (mirrors SupplierPaymentEntity — append-only accounting ledger)
CREATE TABLE IF NOT EXISTS pos_supplier_payments (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    supplier_uuid CHAR(36) NULL,
    supplier_local_id BIGINT NOT NULL DEFAULT 0,
    supplier_name VARCHAR(200) NOT NULL,
    amount_cents BIGINT NOT NULL DEFAULT 0,
    previous_debt_cents BIGINT NOT NULL DEFAULT 0,
    new_debt_cents BIGINT NOT NULL DEFAULT 0,
    payment_method VARCHAR(30) NOT NULL DEFAULT 'CASH',
    notes TEXT NOT NULL,
    timestamp_ms BIGINT NOT NULL,
    cashier_name VARCHAR(150) NOT NULL DEFAULT '',
    purchase_local_id BIGINT NOT NULL DEFAULT 0,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_sp_uuid (merchant_id, store_id, uuid),
    INDEX idx_sp_time (merchant_id, store_id, timestamp_ms),
    CONSTRAINT fk_pos_sp_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_sp_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 16. Cash Transactions (mirrors TransactionEntity)
CREATE TABLE IF NOT EXISTS pos_transactions (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    transaction_number VARCHAR(80) NOT NULL,
    timestamp_ms BIGINT NOT NULL,
    cashier_name VARCHAR(150) NOT NULL DEFAULT '',
    customer_local_id BIGINT NULL,
    customer_name VARCHAR(200) NOT NULL DEFAULT '',
    subtotal_cents BIGINT NOT NULL DEFAULT 0,
    discount_amount_cents BIGINT NOT NULL DEFAULT 0,
    discount_type VARCHAR(20) NOT NULL DEFAULT 'VALUE',
    tax_amount_cents BIGINT NOT NULL DEFAULT 0,
    total_amount_cents BIGINT NOT NULL DEFAULT 0,
    paid_amount_cents BIGINT NOT NULL DEFAULT 0,
    change_amount_cents BIGINT NOT NULL DEFAULT 0,
    payment_method VARCHAR(30) NOT NULL DEFAULT 'CASH',
    type VARCHAR(30) NOT NULL DEFAULT 'SALE',
    status VARCHAR(30) NOT NULL DEFAULT 'COMPLETED',
    notes TEXT NOT NULL,
    is_voided TINYINT(1) NOT NULL DEFAULT 0,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_tx_uuid (merchant_id, store_id, uuid),
    UNIQUE KEY uq_tx_num (merchant_id, store_id, transaction_number),
    CONSTRAINT fk_pos_tx_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_tx_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 17. Store Settings Snapshot (mirrors GlobalSettingsEntity — excludes private hardware secrets)
CREATE TABLE IF NOT EXISTS pos_store_settings (
    store_id BIGINT UNSIGNED PRIMARY KEY,
    merchant_id BIGINT UNSIGNED NOT NULL,
    shop_name VARCHAR(200) NOT NULL DEFAULT '',
    shop_address VARCHAR(255) NOT NULL DEFAULT '',
    shop_phone VARCHAR(60) NOT NULL DEFAULT '',
    tax_number VARCHAR(80) NOT NULL DEFAULT '',
    receipt_header TEXT NOT NULL,
    receipt_footer TEXT NOT NULL,
    language VARCHAR(10) NOT NULL DEFAULT 'AR',
    currency VARCHAR(10) NOT NULL DEFAULT 'MAD',
    allow_negative_stock TINYINT(1) NOT NULL DEFAULT 0,
    settings_json JSON NULL,
    updated_at_ms BIGINT NOT NULL,
    CONSTRAINT fk_pss_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pss_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 18. Store Audit Logs (mirrors AuditLogEntity — append-only)
CREATE TABLE IF NOT EXISTS pos_audit_logs (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    uuid CHAR(36) NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    store_id BIGINT UNSIGNED NOT NULL,
    local_id BIGINT NULL,
    action_type VARCHAR(80) NOT NULL,
    entity_type VARCHAR(60) NOT NULL,
    entity_id VARCHAR(120) NOT NULL,
    details TEXT NOT NULL,
    username VARCHAR(150) NOT NULL,
    user_role VARCHAR(40) NOT NULL DEFAULT 'CASHIER',
    timestamp_ms BIGINT NOT NULL,
    is_critical TINYINT(1) NOT NULL DEFAULT 0,
    server_sequence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    UNIQUE KEY uq_al_uuid (merchant_id, store_id, uuid),
    INDEX idx_al_time (merchant_id, store_id, timestamp_ms),
    CONSTRAINT fk_pos_al_merchant FOREIGN KEY (merchant_id) REFERENCES merchants(id) ON DELETE CASCADE,
    CONSTRAINT fk_pos_al_store FOREIGN KEY (store_id) REFERENCES stores(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SET FOREIGN_KEY_CHECKS = 1;
