import React, { useState } from 'react';
import { cloudApi, exportRowsToCsv } from '../api/client';
import { formatMoneyCents, Lang, TRANSLATIONS } from '../i18n/translations';

export const ReportsPage: React.FC<{
  lang: Lang;
  sales: any[];
  purchases: any[];
  products: any[];
}> = ({ lang, sales, purchases, products }) => {
  const t = TRANSLATIONS[lang];

  const exportSales = () => {
    exportRowsToCsv(
      `rmpos_sales_report_${Date.now()}.csv`,
      ['Invoice', 'Merchant', 'Store', 'Customer', 'Cashier', 'Total (MAD)', 'Paid (MAD)', 'Method', 'Voided'],
      sales.map((s) => [
        s.invoice_number,
        s.merchant_name,
        s.store_name,
        s.customer_name,
        s.cashier_name,
        (Number(s.total_amount_cents || 0) / 100).toFixed(2),
        (Number(s.paid_amount_cents || 0) / 100).toFixed(2),
        s.payment_method,
        s.is_voided ? 'YES' : 'NO'
      ])
    );
  };

  const exportInventory = () => {
    exportRowsToCsv(
      `rmpos_inventory_report_${Date.now()}.csv`,
      ['Barcode', 'Name', 'Store', 'Buy (MAD)', 'Sell (MAD)', 'Stock', 'Min Stock'],
      products.map((p) => [
        p.barcode,
        p.name,
        p.store_name,
        (Number(p.purchase_price_cents || 0) / 100).toFixed(2),
        (Number(p.sell_price_cents || 0) / 100).toFixed(2),
        p.current_stock,
        p.min_stock
      ])
    );
  };

  const totalSales = sales.filter((s) => !s.is_voided).reduce((a, b) => a + Number(b.total_amount_cents || 0), 0);
  const totalPurchases = purchases.filter((p) => !p.is_voided).reduce((a, b) => a + Number(b.total_amount_cents || 0), 0);

  return (
    <div className="card">
      <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 10 }}>
        <h3 style={{ margin: 0 }}>{t.reports}</h3>
        <div className="row-actions no-print">
          <button className="btn btn-primary" onClick={exportSales}>{t.exportCsv} ({t.sales})</button>
          <button className="btn" onClick={exportInventory}>{t.exportCsv} ({t.products})</button>
          <button className="btn" onClick={() => window.print()}>{t.printPdf}</button>
        </div>
      </div>
      <div className="kpi-grid" style={{ marginTop: 16 }}>
        <div className="card"><div className="kpi-label">{t.totalSales}</div><div className="kpi-value">{formatMoneyCents(totalSales)}</div></div>
        <div className="card"><div className="kpi-label">{t.totalPurchases}</div><div className="kpi-value">{formatMoneyCents(totalPurchases)}</div></div>
        <div className="card"><div className="kpi-label">{t.products}</div><div className="kpi-value">{products.length}</div></div>
      </div>
    </div>
  );
};

