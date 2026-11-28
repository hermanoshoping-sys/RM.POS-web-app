import React, { useCallback, useEffect, useState } from 'react';
import { AuthUser, cloudApi } from './api/client';
import { AdminLayout, AdminSection } from './components/Layout';
import { Lang } from './i18n/translations';
import { FinancePage, ProductsPage, PurchasesPage, SalesPage } from './pages/CommercePages';
import { DashboardPage } from './pages/DashboardPage';
import { LoginPage } from './pages/LoginPage';
import { MerchantsPage, StoresPage } from './pages/MerchantsAndStoresPages';
import {
  AuditLogsPage,
  LicensesPage,
  NotificationsPage,
  PlatformSettingsPage,
  ReportsPage
} from './pages/ReportsLicensesSystemPages';
import { DevicesPage, UsersPage } from './pages/UsersAndDevicesPages';

export const App: React.FC = () => {
  const [lang, setLang] = useState<Lang>('ar');
  const [user, setUser] = useState<AuthUser | null>(null);
  const [section, setSection] = useState<AdminSection>('dashboard');
  const [selectedMerchantId, setSelectedMerchantId] = useState('');
  const [selectedStoreId, setSelectedStoreId] = useState('');
  const [loading, setLoading] = useState(false);

  const [dashboard, setDashboard] = useState<any>(null);
  const [merchants, setMerchants] = useState<any[]>([]);
  const [stores, setStores] = useState<any[]>([]);
  const [users, setUsers] = useState<any[]>([]);
  const [devices, setDevices] = useState<any[]>([]);
  const [sales, setSales] = useState<any[]>([]);
  const [purchases, setPurchases] = useState<any[]>([]);
  const [products, setProducts] = useState<any[]>([]);
  const [finance, setFinance] = useState<any>(null);
  const [subscriptions, setSubscriptions] = useState<any[]>([]);
  const [auditLogs, setAuditLogs] = useState<any[]>([]);
  const [notifications, setNotifications] = useState<any[]>([]);
  const [settings, setSettings] = useState<Record<string, string>>({});

  useEffect(() => {
    document.documentElement.lang = lang;
    document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr';
  }, [lang]);

  const loadData = useCallback(async () => {
    if (!user) return;
    setLoading(true);
    const scope = { merchant_id: selectedMerchantId || undefined, store_id: selectedStoreId || undefined };
    try {
      const [mRes, sRes, nRes] = await Promise.all([
        cloudApi.listMerchants().catch(() => ({ items: [] })),
        cloudApi.listStores(selectedMerchantId || undefined).catch(() => ({ items: [] })),
        cloudApi.notifications(scope).catch(() => ({ items: [] }))
      ]);
      setMerchants(mRes.items || []);
      setStores(sRes.items || []);
      setNotifications(nRes.items || []);

      if (section === 'dashboard') {
        setDashboard(await cloudApi.dashboard(selectedMerchantId || undefined, selectedStoreId || undefined));
      } else if (section === 'users') {
        setUsers((await cloudApi.listUsers(selectedMerchantId || undefined)).items || []);
      } else if (section === 'devices') {
        setDevices((await cloudApi.listDevices(selectedMerchantId || undefined)).items || []);
      } else if (section === 'sales') {
        setSales((await cloudApi.listSales(scope)).items || []);
      } else if (section === 'purchases') {
        setPurchases((await cloudApi.listPurchases(scope)).items || []);
      } else if (section === 'products') {
        setProducts((await cloudApi.listProducts(scope)).items || []);
      } else if (section === 'finance') {
        setFinance(await cloudApi.financeOverview(scope));
      } else if (section === 'reports') {
        const [sl, pu, pr] = await Promise.all([
          cloudApi.listSales(scope),
          cloudApi.listPurchases(scope),
          cloudApi.listProducts(scope)
        ]);
        setSales(sl.items || []);
        setPurchases(pu.items || []);
        setProducts(pr.items || []);
      } else if (section === 'licenses') {
        setSubscriptions((await cloudApi.listSubscriptions()).items || []);
      } else if (section === 'audit') {
        setAuditLogs((await cloudApi.auditLogs(scope)).items || []);
      } else if (section === 'settings') {
        setSettings((await cloudApi.getSettings()).settings || {});
      }
    } finally {
      setLoading(false);
    }
  }, [user, section, selectedMerchantId, selectedStoreId]);

  useEffect(() => {
    loadData();
  }, [loadData]);

  if (!user) {
    return <LoginPage lang={lang} onChangeLang={setLang} onAuthenticated={setUser} />;
  }

  const unreadCount = notifications.filter((n) => !n.is_read).length;

  return (
    <AdminLayout
      lang={lang}
      onChangeLang={setLang}
      section={section}
      onSelectSection={setSection}
      user={user}
      merchants={merchants}
      stores={stores}
      selectedMerchantId={selectedMerchantId}
      selectedStoreId={selectedStoreId}
      onMerchantChange={setSelectedMerchantId}
      onStoreChange={setSelectedStoreId}
      unreadNotifications={unreadCount}
      onRefresh={loadData}
      onLogout={async () => {
        await cloudApi.logout();
        setUser(null);
      }}
    >
      {section === 'dashboard' && <DashboardPage lang={lang} data={dashboard} loading={loading} />}
      {section === 'merchants' && <MerchantsPage lang={lang} merchants={merchants} onReload={loadData} />}
      {section === 'stores' && <StoresPage lang={lang} merchants={merchants} stores={stores} onReload={loadData} />}
      {section === 'users' && <UsersPage lang={lang} merchants={merchants} stores={stores} users={users} onReload={loadData} />}
      {section === 'devices' && <DevicesPage lang={lang} devices={devices} onReload={loadData} />}
      {section === 'sales' && <SalesPage lang={lang} sales={sales} />}
      {section === 'purchases' && <PurchasesPage lang={lang} purchases={purchases} />}
      {section === 'products' && <ProductsPage lang={lang} products={products} />}
      {section === 'finance' && <FinancePage lang={lang} finance={finance} />}
      {section === 'reports' && <ReportsPage lang={lang} sales={sales} purchases={purchases} products={products} />}
      {section === 'licenses' && <LicensesPage lang={lang} merchants={merchants} subscriptions={subscriptions} onReload={loadData} />}
      {section === 'audit' && <AuditLogsPage lang={lang} logs={auditLogs} />}
      {section === 'notifications' && <NotificationsPage lang={lang} notifications={notifications} />}
      {section === 'settings' && <PlatformSettingsPage lang={lang} settings={settings} onReload={loadData} />}
    </AdminLayout>
  );
};
