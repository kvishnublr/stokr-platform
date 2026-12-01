// Shared number / date formatting for the core pages.

const inrFormatter = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 0 });

export function inr(v) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '—';
  const n = Number(v);
  return `${n < 0 ? '-' : ''}₹${inrFormatter.format(Math.abs(n))}`;
}

export function num(v, digits = 2) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '—';
  return Number(v).toLocaleString('en-IN', { maximumFractionDigits: digits });
}

export function pnlClass(v) {
  const n = Number(v);
  if (!n) return 'text-slate-600';
  return n > 0 ? 'text-emerald-600' : 'text-rose-600';
}

export function when(s) {
  if (!s) return '—';
  return String(s).replace('T', ' ').slice(0, 16);
}

export function todayIst() {
  return new Date(Date.now() + 5.5 * 3600 * 1000).toISOString().slice(0, 10);
}

export function daysAgo(n) {
  return new Date(Date.now() + 5.5 * 3600 * 1000 - n * 86400 * 1000).toISOString().slice(0, 10);
}

export function isAdmin() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role === 'ADMIN';
  } catch {
    return false;
  }
}

export function errorText(e) {
  return e?.response?.data?.error || e?.response?.data?.message || e?.message || 'Request failed';
}
