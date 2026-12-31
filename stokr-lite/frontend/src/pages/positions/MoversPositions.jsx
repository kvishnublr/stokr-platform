// Positions › Morning movers: Intraday (MIS) + Positional Swing (CNC 5-15D) quant desks with live Equity Curve & per-stock backtest history.
import { Fragment, useEffect, useMemo, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

function role() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role;
  } catch {
    return null;
  }
}

const signed = (v) => {
  if (v == null) return '—';
  const n = Number(v || 0);
  return (n > 0 ? '+' : n < 0 ? '−' : '') + inr(Math.abs(n)).replace('-', '');
};

function useCountUp(target) {
  const [v, setV] = useState(Number(target || 0));
  const from = useRef(0);
  useEffect(() => {
    if (target == null || Number.isNaN(Number(target))) return undefined;
    const start = performance.now();
    const a = from.current;
    const b = Number(target);
    let raf;
    const step = (t) => {
      const k = Math.min(1, (t - start) / 700);
      const e = 1 - (1 - k) ** 3;
      setV(a + (b - a) * e);
      if (k < 1) raf = requestAnimationFrame(step);
      else from.current = b;
    };
    raf = requestAnimationFrame(step);
    return () => cancelAnimationFrame(raf);
  }, [target]);
  return v;
}

function HeroBadge({ children, tone = 'slate', live = false }) {
  const styles = {
    green: { bg: 'rgba(16, 185, 129, 0.22)', border: 'rgba(52, 211, 153, 0.45)', color: '#6ee7b7' },
    amber: { bg: 'rgba(245, 158, 11, 0.22)', border: 'rgba(251, 191, 36, 0.45)', color: '#fcd34d' },
    red: { bg: 'rgba(244, 63, 94, 0.22)', border: 'rgba(251, 113, 133, 0.45)', color: '#fda4af' },
    indigo: { bg: 'rgba(99, 102, 241, 0.28)', border: 'rgba(129, 140, 248, 0.50)', color: '#c7d2fe' },
    slate: { bg: 'rgba(255, 255, 255, 0.11)', border: 'rgba(255, 255, 255, 0.22)', color: '#e2e8f0' },
  }[tone] || { bg: 'rgba(255,255,255,0.11)', border: 'rgba(255,255,255,0.22)', color: '#e2e8f0' };
  return (
    <span
      className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full text-[10px] font-extrabold tracking-wide uppercase whitespace-nowrap"
      style={{ background: styles.bg, border: `1px solid ${styles.border}`, color: styles.color }}
    >
      {live && <span className="w-1.5 h-1.5 rounded-full bg-emerald-400 animate-pulse" />}
      {children}
    </span>
  );
}

function HeroRing({ value, max = 100, label, sub, color = '#34d399' }) {
  const anim = useCountUp(value);
  const pct = Math.max(0, Math.min(1, max ? anim / max : 0));
  const r = 42;
  const c = 2 * Math.PI * r;
  return (
    <div className="relative w-28 h-28 shrink-0">
      <svg viewBox="0 0 112 112" className="w-full h-full -rotate-90">
        <circle cx="56" cy="56" r={r} fill="none" stroke="rgba(255,255,255,0.12)" strokeWidth="9" />
        <circle
          cx="56" cy="56" r={r} fill="none" stroke={color} strokeWidth="9" strokeLinecap="round"
          strokeDasharray={`${c * pct} ${c}`}
          style={{ filter: `drop-shadow(0 0 8px ${color}88)`, transition: 'stroke-dasharray .7s ease' }}
        />
      </svg>
      <div className="absolute inset-0 flex flex-col items-center justify-center text-center px-1">
        <div className="text-lg font-black text-white num leading-tight">{label}</div>
        <div className="text-[9px] font-bold uppercase tracking-wider mt-0.5" style={{ color: 'rgba(226,232,240,0.75)' }}>
          {sub}
        </div>
      </div>
    </div>
  );
}

function GlassStat({ label, value, sub, toneColor = '#ffffff', money = false, suffix = '' }) {
  const anim = useCountUp(Number(value || 0));
  const hasNum = value != null && value !== '' && Number.isFinite(Number(value));
  const color = money
    ? (Number(value) > 0 ? '#34d399' : Number(value) < 0 ? '#fb7185' : '#f8fafc')
    : toneColor;
  return (
    <div
      className="rounded-2xl p-3.5"
      style={{
        background: 'rgba(255, 255, 255, 0.06)',
        border: '1px solid rgba(255, 255, 255, 0.13)',
        backdropFilter: 'blur(10px)',
      }}
    >
      <div className="text-[10px] font-extrabold uppercase tracking-wider" style={{ color: 'rgba(203,213,225,0.72)' }}>
        {label}
      </div>
      <div className="text-xl md:text-2xl font-black num mt-1" style={{ color }}>
        {money ? signed(Math.round(anim)) : hasNum ? `${num(Math.round(anim))}${suffix}` : '—'}
      </div>
      <div className="text-[11px] mt-0.5 leading-snug" style={{ color: 'rgba(203,213,225,0.72)' }}>
        {sub}
      </div>
    </div>
  );
}

/**
 * Directional 4-point trade ladder (Stop Loss ALWAYS on left at 0%, Entry/Trigger at 28%, T1 at 65%, T2 on right at 100%)
 * for BOTH LONG and SHORT directions, plus a live pulsing LTP marker showing exact trade progress.
 */
function PriceLadder({ direction, ltp, stop, trigger, t1, t2, triggerLabel = '20D High' }) {
  if (stop == null || trigger == null || t1 == null || t2 == null) return null;
  const s = Number(stop);
  const tr = Number(trigger);
  const l = Number(ltp || tr);
  const isShort = direction === 'SHORT';
  const risk = isShort ? (s - tr) : (tr - s);
  const maxSpan = isShort ? (s - Number(t2)) : (Number(t2) - s);
  // Compute directional live LTP position along [SL (0%) -> Entry (28%) -> T2 (100%)]
  let ltpPos = 28;
  if (risk > 0 && maxSpan > 0) {
    const progressFromSl = isShort ? (s - l) : (l - s);
    if (progressFromSl <= risk) {
      ltpPos = Math.max(2, Math.min(28, (progressFromSl / risk) * 28));
    } else {
      const progressPastEntry = progressFromSl - risk;
      const targetDist = maxSpan - risk;
      ltpPos = 28 + Math.max(0, Math.min(70, (progressPastEntry / (targetDist || 1)) * 72));
    }
  }
  return (
    <div className="mt-2.5">
      <div className="h-2 rounded-full relative" style={{ background: 'var(--panel-border)' }}>
        <div
          className="absolute inset-y-0 left-0 right-0 rounded-full"
          style={{ background: 'linear-gradient(90deg, rgba(244,63,94,0.45) 0%, rgba(99,102,241,0.45) 28%, rgba(16,185,129,0.55) 100%)' }}
        />
        <span title={`SL ₹${num(stop, 2)}`} className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-2.5 h-2.5 rounded-full bg-rose-500 ring-2 ring-white" style={{ left: '4%' }} />
        <span title={`Entry/Trigger ₹${num(trigger, 2)}`} className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-2.5 h-2.5 rounded-full bg-indigo-500 ring-2 ring-white" style={{ left: '28%' }} />
        <span title={`T1 ₹${num(t1, 2)}`} className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-2.5 h-2.5 rounded-full bg-emerald-400 ring-2 ring-white" style={{ left: '65%' }} />
        <span title={`T2 ₹${num(t2, 2)}`} className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-2.5 h-2.5 rounded-full bg-emerald-600 ring-2 ring-white" style={{ left: '96%' }} />
        <span
          title={`Live LTP ₹${num(l, 2)}`}
          className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-3.5 h-3.5 rounded-full bg-amber-400 ring-2 ring-slate-900 shadow"
          style={{ left: `${ltpPos}%`, transition: 'left .4s ease' }}
        />
      </div>
        <div className="grid grid-cols-4 gap-1 text-[10px] num mt-1.5">
        <div><span className="t-muted">Stop Loss</span> <b className="t-red block">₹{num(stop, 1)}</b></div>
        <div><span className="t-muted">{triggerLabel}</span> <b className="t-text block">₹{num(trigger, 1)}</b></div>
        <div><span className="t-muted">Target 1</span> <b className="t-green block">₹{num(t1, 1)}</b></div>
        <div className="text-right"><span className="t-muted">Target 2</span> <b className="t-green block">₹{num(t2, 1)}</b></div>
      </div>
    </div>
  );
}

/** Smooth interactive SVG Equity Curve showing 2025 Design vs 2026 OOS Check growth. */
function EquityCurve({ curve = [], title, splitDate = '2026-01-01', net, trades, winRate, pf }) {
  const [hover, setHover] = useState(null);
  if (!curve.length) return null;
  const W = 680, H = 180, P = { l: 58, r: 16, t: 18, b: 28 };
  const pts = [{ day: curve[0].day, eq: 0, oos: false, symbol: 'START', net: 0 }, ...curve];
  const ys = pts.map((p) => Number(p.eq));
  const yMin = Math.min(0, ...ys);
  const yMax = Math.max(1000, ...ys);
  const span = yMax - yMin || 1;
  const X = (i) => P.l + (i / Math.max(1, pts.length - 1)) * (W - P.l - P.r);
  const Y = (v) => P.t + (1 - (v - yMin) / span) * (H - P.t - P.b);
  const path = pts.map((p, i) => `${i === 0 ? 'M' : 'L'}${X(i).toFixed(1)},${Y(p.eq).toFixed(1)}`).join(' ');
  const area = `${path} L${X(pts.length - 1).toFixed(1)},${Y(0).toFixed(1)} L${X(0).toFixed(1)},${Y(0).toFixed(1)} Z`;
  const splitIdx = pts.findIndex((p) => String(p.day) >= splitDate);
  const gradId = `eq-${title.replace(/[^a-zA-Z0-9]/g, '')}`;

  return (
    <div className="panel panel-pad rounded-2xl">
      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
        <div>
          <h4 className="text-sm font-extrabold t-text">{title}</h4>
          <div className="text-[11px] t-muted">
            {trades} trades · {winRate}% win · PF {pf} ·{' '}
            {hover ? (
              <b className="t-text">
                {hover.day} · {hover.symbol}: {signed(hover.net)} (Cum {signed(hover.eq)})
              </b>
            ) : (
              'Hover curve for individual trade contribution'
            )}
          </div>
        </div>
        <div className={`text-lg font-black num ${pnlClass(net)}`}>{signed(net)} net</div>
      </div>

      <svg
        viewBox={`0 0 ${W} ${H}`}
        className="w-full h-auto"
        onMouseMove={(e) => {
          const r = e.currentTarget.getBoundingClientRect();
          const relX = ((e.clientX - r.left) / r.width) * W - P.l;
          const idx = Math.max(0, Math.min(pts.length - 1, Math.round((relX / (W - P.l - P.r)) * (pts.length - 1))));
          setHover(pts[idx]);
        }}
        onMouseLeave={() => setHover(null)}
      >
        <defs>
          <linearGradient id={gradId} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor="#10b981" stopOpacity="0.32" />
            <stop offset="100%" stopColor="#10b981" stopOpacity="0.02" />
          </linearGradient>
        </defs>
        <line x1={P.l} x2={W - P.r} y1={Y(0)} y2={Y(0)} stroke="var(--panel-border)" strokeWidth="1" />
        {[yMin, yMax].map((v) => (
          <text key={v} x={P.l - 6} y={Y(v) + 4} textAnchor="end" fontSize="10" fill="var(--muted)">
            {inr(v)}
          </text>
        ))}
        {splitIdx > 0 && (
          <g>
            <line x1={X(splitIdx)} x2={X(splitIdx)} y1={P.t} y2={H - P.b} stroke="#f59e0b" strokeDasharray="4 4" strokeWidth="1.4" />
            <text x={X(splitIdx) + 4} y={P.t + 10} fontSize="9.5" fontWeight="bold" fill="#f59e0b">
              2026 OOS →
            </text>
          </g>
        )}
        <path d={area} fill={`url(#${gradId})`} />
        <path d={path} fill="none" stroke="#10b981" strokeWidth="2.4" strokeLinejoin="round" />
        {pts.length > 1 && (
          <circle cx={X(pts.length - 1)} cy={Y(pts[pts.length - 1].eq)} r="4" fill="#10b981" stroke="#fff" strokeWidth="1.5" />
        )}
      </svg>
    </div>
  );
}

function distToTrigPct(row) {
  const ltp = Number(row.ltp || 0);
  const trig = Number(row.trigger_price || ltp);
  if (ltp <= 0 || trig <= 0) return 0;
  return row.direction === 'SHORT'
    ? ((ltp - trig) / ltp) * 100
    : ((trig - ltp) / ltp) * 100;
}

function isIntradayWindowClosed(dayLabel, horizon) {
  if (horizon === 'POSITIONAL') return false;
  const nowIst = new Date(new Date().toLocaleString('en-US', { timeZone: 'Asia/Kolkata' }));
  const y = nowIst.getFullYear();
  const m = String(nowIst.getMonth() + 1).padStart(2, '0');
  const d = String(nowIst.getDate()).padStart(2, '0');
  const todayStr = `${y}-${m}-${d}`;
  const scanStr = String(dayLabel || '').slice(0, 10);
  if (scanStr && /^\d{4}-\d{2}-\d{2}$/.test(scanStr) && scanStr < todayStr) return true;
  if (scanStr === todayStr) return nowIst.getHours() * 60 + nowIst.getMinutes() >= 9 * 60 + 45;
  return false;
}

