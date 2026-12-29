import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import client from '../api/client';
import PageHeader from './core/PageHeader';
import { isAdmin, errorText, when } from '../lib/format';

// Zerodha connection for market data: browser login, or the 08:30 auto-login with stored credentials.
export default function Zerodha() {
  const admin = isAdmin();
  const qc = useQueryClient();
  const [params] = useSearchParams();
  const [form, setForm] = useState({ clientId: '', password: '', totpSecret: '', enabled: true });
  const [msg, setMsg] = useState(null);
  const status = useQuery({ queryKey: ['zerodha'], queryFn: () => client.get('/zerodha/status').then((r) => r.data), enabled: admin });
  const s = status.data || {};
  const refresh = () => {
    qc.invalidateQueries({ queryKey: ['zerodha'] });
    window.dispatchEvent(new Event('zerodha-status-changed'));
  };

  useEffect(() => {
    if (params.get('zerodha') === 'connected') refresh();
  }, [params]);

  const login = useMutation({
    mutationFn: () => client.get('/zerodha/login-url').then((r) => r.data.url),
    onSuccess: (url) => { window.location.href = url; },
    onError: (e) => setMsg(errorText(e)),
  });
  const save = useMutation({
    mutationFn: () => client.put('/zerodha/auto-login', form),
    onSuccess: () => { setMsg('Saved.'); setForm({ ...form, password: '', totpSecret: '' }); refresh(); },
    onError: (e) => setMsg(errorText(e)),
  });
  const run = useMutation({
    mutationFn: () => client.post('/zerodha/auto-login/run').then((r) => r.data),
    onSuccess: (d) => { setMsg(`Auto-login: ${d.result}`); refresh(); },
    onError: (e) => setMsg(errorText(e)),
  });

  if (!admin) {
    return (
      <div>
        <PageHeader title="Zerodha" subtitle="Market data connection." />
        <p className="text-sm text-slate-500">Only an admin can manage the Zerodha connection.</p>
      </div>
    );
  }

  const callback = params.get('zerodha');
  const input = 'input-crystal w-full px-3 py-2 rounded-lg border border-slate-200 text-sm';
  return (
    <div>
      <PageHeader title="Zerodha" subtitle="Market data for live paper trading and backtests. Kite tokens expire every morning." />

      {callback && (
        <div className={`rounded-xl px-4 py-3 mb-4 text-sm border ${callback === 'connected' ? 'bg-emerald-50 border-emerald-200 text-emerald-800' : 'bg-rose-50 border-rose-200 text-rose-800'}`}>
          {callback === 'connected' ? 'Zerodha connected.' : `Zerodha login failed: ${params.get('message') || 'unknown error'}`}
        </div>
      )}

      <div className="card-crystal p-5 mb-5">
        <h3 className="font-bold text-slate-800">Connection</h3>
        <div className="text-sm mt-2 space-y-1">
          <div>Status: <b className={s.connected ? 'text-emerald-700' : 'text-rose-700'}>{s.connected ? 'Connected' : 'Not connected'}</b>{s.clientId ? ` · ${s.clientId}` : ''}</div>
          {s.tokenExpiry && <div>Token valid until {when(s.tokenExpiry)}</div>}
          {!s.apiKeyConfigured && <div className="text-rose-700">ZERODHA_API_KEY / ZERODHA_API_SECRET are not set on the server.</div>}
        </div>
        <button onClick={() => login.mutate()} disabled={!s.apiKeyConfigured} className="mt-3 px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold disabled:opacity-50">Log in with Zerodha</button>
      </div>

      <div className="card-crystal p-5">
        <h3 className="font-bold text-slate-800">Auto-login before the open</h3>
        <p className="text-sm text-slate-500 mt-1">
          At 08:30 on trading days the server logs in with these details so data is ready by 09:15, and it checks every 10 minutes (07:00–24:00) to log in again if the token expired or Zerodha rejected it.
          {s.autoLoginReady ? ' Set up.' : ' Not set up.'}{s.lastAutoLogin ? ` Last successful login ${when(s.lastAutoLogin)}.` : ''}{s.lastAutoLoginResult ? ` Last attempt: ${s.lastAutoLoginResult}.` : ''}
          Stored values are never shown; leave a field blank to keep it.
        </p>
        <div className="grid grid-cols-1 md:grid-cols-3 gap-3 mt-3">
          <label className="text-sm font-semibold">Zerodha user id<input className={input} value={form.clientId} placeholder={s.clientId || 'AB1234'} onChange={(e) => setForm({ ...form, clientId: e.target.value })} /></label>
          <label className="text-sm font-semibold">Password<input type="password" className={input} value={form.password} onChange={(e) => setForm({ ...form, password: e.target.value })} /></label>
          <label className="text-sm font-semibold">TOTP secret<input type="password" className={input} value={form.totpSecret} onChange={(e) => setForm({ ...form, totpSecret: e.target.value })} /></label>
        </div>
        <label className="flex items-center gap-2 text-sm mt-3">
          <input type="checkbox" checked={form.enabled} onChange={(e) => setForm({ ...form, enabled: e.target.checked })} /> Auto-login enabled
        </label>
        <div className="flex flex-wrap items-center gap-3 mt-3">
          <button onClick={() => save.mutate()} className="px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold">Save</button>
          <button onClick={() => run.mutate()} disabled={!s.autoLoginReady} className="px-4 py-2 rounded-lg border border-slate-300 text-sm font-bold disabled:opacity-50">Run auto-login now</button>
          {msg && <span className="text-sm text-slate-600">{msg}</span>}
        </div>
      </div>
    </div>
  );
}
