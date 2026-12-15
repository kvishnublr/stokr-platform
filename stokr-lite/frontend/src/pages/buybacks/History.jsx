// Buyback history: every offer whose last buy day has passed, replayed on real daily prices, with the performance of the
// strategy across all of them. Three honest views of the same trades: the acceptance we know (the published result, else the
// plan), the plan, and the floor (only the entitlement accepted). Plus the automatic paper trades that were actually booked.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ResponsiveContainer, BarChart, Bar, XAxis, YAxis, Tooltip, ReferenceLine, Cell, AreaChart, Area } from 'recharts';
import client from '../../api/client';
import { Empty } from '../../components/ui';
import { inr, num } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';
import { PHASE, PositionCard, short, signed, tone, pctOf } from './shared';

const VIEWS = [
  ['known', 'Best known', 'the published acceptance where it is out, otherwise the plan'],
  ['plan', 'Plan', 'our expected acceptance (entitlement or 20% assumed)'],
  ['floor', 'Worst case', 'only the entitlement accepted (7% assumed where unknown)'],
];
const GREEN = '#10b981', RED = '#f43f5e';

function pick(c, view) {
  const s = c?.scenarios || {};
  if (view === 'floor') return s.floor;
  if (view === 'plan') return s.plan;
  return s.actual || s.plan;
}

// How the offer is traded. Acceptance views only change the two strategies that tender.
export const STRATS = [
  ['AUTO', 'Our automatic rule', 'Live rule: buy on the last day only when it pays at 20% accepted with the rest 10% lower (about a 40% gap). Otherwise skip.'],
  ['RUNUP', 'Ride the run-up', 'Buy the day after the announcement, sell everything the day before the record date. Never tender.'],
  ['EARLY', 'Buy early + tender', 'Buy the day after the announcement (₹1.7L, trimmed to stay under ₹2L), tender, sell the rest when it comes back.'],
  ['LAST_DAY', 'Buy last day + tender', 'Classic: buy ₹2L the day before the record date, tender, sell the rest when it comes back.'],
];

/** One trade of an offer under a strategy and an acceptance view, in one shape for the cards and the totals. */
function legOf(c, view, strat) {
  const s = pick(c, view);
  if (!s) return null;
  if (strat === 'LAST_DAY') return { ...s, in: c.buyDay, entry: c.entry, out: c.exitDay, exit: c.exit, days: c.daysHeld, shares: c.shares, capital: c.capital, tender: true };
  const l = c.strategies?.[strat];
  if (!l) return null;
  if (strat === 'AUTO') return { ...l, acceptance: c.acceptance, tender: l.taken !== false, skipped: l.taken === false };
  if (strat === 'RUNUP') return { ...l, acceptance: 0, tender: false };
  // early + tender: rescale by the acceptance view relative to the one the server used
  return { ...l, acceptance: c.acceptance, tender: true };
}

function Ring({ value, size = 96, color = GREEN, children }) {
  const r = (size - 10) / 2, c = 2 * Math.PI * r;
  return (
    <div className="relative shrink-0" style={{ width: size, height: size }}>
      <svg width={size} height={size} className="-rotate-90">
        <circle cx={size / 2} cy={size / 2} r={r} fill="none" stroke="rgba(255,255,255,0.14)" strokeWidth="8" />
        <circle cx={size / 2} cy={size / 2} r={r} fill="none" stroke={color} strokeWidth="8" strokeLinecap="round"
          strokeDasharray={c} strokeDashoffset={c * (1 - Math.max(0, Math.min(100, value)) / 100)} style={{ transition: 'stroke-dashoffset 1s ease' }} />
      </svg>
      <div className="absolute inset-0 flex flex-col items-center justify-center">{children}</div>
    </div>
  );
}

function Stat({ label, children, sub }) {
  return (
    <div className="rounded-2xl px-4 py-3" style={{ background: 'rgba(255,255,255,0.07)', border: '1px solid rgba(255,255,255,0.10)' }}>
      <div className="text-[10px] font-extrabold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.6)' }}>{label}</div>
      <div className="text-xl font-black num mt-0.5">{children}</div>
      {sub && <div className="text-[11px]" style={{ color: 'rgba(255,255,255,0.6)' }}>{sub}</div>}
    </div>
  );
}

