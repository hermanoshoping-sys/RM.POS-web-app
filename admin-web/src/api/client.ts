/**
 * RM.POS Cloud REST API Client for Admin Web.
 * SECURITY: Access & Refresh tokens are held STRICTLY in JavaScript memory (NEVER localStorage).
 */

export interface AuthUser {
  id: number;
  uuid: string;
  email: string;
  full_name: string;
  platform_role: string;
  mfa_enabled: boolean;
}

class MemoryTokenVault {
  accessToken = '';
  refreshToken = '';
  baseUrl = (import.meta.env.VITE_CLOUD_API_BASE_URL as string | undefined)?.replace(/\/+$/, '') || window.location.origin;

  clear() {
    this.accessToken = '';
    this.refreshToken = '';
  }
}

export const tokenVault = new MemoryTokenVault();

export function setApiBaseUrl(url: string) {
  tokenVault.baseUrl = url.trim().replace(/\/+$/, '');
}

export function getApiBaseUrl(): string {
  return tokenVault.baseUrl;
}

async function rawRequest<T>(path: string, init: RequestInit = {}, retryOn401 = true): Promise<T> {
  const headers = new Headers(init.headers || {});
  if (!headers.has('Content-Type') && init.body) {
    headers.set('Content-Type', 'application/json');
  }
  if (tokenVault.accessToken) {
    headers.set('Authorization', `Bearer ${tokenVault.accessToken}`);
  }

  const res = await fetch(`${tokenVault.baseUrl}${path}`, { ...init, headers });
  const text = await res.text();
  const data = text ? JSON.parse(text) : {};

  if (res.status === 401 && retryOn401 && tokenVault.refreshToken && !path.includes('/auth/refresh')) {
    const refreshed = await tryRefreshToken();
    if (refreshed) {
      return rawRequest<T>(path, init, false);
    }
  }

  if (!res.ok || data.ok === false) {
    const err = new Error(data.message || data.error || `HTTP ${res.status}`) as Error & {
      code?: string;
      mfaRequired?: boolean;
      status?: number;
    };
    err.code = data.error;
    err.mfaRequired = Boolean(data.mfa_required);
    err.status = res.status;
    throw err;
  }

  return data as T;
}

async function tryRefreshToken(): Promise<boolean> {
  try {
    const res = await fetch(`${tokenVault.baseUrl}/api/v1/auth/refresh`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refresh_token: tokenVault.refreshToken })
    });
    const data = await res.json();
    if (res.ok && data.ok && data.access_token && data.refresh_token) {
      tokenVault.accessToken = data.access_token;
      tokenVault.refreshToken = data.refresh_token;
      return true;
    }
    tokenVault.clear();
    return false;
  } catch {
    return false;
  }
}

function buildQuery(params: Record<string, string | number | undefined | null>): string {
  const sp = new URLSearchParams();
  Object.entries(params).forEach(([k, v]) => {
    if (v !== undefined && v !== null && String(v).trim() !== '') {
      sp.set(k, String(v));
    }
  });
  const q = sp.toString();
  return q ? `?${q}` : '';
}

