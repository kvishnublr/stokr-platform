// Expiry books, redesigned: a hero result, the rules at a glance, the 15:00-15:30 session timeline with every entry,
// the payoff across settlement levels with the strikes held, settlement stress as diverging bars, the positions with
// what was paid against the ask, why signals were skipped, and the record by expiry as a chart.
import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

function role() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role;
  } catch {
    return null;
  }
}

const INDICES = [
  { v: 'NIFTY', label: 'NIFTY', cadence: 'Tue · weekly', ex: 'NSE', c1: '#6366f1', c2: '#22d3ee' },
  { v: 'SENSEX', label: 'SENSEX', cadence: 'Thu · weekly', ex: 'BSE', c1: '#f59e0b', c2: '#ef4444' },
  { v: 'BANKNIFTY', label: 'BANKNIFTY', cadence: 'monthly', ex: 'NSE', c1: '#10b981', c2: '#3b82f6' },
  { v: 'FINNIFTY', label: 'FINNIFTY', cadence: 'monthly', ex: 'NSE', c1: '#ec4899', c2: '#8b5cf6' },
  { v: 'MIDCPNIFTY', label: 'MIDCPNIFTY', cadence: 'monthly', ex: 'NSE', c1: '#14b8a6', c2: '#84cc16' },
  { v: 'BANKEX', label: 'BANKEX', cadence: 'monthly', ex: 'BSE', c1: '#f97316', c2: '#eab308' },
];

