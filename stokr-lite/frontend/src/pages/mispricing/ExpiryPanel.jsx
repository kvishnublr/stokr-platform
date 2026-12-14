// Expiry-day settlement window (15:00-15:30): options bought or sold because settlement is the average of the last
// 30 minutes, not the 15:30 print. Each expiry scored at the official NSE settlement, distinct trades only, with what the
// capital could actually have taken. Shown beside what the live paper expiry book really did. Paper only.
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { ResponsiveContainer, ComposedChart, Line, XAxis, YAxis, Tooltip, CartesianGrid, ReferenceLine, ReferenceArea } from 'recharts';
import client from '../../api/client';
import { Empty, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber, Icon, dur, useTick } from './MonitorVisuals';

const DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const dayOf = (d) => DAY.format(new Date(`${d}T12:00:00+05:30`));
const tone = (v) => (v > 0 ? 'var(--green)' : v < 0 ? 'var(--red)' : 'var(--muted)');
const pct = (a, b) => (b > 0 ? Math.max(0, Math.min(100, (100 * a) / b)) : 0);

// ---------------------------------------------------------------- small pieces

function Ring({ value, size = 44, color = 'var(--green)', label }) {
  const r = (size - 6) / 2, c = 2 * Math.PI * r;
  return (
    <div className="relative shrink-0" style={{ width: size, height: size }}>
      <svg width={size} height={size} className="-rotate-90">
        <circle cx={size / 2} cy={size / 2} r={r} fill="none" stroke="var(--panel-border)" strokeWidth="5" />
        <circle cx={size / 2} cy={size / 2} r={r} fill="none" stroke={color} strokeWidth="5" strokeLinecap="round"
          strokeDasharray={c} strokeDashoffset={c * (1 - value / 100)} style={{ transition: 'stroke-dashoffset 1s ease' }} />
      </svg>
      <div className="absolute inset-0 flex items-center justify-center text-[11px] font-extrabold t-text num">{label ?? `${Math.round(value)}%`}</div>
    </div>
  );
}

function Bar({ value, max, color = 'var(--accent)', h = 6 }) {
  return (
    <div className="w-full rounded-full overflow-hidden" style={{ height: h, background: 'var(--panel-border)' }}>
      <div className="h-full rounded-full mp-grow" style={{ width: `${pct(value, max)}%`, background: color }} />
    </div>
  );
}

function Score({ icon, label, value, sub, color = 'var(--accent)', children }) {
  return (
    <div className="panel panel-pad mp-up relative overflow-hidden">
      <div className="absolute -right-8 -top-8 w-24 h-24 rounded-full opacity-15" style={{ background: color }} />
      <div className="flex items-center gap-2 mb-2">
        <span className="w-7 h-7 rounded-lg flex items-center justify-center p-1.5" style={{ background: `color-mix(in srgb, ${color} 15%, transparent)`, color }}>{icon}</span>
        <span className="text-[10px] uppercase font-bold tracking-wider t-muted">{label}</span>
      </div>
      <div className="text-2xl font-extrabold num" style={{ color }}>{value}</div>
      {sub && <div className="text-[11px] t-muted mt-0.5">{sub}</div>}
      {children}
    </div>
  );
}

// ---------------------------------------------------------------- header: next expiry + the window explained

function nextExpiry(upcoming) {
  const row = (upcoming || []).find((u) => u.index === 'NIFTY');
  const m = row && /^(\d{4}-\d{2}-\d{2})/.exec(row.next);
  return m ? m[1] : null;
}

function Countdown({ day }) {
  useTick(1000);
  if (!day) return null;
  const start = new Date(`${day}T15:00:00+05:30`), end = new Date(`${day}T15:30:00+05:30`), now = new Date();
  const live = now >= start && now < end;
  const done = now >= end;
  return (
    <div className="rounded-2xl px-4 py-3 flex items-center gap-3" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="relative w-11 h-11 shrink-0">
        {live && <span className="mp-ring" style={{ borderColor: 'var(--amber)' }} />}
        <div className="absolute inset-0 rounded-full flex items-center justify-center p-2.5" style={{ background: 'var(--amber-soft)', color: 'var(--amber)' }}>{Icon.clock}</div>
      </div>
      <div>
        <div className="text-[10px] uppercase font-bold tracking-wider t-muted">Next NIFTY expiry</div>
        <div className="font-extrabold t-text">{dayOf(day)}</div>
        <div className="text-xs t-muted">
          {live ? <b style={{ color: 'var(--amber)' }}>window live · {dur((end - now) / 1000)} left</b>
            : done ? 'window closed · scoring at settlement'
              : <>window opens in <b className="t-text num">{dur((start - now) / 1000)}</b></>}
        </div>
      </div>
    </div>
  );
}

