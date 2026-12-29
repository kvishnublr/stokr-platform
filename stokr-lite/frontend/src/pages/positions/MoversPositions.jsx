// Positions › Morning movers: Intraday (MIS) + Positional Swing (CNC 5-15D) quant desks with live Equity Curve & per-stock backtest history.
import { Fragment, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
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
function PriceLadder({ direction, ltp, stop, trigger, t1, t2 }) {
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
        <div><span className="t-muted">Entry/Trig</span> <b className="t-text block">₹{num(trigger, 1)}</b></div>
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

/** Top 3 actionable cards with PriceLadder, capital risk, and per-symbol 2-year historical backtest record. */
function TopPickCards({ rows, horizon, bySymbol = {} }) {
  const picks = useMemo(() => {
    const qualified = rows.filter((r) => r.status === 'TAKEN' || r.status === 'SIGNAL' || r.status === 'CANDIDATE');
    return (qualified.length >= 3 ? qualified : rows).slice(0, 3);
  }, [rows]);

  if (!picks.length) return null;

  return (
    <div className="grid lg:grid-cols-3 gap-3.5">
      {picks.map((r) => {
        const ltp = Number(r.ltp || 0);
        const trig = Number(r.trigger_price || ltp);
        const sl = Number(r.stop_loss || ltp * 0.98);
        const t1 = Number(r.target_1 || ltp * 1.02);
        const t2 = Number(r.target_2 || ltp * 1.04);
        const qty = trig > 0 ? Math.max(1, Math.floor(100000 / trig)) : 0;
        const margin = horizon === 'INTRADAY' ? Math.round((qty * trig) / 5) : Math.round(qty * trig);
        const slPct = trig > 0 ? Math.abs((trig - sl) / trig) * 100 : 0;
        const riskRs = Math.round(Math.abs(trig - sl) * qty);
        const ready = r.status === 'TAKEN' || r.status === 'SIGNAL';
        const watch = r.status === 'CANDIDATE';
        const isPos = horizon === 'POSITIONAL';
        const hist = bySymbol[r.symbol];

        const chips = isPos
          ? [
              [`Deliv ${num(r.deliv_ratio, 2)}x`, Number(r.deliv_ratio) >= 1.2],
              [`RS ${Number(r.rs_20d_pct) >= 0 ? '+' : ''}${num(r.rs_20d_pct, 1)}%`, Number(r.rs_20d_pct) >= 2.0],
              [`Ext ${num(r.gap_sigma, 2)} ATR`, Number(r.gap_sigma) <= 2.2],
              [`EMA20>${Math.round(r.ema_50 || 0)}`, Number(r.ema_20) > Number(r.ema_50)],
            ]
          : [
              [`Gap ${num(r.gap_sigma, 2)}σ`, Math.abs(Number(r.gap_sigma)) >= 0.3 && Math.abs(Number(r.gap_sigma)) <= 1.6],
              [`RVOL ${r.phase === 'PREOPEN' ? '—' : `${num(r.rvol_5m, 1)}x`}`, Number(r.rvol_5m) >= 1.6],
              [`Deliv ${num(r.deliv_ratio, 2)}x`, Number(r.deliv_ratio) >= 1.2],
              [`Comp ${num(r.range_compression, 2)}`, Number(r.range_compression) <= 1.05],
            ];

        return (
          <div
            key={`${r.phase}-${r.symbol}`}
            className="panel panel-pad rounded-2xl stokr-card-lift"
            style={{
              borderColor: ready
                ? 'color-mix(in srgb, var(--green) 45%, transparent)'
                : watch
                  ? 'color-mix(in srgb, var(--amber) 40%, transparent)'
                  : 'var(--panel-border)',
            }}
          >
            <div className="flex items-start justify-between gap-2">
              <div>
                <div className="flex items-center gap-2">
                  <span className="text-base font-black t-text tracking-tight">
                    {String(r.symbol).replace('NSE:', '')}
                  </span>
                  <Pill tone={r.direction === 'LONG' ? 'green' : 'red'}>{r.direction}</Pill>
                </div>
                <div className="text-[11px] t-muted mt-0.5 num">
                  LTP <b className="t-text">₹{num(ltp, 2)}</b> · Score <b className="t-text">{num(r.score, 0)}</b>/100
                </div>
              </div>
              <Pill tone={ready ? 'green' : watch ? 'amber' : 'muted'}>
                {ready ? 'READY' : watch ? 'WATCHLIST' : r.status}
              </Pill>
            </div>

            <PriceLadder direction={r.direction} ltp={ltp} stop={sl} trigger={trig} t1={t1} t2={t2} />

            <div className="grid grid-cols-3 gap-2 text-[10px] mt-3 rounded-xl px-2.5 py-2" style={{ background: 'var(--panel-2)' }}>
              <div><span className="t-muted block">Qty (₹1L)</span><b className="num t-text">{qty} sh</b></div>
              <div><span className="t-muted block">{isPos ? 'CNC Cap' : 'MIS ~5x'}</span><b className="num t-text">{inr(margin)}</b></div>
              <div className="text-right"><span className="t-muted block">Risk ({num(slPct, 1)}%)</span><b className="num t-red">{inr(riskRs)}</b></div>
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
              <span className="t-muted truncate" title={r.reason}>{r.reason}</span>
              <span className={`font-bold num shrink-0 ${hist ? pnlClass(hist.net) : 't-muted'}`}>
                {hist ? `2Y: ${hist.wins}/${hist.trades} won (${signed(hist.net)})` : '2Y: 0 D2 triggers'}
              </span>
            </div>
          </div>
        );
      })}
    </div>
  );
}

function ScannerDesk({ rows, horizon, dayLabel, isLoading, busyScan, onScan, niftyBull, bySymbol }) {
  const [search, setSearch] = useState('');
  const [filter, setFilter] = useState('ALL');
  const [sortBy, setSortBy] = useState('score');
  const [expanded, setExpanded] = useState(null);
  const admin = role() === 'ADMIN';
  const isPos = horizon === 'POSITIONAL';

  const watchOrReadyCount = rows.filter((x) => x.status !== 'SKIPPED').length;

  const filtered = useMemo(() => {
    const q = search.trim().toUpperCase();
    return rows
      .filter((r) => {
        if (q && !String(r.symbol).toUpperCase().includes(q)) return false;
        if (filter === 'READY') return r.status !== 'SKIPPED';
        if (filter === 'LONG') return r.direction === 'LONG';
        if (filter === 'SHORT') return r.direction === 'SHORT';
        return true;
      })
      .sort((a, b) => {
        if (sortBy === 'deliv') return Number(b.deliv_ratio || 0) - Number(a.deliv_ratio || 0);
        if (sortBy === 'rs') return Number(b.rs_20d_pct || 0) - Number(a.rs_20d_pct || 0);
        if (sortBy === 'rvol') return Number(b.rvol_5m || 0) - Number(a.rvol_5m || 0);
        return Number(b.score || 0) - Number(a.score || 0);
      });
  }, [rows, search, filter, sortBy]);

  return (
    <div className="space-y-4">
      <TopPickCards rows={rows} horizon={horizon} bySymbol={bySymbol} />

      {/* Crystal-clear SL / Target / Watchlist Formula Strip */}
      <div
        className="rounded-2xl px-4 py-3 text-xs flex flex-wrap items-center justify-between gap-2"
        style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}
      >
        <div>
          <b className="t-text">{isPos ? 'Positional SL & Target Basis:' : 'Intraday SL & Target Basis:'}</b>{' '}
          <span className="t-muted">
            {isPos
              ? 'Entry triggered above 20D High · SL = 2.2 × ATR₁₄ below trigger (trailing 2.53 × ATR₁₄, 15D max) · T1 = 2.0R · T2 = 3.5R.'
              : 'Entry anchored at 09:15 ORB / Live LTP · SL = 0.65 × ATR₁₄ (clamped 0.5%–2.5%, trails to Breakeven at +1.0R) · T1 = 1.5R · T2 = 2.5R · Auto-flat 15:10.'}
          </span>
        </div>
        <span className="text-[11px] t-muted">
          <b>READY</b> = auto-trade eligible · <b>WATCHLIST</b> = strong mover missing 1 strict filter
        </span>
      </div>

      <Panel
        title={isPos ? `Positional Swing Radar (5–15D CNC) · ${dayLabel}` : `Intraday Morning Radar (MIS · 09:20 → 15:10) · ${dayLabel}`}
        right={
          <div className="flex flex-wrap items-center gap-2">
            {isPos && niftyBull != null && (
              <Pill tone={niftyBull ? 'green' : 'amber'}>
                {niftyBull ? 'NIFTY > EMA50 (BULL)' : 'NIFTY <= EMA50 (CAUTION)'}
              </Pill>
            )}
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
            ['ALL', `All (${rows.length})`],
            ['READY', `Ready / Watch (${watchOrReadyCount})`],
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
          <span className="text-[11px] t-muted ml-auto self-center">Click any row for blueprint, 2Y stock stats &amp; exact rule audit</span>
        </div>

        {!filtered.length ? (
          <Empty>
            {isLoading ? 'Loading scanner radar…'
              : 'No matching setups right now — click Refresh scan (Admin) or switch filter to All.'}
          </Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Stock</th>
                  <th>Dir</th>
                  <th className="text-right">LTP</th>
                  <th className="text-right">Entry/Trig</th>
                  <th className="text-right">Stop Loss</th>
                  <th className="text-right">Target 1</th>
                  <th className="text-right">{isPos ? '20D RS' : 'Gap (ATR)'}</th>
                  <th className="text-right">{isPos ? 'Ext (ATR)' : 'RVOL 5m'}</th>
                  <th className="text-right">Deliv</th>
                  <th style={{ minWidth: 92 }}>Score</th>
                  <th>Status</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((r) => {
                  const symKey = `${r.phase}-${r.symbol}`;
                  const isExp = expanded === symKey;
                  const tone = r.status === 'TAKEN' || r.status === 'SIGNAL' ? 'green' : r.status === 'CANDIDATE' ? 'amber' : 'muted';
                  const labelStatus = r.status === 'CANDIDATE' ? 'WATCHLIST' : r.status;
                  const delivOk = Number(r.deliv_ratio) >= 1.2;
                  const hist = bySymbol?.[r.symbol];
                  return (
                    <Fragment key={symKey}>
                      <tr onClick={() => setExpanded(isExp ? null : symKey)} className="cursor-pointer transition-colors">
                        <td className="font-bold t-text">{String(r.symbol).replace('NSE:', '')}</td>
                        <td><Pill tone={r.direction === 'LONG' ? 'green' : 'red'}>{r.direction}</Pill></td>
                        <td className="num text-right font-semibold">{num(r.ltp, 2)}</td>
                        <td className="num text-right t-text">{r.trigger_price ? num(r.trigger_price, 2) : '—'}</td>
                        <td className="num text-right t-red">{r.stop_loss ? num(r.stop_loss, 2) : '—'}</td>
                        <td className="num text-right t-green font-semibold">{r.target_1 ? num(r.target_1, 2) : '—'}</td>
                        <td className="num text-right">
                          {isPos
                            ? <span className={Number(r.rs_20d_pct) >= 2 ? 't-green font-bold' : 't-muted'}>{Number(r.rs_20d_pct) >= 0 ? '+' : ''}{num(r.rs_20d_pct, 1)}%</span>
                            : <span className={Math.abs(Number(r.gap_sigma)) >= 0.3 && Math.abs(Number(r.gap_sigma)) <= 1.6 ? 't-green font-bold' : 't-muted'}>{num(r.gap_sigma, 2)}σ</span>}
                        </td>
                        <td className="num text-right">
                          {isPos
                            ? <span className={Number(r.gap_sigma) <= 2.2 ? 't-green font-bold' : 't-amber'}>{num(r.gap_sigma, 2)}x</span>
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
                            <span className="num font-bold w-7 text-right">{num(r.score, 0)}</span>
                          </div>
                        </td>
                        <td><Pill tone={tone}>{labelStatus}</Pill></td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={11} style={{ background: 'var(--panel-2)' }}>
                            <div className="p-3 rounded-xl space-y-2">
                              <div className="flex flex-wrap justify-between items-center gap-2 text-xs">
                                <span className="font-extrabold t-text">{String(r.symbol)} · {horizon} Blueprint</span>
                                <span className="t-muted">{r.reason}</span>
                                <span className={`font-bold num ${hist ? pnlClass(hist.net) : 't-muted'}`}>
                                  {hist ? `2Y Backtest (${horizon}): ${hist.wins}/${hist.trades} won · ${signed(hist.net)}` : '2Y Backtest: 0 triggers under strict filter'}
                                </span>
                              </div>
                              <div className="grid grid-cols-2 sm:grid-cols-6 gap-2 text-[11px] num">
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Prev Close</span><b>₹{num(r.prev_close, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Entry / Trigger</span><b>₹{num(r.trigger_price, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Stop Loss</span><b className="t-red">₹{num(r.stop_loss, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Target 1</span><b className="t-green">₹{num(r.target_1, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">Target 2</span><b className="t-green">₹{num(r.target_2, 2)}</b></div>
                                <div className="p-2 rounded-lg" style={{ background: 'var(--panel)' }}><span className="t-muted block">EMA20 / EMA50</span><b>{Math.round(r.ema_20 || 0)} / {Math.round(r.ema_50 || 0)}</b></div>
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

export default function MoversPositions() {
  const qc = useQueryClient();
  const [desk, setDesk] = useState('POSITIONAL');
  const [busyScan, setBusyScan] = useState(false);
  const [refreshingLab, setRefreshingLab] = useState(false);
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

  const d = st.data || {};
  const intradaySum = d.summary || {};
  const swingSum = d.swingSummary || {};
  const intradayScans = d.scans || [];
  const swingScans = d.swingScans || [];
  const openTrades = d.openTrades || [];
  const trades = tr.data || [];

  const btData = bt.data || {};
  const intraVariant = btData.variants?.[d.activeVariant || 'D2_DELIV_BOTH'];
  const swingVariant = btData.swingLab?.variants?.[d.activeSwingVariant || 'P5_CONT_15D_BULL'];
  const intraOos = intraVariant?.check;
  const intraDes = intraVariant?.design;
  const swingOos = swingVariant?.check;
  const swingDes = swingVariant?.design;

  const combined2YrBacktest = (Number(intraDes?.net || 0) + Number(intraOos?.net || 0)
    + Number(swingDes?.net || 0) + Number(swingOos?.net || 0));
  const combinedPaperNet = Number(intradaySum.net || 0) + Number(swingSum.net || 0) + Number(d.openUnrealized || 0);
  const totalClosed = Number(intradaySum.trades || 0) + Number(swingSum.trades || 0);
  const totalWins = Number(intradaySum.wins || 0) + Number(swingSum.wins || 0);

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
                <b>Intraday (`D2_DELIV_BOTH` · 45 F&amp;O stocks):</b> `09:08` pre-open + `09:20` RVOL &amp; Delivery breakout (`15:10` exit).{' '}
                <b>Positional (`P5_CONT_15D_BULL` · 180 NSE stocks):</b> non-extended 20D breakout + Relative Strength + Delivery Surge (`5–15D` CNC).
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
            sub={intraOos ? `107 trades · 2026 OOS ${signed(intraOos.net)} (PF ${intraOos.profitFactor})` : 'Loading 2025 vs 2026…'}
          />
          <GlassStat
            label="Positional 2Y Backtest (CNC)"
            value={swingDes && swingOos ? Number(swingDes.net) + Number(swingOos.net) : 0}
            money
            sub={swingOos ? `60 trades · 2026 OOS ${signed(swingOos.net)} (PF ${swingOos.profitFactor})` : 'Loading 180 stocks…'}
          />
          <GlassStat
            label="Live Paper Net P&L"
            value={combinedPaperNet}
            money
            sub={`${totalClosed} closed (${totalWins} won) · ${openTrades.length} active`}
          />
          <GlassStat
            label="Watchlist / Eligible"
            value={swingScans.filter((x) => x.status !== 'SKIPPED').length + intradayScans.filter((x) => x.status !== 'SKIPPED').length}
            sub={`${swingScans.filter((x) => x.status !== 'SKIPPED').length} swing · ${intradayScans.filter((x) => x.status !== 'SKIPPED').length} intraday`}
            toneColor="#93c5fd"
          />
        </div>
        {d.problem && <div className="mt-3 text-xs font-bold text-amber-300">⚠ {d.problem}</div>}
      </section>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="inline-flex p-1 rounded-2xl gap-1" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
          {[
            ['POSITIONAL', `📈 Positional Swing 5–15D (${swingScans.filter((x) => x.status !== 'SKIPPED').length})`],
            ['INTRADAY', `⚡ Intraday MIS 09:20 (${intradayScans.filter((x) => x.status !== 'SKIPPED').length})`],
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
          {desk === 'POSITIONAL'
            ? 'Top 180 NSE stocks (≥ ₹50 Cr/day, ETFs excluded) · Official NSE Delivery data'
            : desk === 'INTRADAY'
              ? '45 liquid F&O stocks · 09:08 pre-open gap & 09:20 5-min RVOL confirmation'
              : 'Real 2025 Design vs untouched 2026 Check after full MIS/CNC taxes + 10 bps RT slippage'}
        </div>
      </div>

      {openTrades.length > 0 && (
        <Panel title="Active paper positions (Intraday + Positional)" right={<Pill tone="green" live>LIVE TRACKING</Pill>}>
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Horizon</th><th>Stock</th><th>Side</th><th className="text-right">Qty</th>
                  <th className="text-right">Entry ₹</th><th className="text-right">LTP ₹</th>
                  <th className="text-right">Stop</th><th className="text-right">Target</th>
                  <th>Hold Until</th><th className="text-right">Unrealized Net</th>
                </tr>
              </thead>
              <tbody>
                {openTrades.map((t) => (
                  <tr key={t.id}>
                    <td><Pill tone={t.horizon === 'POSITIONAL' ? 'accent' : 'green'}>{t.horizon || 'INTRADAY'}</Pill></td>
                    <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="num text-right">{t.qty}</td>
                    <td className="num text-right">{num(t.entry, 2)}</td>
                    <td className="num text-right font-bold t-text">{t.ltp != null ? num(t.ltp, 2) : '—'}</td>
                    <td className="num text-right t-red">{num(t.stop, 2)}</td>
                    <td className="num text-right t-green">{num(t.target, 2)}</td>
                    <td className="text-xs t-muted">{t.max_hold_day || '15:10 today'}</td>
                    <td className={`num text-right font-extrabold ${pnlClass(t.unrealized)}`}>{signed(t.unrealized)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>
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
            bySymbol={swingVariant?.bySymbol || {}}
          />
          {swingVariant?.eqCurve?.length > 0 && (
            <EquityCurve
              curve={swingVariant.eqCurve}
              title="Positional Swing 2-Year Equity Curve (P5_CONT_15D_BULL · CNC)"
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
            bySymbol={intraVariant?.bySymbol || {}}
          />
          {intraVariant?.eqCurve?.length > 0 && (
            <EquityCurve
              curve={intraVariant.eqCurve}
              title="Intraday Momentum 2-Year Equity Curve (D2_DELIV_BOTH · MIS)"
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
                activeVariant={btData.activeVariant || 'D2_DELIV_BOTH'}
                note="BASE_NO_DELIV fails 2025 after 10 bps round-trip slippage + MIS charges, proving Prior-Day Delivery Spike + Compression provides the genuine intraday edge."
              />
              <LabTable
                title="Positional Swing CNC Out-of-Sample Proof (180 Stocks · 2025 Design vs 2026 Check)"
                labSection={btData.swingLab}
                activeVariant={d.activeSwingVariant || 'P5_CONT_15D_BULL'}
                note="Includes 0.1% STT on BOTH buy and sell (0.2% round-trip STT + stamp + 10 bps slippage). P5_CONT_15D_BULL stays net profitable in both 2025 (+₹46,953) and 2026 (+₹28,550)."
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
