import React, { useState } from 'react';
import { cloudApi } from '../api/client';
import { Lang, TRANSLATIONS } from '../i18n/translations';

export const MerchantsPage: React.FC<{
  lang: Lang;
  merchants: any[];
  onReload: () => void;
}> = ({ lang, merchants, onReload }) => {
  const t = TRANSLATIONS[lang];
  const [form, setForm] = useState({
    business_name: '',
    owner_name: '',
    owner_email: '',
    owner_password: '',
    phone: '',
    plan_code: 'PRO',
    max_stores: 3,
    max_devices: 5,
    max_employees: 15
  });
  const [msg, setMsg] = useState('');
  const [err, setErr] = useState('');

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setMsg('');
    setErr('');
    try {
      await cloudApi.createMerchant(form);
      setMsg('Merchant created');
      setForm({ ...form, business_name: '', owner_name: '', owner_email: '', owner_password: '', phone: '' });
      onReload();
    } catch (ex: any) {
      setErr(ex.message);
    }
  };

  const toggleStatus = async (id: number, current: string) => {
    const next = current === 'ACTIVE' ? 'SUSPENDED' : 'ACTIVE';
    await cloudApi.updateMerchantStatus(id, next);
    onReload();
  };

  return (
    <>
      <form className="card" onSubmit={handleCreate}>
        <h3 style={{ marginTop: 0 }}>{t.create} — {t.merchants}</h3>
        <div className="form-grid">
          <input placeholder="Business Name / اسم التاجر" value={form.business_name} onChange={(e) => setForm({ ...form, business_name: e.target.value })} required />
          <input placeholder="Owner Name / اسم المالك" value={form.owner_name} onChange={(e) => setForm({ ...form, owner_name: e.target.value })} required />
          <input type="email" placeholder="Owner Email" value={form.owner_email} onChange={(e) => setForm({ ...form, owner_email: e.target.value })} required />
          <input type="password" placeholder="Owner Password (min 8)" value={form.owner_password} onChange={(e) => setForm({ ...form, owner_password: e.target.value })} required />
          <input placeholder="Phone" value={form.phone} onChange={(e) => setForm({ ...form, phone: e.target.value })} />
          <select value={form.plan_code} onChange={(e) => setForm({ ...form, plan_code: e.target.value })}>
            <option value="STARTER">STARTER</option>
            <option value="PRO">PRO</option>
            <option value="ENTERPRISE">ENTERPRISE</option>
          </select>
          <input type="number" min={1} placeholder="Max Stores" value={form.max_stores} onChange={(e) => setForm({ ...form, max_stores: Number(e.target.value) })} />
          <input type="number" min={1} placeholder="Max Devices" value={form.max_devices} onChange={(e) => setForm({ ...form, max_devices: Number(e.target.value) })} />
        </div>
        <div className="row-actions" style={{ marginTop: 12 }}>
          <button className="btn btn-primary" type="submit">{t.create}</button>
          {msg && <span className="badge badge-success">{msg}</span>}
          {err && <span className="badge badge-danger">{err}</span>}
        </div>
      </form>

      <div className="card table-wrap">
        <table>
          <thead>
            <tr>
              <th>Code</th>
              <th>{t.merchants}</th>
              <th>{t.email}</th>
              <th>Plan</th>
              <th>Stores</th>
              <th>Devices</th>
              <th>{t.status}</th>
              <th>{t.actions}</th>
            </tr>
          </thead>
          <tbody>
            {merchants.map((m) => (
              <tr key={m.id}>
                <td><strong>{m.code}</strong></td>
                <td>{m.business_name}</td>
                <td>{m.owner_email}</td>
                <td>{m.plan_code || 'PRO'}</td>
                <td>{m.stores_count ?? 0} / {m.max_stores ?? '-'}</td>
                <td>{m.devices_count ?? 0} / {m.max_devices ?? '-'}</td>
                <td>
                  <span className={`badge ${m.status === 'ACTIVE' ? 'badge-success' : 'badge-danger'}`}>{m.status}</span>
                </td>
                <td>
                  <button className="btn btn-sm" onClick={() => toggleStatus(m.id, m.status)}>
                    {m.status === 'ACTIVE' ? t.suspend : t.activate}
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

export const StoresPage: React.FC<{
  lang: Lang;
  merchants: any[];
  stores: any[];
  onReload: () => void;
}> = ({ lang, merchants, stores, onReload }) => {
  const t = TRANSLATIONS[lang];
  const [form, setForm] = useState({ merchant_id: '', name: '', phone: '', address: '', currency: 'MAD' });
  const [err, setErr] = useState('');

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr('');
    try {
      await cloudApi.createStore({ ...form, merchant_id: Number(form.merchant_id) });
      setForm({ merchant_id: form.merchant_id, name: '', phone: '', address: '', currency: 'MAD' });
      onReload();
    } catch (ex: any) {
      setErr(ex.message);
    }
  };

  return (
    <>
      <form className="card" onSubmit={handleCreate}>
        <h3 style={{ marginTop: 0 }}>{t.create} — {t.stores}</h3>
        <div className="form-grid">
          <select value={form.merchant_id} onChange={(e) => setForm({ ...form, merchant_id: e.target.value })} required>
            <option value="">-- Select Merchant --</option>
            {merchants.map((m) => <option key={m.id} value={String(m.id)}>{m.business_name} ({m.code})</option>)}
          </select>
          <input placeholder="Store Name / اسم المحل" value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} required />
          <input placeholder="Phone" value={form.phone} onChange={(e) => setForm({ ...form, phone: e.target.value })} />
          <input placeholder="Address" value={form.address} onChange={(e) => setForm({ ...form, address: e.target.value })} />
          <input placeholder="Currency" value={form.currency} onChange={(e) => setForm({ ...form, currency: e.target.value })} />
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
              <th>Code</th>
              <th>{t.stores}</th>
              <th>{t.merchants}</th>
              <th>Currency</th>
              <th>Last Sync</th>
              <th>{t.status}</th>
            </tr>
          </thead>
          <tbody>
            {stores.map((s) => (
              <tr key={s.id}>
                <td><strong>{s.code}</strong></td>
                <td>{s.name}</td>
                <td>{s.merchant_name}</td>
                <td>{s.currency}</td>
                <td>{s.last_sync_at || '—'}</td>
                <td><span className={`badge ${s.status === 'ACTIVE' ? 'badge-success' : 'badge-warning'}`}>{s.status}</span></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
};