/** Where the result sat on the acceptance scale: what had to be accepted to break even vs the entitlement and the result. */
function AcceptanceGauge({ c, o }) {
  const be = c.breakEvenAcceptance, ent = o.entitlement_small, act = o.actual_acceptance;
  const max = Math.min(1, Math.max(0.4, (be ?? 0) + 0.1, (act ?? 0) + 0.1, (ent ?? 0) + 0.1));
  const x = (v) => `${Math.max(0, Math.min(100, (v / max) * 100))}%`;
  const safe = be != null && act != null ? act >= be : null;
  return (
    <div className="mt-3">
      <div className="flex items-center justify-between text-[10px] font-extrabold uppercase tracking-wider t-muted">
        <span>Acceptance needed vs got</span>
        {be == null ? <span style={{ color: RED }}>loses even at 100%</span> : be === 0 ? <span style={{ color: GREEN }}>paid at 0% accepted</span> : <span>break-even {pctOf(be)}</span>}
      </div>
      <div className="relative h-3 rounded-full mt-2" style={{ background: `linear-gradient(90deg, color-mix(in srgb, ${RED} 35%, transparent) 0%, color-mix(in srgb, ${RED} 35%, transparent) ${be != null ? x(be) : '100%'}, color-mix(in srgb, ${GREEN} 35%, transparent) ${be != null ? x(be) : '100%'}, color-mix(in srgb, ${GREEN} 35%, transparent) 100%)` }}>
        {ent != null && <span title="entitlement" className="absolute -top-1 w-[3px] h-5 rounded" style={{ left: x(ent), background: '#94a3b8' }} />}
        {act != null && <span title="final acceptance" className="absolute -top-1.5 w-3.5 h-6 rounded-md -translate-x-1/2 border-2" style={{ left: x(act), background: safe ? GREEN : RED, borderColor: 'var(--panel)' }} />}
      </div>
      <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-[11px] t-muted mt-1.5">
        {ent != null && <span><span className="inline-block w-2 h-2 rounded-sm mr-1" style={{ background: '#94a3b8' }} />entitlement {pctOf(ent)}</span>}
        {act != null ? <span><span className="inline-block w-2 h-2 rounded-sm mr-1" style={{ background: safe ? GREEN : RED }} />result {num(act * 100, 1)}%</span> : <span>result not published</span>}
      </div>
    </div>
  );
}

function Spark({ c, o, color, leg }) {
  const rows = (c.spark || []).map((p) => ({ d: p.d, close: p.close }));
  if (rows.length < 2) return null;
  const id = `bbg-${o.id}`;
  return (
    <div style={{ height: 70 }} className="mt-2 -mx-1">
      <ResponsiveContainer>
        <AreaChart data={rows} margin={{ top: 4, right: 4, bottom: 0, left: 4 }}>
          <defs>
            <linearGradient id={id} x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor={color} stopOpacity={0.45} />
              <stop offset="100%" stopColor={color} stopOpacity={0} />
            </linearGradient>
          </defs>
          <XAxis dataKey="d" hide />
          <YAxis hide domain={['dataMin', (m) => Math.max(m, Number(o.buyback_price))]} />
          <Tooltip contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 10, fontSize: 11 }} labelFormatter={(d) => short(d)} formatter={(v) => [`₹${num(v, 2)}`, 'close']} />
          <ReferenceLine y={Number(o.buyback_price)} stroke={GREEN} strokeDasharray="4 4" />
          <ReferenceLine x={leg.in} stroke="#0ea5e9" />
          <ReferenceLine x={leg.out} stroke="#f59e0b" />
          <Area type="monotone" dataKey="close" stroke={color} strokeWidth={2} fill={`url(#${id})`} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}

