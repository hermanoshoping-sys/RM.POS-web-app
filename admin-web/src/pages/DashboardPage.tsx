import React from 'react';
import { BarChartCard } from '../components/Charts';
import { formatMoneyCents, Lang, TRANSLATIONS } from '../i18n/translations';

export const DashboardPage: React.FC<{
  lang: Lang;
  data: any;
  loading: boolean;
}> = ({ lang, data, loading }) => {
  const t = TRANSLATIONS[lang];
  if (loading && !data) {
    return <div className="card">Loading...</div>;
  }

  const kpis = data?.kpis || {};
  const daily = (data?.charts?.daily_sales || []).map((r: any) => ({
    label: String(r.day || ''),
    value: Number(r.total_cents || 0) / 100
  }));
  const monthly = (data?.charts?.monthly_sales || []).map((r: any) => ({
    label: String(r.month || ''),
    value: Number(r.total_cents || 0) / 100
  }));
  const merchantsComp = (data?.merchant_comparison || []).map((r: any) => ({
    label: `${r.business_name} (${r.code})`,
    value: Number(r.sales_cents || 0) / 100
  }));

  return (
    <>
      <div className="kpi-grid">
        <div className="card">
          <div className="kpi-label">{t.todaySales}</div>
          <div className="kpi-value" style={{ color: '#1d4ed8' }}>{formatMoneyCents(kpis.today_sales_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.totalSales}</div>
          <div className="kpi-value" style={{ color: '#15803d' }}>{formatMoneyCents(kpis.total_sales_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.totalPurchases}</div>
          <div className="kpi-value">{formatMoneyCents(kpis.total_purchases_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.totalExpenses}</div>
          <div className="kpi-value" style={{ color: '#b45309' }}>{formatMoneyCents(kpis.total_expenses_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.customerDebts}</div>
          <div className="kpi-value" style={{ color: '#b91c1c' }}>{formatMoneyCents(kpis.customer_debts_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.supplierDebts}</div>
          <div className="kpi-value">{formatMoneyCents(kpis.supplier_debts_cents)}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.activeMerchants} / {t.activeStores}</div>
          <div className="kpi-value">{kpis.active_merchants ?? 0} / {kpis.active_stores ?? 0}</div>
        </div>
        <div className="card">
          <div className="kpi-label">{t.lowStock}</div>
          <div className="kpi-value" style={{ color: Number(kpis.low_stock_products || 0) > 0 ? '#b91c1c' : '#15803d' }}>
            {kpis.low_stock_products ?? 0}
          </div>
        </div>
      </div>

      <div className="grid-2">
        <BarChartCard title={`${t.sales} (14d)`} data={daily} accent="#1d4ed8" valueFormatter={(v) => `${v.toFixed(2)} MAD`} />
        <BarChartCard title={`${t.sales} (12m)`} data={monthly} accent="#0f766e" valueFormatter={(v) => `${v.toFixed(2)} MAD`} />
      </div>

      <BarChartCard title={t.merchants} data={merchantsComp} accent="#7c3aed" valueFormatter={(v) => `${v.toFixed(2)} MAD`} />
    </>
  );
};