/** Counts up to {@code target} over ~0.7 s whenever it changes. */
function useCountUp(target) {
  const [v, setV] = useState(target ?? 0);
  const from = useRef(0);
  useEffect(() => {
    if (target == null || Number.isNaN(Number(target))) return undefined;
    const start = performance.now(), a = from.current, b = Number(target);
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

/** Ring gauge: share of the ring filled, with the label in the middle. */
function Ring({ pct, color, label, sub }) {
  const r = 46, c = 2 * Math.PI * r, f = Math.max(0, Math.min(1, pct));
  return (
    <div className="relative w-32 h-32 shrink-0">
      <svg viewBox="0 0 120 120" className="w-full h-full -rotate-90">
        <circle cx="60" cy="60" r={r} fill="none" stroke="rgba(255,255,255,0.10)" strokeWidth="10" />
        <circle cx="60" cy="60" r={r} fill="none" stroke={color} strokeWidth="10" strokeLinecap="round"
          strokeDasharray={`${c * f} ${c}`} style={{ filter: `drop-shadow(0 0 6px ${color})`, transition: 'stroke-dasharray .8s ease' }} />
      </svg>
      <div className="absolute inset-0 flex flex-col items-center justify-center text-center">
        <div className="text-xl font-black text-white num">{label}</div>
        <div className="text-[10px] uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.6)' }}>{sub}</div>
      </div>
    </div>
  );
}

function Glass({ label, value, sub, color, children }) {
  return (
    <div className="rounded-2xl p-4 backdrop-blur" style={{ background: 'rgba(255,255,255,0.06)', border: '1px solid rgba(255,255,255,0.12)' }}>
      <div className="text-[10px] font-extrabold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.55)' }}>{label}</div>
      <div className="text-2xl font-extrabold num mt-1" style={{ color: color || '#fff' }}>{value}</div>
      {sub && <div className="text-[11px] leading-snug mt-1" style={{ color: 'rgba(255,255,255,0.6)' }}>{sub}</div>}
      {children}
    </div>
  );
}

const ICONS = { session: '⏱', payoff: '📈', stress: '🌡', positions: '🎟', skipped: '🧹', record: '🏆', log: '📜' };
const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const dayShort = (d) => (d ? WD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const hms = (s) => (s ? String(s).slice(11, 19) : '—');
const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);
const tone = (v) => (v == null || Number(v) === 0 ? 'var(--muted)' : Number(v) > 0 ? 'var(--green)' : 'var(--red)');
const secOf = (s) => {
  const t = String(s).slice(11, 19).split(':').map(Number);
  return t.length === 3 ? t[0] * 3600 + t[1] * 60 + t[2] : null;
};

function Card({ children, className = '', style }) {
  return <section className={`panel panel-pad rounded-3xl ${className}`} style={{ boxShadow: '0 10px 30px -18px rgba(15,23,42,0.35)', ...style }}>{children}</section>;
}

function Title({ children, right, sub, icon, color = 'var(--accent)' }) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-2 mb-4">
      <div className="flex items-center gap-3">
        {icon && (
          <span className="w-9 h-9 rounded-xl flex items-center justify-center text-base shrink-0"
            style={{ background: `color-mix(in srgb, ${color} 16%, transparent)`, boxShadow: `inset 0 0 0 1px color-mix(in srgb, ${color} 30%, transparent)` }}>{icon}</span>
        )}
        <div>
          <h3 className="font-extrabold t-text text-[15px] tracking-tight">{children}</h3>
          {sub && <div className="text-[11px] t-muted mt-0.5">{sub}</div>}
        </div>
      </div>
      {right}
    </div>
  );
}

function Chip({ active, onClick, children, title }) {
  return (
    <button type="button" onClick={onClick} title={title}
      className="px-3 py-1.5 rounded-full text-xs font-bold transition whitespace-nowrap"
      style={active
        ? { background: 'linear-gradient(135deg, var(--accent), var(--accent-2))', color: '#fff', boxShadow: '0 4px 14px color-mix(in srgb, var(--accent) 35%, transparent)' }
        : { background: 'var(--panel-2)', color: 'var(--text-2)', border: '1px solid var(--panel-border)' }}>
      {children}
    </button>
  );
}

function Bar({ value, max, color }) {
  const pct = Math.max(0, Math.min(100, max ? (value / max) * 100 : 0));
  return (
    <div className="h-1.5 rounded-full mt-1" style={{ background: 'var(--panel-border)' }}>
      <div className="h-1.5 rounded-full" style={{ width: `${pct}%`, background: color || 'var(--accent)' }} />
    </div>
  );
}

/** 15:00-15:30: the settlement average window, the entry window, each position bought and each signal skipped. */
function SessionTimeline({ taken, skipped, window }) {
  const [a, b] = String(window || '15:10-15:20').split('-');
  const s0 = 15 * 3600, s1 = 15 * 3600 + 30 * 60;
  const x = (sec) => `${Math.max(0, Math.min(100, ((sec - s0) / (s1 - s0)) * 100))}%`;
  const toSec = (hm) => { const [h, m] = hm.split(':').map(Number); return h * 3600 + m * 60; };
  const ticks = [0, 5, 10, 15, 20, 25, 30];
  return (
    <div>
      <div className="relative h-28 rounded-xl" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
        <div className="absolute top-0 bottom-0 rounded-lg" style={{ left: x(toSec(a)), width: `calc(${x(toSec(b))} - ${x(toSec(a))})`, background: 'color-mix(in srgb, var(--accent) 14%, transparent)', borderLeft: '2px solid var(--accent)', borderRight: '2px solid var(--accent)' }} />
        <div className="absolute text-[10px] font-bold" style={{ left: x(toSec(a) + 20), top: 4, color: 'var(--accent)' }}>entry window {a}–{b}</div>
        {skipped.map((s) => {
          const sec = secOf(s.at);
          return sec == null ? null : <div key={`s${s.id}`} title={`${hms(s.at)} skipped ${s.strike} ${s.type}: ${s.note}`} className="absolute w-1 h-1 rounded-full" style={{ left: x(sec), bottom: 10, background: 'var(--muted)', opacity: 0.6 }} />;
        })}
        {taken.map((p, i) => {
          const sec = secOf(p.at);
          const ce = p.type === 'CE';
          // spread labels of buys close in time over three rows
          let row = 0;
          for (let j = i - 1, r0 = 1; j >= 0 && r0 < 3; j--, r0++) if (sec != null && Math.abs(sec - secOf(taken[j].at)) < 60) row = r0;
          return sec == null ? null : (
            <div key={`t${p.id}`} title={`${hms(p.at)} bought ${p.lots} × ${p.strike} ${p.type} @ ${num(p.entry, 2)}`} className="absolute flex flex-col items-center" style={{ left: x(sec), top: 16 + row * 26, transform: 'translateX(-50%)' }}>
              <div className="w-3 h-3 rounded-full" style={{ background: ce ? '#0ea5e9' : '#a855f7', boxShadow: '0 0 0 2px var(--panel)' }} />
              <div className="text-[9px] font-bold mt-0.5 px-1 rounded" style={{ color: ce ? '#0ea5e9' : '#a855f7', background: 'var(--panel-2)' }}>{p.strike}{ce ? 'C' : 'P'}</div>
            </div>
          );
        })}
        <div className="absolute top-0 bottom-0 w-0.5" style={{ right: 0, background: 'var(--amber)' }} />
        <div className="absolute text-[10px] font-bold" style={{ right: 4, top: 4, color: 'var(--amber)' }}>settles 15:30</div>
      </div>
      <div className="relative h-4 mt-1">
        {ticks.map((m) => <span key={m} className="absolute text-[10px] t-muted" style={{ left: x(s0 + m * 60), transform: m === 0 ? 'none' : m === 30 ? 'translateX(-100%)' : 'translateX(-50%)' }}>15:{String(m).padStart(2, '0')}</span>)}
      </div>
      <div className="flex flex-wrap gap-3 text-[10px] t-muted mt-1">
        <span><span className="inline-block w-2 h-2 rounded-full mr-1" style={{ background: '#0ea5e9' }} />call bought</span>
        <span><span className="inline-block w-2 h-2 rounded-full mr-1" style={{ background: '#a855f7' }} />put bought</span>
        <span><span className="inline-block w-1.5 h-1.5 rounded-full mr-1" style={{ background: 'var(--muted)' }} />signal skipped</span>
        <span>the settlement is the average of the index from 15:00 to 15:30</span>
      </div>
    </div>
  );
}

/** Book net across settlement levels: profit area, loss area, the strikes held, the settlement and the worst point. */
function PayoffChart({ curve, centre, centreIs, positions }) {
  const [hover, setHover] = useState(null);
  if (!curve?.length) return <Empty>No positions to chart.</Empty>;
  const W = 760, H = 260, P = { l: 64, r: 16, t: 18, b: 42 };
  const xs = curve.map((p) => p.s), ys = curve.map((p) => p.net);
  const x0 = Math.min(...xs), x1 = Math.max(...xs);
  const yMin = Math.min(0, ...ys), yMax = Math.max(0, ...ys);
  const pad = (yMax - yMin) * 0.1 || 100;
  const y0 = yMin - pad, y1 = yMax + pad;
  const X = (s) => P.l + ((s - x0) / (x1 - x0 || 1)) * (W - P.l - P.r);
  const Y = (v) => P.t + (1 - (v - y0) / (y1 - y0 || 1)) * (H - P.t - P.b);
  const line = curve.map((p, i) => `${i ? 'L' : 'M'}${X(p.s).toFixed(1)},${Y(p.net).toFixed(1)}`).join(' ');
  const area = `${line} L${X(x1).toFixed(1)},${Y(0).toFixed(1)} L${X(x0).toFixed(1)},${Y(0).toFixed(1)} Z`;
  const worst = curve.reduce((a, p) => (p.net < a.net ? p : a), curve[0]);
  const ticksY = [yMin, (yMin + yMax) / 2, yMax].filter((v, i, arr) => arr.indexOf(v) === i);
  const onMove = (e) => {
    const r = e.currentTarget.getBoundingClientRect();
    const sx = x0 + (((e.clientX - r.left) / r.width) * W - P.l) / (W - P.l - P.r) * (x1 - x0);
    let best = curve[0];
    for (const p of curve) if (Math.abs(p.s - sx) < Math.abs(best.s - sx)) best = p;
    setHover(best);
  };
  return (
    <div className="relative">
      <svg viewBox={`0 0 ${W} ${H}`} className="w-full h-auto" onMouseMove={onMove} onMouseLeave={() => setHover(null)} role="img" aria-label="Book payoff by settlement">
        <defs>
          <linearGradient id="pf-up" x1="0" x2="0" y1="0" y2="1"><stop offset="0%" stopColor="var(--green)" stopOpacity="0.38" /><stop offset="100%" stopColor="var(--green)" stopOpacity="0.04" /></linearGradient>
          <linearGradient id="pf-dn" x1="0" x2="0" y1="1" y2="0"><stop offset="0%" stopColor="var(--red)" stopOpacity="0.38" /><stop offset="100%" stopColor="var(--red)" stopOpacity="0.04" /></linearGradient>
          <clipPath id="pf-above"><rect x="0" y="0" width={W} height={Y(0)} /></clipPath>
          <clipPath id="pf-below"><rect x="0" y={Y(0)} width={W} height={H} /></clipPath>
        </defs>
        {ticksY.map((t) => (
          <g key={t}>
            <line x1={P.l} x2={W - P.r} y1={Y(t)} y2={Y(t)} stroke="var(--panel-border)" strokeDasharray="3 5" />
            <text x={P.l - 8} y={Y(t) + 4} textAnchor="end" fontSize="11" fill="var(--muted)">{inr(t)}</text>
          </g>
        ))}
        <path d={area} fill="url(#pf-up)" clipPath="url(#pf-above)" />
        <path d={area} fill="url(#pf-dn)" clipPath="url(#pf-below)" />
        <line x1={P.l} x2={W - P.r} y1={Y(0)} y2={Y(0)} stroke="var(--muted)" strokeWidth="1" />
        <path d={line} fill="none" stroke="var(--accent)" strokeWidth="2.6" strokeLinejoin="round" />
        {(positions || []).map((p) => {
          if (p.strike < x0 || p.strike > x1) return null;
          const ce = p.type === 'CE';
          return (
            <g key={`k${p.id}`}>
              <line x1={X(p.strike)} x2={X(p.strike)} y1={H - P.b} y2={H - P.b + 6} stroke={ce ? '#0ea5e9' : '#a855f7'} strokeWidth="2" />
              <text x={X(p.strike)} y={H - P.b + 17} textAnchor="middle" fontSize="9" fontWeight="700" fill={ce ? '#0ea5e9' : '#a855f7'}>{p.strike}{ce ? 'C' : 'P'}</text>
            </g>
          );
        })}
        {[x0, x1].map((s, i) => (
          <text key={s} x={X(s)} y={H - 4} textAnchor={i === 0 ? 'start' : 'end'} fontSize="11" fill="var(--muted)">{num(s, 0)}</text>
        ))}
        <g>
          <circle cx={X(worst.s)} cy={Y(worst.net)} r="4" fill="var(--panel)" stroke={worst.net < 0 ? 'var(--red)' : 'var(--green)'} strokeWidth="2" />
          <text x={X(worst.s)} y={Y(worst.net) - 9} textAnchor="middle" fontSize="10" fontWeight="700" fill={worst.net < 0 ? 'var(--red)' : 'var(--green)'}>worst {signed(worst.net)}</text>
        </g>
        {centre != null && centre >= x0 && centre <= x1 && (
          <g>
            <line x1={X(centre)} x2={X(centre)} y1={P.t} y2={H - P.b} stroke="var(--amber)" strokeWidth="1.6" strokeDasharray="5 4" />
            <rect x={X(centre) - 62} y={P.t - 2} width="124" height="17" rx="8" fill="var(--amber)" />
            <text x={X(centre)} y={P.t + 10} textAnchor="middle" fontSize="10" fontWeight="800" fill="#fff">{centreIs} {num(centre, 2)}</text>
          </g>
        )}
        {hover && (
          <g>
            <line x1={X(hover.s)} x2={X(hover.s)} y1={P.t} y2={H - P.b} stroke="var(--text-2)" strokeWidth="0.8" />
            <circle cx={X(hover.s)} cy={Y(hover.net)} r="4.5" fill="var(--accent)" />
          </g>
        )}
      </svg>
      {hover && (
        <div className="absolute top-8 right-4 text-xs rounded-xl px-3 py-2 shadow" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
          <div className="t-muted">If it settles at <b className="t-text">{num(hover.s, 0)}</b></div>
          <div className="text-base font-extrabold num" style={{ color: tone(hover.net) }}>{signed(hover.net)}</div>
        </div>
      )}
    </div>
  );
}

/** Settlement moved by −50…+50 points: diverging bars around zero. */
function Stress({ stress }) {
  if (!stress) return <Empty>No positions.</Empty>;
  const rows = Object.entries(stress);
  const max = Math.max(1, ...rows.map(([, v]) => Math.abs(v)));
  return (
    <div className="space-y-2.5">
      {rows.map(([k, v]) => (
        <div key={k} className="grid items-center gap-2" style={{ gridTemplateColumns: '64px 1fr 84px' }}>
          <div className="text-xs t-muted font-bold">{k} pts</div>
          <div className="relative h-5 rounded-md" style={{ background: 'var(--panel-2)' }}>
            <div className="absolute top-0 bottom-0 w-px" style={{ left: '50%', background: 'var(--panel-border)' }} />
            <div className="absolute top-0.5 bottom-0.5 rounded" style={v >= 0
              ? { left: '50%', width: `${(v / max) * 50}%`, background: 'linear-gradient(90deg, color-mix(in srgb, var(--green) 55%, transparent), var(--green))' }
              : { right: '50%', width: `${(-v / max) * 50}%`, background: 'linear-gradient(270deg, color-mix(in srgb, var(--red) 55%, transparent), var(--red))' }} />
          </div>
          <div className="text-right text-xs font-extrabold num" style={{ color: tone(v) }}>{signed(v)}</div>
        </div>
      ))}
    </div>
  );
}

const REASONS = [
  [/deep in the money/i, 'Too deep in the money'],
  [/spread/i, 'Spread too wide'],
  [/quote .* old/i, 'Quote too old'],
  [/edge .*spread/i, 'Edge under 3× spread'],
  [/edge .*% of price/i, 'Edge under 2% of price'],
  [/charges/i, 'Charges eat the edge'],
  [/quantity/i, 'Too little quantity'],
  [/would let the book lose/i, 'Worst-case guard'],
  [/leans/i, 'Book already leans that way'],
  [/capital/i, 'No capital left'],
  [/sell signal/i, 'Sell signal (buys only)'],
  [/loss limit/i, 'Loss stop reached'],
  [/per-position|cap/i, 'Position cap'],
];
const reasonOf = (note) => {
  const n = String(note || '').replace(/^replay[^:]*:\s*/i, '');
  for (const [re, label] of REASONS) if (re.test(n)) return label;
  return n || 'Other';
};

function SkipReasons({ skipped }) {
  const groups = useMemo(() => {
    const m = new Map();
    for (const s of skipped) m.set(reasonOf(s.note), (m.get(reasonOf(s.note)) || 0) + 1);
    return [...m.entries()].sort((a, b) => b[1] - a[1]);
  }, [skipped]);
  if (!groups.length) return <Empty>Nothing skipped.</Empty>;
  const max = groups[0][1];
  return (
    <div className="space-y-2">
      {groups.map(([label, n]) => (
        <div key={label}>
          <div className="flex justify-between text-xs"><span className="t-text">{label}</span><b className="num">{n}</b></div>
          <Bar value={n} max={max} color="var(--muted)" />
        </div>
      ))}
    </div>
  );
}

function RecordChart({ history, selected, onPick }) {
  const rows = [...(history || [])].reverse();
  if (!rows.length) return <Empty>No expiry traded yet.</Empty>;
  const max = Math.max(1, ...rows.map((h) => Math.abs(h.net || 0)));
  let cum = 0;
  return (
    <div>
      <div className="flex items-end gap-2 h-36 px-1">
        {rows.map((h) => {
          cum += h.net || 0;
          const v = h.net || 0;
          const pct = (Math.abs(v) / max) * 100;
          return (
            <button type="button" key={h.day} onClick={() => onPick(h.day)} title={`${dayShort(h.day)}: ${signed(h.net)} · running ${signed(cum)}`}
              className="flex-1 min-w-[28px] max-w-[64px] flex flex-col items-center justify-end h-full group">
              <div className="text-[10px] font-bold num mb-1" style={{ color: tone(v) }}>{h.net == null ? 'open' : signed(v)}</div>
              <div className="w-full rounded-t-lg transition" style={{ height: `${Math.max(4, pct * 0.8)}%`, background: v >= 0 ? 'linear-gradient(180deg, var(--green), color-mix(in srgb, var(--green) 45%, transparent))' : 'linear-gradient(0deg, var(--red), color-mix(in srgb, var(--red) 45%, transparent))', outline: selected === h.day ? '2px solid var(--accent)' : 'none', outlineOffset: 2 }} />
              <div className="text-[10px] t-muted mt-1 whitespace-nowrap">{dayShort(h.day).replace(/^\w+,?\s*/, '')}</div>
            </button>
          );
        })}
      </div>
    </div>
  );
}

function PairScannerCard({ upcoming }) {
  const admin = role() === 'ADMIN';
  const [dryIdx, setDryIdx] = useState(null);
  const [dryOut, setDryOut] = useState(null);
  const rep = useQuery({ queryKey: ['expiry-pairs-report'], queryFn: () => client.get('/research/expiry-pairs').then((r) => r.data), refetchInterval: 20000 });
  const st = useQuery({ queryKey: ['expiry-pairs-status'], queryFn: () => client.get('/research/expiry-pairs/status').then((r) => r.data), refetchInterval: 60000 });
  const rData = rep.data || {};
  const sData = st.data || {};
  const names = ['NIFTY', 'BANKNIFTY', 'FINNIFTY', 'MIDCPNIFTY', 'SENSEX'];

  async function runDry(ix) {
    setDryIdx(ix);
    try {
      const res = await client.post(`/admin/research/expiry-pairs/dry-run?index=${ix}`, null, { timeout: 60000 }).then((r) => r.data);
      setDryOut({ index: ix, ...res });
    } finally {
      setDryIdx(null);
    }
  }

  return (
    <Card>
      <Title
        icon="🔒"
        color="#10b981"
        sub="Scans 14:30–15:29 on expiry days for locked Deep-ITM Call + Put pairs where (Put Strike − Call Strike) > (Call Ask + Put Ask + charges + ₹100)."
        right={<Pill tone={sData.enabled !== false ? 'green' : 'amber'}>{sData.enabled !== false ? 'PAIR SCANNER LIVE · PAPER' : 'PAIR SCANNER OFF'}</Pill>}
      >
        Deep-ITM Locked Pair Arbitrage (14:30–15:29)
      </Title>
      <div className="overflow-x-auto">
        <table className="table-crystal text-xs">
          <thead>
            <tr>
              <th>Index</th>
              <th>Next Expiry</th>
              <th className="text-right">Lot</th>
              <th className="text-right">Days Scanned</th>
              <th className="text-right">Last Minutes</th>
              <th className="text-right">Pairs Taken</th>
              <th className="text-right">Net P&amp;L</th>
              <th>Verdict</th>
              {admin && <th className="text-right">Test Live</th>}
            </tr>
          </thead>
          <tbody>
            {names.map((nm) => {
              const info = sData[nm] || {};
              const repRow = rData[nm] || {};
              const days = repRow.days || [];
              const last = days[days.length - 1];
              const isToday = Boolean(upcoming?.[nm]?.expiresToday);
              return (
                <tr key={nm}>
                  <td className="font-bold t-text">
                    {nm} {isToday && <Pill tone="green" live>TODAY</Pill>}
                  </td>
                  <td className="text-xs t-muted">{info.nextExpiry || upcoming?.[nm]?.next || '—'}</td>
                  <td className="num text-right">{info.lot || '—'}</td>
                  <td className="num text-right">{repRow.expiryDays ?? 0}</td>
                  <td className="num text-right">{last ? `${last.minutes}/60 (${last.d})` : '—'}</td>
                  <td className="num text-right font-bold">{repRow.pairs ?? 0}</td>
                  <td className={`num text-right font-bold ${pnlClass(repRow.totalNet)}`}>{signed(repRow.totalNet || 0)}</td>
                  <td><Pill tone={String(repRow.verdict || '').startsWith('PASS') ? 'green' : String(repRow.verdict || '').startsWith('FAIL') ? 'red' : 'muted'}>{repRow.verdict || 'READY'}</Pill></td>
                  {admin && (
                    <td className="text-right">
                      <button
                        type="button"
                        onClick={() => runDry(nm)}
                        disabled={dryIdx === nm}
                        className="px-2 py-1 rounded-lg text-[11px] font-bold btn-ghost cursor-pointer"
                      >
                        {dryIdx === nm ? 'Checking…' : 'Dry-run'}
                      </button>
                    </td>
                  )}
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {dryOut && (
        <div className="mt-3 rounded-xl p-3 text-xs space-y-1" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <b>Dry-run: {dryOut.index} ({dryOut.expiry || '—'}, {dryOut.optionsListed || 0} opts, lot {dryOut.lot || '—'})</b>
            {dryOut.error && <span className="t-red font-bold">{dryOut.error}</span>}
          </div>
          {!dryOut.error && (
            <div className="t-muted">
              Spot <b className="t-text">{num(dryOut.spot, 2)}</b> · Calls {dryOut.calls} / Puts {dryOut.puts} · Best Edge <b className={pnlClass(dryOut.bestEdgePoints)}>{dryOut.bestEdgePoints != null ? `${num(dryOut.bestEdgePoints, 2)} pts (${dryOut.bestPair})` : '—'}</b> · Qualifying now: <b className="t-text">{dryOut.qualifying ?? 0}</b>
            </div>
          )}
        </div>
      )}
    </Card>
  );
}

function ExpiryReplayBacktestCard() {
  const [run, setRun] = useState(false);
  const q = useQuery({ queryKey: ['expiry-book-backtest'], queryFn: () => client.get('/mispricing/expiry-book/backtest', { timeout: 120000 }).then((r) => r.data), enabled: run, staleTime: 600000 });
  const vs = q.data?.variants || [];
  return (
    <Card>
      <Title
        icon="📊"
        color="#6366f1"
        sub="Replays all recorded expiry days across 6 filter & vol configurations to verify whether settlement-book buying pays after real spreads."
        right={!run && <button type="button" className="btn btn-primary text-xs" onClick={() => setRun(true)}>Run Settlement Backtest</button>}
      >
        Settlement Book Historical Replay
      </Title>
      {!run ? (
        <div className="text-xs t-muted">Click to replay every recorded expiry day under strict spreads (`15:10` vs `15:00` vs relook + measured vol).</div>
      ) : q.isLoading ? (
        <Empty>Running historical settlement replay…</Empty>
      ) : q.isError ? (
        <Empty>Could not run replay backtest.</Empty>
      ) : (
        <div className="overflow-x-auto">
          <table className="table-crystal text-xs">
            <thead>
              <tr><th>Rule Variant</th><th className="text-right">Days</th><th className="text-right">Up Days</th><th className="text-right">Trades</th><th className="text-right">Wins</th><th className="text-right">Worst Day</th><th className="text-right">Net P&amp;L</th></tr>
            </thead>
            <tbody>
              {vs.map((v) => (
                <tr key={v.variant}>
                  <td className="font-bold t-text">{v.variant}</td>
                  <td className="num text-right">{v.days}</td>
                  <td className="num text-right">{v.upDays}</td>
                  <td className="num text-right">{v.trades}</td>
                  <td className="num text-right">{v.wins}</td>
                  <td className="num text-right t-red">{signed(v.worstDay)}</td>
                  <td className={`num text-right font-black ${pnlClass(v.net)}`}>{signed(v.net)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

export default function ExpiryBookView({ focusIndex }) {
  const [day, setDay] = useState('');
  const [und, setUnd] = useState(focusIndex || 'NIFTY');
  const [showAll, setShowAll] = useState(false);
  const [showRules, setShowRules] = useState(false);
  useEffect(() => {
    if (focusIndex) { setUnd(focusIndex); setDay(''); }
  }, [focusIndex]);
  const cp = useQuery({ queryKey: ['capital-plan-upcoming'], queryFn: () => client.get('/mispricing/capital-plan', { params: { weeks: 1 } }).then((r) => r.data), staleTime: 60000 });
  const upcomingMap = useMemo(() => Object.fromEntries((cp.data?.upcoming || []).map((u) => [u.index, u])), [cp.data]);
  const q = useQuery({
    queryKey: ['expiry-book', und, day],
    queryFn: () => client.get('/mispricing/expiry-book', { params: { underlying: und, ...(day ? { day } : {}) } }).then((r) => r.data),
    refetchInterval: 3000,
  });
  const d = q.data || {};
  const s = d.summary || {};
  const r = d.rules || {};
  const ls = d.liveSettlement;
  const hist = d.history || [];
  const taken = d.positions || [];
  const skipped = (d.decisions || []).filter((x) => !x.held);
  const open = taken.filter((p) => p.status === 'OPEN');
  const official = String(s.settlementSource || '');
  const bookEnabled = r.enabled !== false;
  const activeIndices = r.activeIndices || ['SENSEX'];
  const state = s.settled
    ? (official.includes('provisional') ? 'SETTLED · provisional' : 'SETTLED')
    : open.length
      ? 'HOLDING TO 15:30'
      : !bookEnabled
        ? 'RECORD ONLY · BOOK OFF'
        : ls
          ? 'WINDOW LIVE'
          : 'WAITING FOR EXPIRY';
  const result = s.settled ? s.net : s.atCentre;
  const used = Number(s.capitalUsed || 0);
  const roc = used > 0 && result != null ? (result / used) * 100 : null;
  const settled = hist.filter((h) => h.net != null);
  const total = settled.reduce((a, h) => a + h.net, 0);
  const wins = settled.filter((h) => h.net > 0).length;
  const maxNet = Math.max(1, ...taken.map((p) => Math.abs(p.net ?? p.atCentre ?? 0)));
  const good = (result ?? 0) >= 0;
  const idx = INDICES.find((x) => x.v === und) || INDICES[0];
  const shown = useCountUp(taken.length ? result : 0);
  const [view, setView] = useState('cards');

  return (
    <div className="space-y-4">
      {/* index and day */}
      <div className="grid grid-cols-2 sm:grid-cols-3 xl:grid-cols-6 gap-2">
        {INDICES.map((x) => {
          const on = und === x.v;
          const up = upcomingMap[x.v];
          const expToday = Boolean(up?.expiresToday);
          const idxBookOn = activeIndices.includes(x.v);
          return (
            <button key={x.v} type="button" onClick={() => { setUnd(x.v); setDay(''); }}
              className="rounded-2xl p-3 text-left transition hover:-translate-y-0.5 cursor-pointer"
              style={on
                ? { background: `linear-gradient(135deg, ${x.c1}, ${x.c2})`, color: '#fff', boxShadow: `0 10px 24px -10px ${x.c1}` }
                : { background: 'var(--panel)', border: expToday ? `1px solid ${x.c1}` : '1px solid var(--panel-border)' }}>
              <div className="flex items-center justify-between gap-1">
                <span className="text-sm font-black tracking-tight" style={on ? undefined : { color: 'var(--text)' }}>{x.label}</span>
                <div className="flex items-center gap-1">
                  {expToday && (
                    <span className="text-[9px] font-black px-1.5 py-0.5 rounded-md uppercase"
                      style={on ? { background: 'rgba(16,185,129,0.35)', color: '#fff' } : { background: 'var(--green-soft)', color: 'var(--green)' }}>
                      TODAY
                    </span>
                  )}
                  <span className="text-[9px] font-extrabold px-1.5 py-0.5 rounded-md" style={on ? { background: 'rgba(255,255,255,0.22)' } : { background: 'var(--panel-2)', color: 'var(--muted)' }}>{x.ex}</span>
                </div>
              </div>
              <div className="flex items-center justify-between gap-1.5 mt-1.5">
                <span className="flex items-center gap-1.5">
                  <span className="w-2 h-2 rounded-full" style={{ background: on ? '#fff' : `linear-gradient(135deg, ${x.c1}, ${x.c2})` }} />
                  <span className="text-[11px] font-semibold" style={on ? { opacity: 0.9 } : { color: 'var(--muted)' }}>{x.cadence}</span>
                </span>
                <span className="text-[9px] font-extrabold" style={on ? { opacity: 0.92 } : { color: idxBookOn ? 'var(--green)' : 'var(--muted)' }}>
                  {idxBookOn ? 'BOOK ON' : 'REC ONLY'}
                </span>
              </div>
            </button>
          );
        })}
      </div>
      {hist.length > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-[11px] t-muted font-bold uppercase tracking-wider mr-1">Expiry</span>
          <Chip active={!day} onClick={() => setDay('')}>Latest</Chip>
          {hist.slice(0, 8).map((h) => (
            <Chip key={h.day} active={day === h.day} onClick={() => setDay(h.day)}>
              {dayShort(h.day)} <span style={{ color: day === h.day ? '#fff' : tone(h.net) }}>{h.net == null ? '· open' : `· ${signed(h.net)}`}</span>
            </Chip>
          ))}
        </div>
      )}

      {q.isLoading ? <Card><Empty>Loading the {und} book…</Empty></Card> : q.isError ? <Card><Empty>Could not load the {und} book.</Empty></Card> : (
        <>
          {/* hero: a dark terminal banner whatever the theme */}
          <section className="rounded-3xl p-5 md:p-7 relative overflow-hidden text-white" style={{
            background: `radial-gradient(900px 300px at 0% 0%, ${idx.c1}55, transparent 60%), radial-gradient(700px 260px at 100% 100%, ${idx.c2}40, transparent 60%), linear-gradient(135deg, #0b1020, #121a3a 60%, #0b1020)`,
            boxShadow: '0 24px 60px -28px rgba(15,23,42,0.8)',
          }}>
            <div className="absolute inset-0 pointer-events-none opacity-[0.07]" style={{ backgroundImage: 'linear-gradient(rgba(255,255,255,1) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,1) 1px, transparent 1px)', backgroundSize: '32px 32px' }} />
            <div className="relative">
              <div className="flex flex-wrap items-center gap-2 mb-5">
                <span className="text-xs font-extrabold uppercase tracking-[0.2em]" style={{ color: 'rgba(255,255,255,0.6)' }}>{idx.ex} · {idx.label} settlement book</span>
                <span className="text-xs" style={{ color: 'rgba(255,255,255,0.5)' }}>· {dayShort(d.day)}</span>
                <span className="ml-auto flex gap-2">
                  <span className="px-2.5 py-1 rounded-full text-[10px] font-extrabold" style={{ background: 'rgba(255,255,255,0.12)' }}>PAPER</span>
                  <span className="px-2.5 py-1 rounded-full text-[10px] font-extrabold flex items-center gap-1.5" style={{ background: s.settled ? 'rgba(16,185,129,0.22)' : open.length || ls ? 'rgba(245,158,11,0.25)' : !bookEnabled ? 'rgba(245,158,11,0.20)' : 'rgba(255,255,255,0.12)', color: s.settled ? '#6ee7b7' : open.length || ls || !bookEnabled ? '#fcd34d' : '#fff' }}>
                    {(state === 'WINDOW LIVE' || state === 'HOLDING TO 15:30') && <span className="w-1.5 h-1.5 rounded-full animate-pulse" style={{ background: '#fcd34d' }} />}{state}
                  </span>
                </span>
              </div>
              <div className="grid lg:grid-cols-[1.2fr_2fr] gap-5 items-center">
                <div className="flex flex-col sm:flex-row items-center gap-4 sm:gap-5 text-center sm:text-left">
                  <Ring pct={roc == null ? 0 : Math.abs(roc) / 5} color={good ? '#34d399' : '#fb7185'} label={roc == null ? '—' : `${num(roc, 1)}%`} sub="on capital" />
                  <div>
                    <div className="text-[11px] font-extrabold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.6)' }}>{s.settled ? 'Result after all charges' : taken.length ? `At the ${s.centreIs}` : 'No positions yet'}</div>
                    <div className="text-4xl sm:text-5xl md:text-6xl font-black num leading-none mt-1 whitespace-nowrap" style={{ color: taken.length ? (good ? '#34d399' : '#fb7185') : 'rgba(255,255,255,0.5)', textShadow: taken.length ? `0 0 28px ${good ? 'rgba(52,211,153,0.45)' : 'rgba(251,113,133,0.45)'}` : 'none' }}>
                      {taken.length ? signed(Math.round(shown)) : '—'}
                    </div>
                    {taken.length > 0 && (
                      <div className="flex flex-wrap justify-center sm:justify-start gap-2 mt-3 text-[11px]">
                        <span className="px-2 py-1 rounded-lg" style={{ background: 'rgba(255,255,255,0.08)' }}><b>{s.wins ?? 0}/{s.taken ?? 0}</b> options paid</span>
                        {s.centre != null && <span className="px-2 py-1 rounded-lg" style={{ background: 'rgba(255,255,255,0.08)' }}>{s.centreIs} <b>{num(s.centre, 2)}</b></span>}
                        {s.settled && <span className="px-2 py-1 rounded-lg" style={{ background: 'rgba(255,255,255,0.08)' }}>{official}</span>}
                      </div>
                    )}
                  </div>
                </div>
                <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
                  <Glass label="Capital used" value={inr(used)} sub={`${inr(s.capitalFree)} free of ${inr(r.capital)}`}>
                    <div className="h-1.5 rounded-full mt-2" style={{ background: 'rgba(255,255,255,0.12)' }}>
                      <div className="h-1.5 rounded-full" style={{ width: `${Math.min(100, (used / (r.capital || 1)) * 100)}%`, background: `linear-gradient(90deg, ${idx.c1}, ${idx.c2})` }} />
                    </div>
                  </Glass>
                  <Glass label="Worst case" value={d.payoffRange ? signed(d.payoffRange.worst) : '—'} color={d.payoffRange ? (d.payoffRange.worst >= 0 ? '#34d399' : '#fb7185') : undefined}
                    sub={`within ${r.guardRange || `±${r.worstCaseRange || 200} pts`} · guard −${inr(r.worstCaseLimit)}`} />
                  <Glass label="Lean per point" value={`${Number(s.exposurePerPoint) > 0 ? '+' : ''}${inr(s.exposurePerPoint)}`} sub={`limit ±${inr(r.maxPerPoint)}`}>
                    <div className="relative h-1.5 rounded-full mt-2" style={{ background: 'linear-gradient(90deg, #fb7185, rgba(255,255,255,0.15) 50%, #34d399)' }}>
                      <div className="absolute -top-1 w-1 h-3.5 rounded bg-white" style={{ left: `calc(${50 + Math.max(-1, Math.min(1, (Number(s.exposurePerPoint) || 0) / (r.maxPerPoint || 1))) * 50}% - 2px)` }} />
                    </div>
                  </Glass>
                  <Glass label={open.length ? 'If sold now' : 'Loss stop'} value={open.length ? signed(s.markedToBid) : s.stopped ? 'STOPPED' : 'Armed'}
                    color={open.length ? (s.markedToBid >= 0 ? '#34d399' : '#fb7185') : s.stopped ? '#fb7185' : '#34d399'}
                    sub={open.length ? 'at the bid, after selling charges' : `stops new buys at −${inr(r.lossLimit)}`} />
                </div>
              </div>
              {ls && (
                <div className="mt-5 grid grid-cols-2 md:grid-cols-4 gap-3 text-xs">
                  {[['Running average', num(ls.runningAverage, 2)], ['Window done', `${num((ls.fractionDone || 0) * 100, 0)}%`], ['Projected settlement', `${num(ls.expected, 2)} ± ${num(ls.sd, 1)}`], [idx.label, num(ls.spot, 2)]].map(([k, v]) => (
                    <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'rgba(255,255,255,0.07)', border: '1px solid rgba(255,255,255,0.1)' }}>
                      <div style={{ color: 'rgba(255,255,255,0.6)' }}>{k}</div><div className="font-extrabold num text-sm">{v}</div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          </section>

          {/* honest off-switch banner when this index's settlement book is record-only */}
          {!bookEnabled && (
            <div className="rounded-2xl px-4 py-3 text-xs flex flex-wrap items-center justify-between gap-2"
              style={{ background: 'color-mix(in srgb, var(--amber) 10%, var(--panel))', border: '1px solid color-mix(in srgb, var(--amber) 35%, transparent)' }}>
              <div>
                <b className="t-amber">Settlement book is RECORD-ONLY for {und}.</b>{' '}
                <span className="t-muted">
                  Only <b>{activeIndices.join(', ') || 'SENSEX'}</b> executes 15:10–15:20 paper buys. {und} still streams and logs all qualifying setups as <b>SKIPPED (book off)</b> for replay validation — while <b>Deep-ITM Locked Pair Arbitrage (14:30–15:29)</b> below scans LIVE across all 5 indices.
                </span>
              </div>
              {upcomingMap[und]?.expiresToday && <Pill tone="green" live>EXPIRES TODAY</Pill>}
            </div>
          )}

          {/* rules at a glance */}
          <Card>
            <div className="flex flex-wrap items-center gap-2">
              {[
                ['⏱', `Entries ${r.window}`], ['🛒', 'Buys only'], ['💼', `${inr(r.capital)} book`], ['⚖', `Lean ≤ ${inr(r.maxPerPoint)}/pt`],
                ['📦', `≤ ${inr(r.maxPerPosition)} a position`], ['🛡', `Worst ≤ −${inr(r.worstCaseLimit)} within ±${r.worstCaseRange} pts`], ['⛔', `Stop at −${inr(r.lossLimit)}`], ['🎯', 'Held to 15:30 settlement'],
              ].map(([ic, t]) => (
                <span key={t} className="rounded-full px-3 py-1 text-[11px] font-semibold" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>{ic} {t}</span>
              ))}
              <button type="button" className="text-[11px] font-bold ml-auto" style={{ color: 'var(--accent)' }} onClick={() => setShowRules((v) => !v)}>{showRules ? 'Hide details' : 'How fills are priced'}</button>
            </div>
            {showRules && <div className="text-xs t-muted mt-3 leading-relaxed">Fills: {r.fills}. A signal is taken only if {r.filters}. {und !== 'NIFTY' && 'For this index the lean cap and the guard range scale with its level. '}Valued at the minute-close average after 15:30, then at the official settlement.</div>}
          </Card>

          {/* session timeline */}
          <Card>
            <Title icon={ICONS.session} color={idx.c1} sub="each dot is a position bought; grey dots are signals the rules skipped">Session · 15:00 to 15:30</Title>
            <SessionTimeline taken={taken} skipped={skipped} window={r.window} />
          </Card>

          {/* payoff and stress */}
          <div className="grid lg:grid-cols-3 gap-4">
            <Card className="lg:col-span-2">
              <Title icon={ICONS.payoff} color="#10b981" sub="whole book after buying charges and exercise STT · strikes held marked below the axis"
                right={d.payoffRange && <span className="text-xs t-muted">worst <b style={{ color: tone(d.payoffRange.worst) }}>{signed(d.payoffRange.worst)}</b> · best <b style={{ color: tone(d.payoffRange.best) }}>{signed(d.payoffRange.best)}</b></span>}>
                Payoff at settlement
              </Title>
              <PayoffChart curve={d.payoff} centre={s.centre} centreIs={s.centreIs} positions={taken} />
            </Card>
            <Card>
              <Title icon={ICONS.stress} color="#f59e0b" sub={`from the ${s.centreIs || 'settlement'}`}>If settlement moves</Title>
              <Stress stress={d.stress} />
            </Card>
          </div>

          {/* positions */}
          <Card>
            <Title icon={ICONS.positions} color="#a855f7" sub="bought at the ask plus part of the spread · held to the 15:30 settlement"
              right={(
                <div className="flex items-center gap-2">
                  <span className="text-xs t-muted hidden sm:inline">{s.taken || 0} positions · {s.lots || 0} lots · {inr(used)}</span>
                  <Chip active={view === 'cards'} onClick={() => setView('cards')}>Cards</Chip>
                  <Chip active={view === 'table'} onClick={() => setView('table')}>Table</Chip>
                </div>
              )}>
              Positions
            </Title>
            {!taken.length ? <Empty>No positions. The book trades {r.window} on {idx.label} expiry days ({idx.cadence}).</Empty> : view === 'cards' ? (
              <div className="grid sm:grid-cols-2 xl:grid-cols-4 gap-3">
                {taken.map((p) => {
                  const ce = p.type === 'CE';
                  const net = p.net ?? p.atCentre;
                  const paidNote = String(p.note || '').match(/ask ([\d.]+), spread ([\d.]+)/);
                  const exit = open.length ? p.bid : p.payoff;
                  const cA = ce ? '#0ea5e9' : '#a855f7', cB = ce ? '#22d3ee' : '#ec4899';
                  return (
                    <div key={p.id} className="rounded-2xl overflow-hidden transition hover:-translate-y-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                      <div className="px-4 py-3 text-white flex items-center justify-between" style={{ background: `linear-gradient(135deg, ${cA}, ${cB})` }}>
                        <div>
                          <div className="text-[10px] font-extrabold uppercase tracking-wider opacity-80">{ce ? 'Call' : 'Put'} · bought {hms(p.at)}</div>
                          <div className="text-2xl font-black num leading-tight">{p.strike} <span className="text-sm opacity-90">{p.type}</span></div>
                        </div>
                        <div className="text-right">
                          <div className="text-[10px] opacity-80">lots</div>
                          <div className="text-xl font-black">{p.lots}</div>
                        </div>
                      </div>
                      <div className="px-4 py-3">
                        <div className="flex items-center justify-between text-sm">
                          <div><div className="text-[10px] t-muted uppercase font-bold">Paid</div><b className="num t-text">{num(p.entry, 2)}</b></div>
                          <div className="t-muted">→</div>
                          <div className="text-right"><div className="text-[10px] t-muted uppercase font-bold">{open.length ? 'Bid now' : 'Settled at'}</div><b className="num t-text">{exit != null ? num(exit, 2) : '—'}</b></div>
                        </div>
                        {paidNote && <div className="text-[10px] t-muted mt-1">ask {paidNote[1]} · spread {paidNote[2]} · capital {inr(p.capital)}</div>}
                        <div className="mt-3 flex items-end justify-between">
                          <span className="text-[10px] t-muted">{p.exerciseStt != null ? `STT ${inr(p.exerciseStt)}` : p.status}</span>
                          <span className="text-xl font-black num" style={{ color: tone(net) }}>{signed(net)}{p.net == null ? '*' : ''}</span>
                        </div>
                        <div className="h-1.5 rounded-full mt-2" style={{ background: 'var(--panel-border)' }}>
                          <div className="h-1.5 rounded-full" style={{ width: `${(Math.abs(net || 0) / maxNet) * 100}%`, background: (net || 0) >= 0 ? 'var(--green)' : 'var(--red)' }} />
                        </div>
                      </div>
                    </div>
                  );
                })}
              </div>
            ) : (
              <div className="overflow-x-auto">
                <table className="table-crystal text-xs">
                  <thead><tr>
                    <th>Time</th><th>Option</th><th className="text-right">Lots</th><th className="text-right">Paid</th><th className="text-right">Capital</th>
                    <th className="text-right">{open.length ? 'Bid / ask' : 'Settled at'}</th><th className="text-right">Edge / unit</th><th className="text-right">STT</th><th style={{ minWidth: 160 }}>Net</th>
                  </tr></thead>
                  <tbody>
                    {taken.map((p) => {
                      const ce = p.type === 'CE';
                      const net = p.net ?? p.atCentre;
                      const paidNote = String(p.note || '').match(/ask ([\d.]+), spread ([\d.]+)/);
                      const edge = p.payoff != null ? p.payoff - p.entry : null;
                      return (
                        <tr key={p.id}>
                          <td className="font-mono">{hms(p.at)}</td>
                          <td>
                            <span className="inline-flex items-center gap-1.5">
                              <span className="px-1.5 py-0.5 rounded text-[10px] font-extrabold text-white" style={{ background: ce ? '#0ea5e9' : '#a855f7' }}>{p.type}</span>
                              <b className="t-text">{p.strike}</b>
                            </span>
                          </td>
                          <td className="text-right font-bold">{p.lots}</td>
                          <td className="text-right font-mono">{num(p.entry, 2)}{paidNote && <div className="text-[10px] t-muted">ask {paidNote[1]} · spread {paidNote[2]}</div>}</td>
                          <td className="text-right font-mono t-muted">{inr(p.capital)}</td>
                          <td className="text-right font-mono">{open.length ? (p.bid != null ? `${num(p.bid, 2)} / ${num(p.ask, 2)}` : '—') : (p.payoff != null ? num(p.payoff, 2) : '—')}</td>
                          <td className="text-right font-mono" style={{ color: tone(edge) }}>{edge == null ? '—' : `${edge > 0 ? '+' : ''}${num(edge, 2)}`}</td>
                          <td className="text-right font-mono t-muted">{p.exerciseStt != null ? inr(p.exerciseStt) : '—'}</td>
                          <td>
                            <div className="flex items-center gap-2">
                              <div className="flex-1 h-2 rounded-full" style={{ background: 'var(--panel-2)' }}>
                                <div className="h-2 rounded-full" style={{ width: `${(Math.abs(net || 0) / maxNet) * 100}%`, background: (net || 0) >= 0 ? 'var(--green)' : 'var(--red)' }} />
                              </div>
                              <b className="num w-16 text-right" style={{ color: tone(net) }}>{signed(net)}{p.net == null ? '*' : ''}</b>
                            </div>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                  <tfoot><tr>
                    <td colSpan={2} className="font-extrabold t-text">Total</td>
                    <td className="text-right font-extrabold">{s.lots}</td><td />
                    <td className="text-right font-mono">{inr(used)}</td><td colSpan={3} />
                    <td className="text-right font-extrabold num" style={{ color: tone(result) }}>{signed(result)}</td>
                  </tr></tfoot>
                </table>
                {!s.settled && <div className="text-[11px] t-muted mt-2">* not settled yet: value if {idx.label} settles at the {s.centreIs} ({num(s.centre, 2)}).</div>}
              </div>
            )}
          </Card>

          {/* why skipped + record */}
          <div className="grid lg:grid-cols-3 gap-4">
            <Card>
              <Title icon={ICONS.skipped} color="#64748b" sub={`${skipped.length} signals the rules did not take`}
                right={<button type="button" className="text-[11px] font-bold" style={{ color: 'var(--accent)' }} onClick={() => setShowAll((v) => !v)}>{showAll ? 'Hide log' : 'Every decision'}</button>}>
                Why signals were skipped
              </Title>
              <SkipReasons skipped={skipped} />
            </Card>
            <Card className="lg:col-span-2">
              <Title icon={ICONS.record} color="#eab308" sub="click a bar to open that expiry"
                right={<span className="text-xs t-muted">{settled.length} settled · {wins} profitable · total <b style={{ color: tone(total) }}>{signed(total)}</b></span>}>
                Record by expiry
              </Title>
              <RecordChart history={hist} selected={day || d.day} onPick={setDay} />
              <div className="text-[11px] t-muted mt-2">Days before an index went live are replays of that day&apos;s recorded paper fills through the same rules. Paper fills assume the quantity shown was there at the price shown.</div>
            </Card>
          </div>

          {showAll && (
            <Card>
              <Title icon={ICONS.log} sub="every signal in the entry window, first sighting per option">Decision log</Title>
              <div className="overflow-x-auto max-h-96 overflow-y-auto">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Time</th><th>Signal</th><th className="text-right">Price</th><th className="text-right">Projected at entry</th><th className="text-right">Lots</th><th>Decision</th></tr></thead>
                  <tbody>
                    {(d.decisions || []).map((x) => (
                      <tr key={x.id}>
                        <td className="font-mono">{hms(x.at)}</td>
                        <td className="t-text">{x.side === 'BUY' ? 'Buy' : 'Sell'} {x.strike} {x.type}</td>
                        <td className="text-right font-mono">{num(x.entry, 2)}</td>
                        <td className="text-right font-mono t-muted">{x.projectedAtEntry != null ? num(x.projectedAtEntry, 2) : '—'}</td>
                        <td className="text-right">{x.lots || '—'}</td>
                        <td>{x.held ? <Pill tone="green">bought</Pill> : <span className="t-muted">{reasonOf(x.note)}</span>}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </Card>
          )}
          <PairScannerCard upcoming={upcomingMap} />
          <ExpiryReplayBacktestCard />
        </>
      )}
    </div>
  );
}
