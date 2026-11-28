# RM.POS Backup, Restore & Legacy Cloud Migration Guide

## 1. On-Device Local Protection (RM.POS Android)
RM.POS preserves 100% of its offline-first security architecture:
- **SQLCipher AES-256** encrypts `supermarket_pos_database` at rest.
- **Pre-Migration WAL Backups**: Before any Room schema upgrade (including v23 → v24), `AppDatabase` automatically snapshots the main database + `-wal`/`-shm`/`-journal` files into `databases/migration_backups/`.
- **Encrypted External SAF Backups**: Users can continue creating PBKDF2 + AES-256-GCM encrypted `.rmpos` backups to external storage/Google Drive via **Settings → Backup**.

## 2. Safe Legacy Local-to-Cloud Migration (Existing Stores)
When upgrading an existing single-store RM.POS device to the Cloud SaaS platform:
1. Open **Settings → Cloud Sync & Multi-Store SaaS**.
2. Sign in with the Merchant/Store cloud account.
3. Tap **Start / Resume Cloud Migration**:
   - Step 1: Creates an encrypted local pre-migration safety backup under `files/cloud_migration_backups/pre_cloud_migration_backup_<timestamp>.rmpos`.
   - Step 2: Assigns stable UUIDs in `sync_entity_mappings` for all categories, products, customers, suppliers, sales + items, purchases + items, stock movements, expenses, payments, physical inventories, store settings, and audit logs (excluding local PIN hashes and SQLCipher keys).
   - Step 3: Enqueues deterministic idempotency keys (`MIGRATE:<merchant>:<store>:<type>:<localId>`), so network drops or app restarts resume cleanly without creating duplicate invoices.
   - Step 4: Verifies cloud record counts and integer-cent totals against `/api/v1/sync/migration-summary`.
   - Local Room data is **never deleted**.

## 3. Cloud MySQL Automated Backup & Restore (Server)
Schedule a daily encrypted `mysqldump` via cron (keeping 30 days of retention):
```bash
0 2 * * * mysqldump --single-transaction --routines --triggers -u rmpos_backup -p"$MYSQL_BACKUP_PASS" rmpos_cloud \
  | gzip -9 \
  | openssl enc -aes-256-cbc -pbkdf2 -salt -pass env:BACKUP_ENC_PASS \
  -out /var/backups/rmpos/rmpos_cloud_$(date +\%F).sql.gz.enc
```
### Restoring from Encrypted Cloud Backup
```bash
openssl enc -d -aes-256-cbc -pbkdf2 -pass env:BACKUP_ENC_PASS \
  -in /var/backups/rmpos/rmpos_cloud_2026-11-28.sql.gz.enc \
  | gunzip \
  | mysql -u rmpos_user -p rmpos_cloud
```
Always test restores monthly on a staging database and verify row counts on `pos_sales`, `pos_purchases`, and `sync_operations`.
