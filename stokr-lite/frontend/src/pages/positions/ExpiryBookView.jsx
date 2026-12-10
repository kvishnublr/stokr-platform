// Expiry books, redesigned: a hero result, the rules at a glance, the 15:00-15:30 session timeline with every entry,
// the payoff across settlement levels with the strikes held, settlement stress as diverging bars, the positions with
// what was paid against the ask, why signals were skipped, and the record by expiry as a chart.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Pill } from '../../components/ui';
import { inr, num } from '../../lib/format';

const INDICES = [
  { v: 'NIFTY', label: 'NIFTY', cadence: 'Tue · weekly' },
  { v: 'SENSEX', label: 'SENSEX', cadence: 'Thu · weekly' },
  { v: 'BANKNIFTY', label: 'BANKNIFTY', cadence: 'monthly' },
  { v: 'FINNIFTY', label: 'FINNIFTY', cadence: 'monthly' },
  { v: 'MIDCPNIFTY', label: 'MIDCPNIFTY', cadence: 'monthly' },
  { v: 'BANKEX', label: 'BANKEX', cadence: 'monthly' },
];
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
  return <section className={`panel panel-pad ${className}`} style={style}>{children}</section>;
}

function Title({ children, right, sub }) {
  return (
    <div className="flex flex-wrap items-end justify-between gap-2 mb-3">
      <div>
        <h3 className="font-extrabold t-text text-[15px] tracking-tight">{children}</h3>
        {sub && <div className="text-[11px] t-muted mt-0.5">{sub}</div>}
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

function Stat({ label, value, sub, color, children }) {
  return (
    <div className="rounded-2xl p-4 flex flex-col gap-1" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="text-[10px] font-extrabold uppercase tracking-wider t-muted">{label}</div>
      <div className="text-2xl font-extrabold num" style={{ color: color || 'var(--text)' }}>{value}</div>
      {sub && <div className="text-[11px] t-muted leading-snug">{sub}</div>}
      {children}
    </div>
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

function Lean({ value, cap }) {
  const v = Number(value || 0);
  const pct = Math.max(-1, Math.min(1, cap ? v / cap : 0));
  return (
    <div className="mt-1">
      <div className="relative h-2 rounded-full" style={{ background: 'linear-gradient(90deg, color-mix(in srgb, var(--red) 25%, transparent), var(--panel-border) 50%, color-mix(in srgb, var(--green) 25%, transparent))' }}>
        <div className="absolute -top-1 h-4 w-1 rounded" style={{ left: `calc(${50 + pct * 50}% - 2px)`, background: Math.abs(pct) > 0.9 ? 'var(--amber)' : 'var(--accent)' }} />
        <div className="absolute top-0 h-2 w-px" style={{ left: '50%', background: 'var(--muted)' }} />
      </div>
      <div className="flex justify-between text-[10px] t-muted mt-1"><span>−{inr(cap)}</span><span>0</span><span>+{inr(cap)}</span></div>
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
      <div className="relative h-24 rounded-xl" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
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
            <div key={`t${p.id}`} title={`${hms(p.at)} bought ${p.lots} × ${p.strike} ${p.type} @ ${num(p.entry, 2)}`} className="absolute flex flex-col items-center" style={{ left: x(sec), top: 18 + row * 18, transform: 'translateX(-50%)' }}>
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

export default function ExpiryBookView() {
  const [day, setDay] = useState('');
  const [und, setUnd] = useState('NIFTY');
  const [showAll, setShowAll] = useState(false);
  const [showRules, setShowRules] = useState(false);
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
  const state = s.settled ? (official.includes('provisional') ? 'SETTLED · provisional' : 'SETTLED') : open.length ? 'HOLDING TO 15:30' : ls ? 'WINDOW LIVE' : 'WAITING FOR EXPIRY';
  const result = s.settled ? s.net : s.atCentre;
  const used = Number(s.capitalUsed || 0);
  const roc = used > 0 && result != null ? (result / used) * 100 : null;
  const settled = hist.filter((h) => h.net != null);
  const total = settled.reduce((a, h) => a + h.net, 0);
  const wins = settled.filter((h) => h.net > 0).length;
  const maxNet = Math.max(1, ...taken.map((p) => Math.abs(p.net ?? p.atCentre ?? 0)));
  const good = (result ?? 0) >= 0;
  const idx = INDICES.find((x) => x.v === und) || INDICES[0];

  return (
    <div className="space-y-4">
      {/* index and day */}
      <div className="flex flex-wrap items-center gap-2">
        {INDICES.map((x) => (
          <Chip key={x.v} active={und === x.v} onClick={() => { setUnd(x.v); setDay(''); }} title={x.cadence}>
            {x.label} <span className="opacity-70 font-semibold">· {x.cadence}</span>
          </Chip>
        ))}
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
          {/* hero */}
          <section className="rounded-3xl p-5 md:p-6 relative overflow-hidden" style={{
            background: taken.length ? (good
              ? 'linear-gradient(135deg, color-mix(in srgb, var(--green) 16%, var(--panel)), var(--panel) 60%)'
              : 'linear-gradient(135deg, color-mix(in srgb, var(--red) 16%, var(--panel)), var(--panel) 60%)') : 'var(--panel)',
            border: '1px solid var(--panel-border)',
          }}>
            <div className="flex flex-wrap items-center gap-2 mb-3">
              <span className="text-lg md:text-xl font-extrabold t-text">{idx.label} settlement book</span>
              <span className="t-muted">· {dayShort(d.day)}</span>
              <Pill tone="accent">PAPER</Pill>
              <Pill tone={s.settled ? 'green' : open.length || ls ? 'amber' : 'muted'} live={state === 'WINDOW LIVE' || state === 'HOLDING TO 15:30'}>{state}</Pill>
            </div>
            <div className="grid lg:grid-cols-[1.25fr_2fr] gap-4 items-stretch">
              <div className="rounded-2xl p-5 flex flex-col justify-center" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                <div className="text-[11px] font-extrabold uppercase tracking-wider t-muted">{s.settled ? 'Result after all charges' : taken.length ? `Value at the ${s.centreIs}` : 'No positions'}</div>
                <div className="text-5xl font-black num mt-1" style={{ color: taken.length ? tone(result) : 'var(--muted)' }}>{taken.length ? signed(result) : '—'}</div>
                {taken.length > 0 && (
                  <div className="flex flex-wrap gap-x-4 gap-y-1 mt-2 text-sm">
                    <span><b className="num" style={{ color: tone(result) }}>{roc == null ? '—' : `${num(roc, 2)}%`}</b> <span className="t-muted">on capital used</span></span>
                    <span><b className="num">{s.wins ?? 0}/{s.taken ?? 0}</b> <span className="t-muted">options paid</span></span>
                    {s.centre != null && <span><span className="t-muted">{s.centreIs}</span> <b className="num">{num(s.centre, 2)}</b></span>}
                  </div>
                )}
                {s.settled && <div className="text-[11px] t-muted mt-2">Source: {official || '—'}</div>}
              </div>
              <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
                <Stat label="Capital used" value={inr(used)} sub={`${inr(s.capitalFree)} free of ${inr(r.capital)}`}>
                  <Bar value={used} max={r.capital} />
                </Stat>
                <Stat label="Worst case" value={d.payoffRange ? signed(d.payoffRange.worst) : '—'} color={d.payoffRange ? tone(d.payoffRange.worst) : undefined}
                  sub={`any settlement within ±150 pts · guard −${inr(r.worstCaseLimit)}`} />
                <Stat label="Lean per point" value={`${Number(s.exposurePerPoint) > 0 ? '+' : ''}${inr(s.exposurePerPoint)}`} sub="judged at entry">
                  <Lean value={s.exposurePerPoint} cap={r.maxPerPoint} />
                </Stat>
                <Stat label={open.length ? 'If sold now' : 'Loss stop'} value={open.length ? signed(s.markedToBid) : s.stopped ? 'STOPPED' : 'Armed'}
                  color={open.length ? tone(s.markedToBid) : s.stopped ? 'var(--red)' : 'var(--green)'}
                  sub={open.length ? 'at the bid, after selling charges' : `no new entries below −${inr(r.lossLimit)}`} />
              </div>
            </div>
            {ls && (
              <div className="mt-4 grid grid-cols-2 md:grid-cols-4 gap-3 text-xs">
                {[['Running average', num(ls.runningAverage, 2)], ['Window done', `${num((ls.fractionDone || 0) * 100, 0)}%`], ['Projected settlement', `${num(ls.expected, 2)} ± ${num(ls.sd, 1)}`], [idx.label, num(ls.spot, 2)]].map(([k, v]) => (
                  <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'var(--accent-soft)' }}><div className="t-muted">{k}</div><div className="font-extrabold num t-text text-sm">{v}</div></div>
                ))}
              </div>
            )}
          </section>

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
            <Title sub="each dot is a position bought; grey dots are signals the rules skipped">Session · 15:00 to 15:30</Title>
            <SessionTimeline taken={taken} skipped={skipped} window={r.window} />
          </Card>

          {/* payoff and stress */}
          <div className="grid lg:grid-cols-3 gap-4">
            <Card className="lg:col-span-2">
              <Title sub="whole book after buying charges and exercise STT · strikes held marked below the axis"
                right={d.payoffRange && <span className="text-xs t-muted">worst <b style={{ color: tone(d.payoffRange.worst) }}>{signed(d.payoffRange.worst)}</b> · best <b style={{ color: tone(d.payoffRange.best) }}>{signed(d.payoffRange.best)}</b></span>}>
                Payoff at settlement
              </Title>
              <PayoffChart curve={d.payoff} centre={s.centre} centreIs={s.centreIs} positions={taken} />
            </Card>
            <Card>
              <Title sub={`from the ${s.centreIs || 'settlement'}`}>If settlement moves</Title>
              <Stress stress={d.stress} />
            </Card>
          </div>

          {/* positions */}
          <Card>
            <Title sub="bought at the ask plus part of the spread · held to the 15:30 settlement"
              right={<span className="text-xs t-muted">{s.taken || 0} positions · {s.lots || 0} lots · {inr(used)}</span>}>
              Positions
            </Title>
            {!taken.length ? <Empty>No positions. The book trades {r.window} on {idx.label} expiry days ({idx.cadence}).</Empty> : (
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
              <Title sub={`${skipped.length} signals the rules did not take`}
                right={<button type="button" className="text-[11px] font-bold" style={{ color: 'var(--accent)' }} onClick={() => setShowAll((v) => !v)}>{showAll ? 'Hide log' : 'Every decision'}</button>}>
                Why signals were skipped
              </Title>
              <SkipReasons skipped={skipped} />
            </Card>
            <Card className="lg:col-span-2">
              <Title sub="click a bar to open that expiry"
                right={<span className="text-xs t-muted">{settled.length} settled · {wins} profitable · total <b style={{ color: tone(total) }}>{signed(total)}</b></span>}>
                Record by expiry
              </Title>
              <RecordChart history={hist} selected={day || d.day} onPick={setDay} />
              <div className="text-[11px] t-muted mt-2">Days before an index went live are replays of that day&apos;s recorded paper fills through the same rules. Paper fills assume the quantity shown was there at the price shown.</div>
            </Card>
          </div>

          {showAll && (
            <Card>
              <Title sub="every signal in the entry window, first sighting per option">Decision log</Title>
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
        </>
      )}
    </div>
  );
}