/** 14:55 → 15:30 strip: the averaging window and the three entry bands. */
function WindowStrip() {
  const pos = (m) => `${((m + 5) / 35) * 100}%`;
  const bands = [
    { a: 0, b: 10, t: 'early', c: 'var(--amber)', note: 'most of the average still open' },
    { a: 10, b: 20, t: 'sweet spot', c: 'var(--green)', note: 'a third fixed, options still liquid' },
    { a: 20, b: 30, t: 'late', c: 'var(--accent)', note: 'mostly fixed, thin and few' },
  ];
  return (
    <div className="mt-4">
      <div className="relative h-10 rounded-xl overflow-hidden" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
        {bands.map((x) => (
          <div key={x.a} className="absolute top-0 bottom-0 flex items-center justify-center text-[11px] font-bold"
            style={{ left: pos(x.a), width: `${(10 / 35) * 100}%`, background: `color-mix(in srgb, ${x.c} 16%, transparent)`, color: x.c, borderLeft: `1px dashed ${x.c}` }}>
            {x.t}
          </div>
        ))}
        <div className="absolute top-0 bottom-0 flex items-center pl-2 text-[11px] t-muted" style={{ left: 0, width: pos(0) }}>pre</div>
      </div>
      <div className="relative h-4 text-[10px] t-muted num">
        {[-5, 0, 10, 20, 30].map((m) => (
          <span key={m} className={`absolute ${m < 0 ? '' : m === 30 ? '-translate-x-full' : '-translate-x-1/2'}`} style={{ left: pos(m) }}>{m < 0 ? '14:55' : `15:${String(m).padStart(2, '0')}`}</span>
        ))}
      </div>
      <div className="grid sm:grid-cols-3 gap-2 mt-2 text-[11px] t-muted">
        {bands.map((x) => <div key={x.a} className="flex items-center gap-1.5"><span className="w-2 h-2 rounded-full" style={{ background: x.c }} /><b className="t-text">15:{String(x.a).padStart(2, '0')}–15:{x.b}</b> {x.note}</div>)}
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- one expiry

function PathChart({ path, settlement }) {
  const rows = (path || []).map((p) => ({ t: String(p.t).slice(0, 5), close: Number(p.close), avg: p.minutesIn > 0 ? Number(p.runningAvg) : null }));
  if (!rows.length) return <div className="text-sm t-muted py-10 text-center">No minute bars stored for this day.</div>;
  const vals = rows.flatMap((r) => [r.close, r.avg]).filter((v) => v != null).concat(settlement ? [settlement] : []);
  const lo = Math.min(...vals), hi = Math.max(...vals), padY = Math.max(2, (hi - lo) * 0.12);
  return (
    <div style={{ height: 230 }}>
      <ResponsiveContainer>
        <ComposedChart data={rows} margin={{ top: 10, right: 12, bottom: 0, left: -6 }}>
          <CartesianGrid stroke="var(--panel-border)" vertical={false} />
          <ReferenceArea x1="15:00" x2={rows[rows.length - 1].t} fill="var(--amber)" fillOpacity={0.07} />
          <XAxis dataKey="t" stroke="var(--muted)" fontSize={10} minTickGap={24} />
          <YAxis stroke="var(--muted)" fontSize={10} domain={[Math.floor(lo - padY), Math.ceil(hi + padY)]} tickFormatter={(v) => num(v, 0)} width={52} />
          <Tooltip contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 10, fontSize: 12 }}
            formatter={(v, n) => [num(v, 2), n]} labelStyle={{ color: 'var(--muted)' }} />
          {settlement && <ReferenceLine y={settlement} stroke="var(--green)" strokeDasharray="6 4"
            label={{ value: `settled ${num(settlement, 2)}`, fill: 'var(--green)', fontSize: 10, position: 'insideTopLeft' }} />}
          <Line type="monotone" dataKey="close" name="NIFTY" stroke="var(--muted)" strokeWidth={1.5} dot={false} isAnimationActive animationDuration={900} />
          <Line type="monotone" dataKey="avg" name="Running average" stroke="var(--accent)" strokeWidth={2.5} dot={false} connectNulls isAnimationActive animationDuration={1200} />
        </ComposedChart>
      </ResponsiveContainer>
    </div>
  );
}