function parseVerdict(row, horizon = 'POSITIONAL', windowClosed = false) {
  const reason = String(row.reason || '');
  const status = String(row.status || '');
  const isPos = horizon === 'POSITIONAL';
  const dist = distToTrigPct(row);
  const delivOk = Number(row.deliv_ratio || 0) >= (isPos ? 1.0 : 1.2);
  if (status === 'TAKEN') return { key: 'TAKEN', label: 'TAKEN', tone: 'green', rank: 0, isConfirmed: true, dist };
  if (reason.startsWith('[CONFIRMED · A+]')) return { key: 'CONFIRMED_APLUS', label: 'BUY · A+', tone: 'green', rank: 0, isConfirmed: true, isAPlus: true, dist };
  if (reason.startsWith('[CONFIRMED]')) return { key: 'CONFIRMED', label: 'BUY NOW', tone: 'green', rank: 1, isConfirmed: true, dist };
  if (status === 'SIGNAL') return { key: 'CONFIRMED', label: 'BUY NOW', tone: 'green', rank: 1, isConfirmed: true, dist };
  if (reason.startsWith('[WAIT ORB]')) {
    if (windowClosed) return { key: 'EXPIRED', label: 'EXPIRED', tone: 'muted', rank: 3, isExpired: true, isWatch: true, dist };
    return { key: 'WAIT_ORB', label: 'WAIT ORB', tone: 'accent', rank: 2, isWaitOrb: true, isNear: true, dist };
  }
  if (reason.startsWith('[WATCH]') || status === 'CANDIDATE') {
    if (isPos && dist <= 3.0 && delivOk) {
      return { key: 'NEAR_BREAK', label: 'NEAR TRIG', tone: 'amber', rank: 2, isNear: true, isWatch: true, dist };
    }
    if (!isPos) {
      if (!delivOk) {
        return { key: 'BLOCKED', label: 'BLOCKED', tone: 'red', rank: 3, isBlocked: true, isWatch: true, dist };
      }
      if (windowClosed) {
        return { key: 'EXPIRED', label: 'CLOSED', tone: 'muted', rank: 3, isExpired: true, isWatch: true, dist };
      }
      if (dist <= 1.0) {
        return { key: 'NEAR_BREAK', label: 'NEAR ORB', tone: 'amber', rank: 2, isNear: true, isWatch: true, dist };
      }
      return { key: 'BLOCKED', label: 'BLOCKED', tone: 'red', rank: 3, isBlocked: true, isWatch: true, dist };
    }
    return { key: 'FAR_WATCH', label: 'TOO FAR', tone: 'muted', rank: 3, isWatch: true, isFar: true, dist };
  }
  return { key: 'SKIPPED', label: 'SKIP', tone: 'muted', rank: 4, dist };
}

function cleanReason(reason) {
  return String(reason || '')
    .replace(/^\[(CONFIRMED · A\+|CONFIRMED|WAIT ORB|WATCH)\]\s*/, '')
    .trim();
}

function rowBlockers(row, horizon = 'POSITIONAL') {
  const isPos = horizon === 'POSITIONAL';
  const ltp = Number(row.ltp || 0);
  const trig = Number(row.trigger_price || ltp);
  const deliv = Number(row.deliv_ratio || 0);
  const rvol = Number(row.rvol_5m || 0);
  const comp = Number(row.range_compression || 0);
  const gap = Number(row.gap_sigma || 0);
  const rs = Number(row.rs_20d_pct || 0);
  const orbBroken = row.direction === 'SHORT' ? ltp <= trig : ltp >= trig;
  const misses = [];

  if (isPos) {
    if (Number(row.ema_20 || 0) <= Number(row.ema_50 || 0)) misses.push('EMA20≤50');
    if (ltp <= trig) misses.push(`Below 20D (${num(Math.max(0, distToTrigPct(row)), 1)}%)`);
    if (deliv < 1.0) misses.push(`Deliv ${num(deliv, 2)}x`);
    if (rs < 2.0) misses.push(`RS ${num(rs, 1)}%`);
    if (gap > 2.2) misses.push(`Ext ${num(gap, 1)} ATR`);
  } else {
    if (deliv < 1.2) misses.push(`Deliv ${num(deliv, 2)}x`);
    if (row.phase !== 'PREOPEN' && rvol < 1.6) misses.push(`RVOL ${num(rvol, 1)}x`);
    if (comp > 1.05) misses.push(`Comp ${num(comp, 2)}`);
    if (Math.abs(gap) < 0.3 || Math.abs(gap) > 1.6) misses.push(`Gap ${num(gap, 2)}σ`);
    if (!orbBroken) misses.push('ORB wait');
  }
  if (!misses.length && row.status !== 'SIGNAL' && row.status !== 'TAKEN') {
    const cr = cleanReason(row.reason);
    if (cr) misses.push(cr.slice(0, 26));
  }
  return { misses, count: misses.length };
}

function computePositionSize({ trig, sl, capital, riskPct, isPos }) {
  if (!trig || trig <= 0) return { qty: 0, notional: 0, margin: 0, riskRs: 0, slPct: 0, riskPctActual: 0, cappedBySlot: false };
  const riskPerShare = Math.abs(trig - sl);
  const slPct = (riskPerShare / trig) * 100;
  const riskBudget = capital * (riskPct / 100);
  const slotCap = isPos ? capital / 5 : capital / 3;
  const bySlot = Math.floor(slotCap / trig);
  const byRisk = riskPerShare > 0 ? Math.floor(riskBudget / riskPerShare) : bySlot;
  const qty = Math.max(1, Math.min(bySlot || 1, byRisk || 1));
  const notional = qty * trig;
  const margin = isPos ? Math.round(notional) : Math.round(notional / 5);
  const riskRs = Math.round(qty * riskPerShare);
  return {
    qty,
    notional: Math.round(notional),
    margin,
    riskRs,
    slPct,
    riskPctActual: capital > 0 ? (riskRs / capital) * 100 : 0,
    cappedBySlot: bySlot < byRisk,
  };
}

/** Top 3 actionable cards with PriceLadder, dynamic capital/risk sizing, 6 confirmation pills & 2Y edge record. */
function TopPickCards({ rows, horizon, windowClosed = false, bySymbol = {}, sectorMap = {}, capital, riskPct }) {
  const [copiedKey, setCopiedKey] = useState(null);
  const isPos = horizon === 'POSITIONAL';
  const picks = useMemo(() => {
    const sorted = [...rows].sort((a, b) => {
      const va = parseVerdict(a, horizon, windowClosed);
      const vb = parseVerdict(b, horizon, windowClosed);
      if (va.rank !== vb.rank) return va.rank - vb.rank;
      const ha = bySymbol[a.symbol];
      const hb = bySymbol[b.symbol];
      const negA = ha && ha.trades >= 2 && Number(ha.net) < 0 ? 1 : 0;
      const negB = hb && hb.trades >= 2 && Number(hb.net) < 0 ? 1 : 0;
      if (negA !== negB) return negA - negB;
      if (va.isNear && vb.isNear) return Math.abs(va.dist) - Math.abs(vb.dist);
      return Number(b.score || 0) - Number(a.score || 0);
    });
    return sorted.slice(0, 3);
  }, [rows, horizon, windowClosed, bySymbol]);

  if (!picks.length) return null;

  return (
    <div className="grid lg:grid-cols-3 gap-3.5">
      {picks.map((r) => {
        const ltp = Number(r.ltp || 0);
        const trig = Number(r.trigger_price || ltp);
        const sl = Number(r.stop_loss || ltp * 0.98);
        const t1 = Number(r.target_1 || ltp * 1.02);
        const t2 = Number(r.target_2 || ltp * 1.04);
        const size = computePositionSize({ trig, sl, capital, riskPct, isPos });
        const v = parseVerdict(r, horizon, windowClosed);
        const hist = bySymbol[r.symbol];
        const negEdge = hist && hist.trades >= 2 && Number(hist.net) < 0;
        const orbBroken = r.direction === 'SHORT' ? ltp <= trig : ltp >= trig;
        const rsAligned = r.direction === 'SHORT' ? Number(r.rs_20d_pct) <= 0 : Number(r.rs_20d_pct) >= 0;

        const actionLine = v.isConfirmed
          ? `ENTER NOW (${r.direction}) · ${size.qty} sh · SL ₹${num(sl, 1)}`
          : v.isBlocked
            ? `BLOCKED — ${cleanReason(r.reason) || 'fails rules'}`
            : v.isExpired
              ? 'WINDOW CLOSED (09:20–09:45 IST)'
              : v.isWaitOrb
                ? `WAIT ${r.direction === 'SHORT' ? 'BREAK <' : 'BREAK >'} ₹${num(trig, 1)} before 09:45`
                : v.isNear
                  ? `SET ALERT ${r.direction === 'SHORT' ? '<' : '>'} ₹${num(trig, 1)} (${num(Math.max(0, v.dist), 1)}% away)`
                  : v.isFar
                    ? `DO NOT BUY — ${num(Math.max(0, v.dist), 1)}% below trigger`
                    : 'SKIP — fails rules';

        const chips = isPos
          ? [
              [`Deliv ${num(r.deliv_ratio, 2)}x`, Number(r.deliv_ratio) >= 1.0],
              [`RS ${Number(r.rs_20d_pct) >= 0 ? '+' : ''}${num(r.rs_20d_pct, 1)}%`, Number(r.rs_20d_pct) >= 2.0],
              [`Ext ${num(r.gap_sigma, 2)} ATR`, Number(r.gap_sigma) <= 2.2],
              [`EMA20>${Math.round(r.ema_50 || 0)}`, Number(r.ema_20) > Number(r.ema_50)],
              [`${num(Math.max(0, v.dist), 1)}% to 20D`, v.dist <= 3.0],
              [`A+ ≥1.2x/6%`, Number(r.deliv_ratio) >= 1.2 && Number(r.rs_20d_pct) >= 6.0],
            ]
          : [
              [`Gap ${num(r.gap_sigma, 2)}σ`, Math.abs(Number(r.gap_sigma)) >= 0.3 && Math.abs(Number(r.gap_sigma)) <= 1.6],
              [`RVOL ${r.phase === 'PREOPEN' ? '—' : `${num(r.rvol_5m, 1)}x`}`, Number(r.rvol_5m) >= 1.6],
              [`Deliv ${num(r.deliv_ratio, 2)}x`, Number(r.deliv_ratio) >= 1.2],
              [`Comp ${num(r.range_compression, 2)}`, Number(r.range_compression) <= 1.05],
              [orbBroken ? 'ORB Broken' : 'Wait ORB', orbBroken],
              [`RS ${Number(r.rs_20d_pct) >= 0 ? '+' : ''}${num(r.rs_20d_pct, 1)}%`, rsAligned],
            ];

        const borderColor = v.isConfirmed
          ? 'color-mix(in srgb, var(--green) 55%, transparent)'
          : v.isNear
            ? 'color-mix(in srgb, var(--amber) 48%, transparent)'
            : 'var(--panel-border)';

        return (
          <div
            key={`${r.phase}-${r.symbol}`}
            className="panel panel-pad rounded-2xl stokr-card-lift"
            style={{ borderColor, boxShadow: v.isAPlus ? '0 0 0 1px rgba(16,185,129,0.28), 0 12px 30px -18px rgba(16,185,129,0.45)' : undefined }}
          >
            <div className="flex items-start justify-between gap-2">
              <div>
                <div className="flex items-center gap-2 flex-wrap">
                  <span className="text-base font-black t-text tracking-tight">
                    {String(r.symbol).replace('NSE:', '')}
                  </span>
                  <Pill tone={r.direction === 'LONG' ? 'green' : 'red'}>{r.direction}</Pill>
                  {isPos && sectorMap[r.symbol] && <Pill tone="muted">{sectorMap[r.symbol]}</Pill>}
                </div>
                <div className="text-[11px] t-muted mt-0.5 num">
                  LTP <b className="t-text">₹{num(ltp, 2)}</b> · Score <b className="t-text">{num(r.score, 0)}</b>/100
                </div>
              </div>
              <div className="flex items-center gap-1.5">
                <button
                  onClick={() => {
                    const txt = `${String(r.symbol).replace('NSE:', '')} ${r.direction} | ${isPos ? '20D High' : 'ORB'}: ₹${num(trig, 2)} | SL: ₹${num(sl, 2)} | T1: ₹${num(t1, 2)} | Qty: ${size.qty} (Risk ₹${size.riskRs})`;
                    navigator.clipboard?.writeText(txt);
                    setCopiedKey(r.symbol);
                    setTimeout(() => setCopiedKey(null), 1500);
                  }}
                  className="px-2 py-0.5 rounded-md text-[10px] font-bold cursor-pointer t-muted"
                  style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}
                  title="Copy exact trade plan for Zerodha alert / GTT"
                >
                  {copiedKey === r.symbol ? 'Copied!' : 'Copy'}
                </button>
                <Pill tone={v.tone}>{v.label}</Pill>
              </div>
            </div>

            <div
              className={`mt-2.5 px-2.5 py-1.5 rounded-lg text-[11px] font-extrabold num ${
                v.isConfirmed ? 't-green' : v.isBlocked ? 't-red' : v.isNear ? 't-amber' : 't-muted'
              }`}
              style={{
                background: v.isConfirmed
                  ? 'var(--green-soft)'
                  : v.isBlocked
                    ? 'color-mix(in srgb, var(--red) 12%, transparent)'
                    : v.isNear
                      ? 'color-mix(in srgb, var(--amber) 14%, transparent)'
                      : 'var(--panel-2)',
              }}
            >
              {actionLine}
            </div>

            <PriceLadder
              direction={r.direction}
              ltp={ltp}
              stop={sl}
              trigger={trig}
              t1={t1}
              t2={t2}
              triggerLabel={isPos ? '20D High' : 'ORB Level'}
            />

            <div className="grid grid-cols-3 gap-2 text-[10px] mt-3 rounded-xl px-2.5 py-2" style={{ background: 'var(--panel-2)' }}>
              <div>
                <span className="t-muted block">Qty ({size.cappedBySlot ? 'slot cap' : `${riskPct}% risk`})</span>
                <b className="num t-text">{size.qty} sh</b>
              </div>
              <div>
                <span className="t-muted block">{isPos ? 'CNC Cap' : 'MIS ~5x'}</span>
                <b className="num t-text">{inr(size.margin)}</b>
              </div>
              <div className="text-right">
                <span className="t-muted block">Risk ({num(size.riskPctActual, 2)}% cap)</span>
                <b className="num t-red">{inr(size.riskRs)}</b>
              </div>
            </div>

            <div className="flex flex-wrap gap-1.5 mt-2.5">
              {chips.map(([lbl, ok]) => (
                <span
                  key={lbl}
                  className={`px-2 py-0.5 rounded-md text-[10px] font-bold num ${ok ? 't-green' : 't-muted'}`}
                  style={{ background: ok ? 'var(--green-soft)' : 'var(--panel-2)' }}
                >
                  {ok ? '✓ ' : '✗ '}{lbl}
                </span>
              ))}
            </div>

            <div className="flex items-center justify-between gap-2 mt-2.5 pt-2 text-[10px] border-t" style={{ borderColor: 'var(--panel-border)' }}>
              <span className="t-muted truncate" title={r.reason}>{cleanReason(r.reason)}</span>
              <span className={`font-bold num shrink-0 ${negEdge ? 't-red' : hist ? pnlClass(hist.net) : 't-muted'}`}>
                {hist ? `${negEdge ? '⚠ ' : ''}2Y: ${hist.wins}/${hist.trades} (${signed(hist.net)})` : '2Y: 0 triggers'}
              </span>
            </div>
          </div>
        );
      })}
    </div>
  );
}

