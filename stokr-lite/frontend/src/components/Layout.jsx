import { useEffect, useState } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { ToastContainer } from 'react-toastify';
import 'react-toastify/dist/ReactToastify.css';
import client from '../api/client';
import { applyTheme, currentTheme } from '../lib/theme';
import ErrorBoundary from './ErrorBoundary';

const main = [
  { to: '/', label: 'Cockpit', icon: '◎', end: true },
  { to: '/positions', label: 'Positions', icon: '◧' },
  { to: '/paper', label: 'Paper Trades', icon: '▤' },
  { to: '/backtest', label: 'Backtest', icon: '↗' },
  { to: '/strategies', label: 'Settings & Risk', icon: '⚙' },
];
const swing = [
  { to: '/scoreboard', label: 'Scoreboard', icon: '★' },
  { to: '/rotation', label: 'Month-end rotation', icon: '↻' },
  { to: '/mispricing', label: 'Mispricing Monitor', icon: '⚖' },
  { to: '/buybacks', label: 'Buybacks', icon: '↺' },
];
const system = [
  { to: '/data', label: 'Market Data', icon: '▦' },
  { to: '/brokers', label: 'Zerodha', icon: '⚡' },
  { to: '/arbitrage', label: 'Arbitrage', icon: '⇄' },
];
const admin = [
  { to: '/admin/users', label: 'Users', icon: '☺' },
  { to: '/admin/kill-switch', label: 'Kill Switch', icon: '■' },
];

function tokenPayload() {
  try { return JSON.parse(atob(localStorage.getItem('token').split('.')[1])); } catch { return {}; }
}

/** Banner while Zerodha (the market data source) is not connected. */
function ZerodhaAlert({ isAdmin, path }) {
  const [connected, setConnected] = useState(true);
  const [calendar, setCalendar] = useState('');
  const [dismissed, setDismissed] = useState(false);
  const navigate = useNavigate();
  useEffect(() => {
    if (!isAdmin) return undefined;
    const check = () => client.get('/zerodha/status').then((r) => {
      setConnected(!!r.data.connected);
      setCalendar(r.data.calendarWarning || '');
      if (r.data.connected) setDismissed(false);
    }).catch(() => {});
    check();
    window.addEventListener('zerodha-status-changed', check);
    const t = setInterval(check, 60000);
    return () => {
      window.removeEventListener('zerodha-status-changed', check);
      clearInterval(t);
    };
  }, [isAdmin, path]);
  if (!isAdmin || dismissed) return null;
  if (connected) return calendar ? (
    <div className="flex flex-wrap items-center gap-x-3 gap-y-1 px-4 py-2 text-sm bg-amber-50 t-amber" style={{ borderBottom: '1px solid var(--panel-border)' }}>
      <span className="font-bold">Market calendar:</span>
      <span className="flex-1 min-w-[12rem]">{calendar}.</span>
      <button onClick={() => setDismissed(true)} aria-label="Dismiss" className="opacity-80">✕</button>
    </div>
  ) : null;
  return (
    <div className="flex flex-wrap items-center gap-x-3 gap-y-1 px-4 py-2 text-sm text-white bg-rose-600">
      <span className="font-bold">Zerodha not connected:</span>
      <span className="flex-1 min-w-[12rem]">no market data, so paper trading is paused.</span>
      <button onClick={() => navigate('/brokers')} className="px-3 py-1 rounded bg-white text-rose-700 font-bold">Connect</button>
      <button onClick={() => setDismissed(true)} aria-label="Dismiss" className="opacity-80">✕</button>
    </div>
  );
}

function Links({ items, onPick }) {
  return items.map((l) => (
    <NavLink key={l.to} to={l.to} end={l.end} onClick={onPick} className={({ isActive }) => `nav-link ${isActive ? 'active' : ''}`}>
      <span className="w-5 text-center opacity-80">{l.icon}</span><span>{l.label}</span>
    </NavLink>
  ));
}

export default function Layout() {
  const navigate = useNavigate();
  const location = useLocation();
  const [open, setOpen] = useState(false);
  const [theme, setTheme] = useState(currentTheme());
  const me = tokenPayload();
  const isAdmin = me.role === 'ADMIN';
  useEffect(() => setOpen(false), [location.pathname]);
  const toggleTheme = () => { const t = theme === 'dark' ? 'light' : 'dark'; applyTheme(t); setTheme(t); };
  const logout = () => { localStorage.removeItem('token'); localStorage.removeItem('refreshToken'); navigate('/login'); };

  const sidebar = (
    <aside className={`sidebar fixed md:sticky top-0 left-0 z-50 h-screen w-[240px] shrink-0 flex flex-col px-3 py-4 transition-transform md:translate-x-0 ${open ? 'translate-x-0' : '-translate-x-full'}`}>
      <div className="flex items-center gap-3 px-2 pb-4">
        <div className="w-9 h-9 rounded-xl bg-gradient-to-br from-indigo-500 to-cyan-400 flex items-center justify-center font-black text-white">S</div>
        <div>
          <div className="font-extrabold tracking-tight" style={{ color: "#fff" }}>Stokr</div>
          <div className="text-[10px] font-bold tracking-widest uppercase" style={{ color: 'var(--sidebar-muted)' }}>NIFTY expiry condor</div>
        </div>
      </div>
      <nav className="flex-1 overflow-y-auto space-y-0.5">
        <div className="nav-section">Condor</div>
        <Links items={main} onPick={() => setOpen(false)} />
        <div className="nav-section">Edges</div>
        <Links items={swing} onPick={() => setOpen(false)} />
        <div className="nav-section">System</div>
        <Links items={system} onPick={() => setOpen(false)} />
        {isAdmin && (<><div className="nav-section">Admin</div><Links items={admin} onPick={() => setOpen(false)} /></>)}
      </nav>
      <div className="border-t border-white/10 pt-3 space-y-2">
        <button onClick={toggleTheme} className="nav-link w-full">
          <span className="w-5 text-center">{theme === 'dark' ? '☀' : '☾'}</span><span>{theme === 'dark' ? 'Light mode' : 'Dark mode'}</span>
        </button>
        <div className="flex items-center gap-2 px-3 text-xs" style={{ color: 'var(--sidebar-muted)' }}>
          <span className="truncate flex-1">{me.sub || 'User'}</span>
          <button onClick={logout} className="font-bold hover:text-white">Log out</button>
        </div>
      </div>
    </aside>
  );

  return (
    <div className="min-h-screen md:flex app-bg">
      {sidebar}
      {open && <div className="drawer-backdrop md:hidden" onClick={() => setOpen(false)} />}
      <div className="flex-1 min-w-0">
        <ZerodhaAlert isAdmin={isAdmin} path={location.pathname} />
        <div className="md:hidden sticky top-0 z-40 flex items-center justify-between px-4 py-3 sidebar">
          <button onClick={() => setOpen(true)} aria-label="Menu" className="text-xl" style={{ color: "#fff" }}>☰</button>
          <span className="font-extrabold" style={{ color: "#fff" }}>Stokr</span>
          <button onClick={toggleTheme} aria-label="Theme" style={{ color: "#fff" }}>{theme === 'dark' ? '☀' : '☾'}</button>
        </div>
        <main className="p-4 md:p-7 max-w-[1500px] mx-auto">
          <ErrorBoundary key={location.pathname}><Outlet /></ErrorBoundary>
        </main>
      </div>
      <ToastContainer position="bottom-right" theme={theme === 'dark' ? 'dark' : 'colored'} />
    </div>
  );
}
