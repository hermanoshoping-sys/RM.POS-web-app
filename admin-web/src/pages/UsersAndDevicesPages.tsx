import React, { useState } from 'react';
import { cloudApi } from '../api/client';
import { Lang, TRANSLATIONS } from '../i18n/translations';

const ROLES = ['PLATFORM_ADMIN', 'MERCHANT_OWNER', 'STORE_MANAGER', 'ACCOUNTANT', 'CASHIER'];

export const UsersPage: React.FC<{
  lang: Lang;
  merchants: any[];
  stores: any[];
  users: any[];
  onReload: () => void;
}> = ({ lang, merchants, stores, users, onReload }) => {
  const t = TRANSLATIONS[lang];
  const [form, setForm] = useState({
    full_name: '',
    email: '',
    password: '',
    role_code: 'CASHIER',
    merchant_id: '',
    store_id: ''
  });
  const [err, setErr] = useState('');

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr('');
    try {
      await cloudApi.createUser({
        ...form,
        merchant_id: form.merchant_id ? Number(form.merchant_id) : undefined,
        store_id: form.store_id ? Number(form.store_id) : undefined
      });
      setForm({ ...form, full_name: '', email: '', password: '' });
      onReload();
    } catch (ex: any) {
      setErr(ex.message);
    }
  };

  return (
    <>
      <form className="card" onSubmit={handleCreate}>
        <h3 style={{ marginTop: 0 }}>{t.create} — {t.users}</h3>
        <div className="form-grid">
          <input placeholder={t.fullName} value={form.full_name} onChange={(e) => setForm({ ...form, full_name: e.target.value })} required />
          <input type="email" placeholder={t.email} value={form.email} onChange={(e) => setForm({ ...form, email: e.target.value })} required />
          <input type="password" placeholder={t.password} value={form.password} onChange={(e) => setForm({ ...form, password: e.target.value })} minLength={8} required />
          <select value={form.role_code} onChange={(e) => setForm({ ...form, role_code: e.target.value })}>
            {ROLES.map((r) => <option key={r} value={r}>{r}</option>)}
          </select>
          <select value={form.merchant_id} onChange={(e) => setForm({ ...form, merchant_id: e.target.value, store_id: '' })}>
            <option value="">-- Merchant (optional for Platform Admin) --</option>
            {merchants.map((m) => <option key={m.id} value={String(m.id)}>{m.business_name}</option>)}
          </select>
          <select value={form.store_id} onChange={(e) => setForm({ ...form, store_id: e.target.value })}>
            <option value="">-- Store --</option>
            {stores.filter((s) => !form.merchant_id || String(s.merchant_id) === form.merchant_id).map((s) => (
              <option key={s.id} value={String(s.id)}>{s.name}</option>
            ))}
          </select>
        </div>
        <div className="row-actions" style={{ marginTop: 12 }}>
          <button className="btn btn-primary" type="submit">{t.create}</button>
          {err && <span className="badge badge-danger">{err}</span>}
        </div>
      </form>

      <div className="card table-wrap">
        <table>
          <thead>
            <tr>
              <th>{t.fullName}</th>
              <th>{t.email}</th>
              <th>Role</th>
              <th>MFA</th>
              <th>Last Login</th>
              <th>{t.status}</th>
              <th>{t.actions}</th>
            </tr>
          </thead>
          <tbody>
            {users.map((u) => (
              <tr key={u.id}>
                <td><strong>{u.full_name}</strong></td>
                <td>{u.email}</td>
                <td><span className="badge badge-primary">{u.platform_role}</span></td>
                <td>{u.mfa_enabled ? 'ON' : 'OFF'}</td>
                <td>{u.last_login_at || '—'}</td>
                <td><span className={`badge ${u.status === 'ACTIVE' ? 'badge-success' : 'badge-danger'}`}>{u.status}</span></td>
                <td>
                  <button
                    className="btn btn-sm"
                    onClick={async () => {
                      await cloudApi.updateUserStatus(u.id, u.status === 'ACTIVE' ? 'SUSPENDED' : 'ACTIVE');
                      onReload();
                    }}
                  >
                    {u.status === 'ACTIVE' ? t.suspend : t.activate}
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
};

export const DevicesPage: React.FC<{
  lang: Lang;
  devices: any[];
  onReload: () => void;
}> = ({ lang, devices, onReload }) => {
  const t = TRANSLATIONS[lang];
  return (
    <div className="card table-wrap">
      <table>
        <thead>
          <tr>
            <th>Device ID</th>
            <th>Name</th>
            <th>Platform</th>
            <th>{t.merchants}</th>
            <th>{t.stores}</th>
            <th>Sync Status</th>
            <th>Last Sync</th>
            <th>{t.status}</th>
            <th>{t.actions}</th>
          </tr>
        </thead>
        <tbody>
          {devices.map((d) => (
            <tr key={d.id}>
              <td><code>{d.device_hardware_id}</code></td>
              <td>{d.device_name}</td>
              <td>{d.platform}</td>
              <td>{d.merchant_name}</td>
              <td>{d.store_name || '—'}</td>
              <td><span className="badge badge-primary">{d.last_sync_status}</span></td>
              <td>{d.last_sync_at || '—'}</td>
              <td><span className={`badge ${d.status === 'ACTIVE' ? 'badge-success' : 'badge-danger'}`}>{d.status}</span></td>
              <td className="row-actions">
                <button className="btn btn-sm" onClick={async () => { await cloudApi.updateDeviceStatus(d.id, d.status === 'ACTIVE' ? 'SUSPENDED' : 'ACTIVE'); onReload(); }}>
                  {d.status === 'ACTIVE' ? t.suspend : t.activate}
                </button>
                <button className="btn btn-sm btn-danger" onClick={async () => { await cloudApi.updateDeviceStatus(d.id, 'REVOKED'); onReload(); }}>
                  {t.revoke}
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
};