export const LicensesPage: React.FC<{
  lang: Lang;
  merchants: any[];
  subscriptions: any[];
  onReload: () => void;
}> = ({ lang, merchants, subscriptions, onReload }) => {
  const t = TRANSLATIONS[lang];
  const [issueForm, setIssueForm] = useState({
    merchant_id: '',
    device_hardware_id: '',
    plan_code: 'PRO',
    duration_days: 365,
    grace_days: 30
  });
  const [issuedToken, setIssuedToken] = useState('');
  const [err, setErr] = useState('');

  const handleIssue = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr('');
    setIssuedToken('');
    try {
      const res = await cloudApi.issueLicenseToken({
        ...issueForm,
        merchant_id: Number(issueForm.merchant_id)
      });
      setIssuedToken(res.signed_token);
    } catch (ex: any) {
      setErr(ex.message);
    }
  };

  return (
    <>
      <form className="card" onSubmit={handleIssue}>
        <h3 style={{ marginTop: 0 }}>{t.issueLicense}</h3>
        <div className="form-grid">
          <select value={issueForm.merchant_id} onChange={(e) => setIssueForm({ ...issueForm, merchant_id: e.target.value })} required>
            <option value="">-- Merchant --</option>
            {merchants.map((m) => <option key={m.id} value={String(m.id)}>{m.business_name} ({m.code})</option>)}
          </select>
          <input placeholder="16-char Hex Device ID" value={issueForm.device_hardware_id} onChange={(e) => setIssueForm({ ...issueForm, device_hardware_id: e.target.value })} required />
          <select value={issueForm.plan_code} onChange={(e) => setIssueForm({ ...issueForm, plan_code: e.target.value })}>
            <option value="STARTER">STARTER</option>
            <option value="PRO">PRO</option>
            <option value="ENTERPRISE">ENTERPRISE</option>
          </select>
          <input type="number" min={1} placeholder="Duration Days" value={issueForm.duration_days} onChange={(e) => setIssueForm({ ...issueForm, duration_days: Number(e.target.value) })} />
          <input type="number" min={1} placeholder="Offline Grace Days" value={issueForm.grace_days} onChange={(e) => setIssueForm({ ...issueForm, grace_days: Number(e.target.value) })} />
        </div>
        <div className="row-actions" style={{ marginTop: 12 }}>
          <button className="btn btn-primary" type="submit">{t.issueLicense}</button>
          {err && <span className="badge badge-danger">{err}</span>}
        </div>
        {issuedToken && (
          <div style={{ marginTop: 12 }}>
            <div style={{ fontSize: '0.82rem', fontWeight: 700, marginBottom: 4 }}>Signed ECDSA P-256 Token (k2026-v2):</div>
            <textarea readOnly rows={3} style={{ width: '100%', fontFamily: 'monospace' }} value={issuedToken} />
          </div>
        )}
      </form>

      <div className="card table-wrap">
        <table>
          <thead>
            <tr>
              <th>{t.merchants}</th>
              <th>Plan</th>
              <th>Stores Limit</th>
              <th>Devices Limit</th>
              <th>Expires At</th>
              <th>{t.status}</th>
              <th>{t.actions}</th>
            </tr>
          </thead>
          <tbody>
            {subscriptions.map((sub) => (
              <tr key={sub.id}>
                <td><strong>{sub.merchant_name}</strong></td>
                <td>{sub.plan_code}</td>
                <td>{sub.max_stores}</td>
                <td>{sub.max_devices}</td>
                <td>{sub.expires_at}</td>
                <td><span className={`badge ${sub.status === 'ACTIVE' ? 'badge-success' : 'badge-warning'}`}>{sub.status}</span></td>
                <td>
                  <button
                    className="btn btn-sm btn-primary"
                    onClick={async () => {
                      await cloudApi.updateSubscription(sub.id, { extend_days: 365, status: 'ACTIVE' });
                      onReload();
                    }}
                  >
                    +365d {t.renewPlan}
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

export const AuditLogsPage: React.FC<{ lang: Lang; logs: any[] }> = ({ logs }) => (
  <div className="card table-wrap">
    <table>
      <thead>
        <tr><th>Time</th><th>Action</th><th>Entity</th><th>Actor</th><th>Details</th><th>Critical</th></tr>
      </thead>
      <tbody>
        {logs.map((l) => (
          <tr key={l.id}>
            <td>{l.created_at}</td>
            <td><strong>{l.action_type}</strong></td>
            <td>{l.entity_type} {l.entity_id}</td>
            <td>{l.actor_email || 'SYSTEM'} ({l.actor_role})</td>
            <td>{l.details}</td>
            <td>{l.is_critical ? <span className="badge badge-danger">CRITICAL</span> : '—'}</td>
          </tr>
        ))}
      </tbody>
    </table>
  </div>
);

export const NotificationsPage: React.FC<{ lang: Lang; notifications: any[] }> = ({ notifications }) => (
  <div className="card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
    {notifications.length === 0 ? <div>—</div> : notifications.map((n) => (
      <div key={n.id} style={{ border: '1px solid #e2e8f0', borderRadius: 12, padding: 12 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <strong>{n.title}</strong>
          <span className={`badge ${n.severity === 'CRITICAL' ? 'badge-danger' : n.severity === 'WARNING' ? 'badge-warning' : 'badge-primary'}`}>
            {n.category} • {n.severity}
          </span>
        </div>
        <div style={{ color: '#475569', fontSize: '0.88rem', marginTop: 4 }}>{n.body}</div>
        <div style={{ color: '#94a3b8', fontSize: '0.76rem', marginTop: 4 }}>{n.created_at}</div>
      </div>
    ))}
  </div>
);

export const PlatformSettingsPage: React.FC<{
  lang: Lang;
  settings: Record<string, string>;
  onReload: () => void;
}> = ({ lang, settings, onReload }) => {
  const t = TRANSLATIONS[lang];
  const [draft, setDraft] = useState<Record<string, string>>(settings);
  const [savedMsg, setSavedMsg] = useState('');
  const [mfaSecret, setMfaSecret] = useState<{ secret: string; uri: string } | null>(null);

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    await cloudApi.updateSettings(draft);
    setSavedMsg('Saved');
    onReload();
  };

  return (
    <div className="grid-2">
      <form className="card" onSubmit={handleSave}>
        <h3 style={{ marginTop: 0 }}>{t.settings}</h3>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {Object.keys(draft).map((k) => (
            <label key={k} style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
              {k}
              <input value={draft[k] || ''} onChange={(e) => setDraft({ ...draft, [k]: e.target.value })} />
            </label>
          ))}
        </div>
        <div className="row-actions" style={{ marginTop: 14 }}>
          <button className="btn btn-primary" type="submit">{t.save}</button>
          {savedMsg && <span className="badge badge-success">{savedMsg}</span>}
        </div>
      </form>

      <div className="card">
        <h3 style={{ marginTop: 0 }}>TOTP MFA Security (Platform Owner)</h3>
        <p style={{ color: '#475569', fontSize: '0.88rem' }}>
          Enable RFC 6238 Authenticator MFA on your Platform Owner account for Google Authenticator / Authy.
        </p>
        <button
          className="btn btn-primary"
          onClick={async () => {
            const res = await cloudApi.setupMfa();
            setMfaSecret({ secret: res.secret, uri: res.otpauth_uri });
          }}
        >
          Generate TOTP MFA Secret
        </button>
        {mfaSecret && (
          <div style={{ marginTop: 12, fontSize: '0.84rem' }}>
            <div><strong>Secret:</strong> <code>{mfaSecret.secret}</code></div>
            <div style={{ wordBreak: 'break-all', marginTop: 6 }}><strong>URI:</strong> <code>{mfaSecret.uri}</code></div>
          </div>
        )}
      </div>
    </div>
  );
};