function Buckets({ rows }) {
  const colors = ['var(--amber)', 'var(--green)', 'var(--accent)'];
  return (
    <div className="grid gap-2">
      {(rows || []).map((b, i) => (
        <div key={b.window} className="rounded-xl p-3 flex items-center gap-3 mp-up" style={{ background: 'var(--panel-2)', animationDelay: `${i * 80}ms` }}>
          <Ring value={pct(b.wins, b.trades)} color={colors[i]} />
          <div className="flex-1 min-w-0">
            <div className="flex items-baseline justify-between gap-2">
              <span className="font-mono text-xs font-bold t-text">{b.window}</span>
              <span className="font-extrabold num" style={{ color: tone(b.net) }}>{inr(b.net)}</span>
            </div>
            <div className="text-[11px] t-muted">{b.wins} of {b.trades} profitable · worst single <span className={pnlClass(b.worst)}>{inr(b.worst)}</span></div>
          </div>
        </div>
      ))}
    </div>
  );
}

function PlanCard({ p, on, onClick, capital }) {
  const s = p.ifSettlementMoved || {};
  return (
    <button type="button" onClick={onClick} className="text-left rounded-xl p-3 transition-all"
      style={{ background: on ? 'var(--accent-soft)' : 'var(--panel-2)', border: `1.5px solid ${on ? 'var(--accent)' : 'transparent'}`, transform: on ? 'translateY(-2px)' : 'none' }}>
      <div className="flex items-start justify-between gap-2">
        <div className="text-xs font-bold t-text leading-snug">{p.label}</div>
        {p.balanced && <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full shrink-0" style={{ background: 'var(--green-soft)', color: 'var(--green)' }}>BALANCED</span>}
      </div>
      <div className="text-xl font-extrabold num mt-1" style={{ color: tone(p.net) }}>{inr(p.net)}</div>
      <div className="mt-2 space-y-1.5 text-[10px] t-muted">
        <div className="flex justify-between"><span>{p.wins}/{p.taken} profitable</span><span>worst <span className={pnlClass(p.worst)}>{inr(p.worst)}</span></span></div>
        <Bar value={p.wins} max={p.taken} color="var(--green)" h={4} />
        <div className="flex justify-between"><span>capital used</span><span className="num">{inr(p.capitalUsed)}</span></div>
        <Bar value={p.capitalUsed} max={capital} color="var(--accent)" h={4} />
      </div>
      <div className="flex gap-1 mt-2">
        {['-10', '+10'].map((k) => (
          <span key={k} className="flex-1 text-center rounded-md py-0.5 text-[10px] font-bold num"
            style={{ background: `color-mix(in srgb, ${tone(s[k])} 12%, transparent)`, color: tone(s[k]) }} title={`Same trades if settlement came out ${k} points`}>
            {k} pts {inr(s[k])}
          </span>
        ))}
      </div>
    </button>
  );
}

function Trades({ rows }) {
  if (!rows?.length) return <div className="text-xs t-muted py-3">Nothing taken under this plan.</div>;
  const max = Math.max(...rows.map((t) => Math.abs(Number(t.net) || 0)), 1);
  return (
    <div className="space-y-1.5">
      {rows.map((t, i) => {
        const buy = /^buy/i.test(t.trade);
        return (
          <div key={i} className="flex items-center gap-3 rounded-lg px-3 py-2 text-xs mp-up" style={{ background: 'var(--panel-2)', animationDelay: `${i * 40}ms` }}>
            <span className="font-mono t-muted shrink-0">{String(t.at).slice(0, 5)}</span>
            <span className="t-text flex-1 min-w-0">
              <span className="text-[9px] font-extrabold px-1.5 py-0.5 rounded mr-1.5" style={{ background: buy ? 'var(--green-soft)' : 'var(--red-soft)', color: buy ? 'var(--green)' : 'var(--red)' }}>{buy ? 'BUY' : 'SELL'}</span>
              {t.trade.replace(/^(buy|sell)\s+/i, '')}
              <span className="t-muted"> @ {num(t.price, 2)} × {t.lots}</span>
              {t.note === 'cut to capital' && <span className="t-amber"> · cut</span>}
            </span>
            <span className="text-right num t-muted hidden sm:inline shrink-0" title="capital per lot">{inr(t.capitalPerLot)}/lot</span>
            <div className="flex items-center gap-2 justify-end shrink-0">
              <div className="w-12 h-1.5 rounded-full overflow-hidden hidden sm:block" style={{ background: 'var(--panel-border)' }}>
                <div className="h-full" style={{ width: `${pct(Math.abs(t.net), max)}%`, background: tone(t.net) }} />
              </div>
              <span className="font-bold num" style={{ color: tone(t.net) }}>{inr(t.net)}</span>
            </div>
          </div>
        );
      })}
    </div>
  );
}

function Day({ d, capital, margin, real, realCapital }) {
  const plans = d.plans || [];
  const [plan, setPlan] = useState('mid1510buy');
  const rb = d[plan] || plans[0] || {};
  const best = plans.reduce((a, p) => (a == null || p.net > a.net ? p : a), null);
  const official = d.source?.startsWith('NSE');
  const higher = d.betHigherShare;
  return (
    <div className="space-y-4">
      <div className="grid gap-3 grid-cols-2 xl:grid-cols-4">
        <Score icon={Icon.wallet} label={`Live paper book · ${inr(realCapital)}`} color={real?.net != null ? tone(real.net) : 'var(--muted)'}
          value={real ? (real.net == null ? 'open' : <AnimatedNumber value={real.net} format={inr} />) : '—'}
          sub={real ? `${real.taken} taken · ${real.skipped} skipped by the rules` : 'no live book that day'} />
        <Score icon={Icon.layers} label={`Study · ${rb.label || ''}`} color={tone(rb.net)} value={<AnimatedNumber value={rb.net || 0} format={inr} />}
          sub={`${rb.taken ?? 0} trades · ${rb.lots ?? 0} lots · worst ${inr(rb.worst)}`} />
        <Score icon={Icon.gauge} label="Settlement" color="var(--accent)" value={num(d.settlement, 2)}
          sub={official ? 'official NSE bhavcopy' : 'estimate · NSE file not loaded yet'} />
        <Score icon={Icon.radar} label="Which way signals leaned" color="var(--amber)" value={higher == null ? '—' : `${Math.round(higher)}% up`}
          sub={`${d.wins} of ${d.distinct} distinct signals were right`}>
          {higher != null && (
            <div className="flex h-1.5 rounded-full overflow-hidden mt-2">
              <div style={{ width: `${higher}%`, background: 'var(--green)' }} />
              <div style={{ width: `${100 - higher}%`, background: 'var(--red)' }} />
            </div>
          )}
        </Score>
      </div>

      <div className="grid gap-4 lg:grid-cols-5">
        <div className="lg:col-span-3 panel panel-pad">
          <div className="flex items-center justify-between mb-1">
            <div className="label">Index and its running average · 15:00–15:30</div>
            <div className="flex gap-3 text-[10px] t-muted">
              <span className="flex items-center gap-1"><span className="w-3 h-0.5" style={{ background: 'var(--muted)' }} />NIFTY</span>
              <span className="flex items-center gap-1"><span className="w-3 h-1 rounded" style={{ background: 'var(--accent)' }} />average so far</span>
              <span className="flex items-center gap-1"><span className="w-3 border-t border-dashed" style={{ borderColor: 'var(--green)' }} />settlement</span>
            </div>
          </div>
          <PathChart path={d.path} settlement={d.settlement} />
          <div className="text-[11px] t-muted">As the blue line flattens, the settlement is mostly known while options still trade on the grey line. The gap between them is the edge.</div>
        </div>
        <div className="lg:col-span-2 panel panel-pad">
          <div className="label mb-2">When the entry was made</div>
          <Buckets rows={d.byEntryTime} />
          <div className="text-[11px] t-muted mt-2">Ring = share of trades that ended profitable at settlement.</div>
        </div>
      </div>

      <div className="panel panel-pad">
        <div className="flex flex-wrap items-center justify-between gap-2 mb-3">
          <div>
            <div className="label">What {inr(capital)} could have taken · pick a plan</div>
            <div className="text-[11px] t-muted">Replay of the day's signals under each rule set, capped by capital. Best: <b className="t-text">{best?.label}</b> {inr(best?.net)}.</div>
          </div>
          <Pill tone="muted">study · not the live book</Pill>
        </div>
        <div className="grid gap-2 grid-cols-1 sm:grid-cols-2 xl:grid-cols-3">
          {plans.map((p) => <PlanCard key={p.key} p={p} on={p.key === (rb.key || plan)} onClick={() => setPlan(p.key)} capital={capital} />)}
        </div>
        <div className="flex items-center justify-between mt-5 mb-2">
          <div className="label">Trades in “{rb.label}”</div>
          {rb.exposurePerPointAtEntry != null && <span className="text-[11px] t-muted">leans <b className="t-text num">{inr(rb.exposurePerPointAtEntry)}</b> per point of settlement</span>}
        </div>
        <Trades rows={rb.trades} />
        <details className="mt-4 text-[11px] t-muted">
          <summary className="cursor-pointer font-bold">Sensitivity and theoretical totals</summary>
          <div className="mt-2 grid sm:grid-cols-3 gap-2">
            <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}>All {d.distinct} distinct signals at full size: <b className={pnlClass(d.netAllLots)}>{inr(d.netAllLots)}</b> — needs far more capital than the account has; not achievable.</div>
            <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}>Same signals if settlement 2 pts lower: <b className={pnlClass(d.ifSettlement2ptsLower)}>{inr(d.ifSettlement2ptsLower)}</b></div>
            <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}>Same signals if settlement 2 pts higher: <b className={pnlClass(d.ifSettlement2ptsHigher)}>{inr(d.ifSettlement2ptsHigher)}</b></div>
          </div>
          <div className="mt-2">A bought option ties up its premium; a sold one about {num(margin * 100, 0)}% of index value as margin (estimate incl. the 2% expiry-day extra). Everything settles at 15:30, so the capital is free again next expiry. Balanced plans cap how far the book leans one way using only what was known at each entry.</div>
        </details>
      </div>
    </div>
  );
}