/** The same offer, three ways: a mini bar per strategy. */
function StratCompare({ c }) {
  const legs = STRATS.filter(([k]) => k !== 'AUTO').map(([k, label]) => [k, label, k === 'LAST_DAY' ? c.scenarios?.actual?.net ?? c.scenarios?.plan?.net : c.strategies?.[k]?.net]);
  const max = Math.max(1, ...legs.map((l) => Math.abs(l[2] || 0)));
  return (
    <div className="mt-3 space-y-1.5">
      <div className="text-[10px] font-extrabold uppercase tracking-wider t-muted">Same offer, three ways</div>
      {legs.map(([k, label, v]) => (
        <div key={k} className="flex items-center gap-2 text-[11px]">
          <span className="w-32 shrink-0 t-muted font-bold">{label}</span>
          <div className="flex-1 h-2.5 rounded-full relative" style={{ background: 'var(--panel-2)' }}>
            <span className="absolute top-0 bottom-0 left-1/2 w-px" style={{ background: 'var(--panel-border)' }} />
            {v != null && <span className="absolute top-0 bottom-0 rounded-full mp-grow" style={{ background: v >= 0 ? GREEN : RED, width: `${(Math.abs(v) / max) * 50}%`, ...(v >= 0 ? { left: '50%' } : { right: '50%' }) }} />}
          </div>
          <span className="w-20 text-right font-black num" style={{ color: tone(v) }}>{v == null ? 'n/a' : signed(v)}</span>
        </div>
      ))}
    </div>
  );
}

function HistoryCard({ o, view, strat, i }) {
  const [open, setOpen] = useState(false);
  const c = o.check || {};
  const s = legOf(c, view, strat);
  const ph = PHASE[o.phase] || PHASE.MISSED;
  const booked = (o.paper || []).find((p) => p.status === 'SETTLED');
  if (c.error || !s) {
    return (
      <div className="rounded-3xl p-5 mp-up" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', animationDelay: `${i * 60}ms` }}>
        <div className="font-black t-text">{o.company} <span className="text-xs t-muted font-bold">{o.symbol}</span></div>
        <div className="text-xs t-muted mt-1">{c.error ? `Replay unavailable: ${c.error}` : strat !== 'LAST_DAY' ? `Not available for this way of trading: ${c.strategies?.note || 'no announcement date'}` : 'No result'}</div>
      </div>
    );
  }
  const win = s.net > 0;
  const color = s.skipped ? '#64748b' : win ? GREEN : RED;
  const final = c.final;
  return (
    <div className="rounded-3xl overflow-hidden mp-up flex flex-col" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: '0 12px 30px -20px rgba(15,23,42,0.45)', animationDelay: `${i * 60}ms` }}>
      <div className="h-1.5" style={{ background: `linear-gradient(90deg, ${color}, color-mix(in srgb, ${color} 30%, transparent))` }} />
      <div className="p-5 flex-1 flex flex-col">
        <div className="flex items-start gap-3">
          <div className="w-11 h-11 rounded-2xl flex items-center justify-center font-black text-white shrink-0" style={{ background: `linear-gradient(135deg, ${color}, color-mix(in srgb, ${color} 55%, #0b1020))` }}>
            {o.company.slice(0, 1)}
          </div>
          <div className="min-w-0 flex-1">
            <div className="font-black t-text leading-tight truncate">{o.company}</div>
            <div className="text-[11px] t-muted">{o.symbol} · buyback ₹{num(o.buyback_price, 0)} · record {short(o.record_date)}</div>
          </div>
          <div className="text-right">
            <div className="text-2xl font-black num leading-none" style={{ color }}>{s.skipped ? 'Skipped' : signed(s.net)}</div>
            <div className="text-[11px] font-bold num mt-1" style={{ color: s.skipped ? tone(-s.skippedLoss) : color }}>
              {s.skipped ? (s.skippedLoss < 0 ? `avoided ${inr(-s.skippedLoss)} loss` : `passed up ${signed(s.skippedLoss)}`) : `${num(s.returnPct, 2)}% in ${s.days}d`}
            </div>
          </div>
        </div>
        <div className="flex flex-wrap gap-1.5 mt-3">
          <span className="text-[10px] font-extrabold px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${ph.color} 15%, transparent)`, color: ph.color }}>{ph.label}</span>
          <span className="text-[10px] font-extrabold px-2 py-0.5 rounded-full" style={{ background: final ? 'var(--green-soft)' : 'var(--amber-soft)', color: final ? 'var(--green)' : 'var(--amber)' }}>{final ? 'final' : 'provisional'}</span>
          {booked && <span className="text-[10px] font-extrabold px-2 py-0.5 rounded-full" style={{ background: 'var(--accent-soft)', color: 'var(--accent)' }}>paper booked {signed(booked.net)}</span>}
          {!o.verified && <span className="text-[10px] font-bold px-2 py-0.5 rounded-full t-muted" style={{ background: 'var(--panel-2)' }}>terms unverified</span>}
        </div>
        <Spark c={c} o={o} color={color} leg={s} />
        <div className="grid grid-cols-3 gap-2 mt-2 text-xs">
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">{s.skipped ? 'Would buy' : 'Bought'} {short(s.in)}</div>
            <div className="font-black t-text num">₹{num(s.entry, 2)}</div>
            <div className="text-[10px] t-muted">gap {num(((o.buyback_price - s.entry) / s.entry) * 100, 1)}% · {s.shares} sh</div>
          </div>
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">{s.skipped ? 'Would sell' : s.tender ? 'Rest sold' : 'Sold all'} {short(s.out)}</div>
            <div className="font-black t-text num">₹{num(s.exit, 2)}</div>
            <div className="text-[10px] num" style={{ color: tone(s.exit - s.entry) }}>{num(((s.exit - s.entry) / s.entry) * 100, 1)}% vs entry</div>
          </div>
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">Accepted</div>
            <div className="font-black t-text num">{s.skipped ? <span className="text-[11px]">plan {signed(s.planNet)}</span> : s.tender ? <>{s.accepted} <span className="text-[10px] t-muted">({num(s.acceptance * 100, 1)}%)</span></> : 'no tender'}</div>
            <div className="text-[10px] t-muted">worst dip {num(c.worstDipPct, 1)}%</div>
          </div>
        </div>
        {strat === 'LAST_DAY' || strat === 'AUTO' ? <AcceptanceGauge c={c} o={o} /> : <StratCompare c={c} />}
        <button type="button" className="text-[11px] font-bold mt-3 self-start" style={{ color: 'var(--accent)' }} onClick={() => setOpen((v) => !v)}>{open ? 'Hide details' : 'All three views & notes'}</button>
        {open && (
          <div className="mt-2 space-y-2">
            <div className="grid grid-cols-3 gap-2">
              {VIEWS.map(([k, label]) => {
                const x = pick(c, k);
                return (
                  <div key={k} className="rounded-xl p-2 text-center" style={{ background: k === view ? 'var(--accent-soft)' : 'var(--panel-2)' }}>
                    <div className="text-[10px] font-bold t-muted">{label}</div>
                    <div className="font-black num" style={{ color: tone(x?.net) }}>{signed(x?.net)}</div>
                    <div className="text-[10px] t-muted">{x ? `${num(x.acceptance * 100, 1)}% acc.` : ''}</div>
                  </div>
                );
              })}
            </div>
            {s.gross != null && <div className="text-[11px] t-muted">Gross {signed(s.gross)} · charges {inr(s.charges)} · tax {inr(s.tax)} · capital {inr(s.capital)}</div>}
            {o.notes && <div className="text-[11px] t-muted">{o.notes}</div>}
            {o.source_url && <a className="text-[11px] font-bold" style={{ color: 'var(--accent)' }} href={o.source_url} target="_blank" rel="noreferrer">source ↗</a>}
          </div>
        )}
      </div>
    </div>
  );
}

