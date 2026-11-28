# RM.POS Multi-Tenant SaaS Deployment Guide (Hostinger Shared Hosting & VPS)

## 1. Prerequisites
- PHP **8.2+** with `pdo_mysql`, `openssl`, `json`, `mbstring` extensions (no Composer required — zero-dependency PSR-4 autoloader included).
- MySQL **8.0+** or MariaDB **10.6+** (`utf8mb4_unicode_ci`).
- HTTPS / TLS certificate (Let's Encrypt or Hostinger SSL).
- Node.js **20+** (only at build time for `admin-web`).

## 2. Database Setup (MySQL)
Create a dedicated database and least-privilege user, then import the 3 SQL scripts in exact order:
```bash
mysql -u rmpos_user -p rmpos_cloud < cloud-backend/database/001_multi_tenant_core.sql
mysql -u rmpos_user -p rmpos_cloud < cloud-backend/database/002_pos_business_tables.sql
mysql -u rmpos_user -p rmpos_cloud < cloud-backend/database/003_seed_roles_permissions.sql
```

## 3. Secrets & ECDSA Key Placement (CRITICAL)
1. Copy `cloud-backend/.env.example` to `cloud-backend/.env` **outside** the web-accessible `public/` directory.
2. Generate strong secrets:
   - `JWT_SECRET`: at least 32 random bytes (`openssl rand -hex 32`).
   - `DB_PASS`: dedicated MySQL password.
   - `CORS_ALLOWED_ORIGINS`: exact URL(s) of your Admin Web domain (e.g., `https://admin.your-domain.com`). **Never use `*`.**
3. Place your existing ECDSA P-256 private key (`k2026-v2`) in a server directory outside `public/` (e.g., `/etc/rmpos/keys/license_private_key.pem`, `chmod 600`) and set:
   ```env
   LICENSE_ECDSA_PRIVATE_KEY_PATH=/etc/rmpos/keys/license_private_key.pem
   LICENSE_ECDSA_PUBLIC_KEY_PATH=/etc/rmpos/keys/license_public_key.pem
   LICENSE_KEY_ID=k2026-v2
   ```
   **Never commit or bundle `license_private_key.pem` in Android APKs or `admin-web`.**

## 4. Deploying `cloud-backend`
### Option A: Hostinger Shared Hosting
- Upload `cloud-backend/` above `public_html` (e.g., `/home/<user>/rmpos-cloud/`).
- Point your API subdomain (`api.your-domain.com`) Document Root to `/home/<user>/rmpos-cloud/public` (which already contains `.htaccess` routing all requests to `index.php` and preserving the `Authorization` header).
- Verify `https://api.your-domain.com/api/v1/health` returns `{"ok":true,...}`.

### Option B: Ubuntu VPS (Nginx + PHP-FPM 8.2)
```nginx
server {
    listen 443 ssl http2;
    server_name api.your-domain.com;
    root /var/www/rmpos-cloud/public;
    index index.php;

    location / {
        try_files $uri $uri/ /index.php?$query_string;
    }

    location ~ \.php$ {
        include snippets/fastcgi-php.conf;
        fastcgi_pass unix:/run/php/php8.2-fpm.sock;
    }

    location ~ /\. { deny all; }
}
```

## 5. Building & Deploying `admin-web`
```bash
cd admin-web
npm install
VITE_CLOUD_API_BASE_URL=https://api.your-domain.com npm run build
```
Upload the generated `admin-web/dist/` directory to `https://admin.your-domain.com`.
On first visit, `LoginPage` detects `needs_bootstrap: true` and lets you atomically create your single **Platform Owner** account, then enable **TOTP MFA** under **Platform Settings**.

## 6. Building Android Apps (`:app` and `:manager-app`)
- **RM.POS Android (`:app`)**:
  Set `LICENSE_SERVER_URL=https://api.your-domain.com/api/v1/licenses/verify` and `CLOUD_API_BASE_URL=https://api.your-domain.com` in your release environment before running `gradle :app:assembleRelease`.
- **RM.POS Manager Android (`:manager-app`)**:
  Run `gradle :manager-app:assembleRelease` and install the APK on your management phone, then sign in with your Platform Owner email, password, and TOTP MFA code.