function ScannerDesk({
  rows, horizon, dayLabel, isLoading, busyScan, onScan, niftyBull, niftyBull200, vix, bySymbol,
  sectorMap = {}, capital, setCapital, riskPct, setRiskPct,
}) {
  const [search, setSearch] = useState('');
  const [filter, setFilter] = useState('ACTIONABLE');
  const [sortBy, setSortBy] = useState('verdict');
  const [expanded, setExpanded] = useState(null);
  const admin = role() === 'ADMIN';
  const isPos = horizon === 'POSITIONAL';
  const windowClosed = isIntradayWindowClosed(dayLabel, horizon);

  const counts = useMemo(() => {
    let confirmed = 0, aplus = 0, near = 0, far = 0, blocked = 0, expired = 0, waitOrb = 0;
    for (const r of rows) {
      const v = parseVerdict(r, horizon, windowClosed);
      if (v.isConfirmed) confirmed++;
      if (v.isAPlus) aplus++;
      if (v.isWaitOrb) waitOrb++;
      if (v.isNear) near++;
      if (v.isFar) far++;
      if (v.isBlocked) blocked++;
      if (v.isExpired) expired++;
    }
    return { confirmed, aplus, near, far, blocked, expired, waitOrb, actionable: confirmed + near };
  }, [rows, horizon, windowClosed]);

  const filtered = useMemo(() => {
    const q = search.trim().toUpperCase();
    return rows
      .filter((r) => {
        if (q && !String(r.symbol).toUpperCase().includes(q)) return false;
        const v = parseVerdict(r, horizon, windowClosed);
        if (filter === 'CONFIRMED') return v.isConfirmed;
        if (filter === 'ACTIONABLE') return v.isConfirmed || v.isNear || (!isPos && (v.isBlocked || v.isExpired) && r.status === 'CANDIDATE');
        if (filter === 'FAR') return v.isFar || v.isBlocked;
        if (filter === 'LONG') return r.direction === 'LONG';
        if (filter === 'SHORT') return r.direction === 'SHORT';
        return true;
      })
      .sort((a, b) => {
        if (sortBy === 'verdict') {
          const va = parseVerdict(a, horizon, windowClosed);
          const vb = parseVerdict(b, horizon, windowClosed);
          if (va.rank !== vb.rank) return va.rank - vb.rank;
          if (va.isBlocked && vb.isBlocked) {
            const ma = rowBlockers(a, horizon).count;
            const mb = rowBlockers(b, horizon).count;
            if (ma !== mb) return ma - mb;
          }
          const ha = bySymbol?.[a.symbol];
          const hb = bySymbol?.[b.symbol];
          const negA = ha && ha.trades >= 2 && Number(ha.net) < 0 ? 1 : 0;
          const negB = hb && hb.trades >= 2 && Number(hb.net) < 0 ? 1 : 0;
          if (negA !== negB) return negA - negB;
          if (va.isNear && vb.isNear) return Math.abs(va.dist) - Math.abs(vb.dist);
          return Number(b.score || 0) - Number(a.score || 0);
        }
        if (sortBy === 'dist') return Math.abs(distToTrigPct(a)) - Math.abs(distToTrigPct(b));
        if (sortBy === 'deliv') return Number(b.deliv_ratio || 0) - Number(a.deliv_ratio || 0);
        if (sortBy === 'rs') return Number(b.rs_20d_pct || 0) - Number(a.rs_20d_pct || 0);
        if (sortBy === 'rvol') return Number(b.rvol_5m || 0) - Number(a.rvol_5m || 0);
        return Number(b.score || 0) - Number(a.score || 0);
      });
  }, [rows, search, filter, sortBy, horizon, bySymbol]);

  return (
    <div className="space-y-4">
      {/* Execution Verdict Banner + Capital / Risk Sizing Controls */}
      <div
        className="rounded-2xl px-4 py-3.5 flex flex-wrap items-center justify-between gap-3"
        style={{
          background: counts.confirmed > 0
            ? 'color-mix(in srgb, var(--green) 11%, var(--panel))'
            : 'color-mix(in srgb, var(--amber) 8%, var(--panel))',
          border: `1px solid ${counts.confirmed > 0 ? 'color-mix(in srgb, var(--green) 45%, transparent)' : 'color-mix(in srgb, var(--amber) 38%, transparent)'}`,
        }}
      >
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-black t-text uppercase tracking-wide">
              {counts.confirmed > 0
                ? `ENTER ${counts.confirmed} CONFIRMED TRADE${counts.confirmed > 1 ? 'S' : ''}`
                : 'DO NOT BUY AT MARKET RIGHT NOW'}
            </span>
            <Pill tone={counts.confirmed > 0 ? 'green' : 'muted'}>
              {counts.confirmed} BUY{counts.aplus > 0 ? ` (${counts.aplus} A+)` : ''}
            </Pill>
            <Pill tone={counts.near > 0 ? 'amber' : 'muted'}>
              {counts.near} {isPos ? 'NEAR ≤3%' : 'WAIT ORB'}
            </Pill>
            {!isPos && counts.blocked > 0 && <Pill tone="red">{counts.blocked} BLOCKED</Pill>}
            {!isPos && windowClosed && <Pill tone="muted">WINDOW CLOSED</Pill>}
            {isPos && <Pill tone="muted">{counts.far} TOO FAR</Pill>}
            {niftyBull != null && (
              <Pill tone={niftyBull200 ? 'green' : niftyBull ? 'accent' : 'amber'}>
                {niftyBull200 ? 'NIFTY > EMA50 & 200' : niftyBull ? 'NIFTY > EMA50' : 'NIFTY <= EMA50'}
              </Pill>
            )}
            {vix != null && <Pill tone={Number(vix) <= (isPos ? 21 : 22) ? 'muted' : 'red'}>VIX {num(vix, 1)}</Pill>}
          </div>
          <div className="text-[11px] t-muted">
            {counts.confirmed > 0
              ? 'Take BUY · A+ setups first using the exact risk-capped Qty shown below.'
              : isPos
                ? '0 stocks closed above their 20D High today. Only set price alerts on the few NEAR TRIG stocks (≤3% away, Deliv ≥ 1.0x) — ignore TOO FAR rows.'
                : windowClosed
                  ? '09:20–09:45 ORB entry window is closed for this session. Do not chase entries — review why watches were blocked below.'
                  : 'Wait for a 09:15 High/Low ORB breakout before 09:45 IST. If nothing breaks, take ZERO trades.'}
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-2 text-[11px]">
          <span className="t-muted font-bold">Capital:</span>
          <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[
              [100000, '₹1L'],
              [500000, '₹5L'],
              [1000000, '₹10L'],
              [2000000, '₹20L'],
            ].map(([val, lbl]) => (
              <button
                key={val}
                onClick={() => setCapital(val)}
                className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${capital === val ? 'btn-primary' : 't-muted'}`}
              >
                {lbl}
              </button>
            ))}
          </div>
          <span className="t-muted font-bold ml-1">Risk:</span>
          <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[0.5, 0.75, 1.0].map((val) => (
              <button
                key={val}
                onClick={() => setRiskPct(val)}
                className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${riskPct === val ? 'btn-primary' : 't-muted'}`}
              >
                {val}%
              </button>
            ))}
          </div>
        </div>
      </div>

      <TopPickCards rows={rows} horizon={horizon} windowClosed={windowClosed} bySymbol={bySymbol} sectorMap={sectorMap} capital={capital} riskPct={riskPct} />

      {/* Crystal-clear SL / Target / Watchlist Formula Strip */}
      <div
        className="rounded-2xl px-4 py-3 text-xs flex flex-wrap items-center justify-between gap-2"
        style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}
      >
        <div>
          <b className="t-text">{isPos ? 'Positional Rule (P10_DELIV1_SL28_BULL):' : 'Intraday Rule (D6_ORB_EOD_RIDE):'}</b>{' '}
          <span className="t-muted">
            {isPos
              ? 'Only BUY on EOD close > past 20D High + EMA20 > EMA50 + Ext ≤ 2.2 ATR + RS20 ≥ +2% + Deliv ≥ 1.00x (A+: ≥ 1.20x & RS ≥ +6%). SL = 2.8×ATR₁₄ (trail 3.22×, 15D max) · Max 2/sector.'
              : 'Only BUY/SHORT on 09:15 ORB break (09:20–09:45) + Deliv ≥ 1.20x + Comp ≤ 1.05. No early VWAP exit & no 2.5R cap — BE at +1.0R, ride to 15:10 EOD.'}
          </span>
        </div>
        <span className="text-[11px] t-muted">
          <b>Risk budget:</b> {inr(capital * (riskPct / 100))}/trade ({riskPct}% of {inr(capital)})
        </span>
      </div>

      <Panel
        title={isPos ? `Positional Swing Radar (5–15D CNC) · ${dayLabel}` : `Intraday Morning Radar (MIS · ORB → 15:10) · ${dayLabel}`}
        right={
          <div className="flex flex-wrap items-center gap-2">
            <input
              type="text"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="Search symbol…"
              className="px-2.5 py-1 rounded-lg text-xs border t-text"
              style={{ background: 'var(--panel-2)', borderColor: 'var(--panel-border)', width: 130 }}
            />
            <select
              value={sortBy}
              onChange={(e) => setSortBy(e.target.value)}
              className="px-2 py-1 rounded-lg text-xs border t-text"
              style={{ background: 'var(--panel-2)', borderColor: 'var(--panel-border)' }}
            >
              <option value="verdict">Sort: Actionable</option>
              <option value="dist">Sort: Closest to Trigger</option>
              <option value="score">Sort: Score</option>
              <option value="deliv">Sort: Delivery</option>
              <option value="rs">Sort: 20D RS</option>
              <option value="rvol">Sort: RVOL</option>
            </select>
            {admin && (
              <button className="btn btn-primary text-xs" onClick={onScan} disabled={busyScan}>
                {busyScan ? 'Scanning…' : 'Refresh scan'}
              </button>
            )}
          </div>
        }
      >
        <div className="flex flex-wrap gap-1.5 mb-3">
          {[
            ['ACTIONABLE', !isPos ? `Watch / Actionable (${counts.confirmed + counts.near + counts.blocked + counts.expired})` : `Actionable (${counts.actionable})`],
            ['CONFIRMED', `Buy Now (${counts.confirmed})`],
            ['FAR', !isPos ? `Blocked (${counts.blocked})` : `Too Far (${counts.far})`],
            ['ALL', `All (${rows.length})`],
            ...(!isPos ? [['LONG', 'Longs'], ['SHORT', 'Shorts']] : []),
          ].map(([k, lbl]) => (
            <button
              key={k}
              onClick={() => setFilter(k)}
              className={`px-2.5 py-1 rounded-lg text-[11px] font-bold transition-colors ${filter === k ? 'btn-primary' : 'btn-ghost'}`}
            >
              {lbl}
            </button>
          ))}
          <span className="text-[11px] t-muted ml-auto self-center">
            {isPos ? 'Default shows ONLY Buy Now + Near Trigger (≤3%)' : 'Shows active signals & morning candidates (blocked reasons labeled)'}
          </span>
        </div>

        {!filtered.length ? (
          <Empty>
            {isLoading ? 'Loading scanner radar…'
              : filter === 'ACTIONABLE' || filter === 'CONFIRMED'
                ? 'No actionable setups right now — best trade today is sitting in cash. Switch to "Too Far" or "All" to browse.'
                : 'No matching setups right now.'}
          </Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Stock</th>
                  <th>Dir</th>
                  <th className="text-right">LTP</th>
                  <th className="text-right">{isPos ? '20D High (past)' : 'ORB Level'}</th>
                  <th className="text-right">Dist</th>
                  <th className="text-right">Stop Loss</th>
                  <th className="text-right">Target 1</th>
                  <th className="text-right">Qty</th>
                  <th className="text-right">{isPos ? '20D RS' : 'RVOL 5m'}</th>
                  <th className="text-right">Deliv</th>
                  <th style={{ minWidth: 78 }}>Score</th>
                  <th>Action</th>
                  <th style={{ minWidth: 155 }}>Blocked By / Note</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((r) => {
                  const symKey = `${r.phase}-${r.symbol}`;
                  const isExp = expanded === symKey;
                  const v = parseVerdict(r, horizon, windowClosed);
                  const bl = rowBlockers(r, horizon);
                  const multiMiss = v.isBlocked && bl.count >= 2;
                  const delivThresh = isPos ? 1.0 : 1.2;
                  const delivOk = Number(r.deliv_ratio) >= delivThresh;
                  const hist = bySymbol?.[r.symbol];
                  const negEdge = hist && hist.trades >= 2 && Number(hist.net) < 0;
                  const size = computePositionSize({
                    trig: Number(r.trigger_price || r.ltp),
                    sl: Number(r.stop_loss || r.ltp),
                    capital,
                    riskPct,
                    isPos,
                  });
                  const dist = v.dist;
                  return (
                    <Fragment key={symKey}>
                      <tr onClick={() => setExpanded(isExp ? null : symKey)} className="cursor-pointer transition-colors" style={{ opacity: multiMiss ? 0.68 : 1 }}>
                        <td className="font-bold t-text">
                          {String(r.symbol).replace('NSE:', '')}
                          {negEdge && <span title={`Negative 2Y history: ${signed(hist.net)}`} className="ml-1 text-[10px] t-red">⚠</span>}
                          {isPos && sectorMap[r.symbol] && <span className="ml-1.5 text-[9px] font-bold t-muted">{sectorMap[r.symbol]}</span>}
                        </td>
                        <td><Pill tone={r.direction === 'LONG' ? 'green' : 'red'}>{r.direction}</Pill></td>
                        <td className="num text-right font-semibold">{num(r.ltp, 2)}</td>
                        <td className="num text-right t-text font-semibold">{r.trigger_price ? num(r.trigger_price, 2) : '—'}</td>
                        <td className="num text-right">
                          <span className={dist <= 0.1 ? 't-green font-bold' : dist <= 3.0 ? 't-amber font-bold' : 't-muted'}>
                            {dist <= 0.05 ? 'AT TRIG' : `${num(dist, 1)}%`}
                          </span>
                        </td>
                        <td className="num text-right t-red">{r.stop_loss ? num(r.stop_loss, 2) : '—'}</td>
                        <td className="num text-right t-green font-semibold">{r.target_1 ? num(r.target_1, 2) : '—'}</td>
                        <td className="num text-right t-muted">{size.qty}</td>
                        <td className="num text-right">
                          {isPos
                            ? <span className={Number(r.rs_20d_pct) >= 2 ? 't-green font-bold' : 't-muted'}>{Number(r.rs_20d_pct) >= 0 ? '+' : ''}{num(r.rs_20d_pct, 1)}%</span>
                            : <span>{r.phase === 'PREOPEN' ? '09:20' : `${num(r.rvol_5m, 2)}x`}</span>}
                        </td>
                        <td className="num text-right">
                          <span className={delivOk ? 't-green font-bold' : 't-muted'}>{num(r.deliv_ratio, 2)}x</span>
                        </td>
                        <td>
                          <div className="flex items-center gap-1.5">
                            <div className="flex-1 h-1.5 rounded-full overflow-hidden" style={{ background: 'var(--panel-border)' }}>
                              <div className="h-full rounded-full" style={{ width: `${Math.min(100, Number(r.score || 0))}%`, background: Number(r.score) >= 60 ? '#10b981' : '#6366f1' }} />
                            </div>
                            <span className="num font-bold w-6 text-right">{num(r.score, 0)}</span>
                          </div>
                        </td>
                        <td><Pill tone={v.tone}>{v.label}</Pill></td>
                        <td>
                          {v.isConfirmed ? (
                            <span className="text-[10px] font-bold t-green">All gates passed</span>
                          ) : bl.misses.length ? (
                            <div className="flex flex-wrap items-center gap-1">
                              {bl.count >= 1 && !v.isConfirmed && (
                                <span
                                  className="text-[9px] font-extrabold px-1.5 py-0.5 rounded uppercase"
                                  style={{
                                    background: bl.count === 1 ? 'color-mix(in srgb, var(--amber) 18%, transparent)' : 'var(--panel-2)',
                                    color: bl.count === 1 ? 'var(--amber)' : 'var(--muted)',
                                  }}
                                >
                                  {bl.count} miss
                                </span>
                              )}
                              {bl.misses.slice(0, 3).map((m) => (
                                <span
                                  key={m}
                                  className="text-[10px] font-semibold px-1.5 py-0.5 rounded num whitespace-nowrap"
                                  style={{ background: 'color-mix(in srgb, var(--red) 10%, transparent)', color: 'var(--red)' }}
                                >
                                  {m}
                                </span>
                              ))}
                            </div>
                          ) : (
                            <span className="text-[10px] t-muted">{cleanReason(r.reason) || '—'}</span>
                          )}
                        </td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={13} style={{ background: 'var(--panel-2)' }}>
                            <div className="p-3 rounded-xl space-y-2">
                              <div className="flex flex-wrap justify-between items-center gap-2 text-xs">
                                <span className="font-extrabold t-text">{String(r.symbol)} · {horizon} Blueprint ({size.qty} sh · Risk {inr(size.riskRs)})</span>
                                <span className="t-muted">{r.reason}</span>
                                <span className={`font-bold num ${negEdge ? 't-red' : hist ? pnlClass(hist.net) : 't-muted'}`}>
                                  {hist ? `${negEdge ? '⚠ ' : ''}2Y Backtest (${horizon}): ${hist.wins}/${hist.trades} won · ${signed(hist.net)}` : '2Y Backtest: 0 triggers under active rules'}
                                </span>
                              </div>
                              <div className="grid grid-cols-2 sm:grid-cols-6 gap-2 text-[11px] num">
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Prev Close</span><b>₹{num(r.prev_close, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">{isPos ? '20D High (past)' : 'ORB Level'}</span><b>₹{num(r.trigger_price, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Stop Loss</span><b className="t-red">₹{num(r.stop_loss, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Target 1</span><b className="t-green">₹{num(r.target_1, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Target 2</span><b className="t-green">₹{num(r.target_2, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">{isPos ? 'CNC Capital' : 'MIS Margin (~5x)'}</span><b>{inr(size.margin)}</b></div>
                              </div>
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>
    </div>
  );
}

function LabTable({ title, labSection, activeVariant, note }) {
  const entries = Object.entries(labSection?.variants || {});
  const active = labSection?.variants?.[activeVariant];
  const recent = active?.recentTrades || [];
  const curve = active?.eqCurve || [];
  if (!entries.length) return null;
  const totalNet = Number(active?.all?.net || 0);

  return (
    <div className="space-y-3">
      {curve.length > 0 && (
        <EquityCurve
          curve={curve}
          title={`${title} · Cumulative Equity Curve (${activeVariant})`}
          net={totalNet}
          trades={active?.all?.trades}
          winRate={active?.all?.winRatePct}
          pf={active?.all?.profitFactor}
        />
      )}
      <Panel title={title} right={<Pill tone={labSection.activePassed ? 'green' : 'amber'}>{labSection.activePassed ? `VERIFIED PASS · ${activeVariant}` : 'LOCKED'}</Pill>}>
        <div className="space-y-3">
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Variant</th>
                  <th className="text-right">2025 N</th>
                  <th className="text-right">2025 Win%</th>
                  <th className="text-right">2025 Net</th>
                  <th className="text-right">2025 PF</th>
                  <th className="text-right">2026 N</th>
                  <th className="text-right">2026 Win%</th>
                  <th className="text-right">2026 Net (OOS)</th>
                  <th className="text-right">2026 PF</th>
                  <th className="text-right">Max DD</th>
                  <th>Gate</th>
                </tr>
              </thead>
              <tbody>
                {entries.map(([name, v]) => {
                  const d = v.design || {};
                  const c = v.check || {};
                  const isActive = name === activeVariant;
                  const dd = Math.max(Number(d.maxDrawdown || 0), Number(c.maxDrawdown || 0));
                  return (
                    <tr key={name} style={isActive ? { background: 'color-mix(in srgb, var(--accent) 8%, transparent)' } : undefined}>
                      <td className="font-bold t-text">{name} {isActive && <Pill tone="accent">ACTIVE</Pill>}</td>
                      <td className="num text-right">{d.trades}</td>
                      <td className="num text-right">{d.winRatePct != null ? `${d.winRatePct}%` : '—'}</td>
                      <td className={`num text-right font-bold ${pnlClass(d.net)}`}>{signed(d.net)}</td>
                      <td className="num text-right">{d.profitFactor ?? '—'}</td>
                      <td className="num text-right">{c.trades}</td>
                      <td className="num text-right">{c.winRatePct != null ? `${c.winRatePct}%` : '—'}</td>
                      <td className={`num text-right font-bold ${pnlClass(c.net)}`}>{signed(c.net)}</td>
                      <td className="num text-right">{c.profitFactor ?? '—'}</td>
                      <td className="num text-right t-muted">{inr(dd)}</td>
                      <td><Pill tone={v.pass ? 'green' : 'red'}>{v.pass ? 'PASS' : 'FAIL'}</Pill></td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {note && <div className="text-[11px] t-muted">{note}</div>}
          {recent.length > 0 && (
            <details className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              <summary className="cursor-pointer text-xs font-bold t-text">
                View last {recent.length} simulated {activeVariant} trades
              </summary>
              <div className="overflow-x-auto mt-3">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Entry</th><th>Exit Day</th><th>Stock</th><th className="text-right">Qty</th><th className="text-right">Entry ₹</th><th className="text-right">Exit ₹</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th></tr></thead>
                  <tbody>
                    {recent.map((t, i) => (
                      <tr key={i}>
                        <td>{t.day}</td>
                        <td>{t.exitDay || t.day}</td>
                        <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                        <td className="num text-right">{t.qty}</td>
                        <td className="num text-right">{num(t.entry, 2)}</td>
                        <td className="num text-right">{num(t.exit, 2)}</td>
                        <td>{t.exitReason}</td>
                        <td className="num text-right t-muted">{inr(t.charges)}</td>
                        <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{signed(t.net)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </details>
          )}
        </div>
      </Panel>
    </div>
  );
}

function CoreEquityChart({ curve = [] }) {
  const [hover, setHover] = useState(null);
  if (!curve.length) return null;
  const W = 740, H = 220, P = { l: 52, r: 16, t: 20, b: 28 };
  const allVals = curve.flatMap((p) => [p.core, p.cap8, p.cap5, p.nifty]).map(Number);
  const yMin = Math.min(80, ...allVals);
  const yMax = Math.max(120, ...allVals);
  const span = yMax - yMin || 1;
  const X = (i) => P.l + (i / Math.max(1, curve.length - 1)) * (W - P.l - P.r);
  const Y = (v) => P.t + (1 - (v - yMin) / span) * (H - P.t - P.b);
  const mk = (k) => curve.map((p, i) => `${i === 0 ? 'M' : 'L'}${X(i).toFixed(1)},${Y(Number(p[k])).toFixed(1)}`).join(' ');
  const iVal = curve.findIndex((p) => String(p.mo) >= '2022-01');
  const iOos = curve.findIndex((p) => String(p.mo) >= '2025-01');
  const last = curve[curve.length - 1];

  return (
    <div className="panel panel-pad rounded-2xl">
      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
        <div>
          <h4 className="text-sm font-extrabold t-text">10-Year Growth of ₹100 (2018 → Latest · After 0.372% RT Costs)</h4>
          <div className="text-[11px] t-muted">
            {hover ? (
              <b className="t-text">
                {hover.mo} · Core: ₹{num(hover.core, 0)} · Cap8%: ₹{num(hover.cap8, 0)} · Cap5%: ₹{num(hover.cap5, 0)} · NIFTYBEES: ₹{num(hover.nifty, 0)}
              </b>
            ) : (
              'Hover chart to inspect monthly equity values across all 3 market regimes'
            )}
          </div>
        </div>
        <div className="flex flex-wrap gap-3 text-[10px] font-bold">
          <span style={{ color: '#10b981' }}>● Core Raw (₹{num(last.core, 0)})</span>
          <span style={{ color: '#6366f1' }}>● DD-Cap 8% (₹{num(last.cap8, 0)})</span>
          <span style={{ color: '#06b6d4' }}>● DD-Cap 5% (₹{num(last.cap5, 0)})</span>
          <span className="t-muted">● NIFTYBEES (₹{num(last.nifty, 0)})</span>
        </div>
      </div>
      <svg
        viewBox={`0 0 ${W} ${H}`}
        className="w-full h-auto"
        onMouseMove={(e) => {
          const r = e.currentTarget.getBoundingClientRect();
          const relX = ((e.clientX - r.left) / r.width) * W - P.l;
          const idx = Math.max(0, Math.min(curve.length - 1, Math.round((relX / (W - P.l - P.r)) * (curve.length - 1))));
          setHover(curve[idx]);
        }}
        onMouseLeave={() => setHover(null)}
      >
        {[yMin, Math.round((yMin + yMax) / 2), yMax].map((v) => (
          <g key={v}>
            <line x1={P.l} x2={W - P.r} y1={Y(v)} y2={Y(v)} stroke="var(--panel-border)" strokeWidth="1" strokeDasharray="2 3" />
            <text x={P.l - 6} y={Y(v) + 4} textAnchor="end" fontSize="10" fill="var(--muted)">₹{Math.round(v)}</text>
          </g>
        ))}
        {iVal > 0 && (
          <g>
            <line x1={X(iVal)} x2={X(iVal)} y1={P.t} y2={H - P.b} stroke="#6366f1" strokeDasharray="4 4" strokeWidth="1" />
            <text x={X(iVal) + 3} y={P.t + 10} fontSize="9" fontWeight="bold" fill="#6366f1">2022 VAL</text>
          </g>
        )}
        {iOos > 0 && (
          <g>
            <line x1={X(iOos)} x2={X(iOos)} y1={P.t} y2={H - P.b} stroke="#f59e0b" strokeDasharray="4 4" strokeWidth="1" />
            <text x={X(iOos) + 3} y={P.t + 10} fontSize="9" fontWeight="bold" fill="#f59e0b">2025 OOS</text>
          </g>
        )}
        <path d={mk('nifty')} fill="none" stroke="#94a3b8" strokeWidth="1.6" strokeDasharray="4 3" />
        <path d={mk('cap5')} fill="none" stroke="#06b6d4" strokeWidth="2.0" />
        <path d={mk('cap8')} fill="none" stroke="#6366f1" strokeWidth="2.2" />
        <path d={mk('core')} fill="none" stroke="#10b981" strokeWidth="2.5" />
      </svg>
    </div>
  );
}

function CoreEnsembleTab({ data, isLoading, capital, setCapital, onRefresh, refreshing, paperBook, onPaperRebalance, rebalancing }) {
  const [ddProfile, setDdProfile] = useState('CAP_8');
  const [copied, setCopied] = useState(false);
  const admin = role() === 'ADMIN';

  if (isLoading) return <Empty>Computing 10-year NSE Core Ensemble across 217 stocks (2016 → latest)…</Empty>;
  if (!data || data.error) return <Empty>{data?.error || '10Y Core Ensemble data unavailable.'}</Empty>;

  const scalePct = Number(data.capScalesPct?.[ddProfile] ?? 100);
  const picks = data.picks || [];
  const pairs = data.pairs || [];
  const profiles = data.profiles || [];
  const yearly = data.yearly || [];
  const sleeves = data.sleeves || {};
  const scaledEqPct = (Number(data.equityAllocatedPct || 0) * scalePct) / 100;
  const liquidPct = Math.max(0, 100 - scaledEqPct);

  const copyPlan = () => {
    const lines = picks.map((p) => {
      const wt = (Number(p.weightPct) * scalePct) / 100;
      const amt = capital * (wt / 100);
      const qty = p.ltp > 0 ? Math.max(0, Math.floor(amt / p.ltp)) : 0;
      return `${String(p.symbol).replace('NSE:', '')} | Wt ${num(wt, 1)}% | ₹${Math.round(amt)} | Qty ${qty} @ ₹${num(p.ltp, 2)}`;
    });
    lines.push(`LIQUIDBEES / Cash | Wt ${num(liquidPct, 1)}% | ₹${Math.round(capital * liquidPct / 100)}`);
    navigator.clipboard?.writeText(`10Y Core Ensemble (${ddProfile}, ₹${capital})\n` + lines.join('\n'));
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };

  return (
    <div className="space-y-4">
      {/* Live Regime & Exposure Banner */}
      <div
        className="rounded-2xl px-4 py-3.5 flex flex-wrap items-center justify-between gap-3"
        style={{
          background: data.niftyBull200
            ? 'color-mix(in srgb, var(--green) 10%, var(--panel))'
            : 'color-mix(in srgb, var(--amber) 10%, var(--panel))',
          border: `1px solid ${data.niftyBull200 ? 'color-mix(in srgb, var(--green) 42%, transparent)' : 'color-mix(in srgb, var(--amber) 42%, transparent)'}`,
        }}
      >
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-black t-text uppercase">10Y Regime ({data.asOfDate}):</span>
            <Pill tone={data.niftyBull200 ? 'green' : 'amber'}>
              NIFTYBEES ₹{num(data.niftyPrice, 1)} {data.niftyBull200 ? '>' : '<='} EMA200 (₹{num(data.niftyEma200, 1)})
            </Pill>
            <Pill tone={Number(data.breadth50Pct) > 45 ? 'green' : 'amber'}>
              Breadth50: {num(data.breadth50Pct, 1)}% (10D {Number(data.breadthDelta10) >= 0 ? '+' : ''}{num(data.breadthDelta10, 1)})
            </Pill>
            <Pill tone={sleeves.sm60 === 'ON' ? 'green' : 'muted'}>SM60: {sleeves.sm60}</Pill>
            <Pill tone={sleeves.breadth === 'ON' ? 'green' : 'muted'}>Breadth: {sleeves.breadth}</Pill>
            <Pill tone={sleeves.sm90 === 'ON' ? 'green' : 'muted'}>SM90: {sleeves.sm90}</Pill>
            <Pill tone={sleeves.pairsTriggered > 0 ? 'accent' : 'muted'}>Pairs |Z|≥2: {sleeves.pairsTriggered}</Pill>
          </div>
          <div className="text-[11px] t-muted">
            Vol-scaled exposure for <b>{ddProfile.replace('_', ' ')}</b>: <b className="t-text">{num(scalePct, 0)}%</b> scale →{' '}
            <b className="t-green">{num(scaledEqPct, 1)}% Equities ({inr(capital * scaledEqPct / 100)})</b> ·{' '}
            <b className="t-text">{num(liquidPct, 1)}% LIQUIDBEES / Cash ({inr(capital * liquidPct / 100)})</b> · Realized 20D Core Vol: {num(data.coreVol20Pct, 1)}%
          </div>
        </div>
        <div className="flex flex-wrap items-center gap-2 text-[11px]">
          <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[['CAP_5', 'DD 5%'], ['CAP_8', 'DD 8%'], ['CAP_12', 'DD 12%'], ['UNSCALED', 'Raw']].map(([k, lbl]) => (
              <button key={k} onClick={() => setDdProfile(k)} className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${ddProfile === k ? 'btn-primary' : 't-muted'}`}>{lbl}</button>
            ))}
          </div>
          <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[[100000, '₹1L'], [500000, '₹5L'], [1000000, '₹10L'], [2000000, '₹20L']].map(([val, lbl]) => (
              <button key={val} onClick={() => setCapital(val)} className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${capital === val ? 'btn-primary' : 't-muted'}`}>{lbl}</button>
            ))}
          </div>
          {admin && (
            <button className="btn btn-primary text-xs" onClick={onRefresh} disabled={refreshing}>
              {refreshing ? 'Computing…' : 'Refresh'}
            </button>
          )}
        </div>
      </div>

      {/* Actionable Rebalance Allocation Table */}
      <Panel
        title={`Current Core Rebalance Portfolio · ${picks.length} Leaders (21D / 15D cadence)`}
        right={
          <div className="flex flex-wrap items-center gap-2">
            {admin && (
              <button
                onClick={() => onPaperRebalance(capital, ddProfile)}
                disabled={rebalancing}
                className="btn btn-primary text-[11px]"
              >
                {rebalancing ? 'Logging Paper…' : `Log Paper Rebalance (${ddProfile.replace('_', ' ')})`}
              </button>
            )}
            <button
              onClick={copyPlan}
              className="px-2.5 py-1 rounded-lg text-[11px] font-bold cursor-pointer t-text"
              style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}
            >
              {copied ? 'Copied Plan!' : 'Copy Rebalance Plan'}
            </button>
          </div>
        }
      >
        {!picks.length ? (
          <Empty>All momentum sleeves are currently in CASH / LIQUIDBEES (bear regime or weak breadth).</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Stock</th><th>Sector</th><th>Sleeves</th>
                  <th className="text-right">LTP ₹</th><th className="text-right">Wt %</th>
                  <th className="text-right">Alloc ₹</th><th className="text-right">Qty</th>
                  <th className="text-right">60D Ret</th><th className="text-right">Vol (Ann)</th>
                  <th className="text-right">Sharpe60</th><th className="text-right">% 52W Hi</th>
                </tr>
              </thead>
              <tbody>
                {picks.map((p) => {
                  const wt = (Number(p.weightPct) * scalePct) / 100;
                  const amt = capital * (wt / 100);
                  const qty = p.ltp > 0 ? Math.floor(amt / p.ltp) : 0;
                  return (
                    <tr key={p.symbol}>
                      <td className="font-bold t-text">{String(p.symbol).replace('NSE:', '')}</td>
                      <td><Pill tone="muted">{p.sector}</Pill></td>
                      <td className="text-[10px] font-bold t-muted">{(p.sleeves || []).join(' · ')}</td>
                      <td className="num text-right">{num(p.ltp, 2)}</td>
                      <td className="num text-right font-bold t-green">{num(wt, 1)}%</td>
                      <td className="num text-right">{inr(amt)}</td>
                      <td className="num text-right font-bold t-text">{qty}</td>
                      <td className={`num text-right font-bold ${pnlClass(p.ret60Pct)}`}>{Number(p.ret60Pct) >= 0 ? '+' : ''}{num(p.ret60Pct, 1)}%</td>
                      <td className="num text-right t-muted">{num(p.vol60Pct, 1)}%</td>
                      <td className="num text-right font-bold t-text">{num(p.sharpe60, 2)}</td>
                      <td className="num text-right t-muted">{num(p.near52Pct, 1)}%</td>
                    </tr>
                  );
                })}
                <tr style={{ background: 'var(--panel-2)' }}>
                  <td className="font-bold t-text">LIQUIDBEES / Cash</td>
                  <td><Pill tone="accent">SAFE</Pill></td>
                  <td className="text-[10px] font-bold t-muted">IDLE / BRAKE</td>
                  <td className="num text-right">—</td>
                  <td className="num text-right font-bold t-text">{num(liquidPct, 1)}%</td>
                  <td className="num text-right font-bold">{inr(capital * liquidPct / 100)}</td>
                  <td className="num text-right">—</td>
                  <td className="num text-right t-muted">~6%/yr</td>
                  <td className="num text-right t-muted">~0.5%</td>
                  <td className="num text-right">—</td>
                  <td className="num text-right">—</td>
                </tr>
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* Core Ensemble Paper Book (Strictly Paper-Only) */}
      <Panel
        title="Core Ensemble Paper Book (Track Live vs Backtest)"
        right={
          <div className="flex items-center gap-2 text-xs">
            <Pill tone="accent">{paperBook?.openCount || 0} open · {paperBook?.closedCount || 0} closed</Pill>
            <span className={`font-black num ${pnlClass(paperBook?.totalNet)}`}>{signed(paperBook?.totalNet || 0)}</span>
          </div>
        }
      >
        {!paperBook?.rows?.length ? (
          <Empty>No Core Ensemble paper rebalance logged yet — click <b>Log Paper Rebalance</b> above to snapshot today&apos;s target portfolio and track real fills vs 10Y backtest (paper-only).</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Date</th><th>Stock</th><th className="text-right">Qty</th><th className="text-right">Entry ₹</th><th className="text-right">LTP / Exit ₹</th><th>Next Rebal</th><th>Note</th><th className="text-right">Net P&amp;L</th></tr></thead>
              <tbody>
                {paperBook.rows.map((r) => (
                  <tr key={r.id}>
                    <td>{r.day}</td>
                    <td className="font-bold t-text">{String(r.symbol).replace('NSE:', '')}</td>
                    <td className="num text-right">{r.qty}</td>
                    <td className="num text-right">{num(r.entry, 2)}</td>
                    <td className="num text-right">{num(r.status === 'OPEN' ? r.ltp : r.exit, 2)}</td>
                    <td className="text-[11px] t-muted">{r.status === 'OPEN' ? r.max_hold_day : r.exit_reason}</td>
                    <td className="text-[10px] t-muted">{r.info}</td>
                    <td className={`num text-right font-bold ${pnlClass(r.status === 'OPEN' ? r.unrealized : r.net)}`}>
                      {signed(r.status === 'OPEN' ? r.unrealized : r.net)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* 10-Year Multi-Line Equity Curve */}
      <CoreEquityChart curve={data.eqCurve || []} />

      {/* DD-Cap Comparison Table */}
      <Panel title="10-Year Drawdown-Cap Profiles (2018 → Latest · Design 18–21 | Val 22–24 | OOS 25–26)" right={<span className="text-[11px] t-muted">{data.symbolsLoaded} stocks · {data.daysLoaded} days</span>}>
        <div className="overflow-x-auto">
          <table className="table-crystal text-xs">
            <thead>
              <tr>
                <th>Profile</th><th className="text-right">CAGR</th><th className="text-right">Max DD</th>
                <th className="text-right">Sharpe</th><th className="text-right">Sortino</th><th className="text-right">Calmar</th>
                <th className="text-right">18–21</th><th className="text-right">22–24</th><th className="text-right">25–26 OOS</th>
                <th className="text-right">Med Mo</th><th className="text-right">≥3% Mo</th>
              </tr>
            </thead>
            <tbody>
              {profiles.map((r) => (
                <tr key={r.key} style={r.key === ddProfile ? { background: 'color-mix(in srgb, var(--accent) 9%, transparent)' } : undefined}>
                  <td className="font-bold t-text">{r.label} {r.key === ddProfile && <Pill tone="accent">SELECTED</Pill>}</td>
                  <td className={`num text-right font-bold ${pnlClass(r.cagr)}`}>{num(r.cagr, 1)}%</td>
                  <td className="num text-right t-red">{num(r.mdd, 1)}%</td>
                  <td className="num text-right font-bold">{num(r.sharpe, 2)}</td>
                  <td className="num text-right">{num(r.sortino, 2)}</td>
                  <td className="num text-right font-bold">{num(r.calmar, 2)}</td>
                  <td className={`num text-right ${pnlClass(r.desCagr)}`}>{num(r.desCagr, 1)}%</td>
                  <td className={`num text-right ${pnlClass(r.valCagr)}`}>{num(r.valCagr, 1)}%</td>
                  <td className={`num text-right font-bold ${pnlClass(r.oosCagr)}`}>{num(r.oosCagr, 1)}%</td>
                  <td className="num text-right">{num(r.medMo, 2)}%</td>
                  <td className="num text-right t-muted">{num(r.pct3pMo, 1)}%</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="text-[11px] t-muted mt-2">{data.caveat}</div>
      </Panel>

      {/* Year-by-Year + Pairs Stat-Arb Radar */}
      <div className="grid lg:grid-cols-2 gap-4">
        <Panel title="Year-by-Year Consistency (2018–2026)">
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr><th>Year</th><th className="text-right">Core Raw</th><th className="text-right">DD-Cap 8%</th><th className="text-right">DD-Cap 5%</th><th className="text-right">NIFTYBEES</th></tr>
              </thead>
              <tbody>
                {yearly.map((y) => (
                  <tr key={y.year}>
                    <td className="font-bold t-text">{y.year}</td>
                    <td className={`num text-right font-bold ${pnlClass(y.core?.ret)}`}>{Number(y.core?.ret) >= 0 ? '+' : ''}{num(y.core?.ret, 1)}% <span className="t-muted font-normal">({num(y.core?.mdd, 1)}%)</span></td>
                    <td className={`num text-right font-bold ${pnlClass(y.cap8?.ret)}`}>{Number(y.cap8?.ret) >= 0 ? '+' : ''}{num(y.cap8?.ret, 1)}% <span className="t-muted font-normal">({num(y.cap8?.mdd, 1)}%)</span></td>
                    <td className={`num text-right font-bold ${pnlClass(y.cap5?.ret)}`}>{Number(y.cap5?.ret) >= 0 ? '+' : ''}{num(y.cap5?.ret, 1)}% <span className="t-muted font-normal">({num(y.cap5?.mdd, 1)}%)</span></td>
                    <td className={`num text-right ${pnlClass(y.nifty?.ret)}`}>{Number(y.nifty?.ret) >= 0 ? '+' : ''}{num(y.nifty?.ret, 1)}% <span className="t-muted font-normal">({num(y.nifty?.mdd, 1)}%)</span></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>

        <Panel title="Pairs Stat-Arb Live Radar (15 Same-Sector NSE Pairs)" right={<Pill tone={sleeves.pairsTriggered > 0 ? 'green' : 'muted'}>{sleeves.pairsTriggered} Active |Z|≥2</Pill>}>
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Pair</th><th className="text-right">LTP A / B</th><th className="text-right">60D Z</th><th>Signal</th></tr></thead>
              <tbody>
                {pairs.slice(0, 10).map((pr) => (
                  <tr key={pr.pair} style={pr.triggered ? { background: 'var(--green-soft)' } : undefined}>
                    <td className="font-bold t-text">{pr.pair}</td>
                    <td className="num text-right t-muted">₹{num(pr.ltpA, 0)} / ₹{num(pr.ltpB, 0)}</td>
                    <td className={`num text-right font-bold ${Math.abs(Number(pr.zScore)) >= 2 ? 't-green' : 't-muted'}`}>{Number(pr.zScore) >= 0 ? '+' : ''}{num(pr.zScore, 2)}σ</td>
                    <td><Pill tone={pr.triggered ? 'green' : 'muted'}>{pr.signal}</Pill></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>
      </div>
    </div>
  );
}

function MonthlyFnoTab({ data, isLoading, onRefresh, refreshing }) {
  const [lots, setLots] = useState(1);
  const [copiedCode, setCopiedCode] = useState(null);
  const [pbMsg, setPbMsg] = useState(null);
  const qc = useQueryClient();
  const admin = role() === 'ADMIN';
  const paperQ = useQuery({
    queryKey: ['movers-fno-monthly-paper'],
    queryFn: () => client.get('/movers/fno-monthly/paper').then((r) => r.data),
    refetchInterval: 60000,
  });
  const enterMut = useMutation({
    mutationFn: () => client.post(`/movers/fno-monthly/paper-enter?lots=${lots}`).then((r) => r.data),
    onSuccess: (res) => {
      setPbMsg(res?.ok ? { ok: true, text: `Opened M4 paper spread (${lots} lot${lots > 1 ? 's' : ''}) for ${res.opened?.expiry}` } : { ok: false, text: res?.error || 'Could not open' });
      qc.invalidateQueries({ queryKey: ['movers-fno-monthly-paper'] });
    },
    onError: (e) => setPbMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
  });

  if (isLoading) return <Empty>Loading live NIFTY monthly chain &amp; 2022–2026 fo_bhavcopy backtest…</Empty>;
  if (!data || data.error) return <Empty>{data?.error || 'Monthly F&O data unavailable.'}</Empty>;

  const cards = data.liveCards || [];
  const bt = data.backtest || [];
  const yearly = data.yearly || [];
  const pb = paperQ.data || {};
  const pbOpen = pb.open || [];
  const pbClosed = pb.closed || [];

  return (
    <div className="space-y-4">
      <Panel
        title="M4 Monthly Bull Put Spread · Paper Book"
        right={(
          <div className="flex items-center gap-2 text-xs">
            <Pill tone="green">PAPER ONLY</Pill>
            {admin && (
              <button
                className="btn btn-primary text-xs"
                onClick={() => enterMut.mutate()}
                disabled={enterMut.isPending}
              >
                {enterMut.isPending ? 'Opening…' : `Start M4 Paper (${lots} lot${lots > 1 ? 's' : ''})`}
              </button>
            )}
          </div>
        )}
      >
        <div className="flex flex-wrap gap-4 text-xs mb-2 num">
          <span className="t-muted">Open: <b className="t-text">{pbOpen.length}</b></span>
          <span className="t-muted">Unrealized: <b className={pnlClass(pb.unrealizedNet)}>{signed(pb.unrealizedNet || 0)}</b></span>
          <span className="t-muted">Realized: <b className={pnlClass(pb.realizedNet)}>{signed(pb.realizedNet || 0)}</b></span>
          <span className="t-muted">Closed: <b className="t-text">{pbClosed.length}</b> ({pb.wins || 0} wins)</span>
        </div>
        {pbMsg && (
          <div className="text-xs mb-2 font-semibold" style={{ color: pbMsg.ok ? 'var(--green)' : 'var(--red)' }}>{pbMsg.text}</div>
        )}
        {pbOpen.length === 0 ? (
          <div className="text-xs t-muted">No open M4 paper spread yet. Auto-opens 1 lot at 09:40 IST when NIFTY &gt; EMA50 and DTE 20–36, or click Start M4 Paper above.</div>
        ) : (
          <div className="grid md:grid-cols-2 gap-2.5">
            {pbOpen.map((p) => (
              <div key={p.id} className="rounded-xl p-3 text-xs num" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                <div className="flex items-center justify-between gap-2">
                  <span className="font-black t-text">{p.id} · {p.lots} lot{p.lots > 1 ? 's' : ''}</span>
                  <span className="font-extrabold" style={{ color: (p.unrealizedRs || 0) >= 0 ? 'var(--green)' : 'var(--red)' }}>{signed(p.unrealizedRs || 0)}</span>
                </div>
                <div className="text-[11px] t-muted mt-1">
                  Entry {p.entryDate} · Credit {num(p.creditPts, 2)} pts · Mark debit {p.markDebitPts != null ? num(p.markDebitPts, 2) : '—'} pts · {p.dteLeft ?? '—'} DTE left
                </div>
                <div className="text-[11px] t-muted mt-0.5">
                  Max Profit <b className="t-green">{inr(p.maxProfitRs)}</b> · Max Loss <b className="t-red">{inr(p.maxLossRs)}</b> · BE ₹{num(p.breakevenLow, 0)}
                </div>
              </div>
            ))}
          </div>
        )}
      </Panel>
      <div
        className="rounded-2xl px-4 py-3.5 flex flex-wrap items-center justify-between gap-3"
        style={{
          background: data.dteWindow
            ? 'color-mix(in srgb, var(--green) 10%, var(--panel))'
            : 'var(--panel)',
          border: `1px solid ${data.dteWindow ? 'color-mix(in srgb, var(--green) 42%, transparent)' : 'var(--panel-border)'}`,
        }}
      >
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-black t-text uppercase">NIFTY Monthly F&amp;O ({data.targetExpiry || '—'} · {data.targetDte} DTE):</span>
            <Pill tone={data.niftyBull50 ? 'green' : 'amber'}>NIFTY {num(data.nifty, 0)} {data.niftyBull50 ? '>' : '<='} EMA50 ({num(data.ema50, 0)})</Pill>
            <Pill tone={data.vixOk ? 'green' : 'red'}>VIX {num(data.vix, 1)}</Pill>
            <Pill tone={data.dteWindow ? 'green' : 'amber'}>{data.dteWindow ? '20–36 DTE OPEN' : 'WAIT WINDOW'}</Pill>
            <span className="text-[10px] t-muted">Quotes as of {data.quoteDate} · 1 lot = {data.lotSize} qty</span>
          </div>
          <div className="text-[11px] t-muted">
            <b>Collateral-stack rule:</b> Keep F&amp;O at <b>1–2 lots</b> on pledged `10Y Core` / `LIQUIDBEES` margin (leave ≥70% buffer). <b>Never sell weekly hold-to-expiry condors/BPS.</b>
          </div>
        </div>
        <div className="flex items-center gap-2 text-[11px]">
          <span className="t-muted font-bold">Lots:</span>
          <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[1, 2, 3].map((n) => (
              <button key={n} onClick={() => setLots(n)} className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${lots === n ? 'btn-primary' : 't-muted'}`}>{n}</button>
            ))}
          </div>
          {admin && (
            <button className="btn btn-primary text-xs" onClick={onRefresh} disabled={refreshing}>
              {refreshing ? 'Refreshing…' : 'Refresh'}
            </button>
          )}
        </div>
      </div>

      <div className="grid lg:grid-cols-3 gap-3.5">
        {cards.map((c) => {
          const legs = c.legs || [];
          const copyLegs = () => {
            const txt = `${c.code} ${c.title} | Exp ${c.expiry} | Lots: ${lots} (${lots * (data.lotSize || 65)} qty)\n`
              + legs.map((l) => `${l.action} NIFTY ${c.expiry} ${l.strike} ${l.type} @ ₹${l.ltp}`).join('\n')
              + `\nCredit: ${c.creditPts} pts | Max Prof: ₹${(c.maxProfitRs || 0) * lots} | Max Loss: ₹${(c.maxLossRs || 0) * lots}`;
            navigator.clipboard?.writeText(txt);
            setCopiedCode(c.code);
            setTimeout(() => setCopiedCode(null), 1600);
          };
          return (
            <div
              key={c.code}
              className="panel panel-pad rounded-2xl stokr-card-lift"
              style={{ borderColor: c.ready ? 'color-mix(in srgb, var(--green) 50%, transparent)' : 'var(--panel-border)' }}
            >
              <div className="flex items-start justify-between gap-2">
                <div>
                  <div className="flex items-center gap-2">
                    <span className="text-base font-black t-text">{c.code}</span>
                    <Pill tone={c.ready ? 'green' : 'muted'}>{c.verdict}</Pill>
                  </div>
                  <div className="text-[11px] t-muted mt-0.5">{c.title}</div>
                </div>
                {legs.length > 0 && (
                  <button
                    onClick={copyLegs}
                    className="px-2 py-0.5 rounded-md text-[10px] font-bold cursor-pointer t-muted"
                    style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}
                  >
                    {copiedCode === c.code ? 'Copied!' : 'Copy'}
                  </button>
                )}
              </div>

              {legs.length > 0 && (
                <>
                  <div className="mt-2.5 space-y-1 text-[11px] num">
                    {legs.map((l, idx) => (
                      <div key={idx} className="flex items-center justify-between px-2 py-1 rounded-md" style={{ background: 'var(--panel-2)' }}>
                        <span>
                          <b className={l.action === 'SELL' ? 't-red' : 't-green'}>{l.action}</b>{' '}
                          <b className="t-text">{Math.round(l.strike)} {l.type}</b>
                        </span>
                        <span className="t-muted">₹{num(l.ltp, 2)}</span>
                      </div>
                    ))}
                  </div>
                  <div className="grid grid-cols-3 gap-2 text-[10px] mt-2.5 pt-2 border-t num" style={{ borderColor: 'var(--panel-border)' }}>
                    <div><span className="t-muted block">Max Profit</span><b className="t-green">{inr((c.maxProfitRs || 0) * lots)}</b></div>
                    <div><span className="t-muted block">Max Loss</span><b className="t-red">{inr((c.maxLossRs || 0) * lots)}</b></div>
                    <div className="text-right"><span className="t-muted block">Est. Margin</span><b className="t-text">{inr((c.estMarginRs || 0) * lots)}</b></div>
                  </div>
                  <div className="text-[10px] t-muted mt-2 num">
                    Net Credit: <b className="t-text">{num(c.creditPts, 1)} pts</b> · Breakeven:{' '}
                    <b className="t-text">{c.breakevenLow}{c.breakevenHigh ? ` – ${c.breakevenHigh}` : ' (downside)'}</b>
                  </div>
                </>
              )}
              <div className="text-[10px] t-muted mt-1.5">{c.reason}</div>
            </div>
          );
        })}
      </div>

      <div className="grid lg:grid-cols-2 gap-4">
        <Panel title="2022–2026 Real Backtest (fo_bhavcopy · 1 Lot = 65 Qty)">
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Strategy</th><th className="text-right">N</th><th className="text-right">Win%</th><th className="text-right">PF</th><th className="text-right">5Y Net</th><th className="text-right">Max DD</th></tr></thead>
              <tbody>
                {bt.map((r) => (
                  <tr key={r.code} style={r.avoid ? { background: 'color-mix(in srgb, var(--red) 8%, transparent)' } : undefined}>
                    <td className={`font-bold ${r.avoid ? 't-red' : 't-text'}`}>{r.label}</td>
                    <td className="num text-right">{r.trades}</td>
                    <td className="num text-right">{num(r.winPct, 1)}%</td>
                    <td className="num text-right font-bold">{num(r.pf, 2)}</td>
                    <td className={`num text-right font-bold ${pnlClass(r.net)}`}>{signed(r.net)}</td>
                    <td className="num text-right t-muted">{inr(r.maxDd)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="text-[10px] t-muted mt-2">{data.note}</div>
        </Panel>

        <Panel title="Year-by-Year P&L (1 Lot, Qty=65)">
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Year</th><th className="text-right">M4 BPS</th><th className="text-right">M2 IC</th><th className="text-right">M1 Wide</th><th className="text-right">W1 Weekly (Avoid)</th></tr></thead>
              <tbody>
                {yearly.map((y) => (
                  <tr key={y.year}>
                    <td className="font-bold t-text">{y.year}</td>
                    <td className={`num text-right font-bold ${pnlClass(y.m4)}`}>{signed(y.m4)}</td>
                    <td className={`num text-right font-bold ${pnlClass(y.m2)}`}>{signed(y.m2)}</td>
                    <td className={`num text-right ${pnlClass(y.m1)}`}>{signed(y.m1)}</td>
                    <td className={`num text-right ${pnlClass(y.w1)}`}>{signed(y.w1)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>
      </div>
    </div>
  );
}

export default function MoversPositions() {
  const qc = useQueryClient();
  const [desk, setDesk] = useState('CORE');
  const [busyScan, setBusyScan] = useState(false);
  const [refreshingLab, setRefreshingLab] = useState(false);
  const [refreshingCore, setRefreshingCore] = useState(false);
  const [refreshingFno, setRefreshingFno] = useState(false);
  const [rebalancingCore, setRebalancingCore] = useState(false);
  const [capital, setCapital] = useState(1000000);
  const [riskPct, setRiskPct] = useState(0.5);
  const admin = role() === 'ADMIN';

  const st = useQuery({
    queryKey: ['movers-status'],
    queryFn: () => client.get('/movers/status').then((r) => r.data),
    refetchInterval: 8000,
  });
  const tr = useQuery({
    queryKey: ['movers-trades'],
    queryFn: () => client.get('/movers/trades?days=90').then((r) => r.data),
    refetchInterval: 15000,
  });
  const bt = useQuery({
    queryKey: ['movers-backtest'],
    queryFn: () => client.get('/movers/backtest', { timeout: 120000 }).then((r) => r.data),
    staleTime: 30 * 60000,
  });
  const core = useQuery({
    queryKey: ['movers-core'],
    queryFn: () => client.get('/movers/core', { timeout: 120000 }).then((r) => r.data),
    staleTime: 30 * 60000,
  });
  const corePaper = useQuery({
    queryKey: ['movers-core-paper'],
    queryFn: () => client.get('/movers/core/paper').then((r) => r.data),
    refetchInterval: 20000,
  });
  const fno = useQuery({
    queryKey: ['movers-fno-monthly'],
    queryFn: () => client.get('/movers/fno-monthly', { timeout: 120000 }).then((r) => r.data),
    staleTime: 30 * 60000,
  });

  const d = st.data || {};
  const intradaySum = d.summary || {};
  const swingSum = d.swingSummary || {};
  const intradayScans = d.scans || [];
  const swingScans = d.swingScans || [];
  const openTrades = d.openTrades || [];
  const trades = tr.data || [];
  const closedTrades = trades.filter((t) => t.status === 'CLOSED');
  const closedNetAll = closedTrades.reduce((a, t) => a + Number(t.net || 0), 0);
  const closedWinsAll = closedTrades.filter((t) => Number(t.net || 0) > 0).length;

  const btData = bt.data || {};
  const activeIntraName = d.activeVariant || btData.activeVariant || 'D6_ORB_EOD_RIDE';
  const activeSwingName = d.activeSwingVariant || btData.activeSwingVariant || 'P10_DELIV1_SL28_BULL';
  const intraVariant = btData.variants?.[activeIntraName];
  const swingVariant = btData.swingLab?.variants?.[activeSwingName];
  const intraOos = intraVariant?.check;
  const intraDes = intraVariant?.design;
  const swingOos = swingVariant?.check;
  const swingDes = swingVariant?.design;
  const intraAll = intraVariant?.all;
  const swingAll = swingVariant?.all;

  const combined2YrBacktest = (Number(intraDes?.net || 0) + Number(intraOos?.net || 0)
    + Number(swingDes?.net || 0) + Number(swingOos?.net || 0));
  const combinedPaperNet = closedNetAll + Number(d.openUnrealized || 0);
  const totalClosed = closedTrades.length;
  const totalWins = closedWinsAll;

  async function triggerScan(target) {
    setBusyScan(true);
    try {
      await client.post(`/movers/scan-now?phase=${target}`, null, { timeout: 120000 });
      await qc.invalidateQueries({ queryKey: ['movers-status'] });
      await qc.invalidateQueries({ queryKey: ['movers-trades'] });
    } finally {
      setBusyScan(false);
    }
  }

  async function refreshLab() {
    setRefreshingLab(true);
    try {
      const fresh = await client.get('/movers/backtest?refresh=true', { timeout: 120000 }).then((r) => r.data);
      qc.setQueryData(['movers-backtest'], fresh);
      await qc.invalidateQueries({ queryKey: ['movers-status'] });
    } finally {
      setRefreshingLab(false);
    }
  }

  async function refreshCore() {
    setRefreshingCore(true);
    try {
      const fresh = await client.get('/movers/core?refresh=true', { timeout: 120000 }).then((r) => r.data);
      qc.setQueryData(['movers-core'], fresh);
    } finally {
      setRefreshingCore(false);
    }
  }

  async function refreshFno() {
    setRefreshingFno(true);
    try {
      const fresh = await client.get('/movers/fno-monthly?refresh=true', { timeout: 120000 }).then((r) => r.data);
      qc.setQueryData(['movers-fno-monthly'], fresh);
    } finally {
      setRefreshingFno(false);
    }
  }

  async function runCorePaperRebalance(cap, prof) {
    setRebalancingCore(true);
    try {
      const out = await client.post(`/movers/core/paper-rebalance?capital=${cap}&profile=${prof}`, null, { timeout: 60000 }).then((r) => r.data);
      qc.setQueryData(['movers-core-paper'], out.paperBook);
      await qc.invalidateQueries({ queryKey: ['movers-trades'] });
    } finally {
      setRebalancingCore(false);
    }
  }

  return (
    <div className="space-y-4">
      <section
        className="rounded-3xl p-5 md:p-6 relative overflow-hidden"
        style={{
          background: 'linear-gradient(135deg, #0b1120 0%, #15213d 58%, #0b3b36 100%)',
          border: '1px solid rgba(52, 211, 153, 0.28)',
          boxShadow: '0 22px 50px -20px rgba(15, 23, 42, 0.72)',
        }}
      >
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div className="flex items-center gap-4">
            <HeroRing
              value={combined2YrBacktest > 0 ? 100 : 0}
              label={combined2YrBacktest ? signed(combined2YrBacktest) : 'PASS'}
              sub="2-YR OOS NET"
              color={d.paperTrades || d.swingTrades ? '#34d399' : '#fbbf24'}
            />
            <div>
              <div className="flex flex-wrap items-center gap-2 mb-2">
                <HeroBadge tone={d.paperTrades || d.swingTrades ? 'green' : 'amber'} live={Boolean(d.marketOpen)}>
                  {d.paperTrades || d.swingTrades ? 'PAPER LIVE · BOTH VERIFIED' : 'VERIFYING GATE'}
                </HeroBadge>
                <HeroBadge tone="indigo">INTRADAY MIS + SWING CNC</HeroBadge>
                <HeroBadge tone={d.niftyBull ? 'green' : 'amber'}>
                  {d.niftyBull === false ? 'NIFTY <= EMA50 (CAUTION)' : 'NIFTY BULL REGIME'}
                </HeroBadge>
                {d.vix != null && <HeroBadge tone={d.vix <= 21 ? 'slate' : 'red'}>VIX {num(d.vix, 1)}</HeroBadge>}
              </div>
              <h2 className="text-xl font-black text-white tracking-tight">
                Institutional Delivery + Momentum Desk
              </h2>
              <p className="text-xs mt-1 max-w-2xl" style={{ color: 'rgba(226, 232, 240, 0.85)' }}>
                <b>Intraday ({activeIntraName} · 45 F&amp;O stocks):</b> 09:15 ORB break (09:20–09:45), Delivery ≥ 1.20x, BE trail at +1.0R, ride to 15:10 EOD (no 2.5R cap).{' '}
                <b>Positional ({activeSwingName} · 180 NSE stocks):</b> EOD close &gt; past 20D High + RS ≥ +2% + Delivery ≥ 1.00x (A+: ≥ 1.20x &amp; RS ≥ +6%), 2.8 ATR stop / 3.22 ATR trail.
              </p>
            </div>
          </div>

          {admin && (
            <button
              onClick={() => triggerScan('ALL')}
              disabled={busyScan}
              className="px-4 py-2 rounded-xl text-xs font-extrabold transition cursor-pointer"
              style={{ background: '#10b981', color: '#052e16', boxShadow: '0 6px 18px rgba(16,185,129,0.35)' }}
            >
              {busyScan ? 'Scanning Kite + NSE…' : 'Scan Both Desks Now'}
            </button>
          )}
        </div>

        <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 mt-5">
          <GlassStat
            label="Intraday 2Y Backtest (MIS)"
            value={intraDes && intraOos ? Number(intraDes.net) + Number(intraOos.net) : 0}
            money
            sub={intraOos ? `${intraAll?.trades ?? '—'} trades · 2026 OOS ${signed(intraOos.net)} (PF ${intraOos.profitFactor})` : 'Loading 2025 vs 2026…'}
          />
          <GlassStat
            label="Positional 2Y Backtest (CNC)"
            value={swingDes && swingOos ? Number(swingDes.net) + Number(swingOos.net) : 0}
            money
            sub={swingOos ? `${swingAll?.trades ?? '—'} trades · 2026 OOS ${signed(swingOos.net)} (PF ${swingOos.profitFactor})` : 'Loading 180 stocks…'}
          />
          <GlassStat
            label="Live Paper Net P&L"
            value={combinedPaperNet}
            money
            sub={`${totalClosed} closed (${totalWins} won) · ${openTrades.length} active`}
          />
          <GlassStat
            label="Confirmed / Watchlist"
            value={swingScans.filter((x) => parseVerdict(x).isConfirmed).length + intradayScans.filter((x) => parseVerdict(x).isConfirmed).length}
            sub={`${swingScans.filter((x) => x.status !== 'SKIPPED').length} swing · ${intradayScans.filter((x) => x.status !== 'SKIPPED').length} intraday active`}
            toneColor="#93c5fd"
          />
        </div>
        {d.problem && <div className="mt-3 text-xs font-bold text-amber-300">⚠ {d.problem}</div>}
      </section>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="inline-flex p-1 rounded-2xl gap-1" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
          {[
            ['CORE', '🧠 10Y Core Ensemble'],
            ['POSITIONAL', `📈 Positional Swing 5–15D (${swingScans.filter((x) => x.status !== 'SKIPPED').length})`],
            ['INTRADAY', `⚡ Intraday MIS 09:20 (${intradayScans.filter((x) => x.status !== 'SKIPPED').length})`],
            ['FNO', '📅 Monthly F&O (M4/M2)'],
            ['LAB', '🧪 2-Year OOS Backtest Lab'],
          ].map(([k, lbl]) => (
            <button
              key={k}
              onClick={() => setDesk(k)}
              className="px-3.5 py-2 rounded-xl text-xs font-extrabold transition cursor-pointer"
              style={desk === k
                ? { background: 'linear-gradient(135deg, var(--accent), var(--accent-2))', color: '#fff', boxShadow: '0 4px 12px color-mix(in srgb, var(--accent) 30%, transparent)' }
                : { color: 'var(--text-2)' }}
            >
              {lbl}
            </button>
          ))}
        </div>
        <div className="text-xs t-muted">
          {desk === 'CORE'
            ? '217 NSE stocks · 2018–2026 · Sharpe-Mom + Breadth + Pairs + 6% Cash (DD Caps 5–12%)'
            : desk === 'POSITIONAL'
            ? 'Top 180 NSE stocks (≥ ₹50 Cr/day, ETFs excluded) · Official NSE Delivery data'
            : desk === 'INTRADAY'
              ? `${intradayScans.length || 45} liquid F&O stocks · 09:08 pre-open gap & 09:20–09:44 ORB polling`
              : 'Real 2025 Design vs untouched 2026 Check after full MIS/CNC taxes + 10 bps RT slippage'}
        </div>
      </div>

      {openTrades.length > 0 && (
        <Panel title="Active paper positions (Core + Positional + Intraday)" right={<Pill tone="green" live>LIVE TRACKING · LTP-SAFE</Pill>}>
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Horizon</th><th>Stock</th><th>Side</th><th>Entered</th><th className="text-right">Qty</th>
                  <th className="text-right">Entry ₹</th><th className="text-right">LTP ₹</th>
                  <th className="text-right">Stop</th><th className="text-right">Target</th>
                  <th>Hold Until</th><th>Basis / Rule</th><th className="text-right">Unrealized Net</th>
                </tr>
              </thead>
              <tbody>
                {openTrades.map((t) => (
                  <tr key={t.id}>
                    <td><Pill tone={t.horizon === 'POSITIONAL' ? 'accent' : t.horizon === 'CORE_ENS' ? 'muted' : 'green'}>{t.horizon || 'INTRADAY'}</Pill></td>
                    <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="text-[11px] t-muted num whitespace-nowrap">{String(t.entry_at || t.day || '—').slice(0, 16)}</td>
                    <td className="num text-right">{t.qty}</td>
                    <td className="num text-right">{num(t.entry, 2)}</td>
                    <td className="num text-right font-bold t-text">{t.ltp != null ? num(t.ltp, 2) : '—'}</td>
                    <td className="num text-right t-red">{num(t.stop, 2)}</td>
                    <td className="num text-right t-green">{num(t.target, 2)}</td>
                    <td className="text-xs t-muted whitespace-nowrap">{t.max_hold_day || '15:10 today'}</td>
                    <td className="text-[10px] t-muted max-w-[230px] truncate" title={t.info || ''}>{t.info || '—'}</td>
                    <td className={`num text-right font-extrabold ${pnlClass(t.unrealized)}`}>{signed(t.unrealized)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="text-[10px] t-muted mt-2">
            Pre-open/wide quotes mark safely to <b>LTP</b> (never crossed +10% pre-open bids). Exits execute automatically on stop, target, horizon expiry, or rebalance.
          </div>
        </Panel>
      )}

      <Panel
        title={`Paper Trade History (Closed · ${closedTrades.length})`}
        right={<span className="text-xs t-muted num">Win {closedWinsAll}/{closedTrades.length} · Net <b className={pnlClass(closedNetAll)}>{signed(closedNetAll)}</b></span>}
      >
        {closedTrades.length === 0 ? (
          <Empty>No closed trades in `mover_trades` yet (last 90d). Open positions above automatically move here with exact exit timestamp, reason, charges, and net P&amp;L once closed.</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Horizon</th><th>Stock</th><th>Side</th><th>Entered</th><th className="text-right">Entry ₹</th>
                  <th>Exited</th><th className="text-right">Exit ₹</th><th>Reason</th>
                  <th className="text-right">Qty</th><th className="text-right">Charges</th>
                  <th>Basis / Rule</th><th className="text-right">Net ₹</th>
                </tr>
              </thead>
              <tbody>
                {closedTrades.map((t) => (
                  <tr key={t.id}>
                    <td><Pill tone={t.horizon === 'POSITIONAL' ? 'accent' : t.horizon === 'CORE_ENS' ? 'muted' : 'green'}>{t.horizon || 'INTRADAY'}</Pill></td>
                    <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="text-[11px] t-muted num whitespace-nowrap">{String(t.entry_at || t.day || '—').slice(0, 16)}</td>
                    <td className="num text-right">{num(t.entry, 2)}</td>
                    <td className="text-[11px] t-muted num whitespace-nowrap">{String(t.exit_at || '—').slice(0, 16)}</td>
                    <td className="num text-right">{t.exit != null ? num(t.exit, 2) : '—'}</td>
                    <td className="text-[11px] t-muted">{t.exit_reason || '—'}</td>
                    <td className="num text-right">{t.qty}</td>
                    <td className="num text-right t-muted">{t.charges != null ? inr(t.charges) : '—'}</td>
                    <td className="text-[10px] t-muted max-w-[200px] truncate" title={t.info || ''}>{t.info || '—'}</td>
                    <td className={`num text-right font-extrabold ${pnlClass(t.net)}`}>{signed(t.net)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {desk === 'CORE' && (
        <CoreEnsembleTab
          data={core.data}
          isLoading={core.isLoading}
          capital={capital}
          setCapital={setCapital}
          onRefresh={refreshCore}
          refreshing={refreshingCore}
          paperBook={corePaper.data}
          onPaperRebalance={runCorePaperRebalance}
          rebalancing={rebalancingCore}
        />
      )}

      {desk === 'FNO' && (
        <MonthlyFnoTab
          data={fno.data}
          isLoading={fno.isLoading}
          onRefresh={refreshFno}
          refreshing={refreshingFno}
        />
      )}

      {desk === 'POSITIONAL' && (
        <div className="space-y-4">
          <ScannerDesk
            rows={swingScans}
            horizon="POSITIONAL"
            dayLabel={d.swingDay || 'latest'}
            isLoading={st.isLoading}
            busyScan={busyScan}
            onScan={() => triggerScan('SWING')}
            niftyBull={d.niftyBull}
            niftyBull200={d.niftyBull200}
            vix={d.vix}
            bySymbol={swingVariant?.bySymbol || {}}
            sectorMap={d.sectorMap || {}}
            capital={capital}
            setCapital={setCapital}
            riskPct={riskPct}
            setRiskPct={setRiskPct}
          />
          {swingVariant?.eqCurve?.length > 0 && (
            <EquityCurve
              curve={swingVariant.eqCurve}
              title={`Positional Swing 2-Year Equity Curve (${activeSwingName} · CNC)`}
              net={swingVariant.all?.net}
              trades={swingVariant.all?.trades}
              winRate={swingVariant.all?.winRatePct}
              pf={swingVariant.all?.profitFactor}
            />
          )}
        </div>
      )}

      {desk === 'INTRADAY' && (
        <div className="space-y-4">
          <ScannerDesk
            rows={intradayScans}
            horizon="INTRADAY"
            dayLabel={d.scanDay || 'today'}
            isLoading={st.isLoading}
            busyScan={busyScan}
            onScan={() => triggerScan('INTRADAY')}
            niftyBull={d.niftyBull}
            niftyBull200={d.niftyBull200}
            vix={d.vix}
            bySymbol={intraVariant?.bySymbol || {}}
            sectorMap={d.sectorMap || {}}
            capital={capital}
            setCapital={setCapital}
            riskPct={riskPct}
            setRiskPct={setRiskPct}
          />
          {intraVariant?.eqCurve?.length > 0 && (
            <EquityCurve
              curve={intraVariant.eqCurve}
              title={`Intraday Momentum 2-Year Equity Curve (${activeIntraName} · MIS)`}
              net={intraVariant.all?.net}
              trades={intraVariant.all?.trades}
              winRate={intraVariant.all?.winRatePct}
              pf={intraVariant.all?.profitFactor}
            />
          )}
        </div>
      )}

      {desk === 'LAB' && (
        <div className="space-y-4">
          <div className="flex justify-end">
            {admin && (
              <button className="btn btn-primary text-xs" onClick={refreshLab} disabled={refreshingLab}>
                {refreshingLab ? 'Recalculating 2Y OOS Lab…' : 'Recalculate 2-Year OOS Lab'}
              </button>
            )}
          </div>
          {bt.isLoading ? (
            <Empty>Calculating 2-year Design (2025) vs Check (2026) backtest across Intraday + Positional desks…</Empty>
          ) : (
            <>
              <LabTable
                title="Intraday MIS Out-of-Sample Proof (45 Stocks · 2025 Design vs 2026 Check)"
                labSection={btData}
                activeVariant={activeIntraName}
                note="Active D6_ORB_EOD_RIDE removes the 2.5R cap (rides to 15:10 EOD with BE trail at +1.0R), beating D3_ORB_NOVWAP_BOTH (+₹17.4k extra at ₹5k equal risk, same max DD). Compares against D4, D5, legacy D2_DELIV_BOTH & BASE_NO_DELIV after exact MIS charges + 10 bps RT slippage."
              />
              <LabTable
                title="Positional Swing CNC Out-of-Sample Proof (180 Stocks · 2025 Design vs 2026 Check)"
                labSection={btData.swingLab}
                activeVariant={activeSwingName}
                note="Includes 0.1% STT on BOTH buy & sell + 10 bps RT slippage. Active P10_DELIV1_SL28_BULL (2.8 ATR stop / 3.22 ATR trail) cuts max drawdown nearly in half vs P6 (2.2 ATR) and doubles Return/DD under equal ₹5k risk. P11_APLUS_SL28 tests the A+ tier (Deliv ≥ 1.20x & RS ≥ +6%)."
              />
            </>
          )}
        </div>
      )}

      <Panel title="Paper trades history (Intraday + Positional)" right={<span className="text-xs t-muted">{trades.length} logged</span>}>
        {!trades.length ? (
          <Empty>No closed/open paper trades recorded yet — Intraday arms at 09:20 IST and Positional enters at 09:23 IST when NIFTY &gt; EMA50 and VIX ≤ 21.</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Day</th><th>Horizon</th><th>Stock</th><th>Side</th><th className="text-right">Qty</th>
                  <th className="text-right">Entry ₹</th><th className="text-right">Stop</th><th className="text-right">Target</th>
                  <th className="text-right">Exit ₹</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th>
                </tr>
              </thead>
              <tbody>
                {trades.map((t) => (
                  <tr key={t.id}>
                    <td>{String(t.day).slice(0, 10)} {String(t.entry_at).slice(11, 16)}</td>
                    <td><Pill tone={t.horizon === 'POSITIONAL' ? 'accent' : 'muted'}>{t.horizon || 'INTRADAY'}</Pill></td>
                    <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="num text-right">{t.qty}</td>
                    <td className="num text-right">{num(t.entry, 2)}</td>
                    <td className="num text-right">{num(t.initial_stop, 2)}</td>
                    <td className="num text-right">{num(t.target, 2)}</td>
                    <td className="num text-right">{t.exit != null ? num(t.exit, 2) : 'OPEN'}</td>
                    <td>{t.exit_reason || t.status}</td>
                    <td className="num text-right t-muted">{t.charges != null ? inr(t.charges) : '—'}</td>
                    <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{t.net != null ? signed(t.net) : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>
    </div>
  );
}
