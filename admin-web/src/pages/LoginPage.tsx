import React, { useEffect, useState } from 'react';
import { AuthUser, cloudApi, getApiBaseUrl, setApiBaseUrl } from '../api/client';
import { Lang, TRANSLATIONS } from '../i18n/translations';

export const LoginPage: React.FC<{
  lang: Lang;
  onChangeLang: (l: Lang) => void;
  onAuthenticated: (user: AuthUser) => void;
}> = ({ lang, onChangeLang, onAuthenticated }) => {
  const t = TRANSLATIONS[lang];
  const [serverUrl, setServerUrl] = useState(getApiBaseUrl());
  const [needsBootstrap, setNeedsBootstrap] = useState(false);
  const [fullName, setFullName] = useState('');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [mfaCode, setMfaCode] = useState('');
  const [mfaRequired, setMfaRequired] = useState(false);
  const [error, setError] = useState('');
  const [info, setInfo] = useState('');
  const [loading, setLoading] = useState(false);

  const checkBootstrap = async (url: string) => {
    setApiBaseUrl(url);
    try {
      const res = await cloudApi.bootstrapStatus();
      setNeedsBootstrap(Boolean(res.needs_bootstrap));
    } catch {
      // Ignore until user submits
    }
  };

  useEffect(() => {
    checkBootstrap(serverUrl);
  }, []);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    setInfo('');
    setLoading(true);
    setApiBaseUrl(serverUrl);
    try {
      if (needsBootstrap) {
        await cloudApi.bootstrapOwner({ full_name: fullName, email, password });
        setNeedsBootstrap(false);
        setInfo('Platform Owner created. Sign in now.');
      } else {
        const res = await cloudApi.login({
          email,
          password,
          mfa_code: mfaCode.trim() || undefined
        });
        onAuthenticated(res.user);
      }
    } catch (err: any) {
      if (err?.mfaRequired) setMfaRequired(true);
      setError(err?.message || 'Authentication failed');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="login-shell">
      <form className="login-card" onSubmit={handleSubmit}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 18 }}>
          <h2 style={{ margin: 0, fontSize: '1.25rem' }}>{needsBootstrap ? t.bootstrapTitle : t.loginTitle}</h2>
          <select value={lang} onChange={(e) => onChangeLang(e.target.value as Lang)}>
            <option value="ar">العربية</option>
            <option value="fr">FR</option>
            <option value="en">EN</option>
          </select>
        </div>

        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
            {t.serverUrl}
            <input
              value={serverUrl}
              onChange={(e) => setServerUrl(e.target.value)}
              onBlur={() => checkBootstrap(serverUrl)}
              placeholder="https://api.your-domain.com"
              required
            />
          </label>

          {needsBootstrap && (
            <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
              {t.fullName}
              <input value={fullName} onChange={(e) => setFullName(e.target.value)} required />
            </label>
          )}

          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
            {t.email}
            <input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required />
          </label>

          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
            {t.password}
            <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} minLength={8} required />
          </label>

          {mfaRequired && !needsBootstrap && (
            <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: '0.84rem', fontWeight: 600 }}>
              {t.mfaCode}
              <input value={mfaCode} onChange={(e) => setMfaCode(e.target.value)} maxLength={6} required />
            </label>
          )}

          {info && <div className="badge badge-success" style={{ padding: 10, borderRadius: 10 }}>{info}</div>}
          {error && <div className="badge badge-danger" style={{ padding: 10, borderRadius: 10 }}>{error}</div>}

          <button className="btn btn-primary" type="submit" disabled={loading} style={{ padding: '12px 16px', marginTop: 6 }}>
            {loading ? '...' : needsBootstrap ? t.createOwner : t.signIn}
          </button>
        </div>
      </form>
    </div>
  );
};
