# RM.POS Cloud Multi-Tenant REST API Specification (v1)

Base URL: `https://api.your-domain.com`  
All monetary values are transmitted as **integer cents** (`BIGINT` / `Long`, e.g., `1250` = `12.50 MAD`) matching RM.POS Room v24.

## Authentication & Security
- **Access Token**: Short-lived HS256 JWT (`Authorization: Bearer <access_token>`, default 15 minutes).
- **Refresh Token**: Rotating opaque token stored hashed (SHA-256) in `refresh_tokens`; reuse of a rotated token revokes the entire token family.
- **MFA**: RFC 6238 TOTP supported for `PLATFORM_OWNER` and `PLATFORM_ADMIN`.
- **RBAC Roles**: `PLATFORM_OWNER`, `PLATFORM_ADMIN`, `MERCHANT_OWNER`, `STORE_MANAGER`, `ACCOUNTANT`, `CASHIER`.
- **Tenant Isolation**: Every query is scoped strictly by `merchant_id` and `store_id` enforced server-side in `AuthMiddleware`.

## Endpoints

### 1. Auth & Platform Bootstrap
| Method | Path | Auth | Description |
|---|---|---|---|
| `GET` | `/api/v1/health` | Public | Health check + `server_time_ms` |
| `GET` | `/api/v1/auth/bootstrap-status` | Public | Returns `{needs_bootstrap: bool}` |
| `POST` | `/api/v1/auth/bootstrap-owner` | Public (first-run only) | Atomically creates the single `PLATFORM_OWNER` account |
| `POST` | `/api/v1/auth/login` | Public | Email/password (+ optional `mfa_code`), registers POS device & enforces quota |
| `POST` | `/api/v1/auth/refresh` | Public | Rotates refresh token and issues new access + refresh tokens |
| `POST` | `/api/v1/auth/logout` | Bearer | Revokes active refresh token |
| `GET` | `/api/v1/auth/me` | Bearer | Returns active user profile & merchant/store memberships |
| `POST` | `/api/v1/auth/mfa/setup` | Bearer | Generates encrypted TOTP secret + `otpauth://` URI |

### 2. Multi-Tenant Management
| Method | Path | Permission | Description |
|---|---|---|---|
| `GET` / `POST` | `/api/v1/merchants` | `merchants.read` / `merchants.write` | List or create merchant + owner + default store + subscription |
| `PATCH` | `/api/v1/merchants/{id}/status` | `merchants.write` | Suspend or reactivate merchant (`ACTIVE`, `SUSPENDED`) |
| `GET` / `POST` | `/api/v1/stores` | `stores.read` / `stores.write` | List or create store (enforces subscription `max_stores`) |
| `GET` / `POST` | `/api/v1/users` | `users.read` / `users.write` | List or create cloud user with RBAC role |
| `PATCH` | `/api/v1/users/{id}/status` | `users.write` | Suspend or activate user |
| `GET` | `/api/v1/devices` | `devices.manage` | List registered POS terminals and sync status |
| `PATCH` | `/api/v1/devices/{id}/status` | `devices.manage` | Suspend, activate, or revoke a device |

### 3. Offline-First Bidirectional Sync
| Method | Path | Permission | Description |
|---|---|---|---|
| `POST` | `/api/v1/sync/push` | `sync.execute` | Atomic batch push with `idempotency_key` deduplication & accounting conflict detection (no LWW on financial ledgers) |
| `GET` | `/api/v1/sync/pull` | `sync.execute` | Cursor-based incremental delta feed (`?merchant_id=&store_id=&since=&limit=`) |
| `GET` | `/api/v1/sync/migration-summary` | `sync.execute` | Returns cloud record counts & cent totals to verify legacy Room migration |

### 4. Commerce, Finance, Audit, Notifications & Settings
- `GET /api/v1/dashboard` — KPIs, 14-day daily sales chart, 12-month monthly chart, merchant comparison
- `GET /api/v1/sales` & `GET /api/v1/sales/{id}` — Sales list & line-item details
- `GET /api/v1/purchases` — Purchase invoices
- `GET /api/v1/products` — Catalog & stock levels
- `GET /api/v1/finance` — Expenses, customer debts, supplier debts, recent payments
- `GET /api/v1/audit-logs` — Security & accounting audit trail
- `GET /api/v1/notifications` — Alerts for large sales, voids, low stock, expiring plans
- `GET / PUT /api/v1/settings` — Platform Owner global settings

### 5. Subscriptions & ECDSA P-256 Licensing (`k2026-v2`)
- `GET /api/v1/subscriptions` — List merchant subscriptions
- `PATCH /api/v1/subscriptions/{id}` — Renew (`extend_days`) or update plan limits
- `POST /api/v1/licenses/issue` — Sign `<base64(payload)>.<base64(derSig)>` token with server-side ECDSA P-256 private key
- `POST /api/v1/licenses/verify` (alias `/verify`) — Online verification/renewal/revocation compatible with `LicenseOnlineClient.kt`