export const cloudApi = {
  bootstrapStatus: () => rawRequest<{ ok: boolean; needs_bootstrap: boolean }>('/api/v1/auth/bootstrap-status', {}, false),
  bootstrapOwner: (payload: { full_name: string; email: string; password: string }) =>
    rawRequest<{ ok: boolean }>('/api/v1/auth/bootstrap-owner', { method: 'POST', body: JSON.stringify(payload) }, false),

  async login(payload: { email: string; password: string; mfa_code?: string }) {
    const res = await rawRequest<{
      ok: boolean;
      access_token: string;
      refresh_token: string;
      user: AuthUser;
    }>('/api/v1/auth/login', {
      method: 'POST',
      body: JSON.stringify({ ...payload, platform: 'WEB', device_name: 'RM.POS Admin Web' })
    }, false);
    tokenVault.accessToken = res.access_token;
    tokenVault.refreshToken = res.refresh_token;
    return res;
  },

  async logout() {
    try {
      if (tokenVault.refreshToken) {
        await rawRequest('/api/v1/auth/logout', {
          method: 'POST',
          body: JSON.stringify({ refresh_token: tokenVault.refreshToken })
        }, false);
      }
    } finally {
      tokenVault.clear();
    }
  },

  setupMfa: () => rawRequest<{ ok: boolean; secret: string; otpauth_uri: string }>('/api/v1/auth/mfa/setup', { method: 'POST' }),

  dashboard: (merchantId?: string, storeId?: string) =>
    rawRequest<any>(`/api/v1/dashboard${buildQuery({ merchant_id: merchantId, store_id: storeId })}`),

  listMerchants: () => rawRequest<{ ok: boolean; items: any[] }>('/api/v1/merchants'),
  createMerchant: (payload: any) => rawRequest<any>('/api/v1/merchants', { method: 'POST', body: JSON.stringify(payload) }),
  updateMerchantStatus: (id: number, status: string) =>
    rawRequest<any>(`/api/v1/merchants/${id}/status`, { method: 'PATCH', body: JSON.stringify({ status }) }),

  listStores: (merchantId?: string) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/stores${buildQuery({ merchant_id: merchantId })}`),
  createStore: (payload: any) => rawRequest<any>('/api/v1/stores', { method: 'POST', body: JSON.stringify(payload) }),

  listUsers: (merchantId?: string) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/users${buildQuery({ merchant_id: merchantId })}`),
  createUser: (payload: any) => rawRequest<any>('/api/v1/users', { method: 'POST', body: JSON.stringify(payload) }),
  updateUserStatus: (id: number, status: string) =>
    rawRequest<any>(`/api/v1/users/${id}/status`, { method: 'PATCH', body: JSON.stringify({ status }) }),

  listDevices: (merchantId?: string) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/devices${buildQuery({ merchant_id: merchantId })}`),
  updateDeviceStatus: (id: number, status: string) =>
    rawRequest<any>(`/api/v1/devices/${id}/status`, { method: 'PATCH', body: JSON.stringify({ status }) }),

  listSales: (params: Record<string, any>) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/sales${buildQuery(params)}`),
  saleDetail: (id: number) => rawRequest<{ ok: boolean; sale: any; items: any[] }>(`/api/v1/sales/${id}`),
  listPurchases: (params: Record<string, any>) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/purchases${buildQuery(params)}`),
  listProducts: (params: Record<string, any>) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/products${buildQuery(params)}`),
  financeOverview: (params: Record<string, any>) => rawRequest<any>(`/api/v1/finance${buildQuery(params)}`),
  auditLogs: (params: Record<string, any>) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/audit-logs${buildQuery(params)}`),
  notifications: (params: Record<string, any>) => rawRequest<{ ok: boolean; items: any[] }>(`/api/v1/notifications${buildQuery(params)}`),

  getSettings: () => rawRequest<{ ok: boolean; settings: Record<string, string> }>('/api/v1/settings'),
  updateSettings: (settings: Record<string, string>) =>
    rawRequest<any>('/api/v1/settings', { method: 'PUT', body: JSON.stringify({ settings }) }),

  listSubscriptions: () => rawRequest<{ ok: boolean; items: any[] }>('/api/v1/subscriptions'),
  updateSubscription: (id: number, payload: any) =>
    rawRequest<any>(`/api/v1/subscriptions/${id}`, { method: 'PATCH', body: JSON.stringify(payload) }),
  issueLicenseToken: (payload: {
    merchant_id: number;
    device_hardware_id: string;
    plan_code: string;
    duration_days: number;
    grace_days: number;
  }) => rawRequest<{ ok: boolean; signed_token: string; payload: any }>('/api/v1/licenses/issue', {
    method: 'POST',
    body: JSON.stringify(payload)
  })
};

export function exportRowsToCsv(filename: string, headers: string[], rows: (string | number | null | undefined)[][]) {
  const escape = (val: string | number | null | undefined) => {
    const s = String(val ?? '');
    return `"${s.replace(/"/g, '""')}"`;
  };
  const csvBody = [headers.map(escape).join(','), ...rows.map((r) => r.map(escape).join(','))].join('\n');
  // UTF-8 BOM ensures Arabic text opens cleanly in Microsoft Excel
  const blob = new Blob(['\uFEFF' + csvBody], { type: 'text/csv;charset=utf-8;' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}