/** Band locks taken on paper: bought call + bought put of the expiring series, scored at the official settlement. */
function BandLocks({ rows }) {
  const total = rows.reduce((a, r) => a + (Number(r.actual) || 0), 0);
  return (
    <div className="panel panel-pad">
      <div className="flex flex-wrap items-center gap-3 mb-2">
        <span className="w-8 h-8 rounded-lg flex items-center justify-center p-1.5" style={{ background: 'var(--green-soft)', color: 'var(--green)' }}>{Icon.layers}</span>
        <div className="flex-1 min-w-0">
          <div className="font-bold t-text">Band locks <span className="text-xs t-muted font-normal">· near risk-free</span></div>
          <div className="text-[11px] t-muted">A deep call below the index + a deep put above it pay exactly the strike gap at settlement. Bought for less than the gap after charges, the difference is locked.</div>
        </div>
        {rows.length ? <span className="font-extrabold num" style={{ color: tone(total) }}>{inr(total)}</span>
          : <span className="text-[11px] font-bold px-2 py-1 rounded-full" style={{ background: 'var(--panel-2)', color: 'var(--muted)' }}>none taken yet</span>}
      </div>
      {!!rows.length && (
        <div className="overflow-x-auto">
          <table className="table-crystal text-xs whitespace-nowrap">
            <thead><tr><th>Expiry</th><th>Time</th><th>Band</th><th className="text-right">Call @</th><th className="text-right">Put @</th><th className="text-right">Lots</th><th className="text-right">Premium</th><th className="text-right">Locked at fill</th><th className="text-right">Leg by leg</th><th className="text-right">At settlement</th></tr></thead>
            <tbody>{rows.map((r, i) => (
              <tr key={i}><td>{dayOf(r.day)}</td><td className="font-mono">{String(r.at).slice(0, 8)}</td><td className="t-text">{r.band}</td>
                <td className="text-right font-mono">{num(r.callPrice, 2)}</td><td className="text-right font-mono">{num(r.putPrice, 2)}</td><td className="text-right">{r.lots}</td>
                <td className="text-right font-mono t-muted">{inr(r.premiumPaid)}</td><td className={`text-right font-mono ${pnlClass(r.lockedAtFill)}`}>{inr(r.lockedAtFill)}</td>
                <td className={`text-right font-mono ${pnlClass(r.legByLeg)}`}>{r.legByLeg == null ? '—' : inr(r.legByLeg)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(r.actual)}`}>{r.actual == null ? '—' : inr(r.actual)}</td></tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </div>
  );
}

export default function ExpiryPanel() {
  const q = useQuery({ queryKey: ['mispricing-expiry-study'], queryFn: () => client.get('/mispricing/expiry-study', { params: { days: 60 } }).then((r) => r.data), refetchInterval: 60000 });
  const eb = useQuery({ queryKey: ['expiry-book', 'NIFTY', ''], queryFn: () => client.get('/mispricing/expiry-book', { params: { underlying: 'NIFTY' } }).then((r) => r.data), refetchInterval: 60000 });
  const cp = useQuery({ queryKey: ['capital-plan-upcoming'], queryFn: () => client.get('/mispricing/capital-plan', { params: { weeks: 1 } }).then((r) => r.data), staleTime: 300000 });
  const sw = q.data?.settlementWindow;
  const days = [...(sw?.days || [])].reverse();
  const [pick, setPick] = useState(null);
  const d = days.find((x) => x.day === pick) || days[0];
  const realHist = eb.data?.history || [];
  const real = d && realHist.find((h) => String(h.day).slice(0, 10) === d.day);
  const realCapital = eb.data?.rules?.capital;

  return (
    <div className="space-y-4">
      <div className="panel panel-pad mp-hero">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div className="max-w-2xl">
            <div className="flex items-center gap-2 mb-1">
              <h2 className="text-lg font-extrabold t-text">Expiry-day settlement window</h2>
              <Pill tone="accent">PAPER</Pill>
            </div>
            <div className="text-sm t-muted">
              NIFTY settles at the <b className="t-text">average of 15:00–15:30</b>, not the 15:30 price. As the window fills the settlement becomes largely known while
              options still trade on the live index — cheap ones are bought, one option per trade, held to cash settlement. <b className="t-text">Not risk-free</b>: the part of
              the average still to come can move.
            </div>
          </div>
          <Countdown day={nextExpiry(cp.data?.upcoming)} />
        </div>
        <WindowStrip />
      </div>

      {days.length > 1 && (
        <div className="mp-tabs">
          {days.map((x) => (
            <button key={x.day} type="button" className={`mp-tab ${x.day === d?.day ? 'on' : ''}`} onClick={() => setPick(x.day)}>
              {dayOf(x.day)}
              <span className="num text-[11px]" style={{ color: tone(x[`mid1510buy`]?.net) }}>{inr(x.mid1510buy?.net)}</span>
            </button>
          ))}
        </div>
      )}

      {q.isLoading ? <div className="panel panel-pad"><div className="h-40 rounded-xl mp-shimmer" /></div>
        : !d ? <div className="panel panel-pad"><Empty>No expiry-day settlement trades yet.</Empty></div>
          : (
            <>
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-base font-extrabold t-text">{dayOf(d.day)} expiry</h3>
                <Pill tone={d.source?.startsWith('NSE') ? 'green' : 'amber'}>settlement {num(d.settlement, 2)}</Pill>
                <Link to="/positions" className="text-xs font-bold ml-auto" style={{ color: 'var(--accent)' }}>Open the live expiry books →</Link>
              </div>
              <Day key={d.day} d={d} capital={sw.capital} margin={sw.shortMarginPct} real={real} realCapital={realCapital} />
            </>
          )}

      <BandLocks rows={q.data?.bandLocks || []} />
    </div>
  );
}