export default function History() {
  const [view, setView] = useState('known');
  const [strat, setStrat] = useState('AUTO');
  const q = useQuery({ queryKey: ['buyback-history'], queryFn: () => client.get('/buybacks/history').then((r) => r.data), staleTime: 300000 });
  const offers = q.data?.offers || [];
  const paper = (offers || []).flatMap((o) => (o.paper || []).filter((p) => p.status === 'SETTLED').map((p) => ({ ...p, company: o.company, symbol: o.symbol, exchange: o.exchange, buyback_price: o.buyback_price })));

  const stats = useMemo(() => {
    const rows = offers.map((o) => ({ o, s: legOf(o.check, view, strat), c: o.check })).filter((r) => r.s);
    const n = rows.length;
    const total = rows.reduce((a, r) => a + r.s.net, 0);
    const wins = rows.filter((r) => r.s.net > 0).length;
    const act = rows.filter((r) => !r.s.skipped), m = act.length;
    const avgRet = m ? act.reduce((a, r) => a + r.s.returnPct, 0) / m : 0;
    const avgDays = m ? act.reduce((a, r) => a + (r.s.days || 0), 0) / m : 0;
    const best = rows.reduce((b, r) => (!b || r.s.net > b.s.net ? r : b), null);
    const worst = rows.reduce((b, r) => (!b || r.s.net < b.s.net ? r : b), null);
    const known = rows.filter((r) => r.o.actual_acceptance != null).length;
    const taken = rows.filter((r) => !r.s.skipped).length;
    const avoided = rows.reduce((a, r) => a + (r.s.skipped && r.s.skippedLoss < 0 ? -r.s.skippedLoss : 0), 0);
    const chart = [...rows].sort((a, b) => String(a.o.record_date).localeCompare(String(b.o.record_date)))
      .map((r) => ({ name: r.o.symbol, net: r.s.net, floor: strat === 'LAST_DAY' ? r.c.scenarios?.floor?.net : r.c.scenarios?.actual?.net ?? r.c.scenarios?.plan?.net, company: r.o.company }));
    return { rows, n, taken, avoided, total, wins, avgRet, avgDays, best, worst, known, chart, annual: avgDays > 0 ? (avgRet / avgDays) * 365 : 0 };
  }, [offers, view, strat]);
  // every strategy's totals, to compare them side by side
  const board = useMemo(() => STRATS.map(([k, label, how]) => {
    const rows = offers.map((o) => legOf(o.check, 'known', k)).filter(Boolean);
    const total = rows.reduce((a, r) => a + r.net, 0);
    return { k, label, how, n: rows.length, total, wins: rows.filter((r) => r.net > 0).length,
      avgRet: rows.length ? rows.reduce((a, r) => a + r.returnPct, 0) / rows.length : 0,
      days: rows.length ? rows.reduce((a, r) => a + (r.days || 0), 0) / rows.length : 0,
      worst: rows.reduce((m, r) => Math.min(m, r.net), Infinity),
      taken: rows.filter((r) => !r.skipped).length, avoided: rows.reduce((a, r) => a + (r.skipped && r.skippedLoss < 0 ? -r.skippedLoss : 0), 0),
      missed: rows.reduce((a, r) => a + (r.skipped && r.skippedLoss > 0 ? r.skippedLoss : 0), 0) };
  }), [offers]);
  const bestK = board.reduce((b, x) => (x.n && (!b || x.total > b.total) ? x : b), null)?.k;

  if (q.isLoading) return <div className="grid md:grid-cols-3 gap-4">{[0, 1, 2].map((i) => <div key={i} className="h-64 rounded-3xl mp-shimmer" />)}</div>;
  if (q.isError) return <Empty>History unavailable: {String(q.error?.message || q.error)}</Empty>;
  if (!offers.length) return <Empty>No past offers yet.</Empty>;

  const narrow = typeof window !== 'undefined' && window.innerWidth < 640;
  const base = strat === 'AUTO' ? stats.taken : stats.n;
  const winRate = base ? (stats.wins / base) * 100 : 0;
  const pos = stats.total >= 0;
  return (
    <div className="space-y-4">
      <div className="grid md:grid-cols-2 xl:grid-cols-4 gap-3">
        {board.map((b, i) => {
          const on = b.k === strat, good = b.total >= 0;
          return (
            <button key={b.k} type="button" onClick={() => setStrat(b.k)} className="text-left rounded-3xl p-4 relative overflow-hidden mp-up transition-all"
              style={{ animationDelay: `${i * 70}ms`, background: on ? `linear-gradient(135deg, color-mix(in srgb, ${good ? GREEN : RED} 18%, var(--panel)), var(--panel))` : 'var(--panel)',
                border: `2px solid ${on ? (good ? GREEN : RED) : 'var(--panel-border)'}`, boxShadow: on ? `0 14px 30px -18px ${good ? GREEN : RED}` : 'none' }}>
              <div className="flex items-center gap-2">
                <span className="font-black t-text">{b.label}</span>
                {b.k === bestK && <span className="text-[10px] font-extrabold px-2 py-0.5 rounded-full text-white" style={{ background: GREEN }}>BEST</span>}
                {b.k === 'LAST_DAY' && <span className="text-[10px] font-bold px-2 py-0.5 rounded-full t-muted" style={{ background: 'var(--panel-2)' }}>classic</span>}
              </div>
              <div className="text-3xl font-black num mt-1" style={{ color: good ? 'var(--green)' : 'var(--red)' }}>{b.n ? signed(b.total) : '—'}</div>
              <div className="flex flex-wrap gap-x-3 text-[11px] t-muted font-bold mt-0.5">
                {b.k === 'AUTO' ? <span>{b.taken}/{b.n} taken</span> : <span>{b.wins}/{b.n} won</span>}<span>{num(b.avgRet, 2)}% avg</span><span>{num(b.days, 0)} days</span>{b.n > 0 && <span>worst {signed(b.worst)}</span>}
              </div>
              {b.k === 'AUTO' && b.n > 0 && <div className="text-[11px] font-extrabold mt-1"><span style={{ color: 'var(--green)' }}>losses avoided {inr(b.avoided)}</span>{b.missed > 0 && <span className="t-muted"> · gains passed up {inr(b.missed)}</span>}</div>}
              <div className="text-[11px] t-muted mt-2 leading-snug">{b.how}</div>
            </button>
          );
        })}
      </div>
      <section className="rounded-3xl p-5 md:p-7 relative overflow-hidden text-white" style={{ color: '#fff', background: `radial-gradient(800px 300px at 0% 0%, ${pos ? '#10b98155' : '#f43f5e55'}, transparent 60%), radial-gradient(700px 260px at 100% 100%, #6366f155, transparent 60%), linear-gradient(135deg, #0b1020, #131f3a)` }}>
        <div className="absolute -right-16 -top-16 w-64 h-64 rounded-full opacity-10" style={{ background: pos ? GREEN : RED }} />
        <div className="flex flex-wrap items-center gap-3 relative">
          <div className="text-[11px] font-extrabold uppercase tracking-[0.18em]" style={{ color: 'rgba(255,255,255,0.65)' }}>Track record · {stats.n} past offers · replayed on real prices</div>
          <div className="ml-auto flex gap-1 p-1 rounded-xl" style={{ background: 'rgba(255,255,255,0.08)', display: strat === 'LAST_DAY' ? 'flex' : 'none' }}>
            {VIEWS.map(([k, label, tip]) => (
              <button key={k} type="button" title={tip} onClick={() => setView(k)} className="px-3 py-1.5 rounded-lg text-xs font-extrabold transition-all"
                style={{ background: view === k ? '#fff' : 'transparent', color: view === k ? '#0b1020' : 'rgba(255,255,255,0.75)' }}>{label}</button>
            ))}
          </div>
        </div>
        <div className="grid xl:grid-cols-[auto_1fr] gap-6 items-center mt-5 relative">
          <div className="flex items-center gap-5">
            <Ring value={strat === 'AUTO' && !stats.taken ? 100 : winRate} color={strat === 'AUTO' && !stats.taken ? '#64748b' : winRate >= 50 ? GREEN : RED} size={112}>
              <div className="text-2xl font-black num">{strat === 'AUTO' ? `${stats.wins}/${stats.taken}` : `${stats.wins}/${stats.n}`}</div>
              <div className="text-[10px] font-bold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.6)' }}>{strat === 'AUTO' ? `won of ${stats.taken} taken` : 'won'}</div>
            </Ring>
            <div>
              <div className="text-[11px] font-extrabold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.6)' }}>Total, one ₹2L slot each</div>
              <div className="text-4xl md:text-5xl font-black num leading-tight" style={{ color: pos ? '#34d399' : '#fb7185' }}>
                <AnimatedNumber value={stats.total} format={(v) => `${v > 0 ? '+' : ''}${inr(v)}`} />
              </div>
              <div className="text-xs mt-1 max-w-sm" style={{ color: 'rgba(255,255,255,0.65)' }}>{strat === 'LAST_DAY' ? VIEWS.find((v) => v[0] === view)?.[2] : STRATS.find((x) => x[0] === strat)?.[2]}</div>
            </div>
          </div>
          <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
            <Stat label="Avg per offer" sub={`≈ ${num(stats.annual, 0)}% a year while invested`}><span style={{ color: stats.avgRet >= 0 ? '#34d399' : '#fb7185' }}>{num(stats.avgRet, 2)}%</span></Stat>
            <Stat label="Money tied up" sub="buy day → rest sold">{num(stats.avgDays, 0)} days</Stat>
            {strat === 'AUTO' ? (
              <>
                <Stat label="Taken" sub={`of ${stats.n} offers`}>{stats.taken}</Stat>
                <Stat label="Losses avoided" sub="offers the rule skipped"><span style={{ color: '#34d399' }}>{inr(stats.avoided)}</span></Stat>
              </>
            ) : (
              <>
                <Stat label="Best" sub={stats.best?.o.company}><span style={{ color: '#34d399' }}>{signed(stats.best?.s.net)}</span></Stat>
            <Stat label="Worst" sub={stats.worst?.o.company}><span style={{ color: stats.worst?.s.net < 0 ? '#fb7185' : '#34d399' }}>{signed(stats.worst?.s.net)}</span></Stat>
              </>
            )}
          </div>
        </div>
        {stats.chart.length > 1 && (
          <div className="mt-6 relative" style={{ height: narrow ? 200 : 170 }}>
            <ResponsiveContainer>
              <BarChart data={stats.chart} margin={{ top: 6, right: 6, bottom: 0, left: -8 }} barGap={2}>
                <XAxis dataKey="name" stroke="rgba(255,255,255,0.5)" fontSize={10} tickLine={false} axisLine={false} interval={0} {...(narrow ? { angle: -35, textAnchor: 'end', height: 50 } : {})} />
                <YAxis stroke="rgba(255,255,255,0.4)" fontSize={10} tickLine={false} axisLine={false} tickFormatter={(v) => `${Math.round(v / 1000)}k`} />
                <ReferenceLine y={0} stroke="rgba(255,255,255,0.3)" />
                <Tooltip cursor={{ fill: 'rgba(255,255,255,0.06)' }} contentStyle={{ background: '#0b1020', border: '1px solid rgba(255,255,255,0.15)', borderRadius: 10, fontSize: 12, color: '#fff' }}
                  labelFormatter={(l, p) => p?.[0]?.payload?.company || l} formatter={(v, k) => [signed(v), k === 'floor' ? (strat === 'LAST_DAY' ? 'worst case' : 'classic last day') : 'this strategy']} />
                <Bar dataKey="floor" radius={[4, 4, 4, 4]} fill="rgba(255,255,255,0.16)" maxBarSize={18} />
                <Bar dataKey="net" radius={[6, 6, 6, 6]} maxBarSize={30}>
                  {stats.chart.map((r) => <Cell key={r.name} fill={r.net >= 0 ? GREEN : RED} />)}
                </Bar>
              </BarChart>
            </ResponsiveContainer>
          </div>
        )}
        <div className="text-[11px] mt-3 relative" style={{ color: 'rgba(255,255,255,0.55)' }}>
          {strat === 'AUTO' ? 'Each offer: the rule checked at the close on the last day before the record date; skipped offers count as ₹0, taken ones as the classic trade.'
            : strat === 'RUNUP' ? 'Each offer: ₹1.7 lakh bought at the close of the first trading day after the announcement, all sold at the close on the last day before the record date.'
            : strat === 'EARLY' ? 'Each offer: ₹1.7 lakh bought at the close of the first trading day after the announcement (trimmed on the last day if it would pass ₹2 lakh), tendered, rest sold at the close the day shares came back.'
            : 'Each offer: just under ₹2 lakh bought at the close on the last day before the record date, accepted part paid at the buyback price, rest sold at the close the day shares came back.'}{' '}
          After charges and 20% short-term tax. Published acceptance known for {stats.known} of {stats.n}; the faint bars are {strat === 'LAST_DAY' ? 'the worst case' : 'the classic last-day trade'}.
        </div>
      </section>

      <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-4 items-stretch">
        {offers.map((o, i) => <HistoryCard key={o.id} o={o} view={strat === 'LAST_DAY' ? view : 'known'} strat={strat} i={i} />)}
      </div>

      <section className="rounded-3xl p-5" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
        <div className="flex flex-wrap items-center gap-2">
          <div className="font-black t-text">Booked paper trades</div>
          <span className="text-[11px] t-muted">bought automatically on the buy day, settled with the published result</span>
          <span className="ml-auto font-black num" style={{ color: tone(q.data?.paper?.net) }}>{signed(q.data?.paper?.net)}</span>
        </div>
        {paper.length ? <div className="grid md:grid-cols-2 gap-3 mt-3">{paper.map((p) => <PositionCard key={p.id} p={p} />)}</div>
          : <div className="text-xs t-muted mt-2">None yet: the automatic buyer started with the offers above already past their buy day. The replays above are what it would have done.</div>}
      </section>
    </div>
  );
}
