import React, { useState } from 'react';
import { cloudApi } from '../api/client';
import { formatMoneyCents, Lang, TRANSLATIONS } from '../i18n/translations';

export const SalesPage: React.FC<{ lang: Lang; sales: any[] }> = ({ lang, sales }) => {
  const t = TRANSLATIONS[lang];
  const [query, setQuery] = useState('');
  const [selectedSale, setSelectedSale] = useState<{ sale: any; items: any[] } | null>(null);

  const filtered = sales.filter((s) =>
    !query.trim() ||
    String(s.invoice_number).toLowerCase().includes(query.toLowerCase()) ||
    String(s.customer_name || '').toLowerCase().includes(query.toLowerCase()) ||
    String(s.cashier_name || '').toLowerCase().includes(query.toLowerCase())
  );

  const openDetail = async (id: number) => {
    const res = await cloudApi.saleDetail(id);
    setSelectedSale({ sale: res.sale, items: res.items });
  };

  return (
    <>
      <div className="card">
        <input
          style={{ width: '100%', maxWidth: 360 }}
          placeholder={t.searchPlaceholder}
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
      </div>
      <div className="card table-wrap">
        <table>
          <thead>
            <tr>
              <th>{t.invoice}</th>
              <th>{t.merchants}</th>
              <th>{t.stores}</th>
              <th>{t.customer}</th>
              <th>{t.cashier}</th>
              <th>{t.amount}</th>
              <th>{t.paid}</th>
              <th>{t.status}</th>
              <th>{t.actions}</th>
            </tr>
          </thead>
          <tbody>
            {filtered.map((s) => (
              <tr key={s.id}>
                <td><strong>#{s.invoice_number}</strong></td>
                <td>{s.merchant_name}</td>
                <td>{s.store_name}</td>
                <td>{s.customer_name || 'Walk-in'}</td>
                <td>{s.cashier_name}</td>
                <td>{formatMoneyCents(s.total_amount_cents)}</td>
                <td>{formatMoneyCents(s.paid_amount_cents)}</td>
                <td>
                  <span className={`badge ${s.is_voided ? 'badge-danger' : 'badge-success'}`}>
                    {s.is_voided ? 'VOID' : s.payment_method}
                  </span>
                </td>
                <td>
                  <button className="btn btn-sm" onClick={() => openDetail(s.id)}>{t.details}</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {selectedSale && (
        <div className="modal-backdrop" onClick={() => setSelectedSale(null)}>
          <div className="modal-card" onClick={(e) => e.stopPropagation()}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
              <h3 style={{ margin: 0 }}>{t.invoice} #{selectedSale.sale.invoice_number}</h3>
              <button className="btn btn-sm" onClick={() => setSelectedSale(null)}>X</button>
            </div>
            <p style={{ color: '#475569' }}>
              {t.customer}: {selectedSale.sale.customer_name || '—'} | {t.cashier}: {selectedSale.sale.cashier_name} | {t.amount}: {formatMoneyCents(selectedSale.sale.total_amount_cents)}
            </p>
            <table>
              <thead>
                <tr><th>Product</th><th>Qty</th><th>Unit Price</th><th>Line Total</th></tr>
              </thead>
              <tbody>
                {selectedSale.items.map((it) => (
                  <tr key={it.id}>
                    <td>{it.product_name}</td>
                    <td>{it.quantity}</td>
                    <td>{formatMoneyCents(it.unit_price_cents)}</td>
                    <td>{formatMoneyCents(it.total_line_price_cents)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </>
  );
};

export const PurchasesPage: React.FC<{ lang: Lang; purchases: any[] }> = ({ lang, purchases }) => {
  const t = TRANSLATIONS[lang];
  return (
    <div className="card table-wrap">
      <table>
        <thead>
          <tr>
            <th>{t.invoice}</th>
            <th>{t.merchants}</th>
            <th>{t.stores}</th>
            <th>{t.supplier}</th>
            <th>{t.amount}</th>
            <th>{t.paid}</th>
            <th>{t.status}</th>
          </tr>
        </thead>
        <tbody>
          {purchases.map((p) => (
            <tr key={p.id}>
              <td><strong>{p.invoice_number}</strong></td>
              <td>{p.merchant_name}</td>
              <td>{p.store_name}</td>
              <td>{p.supplier_name}</td>
              <td>{formatMoneyCents(p.total_amount_cents)}</td>
              <td>{formatMoneyCents(p.paid_amount_cents)}</td>
              <td><span className={`badge ${p.is_voided ? 'badge-danger' : 'badge-success'}`}>{p.is_voided ? 'VOID' : 'ACTIVE'}</span></td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
};

export const ProductsPage: React.FC<{ lang: Lang; products: any[] }> = ({ lang, products }) => {
  const t = TRANSLATIONS[lang];
  const [lowOnly, setLowOnly] = useState(false);
  const rows = lowOnly ? products.filter((p) => Number(p.current_stock) <= Number(p.min_stock)) : products;
  return (
    <>
      <div className="card row-actions">
        <label style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 600 }}>
          <input type="checkbox" checked={lowOnly} onChange={(e) => setLowOnly(e.target.checked)} />
          {t.lowStock}
        </label>
      </div>
      <div className="card table-wrap">
        <table>
          <thead>
            <tr>
              <th>Barcode</th>
              <th>Product</th>
              <th>{t.stores}</th>
              <th>Buy</th>
              <th>Sell</th>
              <th>Stock</th>
              <th>Min</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((p) => {
              const isLow = Number(p.current_stock) <= Number(p.min_stock);
              return (
                <tr key={p.id}>
                  <td><code>{p.barcode}</code></td>
                  <td><strong>{p.name}</strong></td>
                  <td>{p.store_name}</td>
                  <td>{formatMoneyCents(p.purchase_price_cents)}</td>
                  <td>{formatMoneyCents(p.sell_price_cents)}</td>
                  <td><span className={`badge ${isLow ? 'badge-danger' : 'badge-success'}`}>{p.current_stock}</span></td>
                  <td>{p.min_stock}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </>
  );
};

export const FinancePage: React.FC<{ lang: Lang; finance: any }> = ({ lang, finance }) => {
  const t = TRANSLATIONS[lang];
  const expenses = finance?.expenses || [];
  const custDebts = finance?.customer_debts || [];
  const supDebts = finance?.supplier_debts || [];

  return (
    <div className="grid-2">
      <div className="card table-wrap">
        <h3 style={{ marginTop: 0 }}>{t.customerDebts}</h3>
        <table>
          <thead><tr><th>{t.customer}</th><th>Phone</th><th>Balance</th></tr></thead>
          <tbody>
            {custDebts.map((c: any) => (
              <tr key={c.id}>
                <td>{c.name}</td>
                <td>{c.phone}</td>
                <td><strong>{formatMoneyCents(c.balance_cents)}</strong></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="card table-wrap">
        <h3 style={{ marginTop: 0 }}>{t.supplierDebts}</h3>
        <table>
          <thead><tr><th>{t.supplier}</th><th>Phone</th><th>Debt</th></tr></thead>
          <tbody>
            {supDebts.map((s: any) => (
              <tr key={s.id}>
                <td>{s.name}</td>
                <td>{s.phone}</td>
                <td><strong>{formatMoneyCents(s.debt_balance_cents)}</strong></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="card table-wrap" style={{ gridColumn: '1 / -1' }}>
        <h3 style={{ marginTop: 0 }}>{t.totalExpenses}</h3>
        <table>
          <thead><tr><th>Title</th><th>Category</th><th>{t.amount}</th></tr></thead>
          <tbody>
            {expenses.map((e: any) => (
              <tr key={e.id}>
                <td>{e.title}</td>
                <td>{e.category}</td>
                <td><strong>{formatMoneyCents(e.amount_cents)}</strong></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
};
