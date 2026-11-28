import React from 'react';
import { AuthUser } from '../api/client';
import { Lang, TRANSLATIONS } from '../i18n/translations';

export type AdminSection =
  | 'dashboard'
  | 'merchants'
  | 'stores'
  | 'users'
  | 'sales'
  | 'purchases'
  | 'products'
  | 'finance'
  | 'reports'
  | 'devices'
  | 'licenses'
  | 'audit'
  | 'notifications'
  | 'settings';

const NAV_ITEMS: AdminSection[] = [
  'dashboard',
  'merchants',
  'stores',
  'users',
  'sales',
  'purchases',
  'products',
  'finance',
  'reports',
  'devices',
  'licenses',
  'audit',
  'notifications',
  'settings'
];

export const AdminLayout: React.FC<{
  lang: Lang;
  onChangeLang: (l: Lang) => void;
  section: AdminSection;
  onSelectSection: (s: AdminSection) => void;
  user: AuthUser;
  merchants: any[];
  stores: any[];
  selectedMerchantId: string;
  selectedStoreId: string;
  onMerchantChange: (id: string) => void;
  onStoreChange: (id: string) => void;
  unreadNotifications: number;
  onRefresh: () => void;
  onLogout: () => void;
  children: React.ReactNode;
}> = ({
  lang,
  onChangeLang,
  section,
  onSelectSection,
  user,
  merchants,
  stores,
  selectedMerchantId,
  selectedStoreId,
  onMerchantChange,
  onStoreChange,
  unreadNotifications,
  onRefresh,
  onLogout,
  children
}) => {
  const t = TRANSLATIONS[lang];
  const visibleStores = selectedMerchantId
    ? stores.filter((s) => String(s.merchant_id) === selectedMerchantId)
    : stores;

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="sidebar-brand">
          <span>RM.POS Cloud</span>
          <span className="badge badge-primary">{user.platform_role}</span>
        </div>
        <nav className="nav-list">
          {NAV_ITEMS.map((item) => (
            <button
              key={item}
              className={`nav-item ${section === item ? 'active' : ''}`}
              onClick={() => onSelectSection(item)}
            >
              <span>{t[item]}</span>
              {item === 'notifications' && unreadNotifications > 0 && (
                <span className="badge badge-danger">{unreadNotifications}</span>
              )}
            </button>
          ))}
        </nav>
        <div style={{ marginTop: 14, paddingTop: 12, borderTop: '1px solid rgba(255,255,255,0.1)' }}>
          <div style={{ fontSize: '0.8rem', color: '#94a3b8', marginBottom: 8 }}>{user.full_name} ({user.email})</div>
          <button className="btn btn-danger" style={{ width: '100%' }} onClick={onLogout}>
            {t.logout}
          </button>
        </div>
      </aside>

      <div className="main-area">
        <header className="topbar">
          <div style={{ fontWeight: 800, fontSize: '1.1rem' }}>{t[section]}</div>
          <div className="row-actions">
            <select value={selectedMerchantId} onChange={(e) => { onMerchantChange(e.target.value); onStoreChange(''); }}>
              <option value="">{t.allMerchants}</option>
              {merchants.map((m) => (
                <option key={m.id} value={String(m.id)}>{m.business_name} ({m.code})</option>
              ))}
            </select>
            <select value={selectedStoreId} onChange={(e) => onStoreChange(e.target.value)}>
              <option value="">{t.allStores}</option>
              {visibleStores.map((s) => (
                <option key={s.id} value={String(s.id)}>{s.name} ({s.code})</option>
              ))}
            </select>
            <select value={lang} onChange={(e) => onChangeLang(e.target.value as Lang)}>
              <option value="ar">العربية (RTL)</option>
              <option value="fr">Français</option>
              <option value="en">English</option>
            </select>
            <button className="btn btn-primary" onClick={onRefresh}>{t.refresh}</button>
          </div>
        </header>
        <main className="content">{children}</main>
      </div>
    </div>
  );
};
