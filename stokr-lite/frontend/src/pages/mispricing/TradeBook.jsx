// Validated paper trade book. Every logged execution is re-checked and replayed through one ₹-capital account
// (minimum net at the fill, one position per strike/expiry, margin must fit). Shows why the raw log shrinks,
// how capital is tied up over time, when trades happened, and per trade: timing, P&L build-up, payoff, checks, legs.
import { Component, useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Area, AreaChart, CartesianGrid, ReferenceLine, ResponsiveContainer, Scatter, ScatterChart, Tooltip, XAxis, YAxis, ZAxis, Cell,
} from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { errorText, inr, num, pnlClass } from '../../lib/format';
import Payoff, { legChargesAt } from './Payoff';
import { ContractNote, Honest, Timeline, seqCash } from './TradeView';

// ---------------------------------------------------------------- time (always IST)

const IST_FMT = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const IST_DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });
const IST_WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const zoned = (str) => /Z$|[+-]\d\d:?\d\d$/.test(str);

/** Server LocalDateTime strings are already IST; anything with Z or an offset is converted. */
export function istTime(s) {
  if (!s) return '—';
  const str = String(s);
  return zoned(str) ? IST_FMT.format(new Date(str)) : str.slice(11, 19);
}
export function istDay(s, fmt = IST_DAY) {
  if (!s) return '—';
  const str = String(s);
  return fmt.format(zoned(str) ? new Date(str) : new Date(`${str.slice(0, 10)}T12:00:00+05:30`));
}
/** Hours since midnight IST (9.25 = 09:15). */
function istHour(s) {
  const [h, m, sec] = istTime(s).split(':').map(Number);
  return h + m / 60 + (sec || 0) / 3600;
}
const istDate = (s) => (zoned(String(s)) ? new Date(String(s)).toLocaleDateString('en-CA', { timeZone: 'Asia/Kolkata' }) : String(s).slice(0, 10));
const epoch = (s) => new Date(zoned(String(s)) ? String(s) : `${String(s).slice(0, 23)}+05:30`).getTime();
const fmtH = (h) => `${String(Math.floor(h)).padStart(2, '0')}:${String(Math.round((h % 1) * 60)).padStart(2, '0')}`;
const ms = (v) => (v == null || v < 0 ? '—' : v < 1000 ? `${v} ms` : `${(v / 1000).toFixed(1)} s`);
const kfmt = (v) => (Math.abs(v) >= 100000 ? `₹${(v / 100000).toFixed(1)}L` : Math.abs(v) >= 1000 ? `₹${(v / 1000).toFixed(1)}k` : `₹${Math.round(v)}`);
const pct = (v, d = 2) => (v == null || !Number.isFinite(v) ? '—' : `${num(v, d)}%`);

// ---------------------------------------------------------------- status vocabulary

const BOOK = {
  TAKEN: { label: 'Taken', tone: 'green', color: 'var(--green)', why: 'Clears the minimum, passes every check, new position, margin available.' },
  TAKEN_PARTIAL: { label: 'Taken (cut)', tone: 'amber', color: 'var(--amber)', why: 'Taken, but only the lots the remaining margin could hold.' },
  BELOW_MIN: { label: 'Below minimum', tone: 'muted', color: 'var(--muted)', why: 'Cleared the bar when seen, but the fill 0.7 s later paid less than the minimum after charges.' },
  REPEAT: { label: 'Repeat', tone: 'muted', color: 'var(--accent-2)', why: 'Same strike and expiry already held to expiry — the same lock seen again, not new money.' },
  NO_MARGIN: { label: 'No margin', tone: 'red', color: 'var(--red)', why: 'Valid, but the capital was already tied up as margin until expiry.' },
  INVALID: { label: 'Failed check', tone: 'red', color: '#b91c1c', why: 'One of the validity checks failed.' },
  NOT_FILLED: { label: 'Not filled', tone: 'muted', color: 'var(--panel-border)', why: 'Gone (or no price) by the time the order would have reached the exchange.' },
};
const QUALIFYING = new Set(['TAKEN', 'TAKEN_PARTIAL', 'REPEAT', 'NO_MARGIN', 'INVALID']);
const FILTERS = [
  ['QUALIFYING', 'Above minimum'], ['TAKEN', 'Taken'], ['REPEAT', 'Repeats'], ['NO_MARGIN', 'No margin'], ['INVALID', 'Failed checks'], ['BELOW_MIN', 'Below minimum'], ['ALL', 'All'],
];
const match = (f, s) => f === 'ALL' || (f === 'QUALIFYING' ? QUALIFYING.has(s) : f === 'TAKEN' ? s === 'TAKEN' || s === 'TAKEN_PARTIAL' : s === f);

// ---------------------------------------------------------------- payoff maths

function legType(l) {
  const sym = String(l?.symbol || '').toUpperCase();
  if (l?.future || /FUT$/.test(sym)) return 'FUT';
  if (/CE$/.test(sym)) return 'CE';
  if (/PE$/.test(sym)) return 'PE';
  return '?';
}

// ---------------------------------------------------------------- per-trade numbers

function tradeMath(b, set, lots, costs) {
  const scale = lots / Math.max(1, b.trade.lotsFilled);
  const lot = set.lot || 65;
  // locked points and exercise STT scale with size; brokerage does not, so trade charges are recomputed per size
  const tradeCharges = legChargesAt(b, lot * lots, lot, costs).reduce((a, x) => a + x, 0);
  const exercise = (b.exerciseStt || 0) * scale;
  const serverTrade = (b.charges || 0) - (b.exerciseStt || 0);
  const grossAll = b.cashAtExpiry != null ? b.cashAtExpiry + (b.charges || 0) : null;
  const cash = grossAll != null ? grossAll * scale - tradeCharges - exercise : b.trade.realizedNet * scale - (tradeCharges - serverTrade * scale);
  const charges = tradeCharges + exercise;
  const logged = (b.recomputedNet ?? b.trade.realizedNet) * scale - (tradeCharges - serverTrade * scale);
  const margin = (b.capitalPerLot > 0 ? b.capitalPerLot : set.marginPerLot || 0) * lots;
  const exp = b.expiry ? new Date(`${b.expiry}T15:30:00+05:30`).getTime() : null;
  const days = exp ? Math.max(0.1, (exp - epoch(b.trade.executedAt)) / 86400000) : null;
  const rom = margin ? (cash / margin) * 100 : null;
  return { cash, charges, gross: cash + charges, logged, interest: logged - cash, margin, days, rom, annual: rom != null && days ? (rom * 365) / days : null };
}

function Kpi({ label, value, sub, tone }) {
  return (
    <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}>
      <div className="text-[10px] font-bold uppercase tracking-wider t-muted">{label}</div>
      <div className={`text-lg font-extrabold num leading-tight mt-0.5 ${tone || 't-text'}`}>{value}</div>
      {sub && <div className="text-[11px] t-muted">{sub}</div>}
    </div>
  );
}

/** Gross edge → charges → what you keep, as proportional bars. */
function Buildup({ m }) {
  const rows = [
    { k: 'Edge locked by the fills', v: m.gross, c: 'var(--accent)' },
    { k: 'Brokerage, STT, exchange, GST, stamp, exercise STT', v: -m.charges, c: 'var(--red)' },
    { k: 'You keep at expiry (cash)', v: m.cash, c: m.cash >= 0 ? 'var(--green)' : 'var(--red)', bold: true },
  ];
  const max = Math.max(...rows.map((r) => Math.abs(r.v)), 1);
  return (
    <div className="space-y-2">
      {rows.map((r) => (
        <div key={r.k}>
          <div className="flex justify-between text-xs"><span className={r.bold ? 't-text font-bold' : 't-muted'}>{r.k}</span><span className={`font-mono ${r.bold ? 'font-extrabold' : ''} ${pnlClass(r.v)}`}>{inr(r.v)}</span></div>
          <div className="h-2 rounded-full mt-1" style={{ background: 'var(--panel-2)' }}><div className="h-2 rounded-full" style={{ width: `${(Math.abs(r.v) / max) * 100}%`, background: r.c }} /></div>
        </div>
      ))}
      {Math.abs(m.interest) >= 1 && (
        <div className="text-[11px] t-muted pt-1">
          {m.interest > 0
            ? <>The logged {inr(m.logged)} adds {inr(m.interest)} of 6.5%-a-year interest on the option premium received — counted here only as cash you actually get.</>
            : <>The logged {inr(m.logged)} is {inr(-m.interest)} lower: the net premium is paid up-front, and that money could have earned 6.5% a year.</>}
        </div>
      )}
    </div>
  );
}

function Checks({ b }) {
  return (
    <div className="space-y-1.5">
      {(b.checks || []).map((c) => (
        <div key={c.name} className="flex items-start gap-2 text-xs">
          <span className={`inline-flex w-5 h-5 shrink-0 items-center justify-center rounded-full font-bold ${c.ok === false ? 't-red' : c.ok ? 't-green' : 't-muted'}`}
            style={{ background: c.ok === false ? 'var(--red-soft)' : c.ok ? 'var(--green-soft)' : 'var(--panel-2)' }}>
            {c.ok === false ? '✕' : c.ok ? '✓' : '·'}
          </span>
          <div><div className="t-text font-semibold">{c.name}</div><div className="t-muted">{c.detail}</div></div>
        </div>
      ))}
    </div>
  );
}

const family = (b) => (/_BOX$/.test(b.kind || '') ? 'BOX' : b.kind || b.trade.detector);

/** Fill history of every paper trade of the same kind: how often the gap was really there when the order arrived. */
function kindStats(all) {
  const by = {};
  for (const b of all) {
    const f = family(b);
    const t = b.trade;
    if (!(t.lotsSeen > 0)) continue;
    const x = (by[f] = by[f] || { n: 0, full: 0, ratio: 0, half: 0, loss: 0, slip: 0 });
    x.n++;
    if (t.lotsFilled >= t.lotsSeen) x.full++;
    x.ratio += t.lotsFilled / t.lotsSeen;
    if (t.realizedNet < 0.5 * t.expectedNet) x.half++;
    if (t.realizedNet < 0) x.loss++;
    x.slip += t.expectedNet - t.realizedNet;
  }
  return by;
}

function Risks({ b, stats, m }) {
  const t = b.trade;
  const st = stats?.[family(b)];
  const box = family(b) === 'BOX';
  const name = box ? 'box' : 'reversal / conversion';
  const pctOf = (x) => (st?.n ? Math.round((x / st.n) * 100) : 0);
  const ageMax = Math.max(...(t.legs || []).map((l) => l.ageFilledMs ?? -1), -1);
  const tone = (bad, warn) => (bad ? 'var(--red)' : warn ? 'var(--amber)' : 'var(--green)');
  const items = [
    st && { c: tone(pctOf(st.loss) >= 25, pctOf(st.half) >= 25), t: `Gap gone by the time the order arrives`,
      d: `Of your ${st.n} ${name} paper trades: ${pctOf(st.full)}% filled every lot seen, ${Math.round((st.ratio / st.n) * 100)}% of lots filled on average, ${pctOf(st.half)}% got less than half of what was seen, ${pctOf(st.loss)}% lost money. Average shortfall ${inr(st.slip / st.n)} a trade.` },
    { c: tone(t.lotsFilled < t.lotsSeen * 0.5, t.lotsFilled < t.lotsSeen), t: 'This trade',
      d: `${t.lotsFilled} of ${t.lotsSeen} lots filled; got ${inr(t.realizedNet)} vs ${inr(t.expectedNet)} seen; oldest quote at fill ${ageMax < 0 ? '—' : `${ageMax} ms`}.` },
    { c: 'var(--red)', t: 'Legging (biggest real-money risk)',
      d: `Paper fills all ${t.legs?.length || 0} legs at one instant. Real orders go one after another (Kite allows ~10 orders/s); if a later leg misses or moves, you hold an unhedged ${box ? 'option spread' : 'future or option'} until it is fixed. Mitigation: limit (IOC) orders, hardest leg first, cancel the rest if it misses.` },
    { c: 'var(--amber)', t: 'Competition and speed',
      d: box ? 'Box gaps last under a second (median 0 s in the monitor); co-located firms take the real ones. Most box sightings here are not catchable from a retail connection.'
        : 'Reversal gaps last about a second (median 1.1 s); the 0.7 s paper delay is optimistic for four sequential retail orders.' },
    { c: m.days != null && m.days < 2 ? 'var(--amber)' : 'var(--green)', t: 'Margin',
      d: `${box ? 'Short legs are hedged, but Zerodha still blocks margin on them' : `About ${inr(m.margin / Math.max(1, m.lots || 1))} a lot is blocked until exit`}${m.days != null && m.days < 2 ? '; on expiry day SEBI adds 2% extra exposure margin on short options' : ''}. A margin call cannot happen once all legs are in, because the position is locked.` },
    { c: 'var(--amber)', t: 'Exercise STT at expiry',
      d: 'Long options that finish in the money pay STT on their intrinsic value; if NIFTY settles far from the strikes this grows (see Scenarios). Squaring those legs off on expiry day avoids it, for normal selling charges.' },
    { c: 'var(--green)', t: 'Settlement and assignment',
      d: 'NIFTY options and futures are European and cash-settled: no early assignment and no delivery. Once every leg is filled, the result at expiry does not depend on where NIFTY goes.' },
  ].filter(Boolean);
  return (
    <div className="space-y-2">
      {items.map((x) => (
        <div key={x.t} className="text-xs pl-2" style={{ borderLeft: `3px solid ${x.c}` }}>
          <div className="t-text font-semibold">{x.t}</div>
          <div className="t-muted">{x.d}</div>
        </div>
      ))}
    </div>
  );
}

/** The same trade filled one leg after another at each leg's own live price: what legging really costs. */
function SeqPanel({ b }) {
  const q = b.seq;
  if (!q) return <div className="text-xs t-muted">Not measured for this trade — leg-by-leg fills are recorded for executions from 8 Dec onwards.</div>;
  const legs = Array.isArray(q.legs) ? q.legs : [];
  const sim = b.cashAtExpiry ?? b.trade.realizedNet;
  const diff = Number(q.net) - sim;
  return (
    <div className="space-y-2 text-xs">
      <div className="grid grid-cols-3 gap-2">
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] uppercase font-bold t-muted">All legs at once</div><div className={`font-extrabold num ${pnlClass(sim)}`}>{inr(sim)}</div><div className="t-muted">{b.trade.lotsFilled} lots</div></div>
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] uppercase font-bold t-muted">Leg by leg</div><div className={`font-extrabold num ${pnlClass(q.net)}`}>{inr(q.net)}</div><div className="t-muted">{q.lots} lots · {q.status}</div></div>
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] uppercase font-bold t-muted">Difference</div><div className={`font-extrabold num ${pnlClass(diff)}`}>{inr(diff)}</div><div className="t-muted">legging loss {inr(q.leggingLoss)}</div></div>
      </div>
      <div className="overflow-x-auto"><table className="table-crystal text-xs whitespace-nowrap">
        <thead><tr><th>#</th><th>Leg</th><th className="text-right">Sent</th><th className="text-right">Price</th><th className="text-right">Lots</th><th className="text-right">Closed</th></tr></thead>
        <tbody>{legs.map((l, i) => (
          <tr key={i}>
            <td className="t-muted">{i + 1}</td>
            <td title={l.symbol}><span className={`font-bold ${l.buy ? 't-green' : 't-red'}`}>{l.buy ? 'B' : 'S'}</span> <span className="t-text">{legType(l)}</span></td>
            <td className="text-right font-mono">+{l.afterMs} ms</td>
            <td className="text-right font-mono">{l.price == null ? <span className="t-red">no price</span> : num(l.price)}</td>
            <td className="text-right font-mono">{l.lots}</td>
            <td className="text-right font-mono">{l.unwound ? <span className="t-red">{l.unwound} lots @ {num(l.unwindPrice)}</span> : '—'}</td>
          </tr>
        ))}</tbody>
      </table></div>
      <div className="t-muted">Options first, future last, {q.gapMs} ms apart (after seen). Each leg fills at its own live price and only the lots the legs before it got; extra lots are closed straight away and that cost is the legging loss.</div>
    </div>
  );
}

function Detail({ b, set, costs, position, stats }) {
  const lot = set.lot || 65;
  const [tab, setTab] = useState('summary');
  const [mode, setMode] = useState(b.bookLots > 0 ? 'book' : 'filled');
  const lots = Math.max(1, mode === 'lot' ? 1 : mode === 'book' ? b.bookLots || 1 : b.trade.lotsFilled || 1);
  const m = tradeMath(b, set, lots, costs);
  const s = BOOK[b.bookStatus] || {};
  const min = (set.minNet || {})[b.trade.detector];
  const TABS = [['summary', 'Summary'], ['note', 'Contract note & charges'], ['payoff', 'Payoff'], ['checks', 'Checks & risks']];
  return (
    <div className="p-4 space-y-4" style={{ background: 'var(--bg)', borderTop: '1px solid var(--panel-border)' }}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap gap-1 p-1 rounded-xl" style={{ background: 'var(--panel-2)' }}>
          {TABS.map(([k, t]) => (
            <button key={k} type="button" onClick={() => setTab(k)} className="px-3 py-1.5 rounded-lg text-xs font-bold"
              style={{ background: tab === k ? 'var(--panel)' : 'transparent', color: tab === k ? 'var(--text)' : 'var(--muted)', boxShadow: tab === k ? 'var(--shadow)' : 'none' }}>{t}</button>
          ))}
        </div>
        <div className="text-xs t-muted"><Pill tone={s.tone}>{s.label}</Pill> <span className="ml-1 hidden md:inline">{s.why}</span></div>
      </div>

      {tab === 'summary' && <>
        <Honest b={b} lot={lot} costs={costs} />
        <Timeline b={b} position={position} />
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="label">Size for the figures below</div>
          <div className="flex gap-1">
            {[['lot', '1 lot'], ['filled', `Filled ${b.trade.lotsFilled}`], ...(b.bookLots > 0 ? [['book', `Booked ${b.bookLots}`]] : [])].map(([k, t]) => (
              <button key={k} type="button" className={`pill ${mode === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setMode(k)}>{t}</button>
            ))}
          </div>
        </div>
        <div className="grid grid-cols-2 md:grid-cols-3 xl:grid-cols-5 gap-2">
          <Kpi label="You keep at expiry" value={inr(m.cash)} tone={pnlClass(m.cash)} sub={`all at once · ${lots} lot${lots > 1 ? 's' : ''}${min ? ` · min ${inr(min)}` : ''}`} />
          <Kpi label="Per lot" value={inr(m.cash / lots)} sub={`${num(b.edgePts)} pts edge`} />
          <Kpi label="Charges" value={inr(m.charges)} sub={`${m.gross ? Math.round((m.charges / m.gross) * 100) : 0}% of the locked edge`} />
          <Kpi label={b.capitalPerLot > 0 ? 'Capital blocked' : 'Margin blocked'} value={inr(m.margin)} sub={`${num(m.days, 1)} days to expiry`} />
          <Kpi label="Return on margin" value={pct(m.rom)} sub={`${pct(m.annual, 1)} a year`} tone={m.annual > 6.5 ? 't-green' : 't-amber'} />
        </div>
        <div className="grid gap-4 lg:grid-cols-2">
          <div className="panel panel-pad"><div className="label mb-2">Where the money comes from</div><Buildup m={m} /></div>
          <div className="panel panel-pad"><div className="label mb-2">Filled leg by leg (real-order test)</div><SeqPanel b={b} /></div>
        </div>
      </>}

      {tab === 'note' && <div className="panel panel-pad"><ContractNote b={b} lot={lot} costs={costs} position={position} /></div>}

      {tab === 'payoff' && <>
        <Payoff b={b} lot={lot} lots={lots} costs={costs} position={position} part="chart" />
        <Payoff b={b} lot={lot} lots={lots} costs={costs} position={position} part="analysis" minNet={min} />
      </>}

      {tab === 'checks' && (
        <div className="grid gap-4 lg:grid-cols-2">
          <div className="panel panel-pad"><div className="label mb-2">Trade validation</div><Checks b={b} /></div>
          <div className="panel panel-pad"><div className="label mb-2">Risks — what can go wrong</div><Risks b={b} stats={stats} m={{ ...m, lots }} /></div>
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- book-level views

/** Raw log → each reason it is not achievable → achievable. Answers "why did ₹1L become ₹2k". */
function Shrink({ s }) {
  const rb = s.rawByStatus || {};
  const raw = Number(s.rawRealized || 0);
  const steps = [
    ['BELOW_MIN', 'Filled under the minimum'],
    ['REPEAT', 'Same position seen again'],
    ['NO_MARGIN', 'No margin left (capital locked to expiry)'],
    ['INVALID', 'Failed a validity check'],
  ].map(([k, t]) => ({ k, t, v: Number(rb[k] || 0) })).filter((x) => Math.abs(x.v) >= 1);
  if (s.cutByMargin >= 1) steps.push({ k: 'CUT', t: 'Lots cut to fit margin', v: Number(s.cutByMargin) });
  const max = Math.max(Math.abs(raw), 1);
  let left = raw;
  return (
    <div className="space-y-2">
      <Bar2 label="Raw log (every sighting, full size, unlimited money)" v={raw} from={0} to={raw} max={max} color="var(--muted)" />
      {steps.map((x) => {
        const from = left - x.v;
        const row = <Bar2 key={x.k} label={`− ${x.t}`} v={-x.v} from={from} to={left} max={max} color={BOOK[x.k]?.color || 'var(--amber)'} />;
        left = from;
        return row;
      })}
      <Bar2 label="Achievable with your capital (as logged)" v={s.feasibleNet} from={0} to={Number(s.feasibleNet || 0)} max={max} color="var(--green)" bold />
      {s.feasibleCashAtExpiry != null && <div className="text-[11px] t-muted">in cash at expiry, no interest assumed (the headline): <b className={pnlClass(s.feasibleCashAtExpiry)}>{inr(s.feasibleCashAtExpiry)}</b></div>}
    </div>
  );
}
function Bar2({ label, v, from, to, max, color, bold }) {
  const a = (Math.min(from, to) / max) * 100;
  const w = (Math.abs(to - from) / max) * 100;
  return (
    <div>
      <div className="flex justify-between text-xs"><span className={bold ? 't-text font-bold' : 't-muted'}>{label}</span><span className={`font-mono ${bold ? 'font-extrabold' : ''} ${pnlClass(v)}`}>{inr(v)}</span></div>
      <div className="relative h-2.5 rounded-full mt-1" style={{ background: 'var(--panel-2)' }}>
        <div className="absolute h-2.5 rounded-full" style={{ left: `${Math.max(0, a)}%`, width: `${Math.max(w, 0.6)}%`, background: color }} />
      </div>
    </div>
  );
}

/** Margin in use over time vs capital: shows the money is locked until expiry. */
function CapitalChart({ trades, set }) {
  const pts = useMemo(() => {
    const t = [...trades].filter((b) => b.bookLots > 0 || b.bookStatus === 'NO_MARGIN').sort((a, b) => epoch(a.trade.executedAt) - epoch(b.trade.executedAt));
    return t.map((b) => ({ x: epoch(b.trade.executedAt), used: b.marginAfter, label: `${istDay(b.trade.executedAt)} ${istTime(b.trade.executedAt)}`, d: b.trade.description, st: b.bookStatus }));
  }, [trades]);
  if (!pts.length) return <Empty>No trade has used margin yet.</Empty>;
  return (
    <div style={{ height: 190 }}>
      <ResponsiveContainer>
        <AreaChart data={pts} margin={{ top: 10, right: 12, bottom: 0, left: 0 }}>
          <defs><linearGradient id="cap" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor="var(--accent)" stopOpacity={0.5} /><stop offset="100%" stopColor="var(--accent)" stopOpacity={0.05} /></linearGradient></defs>
          <CartesianGrid stroke="var(--panel-border)" vertical={false} />
          <XAxis dataKey="x" type="number" domain={['dataMin', 'dataMax']} scale="time" stroke="var(--muted)" fontSize={11} tickFormatter={(v) => IST_DAY.format(new Date(v))} />
          <YAxis stroke="var(--muted)" fontSize={11} tickFormatter={kfmt} width={56} domain={[0, Math.max(set.capital || 0, ...pts.map((p) => p.used)) * 1.1]} />
          <ReferenceLine y={set.capital} stroke="var(--red)" strokeDasharray="5 4" label={{ value: `capital ${inr(set.capital)}`, fill: 'var(--red)', fontSize: 11, position: 'insideTopLeft' }} />
          <Tooltip content={({ payload }) => {
            const p = payload?.[0]?.payload;
            return p ? <div className="panel panel-pad text-xs"><div className="font-bold t-text">{p.label} IST</div><div className="t-muted">{p.d} · {BOOK[p.st]?.label}</div><div>margin in use <b>{inr(p.used)}</b></div></div> : null;
          }} />
          <Area type="stepAfter" dataKey="used" stroke="var(--accent)" strokeWidth={2} fill="url(#cap)" isAnimationActive={false} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}

/** Each day as a lane from 09:15 to 15:30, one dot per execution: when trades happen, and what became of them. */
function TimingMap({ trades, onPick }) {
  const days = useMemo(() => [...new Set(trades.map((b) => istDate(b.trade.executedAt)))].sort(), [trades]);
  const data = useMemo(() => trades.map((b) => ({
    h: istHour(b.trade.executedAt), y: days.indexOf(istDate(b.trade.executedAt)), z: Math.max(1, b.trade.lotsFilled || 1), b,
  })), [trades, days]);
  if (!data.length) return <Empty>No executions.</Empty>;
  return (
    <div style={{ height: Math.max(140, 46 * days.length + 50) }}>
      <ResponsiveContainer>
        <ScatterChart margin={{ top: 8, right: 14, bottom: 0, left: 0 }}>
          <CartesianGrid stroke="var(--panel-border)" />
          <XAxis type="number" dataKey="h" domain={[9.25, 15.5]} ticks={[9.25, 10, 11, 12, 13, 14, 15, 15.5]} tickFormatter={fmtH} stroke="var(--muted)" fontSize={11} />
          <YAxis type="number" dataKey="y" domain={[-0.6, days.length - 0.4]} ticks={days.map((_, i) => i)} tickFormatter={(i) => istDay(days[i], IST_WD)} reversed stroke="var(--muted)" fontSize={11} width={78} />
          <ZAxis type="number" dataKey="z" range={[40, 260]} />
          <Tooltip cursor={{ strokeDasharray: '3 3' }} content={({ payload }) => {
            const p = payload?.[0]?.payload?.b;
            if (!p) return null;
            return (
              <div className="panel panel-pad text-xs">
                <div className="font-bold t-text">{istTime(p.trade.executedAt)} IST · {p.trade.description}</div>
                <div className="t-muted">{p.trade.lotsFilled} lots · got {inr(p.trade.realizedNet)} · {BOOK[p.bookStatus]?.label}</div>
                <div className="t-muted">click to open</div>
              </div>
            );
          }} />
          <Scatter data={data} onClick={(d) => onPick(d?.payload?.b || d?.b)} cursor="pointer" isAnimationActive={false}>
            {data.map((d, i) => <Cell key={i} fill={BOOK[d.b.bookStatus]?.color || 'var(--muted)'} fillOpacity={QUALIFYING.has(d.b.bookStatus) ? 0.9 : 0.35} stroke="var(--panel)" />)}
          </Scatter>
        </ScatterChart>
      </ResponsiveContainer>
    </div>
  );
}

const REASON = {
  TAKEN: (b) => `In the ₹5L book: ${b.bookLots} lots`,
  TAKEN_PARTIAL: (b) => `Book took ${b.bookLots} of ${b.trade.lotsFilled} lots (margin)`,
  REPEAT: () => 'Same strike & expiry already held — not new money',
  NO_MARGIN: () => 'Margin full — capital locked until expiry',
  INVALID: (b) => `Failed: ${(b.checks || []).filter((c) => c.ok === false).map((c) => c.name.toLowerCase()).join(', ')}`,
  BELOW_MIN: () => 'Under the minimum after charges at the fill',
  NOT_FILLED: () => 'Gone before the order arrived',
};

function untilText(ms) {
  if (ms <= 0) return 'settled';
  const d = ms / 86400000;
  return d >= 1 ? `in ${d.toFixed(d < 10 ? 1 : 0)} days` : `in ${Math.max(1, Math.round(ms / 3600000))} h`;
}

/** Plain-words explanation when a trade lost money or got much less than seen. */
function whyLow(b) {
  const t = b.trade;
  const got = b.cashAtExpiry ?? t.realizedNet;
  if (!(t.lotsFilled > 0)) return null;
  const parts = [];
  if (t.lotsFilled < t.lotsSeen) parts.push(`only ${t.lotsFilled} of ${t.lotsSeen} lots were still offered`);
  const slipLegs = (t.legs || []).filter((l) => Math.abs(Number(l.filled) - Number(l.seen)) >= 0.05);
  if (slipLegs.length) parts.push(`${slipLegs.length} leg${slipLegs.length > 1 ? 's' : ''} filled at a worse price`);
  if (got < 0) return { bad: true, text: `Seen ${inr(t.expectedNet)} → ${inr(got)} at fill: the gap closed in the ${t.delayMs} ms before the order arrived${parts.length ? ` (${parts.join('; ')})` : ''}. Entering would have locked a loss.` };
  if (got < 0.5 * t.expectedNet) return { bad: false, text: `Seen ${inr(t.expectedNet)} → ${inr(got)} at fill${parts.length ? `: ${parts.join('; ')}` : ''}.` };
  return null;
}

function Row({ b, open, onToggle, mark, costs, lot }) {
  const t = b.trade;
  const s = BOOK[b.bookStatus] || { label: b.bookStatus, tone: 'muted' };
  const kind = b.kind === 'REVERSAL' ? 'Reversal' : b.kind === 'CONVERSION' ? 'Conversion' : b.kind === 'BUY_BOX' ? 'Buy box' : b.kind === 'SELL_BOX' ? 'Sell box' : t.detector;
  const locked = b.cashAtExpiry ?? t.realizedNet;
  const expMs = b.expiry ? new Date(`${b.expiry}T15:30:00+05:30`).getTime() : null;
  const left = expMs ? expMs - Date.now() : null;
  const why = whyLow(b);
  const close = mark?.closeNow;
  const reason = (REASON[b.bookStatus] || (() => ''))(b);
  return (
    <button type="button" id={`trade-${t.id}`} onClick={onToggle} className="w-full text-left px-4 py-3 hover:opacity-95 block"
      style={{ background: open ? 'var(--accent-soft)' : 'transparent', borderTop: '1px solid var(--panel-border)', borderLeft: `4px solid ${s.color || 'transparent'}` }}>
      <div className="grid gap-3 items-center grid-cols-2 md:grid-cols-[96px_minmax(0,1.4fr)_minmax(0,1fr)_minmax(0,1fr)_minmax(0,1.2fr)_16px]">
        <div>
          <div className="text-[10px] uppercase font-bold tracking-wider t-muted">Entry</div>
          <div className="font-mono font-bold t-text leading-tight">{istTime(t.executedAt)}</div>
          <div className="text-[11px] t-muted">{istDay(t.executedAt, IST_WD)}</div>
        </div>
        <div className="min-w-0">
          <div className="t-text font-semibold truncate"><span className={b.kind === 'REVERSAL' ? 't-green' : /BOX/.test(b.kind || '') ? 't-accent' : 't-amber'}>{kind}</span> {b.strike2 != null ? `${b.strike}/${b.strike2}` : b.strike ?? t.description}</div>
          <div className="text-[11px] t-muted truncate"><LegsChip b={b} /> {t.lotsFilled}/{t.lotsSeen} lots · {num(b.edgePts)} pts · fill +{t.delayMs} ms</div>
        </div>
        <div>
          <div className="text-[10px] uppercase font-bold tracking-wider t-muted">Locked · max at expiry</div>
          <div className={`font-mono font-extrabold ${pnlClass(locked)}`}>{inr(locked)} <span className="text-[10px] font-sans font-bold t-green">net</span></div>
          {b.charges != null && b.cashAtExpiry != null && (
            <div className="text-[10px] t-muted font-mono" title="Gross locked by the fills minus brokerage, exchange, SEBI, GST, stamp, STT on all legs and exercise STT at settlement">
              {inr(b.cashAtExpiry + b.charges)} − {inr(b.charges)} charges
            </div>
          )}
          <div className="text-[11px] t-muted">{b.expiry ? `${istDay(b.expiry)} 15:30 · ${untilText(left)}` : '—'}</div>
        </div>
        <div>
          <div className="text-[10px] uppercase font-bold tracking-wider t-muted">If closed now</div>
          {left != null && left <= 0 ? <><div className="font-mono font-bold t-muted">—</div><div className="text-[11px] t-muted">expired, settled</div></>
            : close == null ? <><div className="font-mono font-bold t-muted">—</div><div className="text-[11px] t-muted">live during market hours</div></>
              : <><div className={`font-mono font-bold ${pnlClass(close)}`}>{inr(close)}</div>
                {(() => {
                  // the biggest exit cost: STT on selling the future (none if held, the future is cash-settled)
                  const i = (t.legs || []).findIndex((l) => legType(l) === 'FUT');
                  const px = i >= 0 && Array.isArray(mark.exitPrices) ? Number(mark.exitPrices[i]) : null;
                  const stt = px && costs ? costs.sttFutureSell * px * (lot || 65) * t.lotsFilled : null;
                  return stt ? <div className="text-[10px] t-muted font-mono">incl. {inr(stt)} STT selling the future</div> : null;
                })()}
                <div className="text-[11px] t-muted">bid/ask {mark.quotesAt ? istTime(new Date(mark.quotesAt).toISOString()) : ''}{mark.sizeOk ? '' : ' · thin book'}</div></>}
        </div>
        <div className="col-span-2 md:col-span-1 min-w-0">
          <Pill tone={s.tone}>{s.label}</Pill>
          <div className="text-[11px] t-muted mt-0.5 truncate" title={reason}>{reason}</div>
        </div>
        <span className="hidden md:block t-muted text-lg">{open ? '▾' : '▸'}</span>
      </div>
      {(why || b.seq) && (
        <div className="mt-2 flex flex-wrap gap-2 text-[11px]">
          {b.seq && <span className="px-2 py-0.5 rounded-md" style={{ background: 'var(--panel-2)' }}>Leg by leg (live-like): <b className={pnlClass(b.seq.net)}>{inr(b.seq.net)}</b> · {b.seq.lots} lots</span>}
          {why && <span className={`px-2 py-0.5 rounded-md ${why.bad ? 't-red' : 't-amber'}`} style={{ background: why.bad ? 'var(--red-soft)' : 'var(--amber-soft)' }}>{why.text}</span>}
        </div>
      )}
    </button>
  );
}

/** Return of the book if the capital also earns liquid-fund interest while it is pledged as margin. */
function Returns({ r, capital }) {
  if (!r) return null;
  return (
    <div className="mt-4 rounded-xl p-3" style={{ background: 'var(--panel)' }}>
      <div className="label mb-2">Return per year, capital in a liquid ETF pledged as margin</div>
      <div className="grid grid-cols-3 gap-2 text-center">
        <div><div className="text-[10px] t-muted uppercase font-bold">Liquid ETF</div><div className="font-extrabold t-text num">{num(r.liquidPct, 1)}%</div><div className="text-[10px] t-muted">{inr(r.liquidInterest)} over {num(r.spanDays, 0)} days</div></div>
        <div><div className="text-[10px] t-muted uppercase font-bold">+ Arbitrage</div><div className="font-extrabold t-green num">{num(r.arbitrageOnCapitalPct, 2)}%</div><div className="text-[10px] t-muted">{num(r.arbitrageOnMarginPct, 1)}% on margin used · {num(r.utilisationPct, 0)}% used</div></div>
        <div><div className="text-[10px] t-muted uppercase font-bold">= Combined</div><div className="font-extrabold t-accent num text-lg">{num(r.combinedPct, 2)}%</div><div className="text-[10px] t-muted">on {inr(capital)}</div></div>
      </div>
      <div className="text-[11px] t-muted mt-2">Assumes the whole capital is held in a liquid ETF (e.g. LIQUIDBEES) and pledged; SEBI counts it as cash for margin. Brokers apply a ~10% haircut, so pledged margin is a little lower than the capital.</div>
    </div>
  );
}

/** Totals of the leg-by-leg fills against the all-at-once fills of the same trades. */
function SeqTest({ q }) {
  if (!q) return null;
  return (
    <div className="mt-3 rounded-xl p-3" style={{ background: 'var(--panel)' }}>
      <div className="label mb-1">Real-order test: legs filled one after another</div>
      {!q.trades ? <div className="text-xs t-muted">Measuring from the next execution (started 8 Dec).</div> : (
        <div className="text-xs t-text">
          Of <b>{q.trades}</b> trades, leg by leg kept <b className={pnlClass(q.sequentialNet)}>{inr(q.sequentialNet)}</b> of the <b>{inr(q.simultaneousNet)}</b> an all-at-once fill shows
          {q.keptPct != null && <> (<b>{num(q.keptPct, 0)}%</b>)</>}. Legging cost {inr(q.leggingLoss)}; every leg filled in {q.allLegsFilled}; {q.missed} missed a leg; {q.worse} came out worse.
        </div>
      )}
    </div>
  );
}

function Hero({ data }) {
  const s = data.summary || {};
  const set = data.settings || {};
  const c = s.counts || {};
  const min = set.minNet || {};
  const raw = Number(s.rawRealized || 0);
  const feas = Number(s.feasibleCashAtExpiry ?? s.feasibleNet ?? 0);
  const lotsFit = set.marginPerLot ? Math.floor(set.capital / set.marginPerLot) : 0;
  const peakPct = set.capital ? Math.min(100, (Number(s.peakMargin || 0) / set.capital) * 100) : 0;
  return (
    <div className="panel panel-pad" style={{ background: 'linear-gradient(135deg, var(--green-soft), transparent 55%)' }}>
      <div className="grid gap-6 lg:grid-cols-2">
        <div>
          <div className="label">Validated paper book · since {istDay(data.from)}</div>
          <div className="text-5xl font-extrabold num mt-1"><span className={pnlClass(feas)}>{inr(feas)}</span></div>
          <div className="text-sm t-muted mt-1">achievable with <b className="t-text">{inr(set.capital)}</b> · {pct(s.feasiblePctOfCapital)} of capital</div>
          <div className="flex flex-wrap gap-2 mt-3 text-xs">
            <Pill tone="accent">Min net {inr(min.CONVERSION ?? 1000)} with a futures leg</Pill>
            <Pill tone="accent">Min net {inr(min.BOX ?? 500)} options-only</Pill>
            <Pill tone={data.marginSource?.startsWith('zerodha') ? 'green' : 'amber'}>margin {inr(set.marginPerLot)}/lot · {data.marginSource}</Pill>
          </div>
          <div className="mt-4">
            <div className="flex justify-between text-[11px] t-muted mb-1"><span>Peak margin used · ₹{num(set.capital / 100000, 1)}L holds {lotsFit} lots at once</span><span>{inr(s.peakMargin)}</span></div>
            <div className="h-2.5 rounded-full overflow-hidden" style={{ background: 'var(--panel-2)' }}>
              <div className="h-full rounded-full" style={{ width: `${peakPct}%`, background: peakPct > 90 ? 'var(--amber)' : 'var(--accent)' }} />
            </div>
          </div>
          <div className="grid grid-cols-4 sm:grid-cols-7 gap-1.5 mt-4">
            {Object.entries(BOOK).map(([k, v]) => (
              <div key={k} className="rounded-lg p-2 text-center" style={{ background: 'var(--panel)', borderTop: `3px solid ${v.color}` }} title={v.why}>
                <div className="text-lg font-extrabold t-text">{c[k] ?? 0}</div>
                <div className="text-[10px] t-muted leading-tight">{v.label}</div>
              </div>
            ))}
          </div>
        </div>
        <div>
          <div className="label mb-2">Why the raw {inr(raw)} is not the real number</div>
          <Shrink s={s} />
          <Returns r={s.returns} capital={set.capital} />
          <SeqTest q={data.sequential?.summary} />
        </div>
      </div>
    </div>
  );
}


/** One trade's detail failing (odd data) must not take the whole page down. */
class Guard extends Component {
  constructor(p) { super(p); this.state = { err: null }; }
  static getDerivedStateFromError(err) { return { err }; }
  render() {
    if (this.state.err) return <div className="p-4 text-xs t-red">Could not show this trade's detail: {String(this.state.err?.message || this.state.err)}</div>;
    return this.props.children;
  }
}

// ---------------------------------------------------------------- executions: filters, sort, groups

const hasFuture = (b) => (b.trade.legs || []).some((l) => legType(l) === 'FUT');
function LegsChip({ b }) {
  const legs = b.trade.legs || [];
  const fut = hasFuture(b);
  const parts = legs.map(legType);
  return (
    <span className="inline-flex items-center gap-1 mr-1 px-1.5 rounded text-[10px] font-bold align-middle"
      style={{ background: fut ? 'var(--accent-soft)' : 'var(--amber-soft)', color: fut ? 'var(--accent)' : 'var(--amber)' }}
      title={fut ? 'Uses a futures leg (minimum ₹1,000 net)' : 'Options only (minimum ₹500 net)'}>
      {parts.join('+') || '—'}
    </span>
  );
}

const SORTS = {
  NEW: ['Newest first', (a, b) => epoch(b.trade.executedAt) - epoch(a.trade.executedAt)],
  OLD: ['Oldest first', (a, b) => epoch(a.trade.executedAt) - epoch(b.trade.executedAt)],
  GOT: ['Highest P&L at fill', (a, b) => b.trade.realizedNet - a.trade.realizedNet],
  BOOK: ['Highest booked', (a, b) => (b.bookedCash || 0) - (a.bookedCash || 0) || b.trade.realizedNet - a.trade.realizedNet],
  PERLOT: ['Highest P&L per lot', (a, b) => b.trade.realizedNet / Math.max(1, b.trade.lotsFilled) - a.trade.realizedNet / Math.max(1, a.trade.lotsFilled)],
  EDGE: ['Biggest edge (pts)', (a, b) => (b.edgePts || 0) - (a.edgePts || 0)],
  LOTS: ['Most lots', (a, b) => b.trade.lotsFilled - a.trade.lotsFilled],
  SLIP: ['Biggest slippage (seen − got)', (a, b) => (b.trade.expectedNet - b.trade.realizedNet) - (a.trade.expectedNet - a.trade.realizedNet)],
  FAST: ['Fastest fill', (a, b) => a.trade.delayMs - b.trade.delayMs],
  STRIKE: ['Strike', (a, b) => (a.strike || 0) - (b.strike || 0) || epoch(a.trade.executedAt) - epoch(b.trade.executedAt)],
};
const DEFAULTS = { outcome: 'QUALIFYING', legs: 'ALL', kind: 'ALL', day: 'ALL', strike: 'ALL', q: '', minGot: '', sort: 'NEW', group: true };
const STORE = 'stokr.mispricing.executions.v1';
function loadPrefs() {
  try { return { ...DEFAULTS, ...JSON.parse(localStorage.getItem(STORE) || '{}') }; } catch { return DEFAULTS; }
}

function Chips({ value, onChange, options }) {
  return (
    <div className="flex flex-wrap gap-1">
      {options.map(([k, t, n]) => (
        <button key={k} type="button" className={`pill ${value === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => onChange(k)}>
          {t}{n != null && <span className="opacity-70 font-normal">{n}</span>}
        </button>
      ))}
    </div>
  );
}

function Select({ label, value, onChange, children }) {
  return (
    <label className="flex items-center gap-1.5 text-xs t-muted">
      {label}
      <select value={value} onChange={(e) => onChange(e.target.value)} className="rounded-lg px-2 py-1 text-xs t-text"
        style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>{children}</select>
    </label>
  );
}

function Stat2({ label, value, tone }) {
  return (
    <div className="px-3 py-2 rounded-lg" style={{ background: 'var(--panel-2)' }}>
      <div className="text-[10px] uppercase font-bold tracking-wider t-muted">{label}</div>
      <div className={`font-extrabold num ${tone || 't-text'}`}>{value}</div>
    </div>
  );
}

function toCsv(rows) {
  const head = ['executed_at_ist', 'detected_at_ist', 'delay_ms', 'kind', 'strike', 'expiry', 'legs', 'lots_seen', 'lots_filled', 'edge_pts',
    'expected_net', 'got_net', 'cash_at_expiry', 'charges', 'book_status', 'book_lots', 'book_net',
    ...[0, 1, 2].flatMap((i) => [`leg${i + 1}_symbol`, `leg${i + 1}_side`, `leg${i + 1}_seen`, `leg${i + 1}_filled`, `leg${i + 1}_age_ms`])];
  const esc = (v) => (v == null ? '' : /[",\n]/.test(String(v)) ? `"${String(v).replace(/"/g, '""')}"` : String(v));
  const lines = rows.map((b) => {
    const t = b.trade;
    const legs = t.legs || [];
    return [`${istDate(t.executedAt)} ${istTime(t.executedAt)}`, `${istDate(t.detectedAt)} ${istTime(t.detectedAt)}`, t.delayMs, b.kind, b.strike, b.expiry,
      hasFuture(b) ? 'with future' : 'options only', t.lotsSeen, t.lotsFilled, b.edgePts, t.expectedNet, t.realizedNet, b.cashAtExpiry, b.charges,
      b.bookStatus, b.bookLots, b.bookNet,
      ...[0, 1, 2].flatMap((i) => (legs[i] ? [legs[i].symbol, legs[i].buy ? 'BUY' : 'SELL', legs[i].seen, legs[i].filled, legs[i].ageFilledMs] : ['', '', '', '', '']))].map(esc).join(',');
  });
  return [head.join(','), ...lines].join('\n');
}

function Executions({ all, set, costs, posByTrade, open, setOpen, focus, marks = {} }) {
  const stats = useMemo(() => kindStats(all), [all]);
  const [f, setF] = useState(loadPrefs);
  const [limit, setLimit] = useState(60);
  useEffect(() => { try { localStorage.setItem(STORE, JSON.stringify(f)); } catch { /* private mode */ } }, [f]);
  const up = (k) => (v) => { setF((x) => ({ ...x, [k]: v })); setLimit(60); };

  const days = useMemo(() => [...new Set(all.map((b) => istDate(b.trade.executedAt)))].sort().reverse(), [all]);
  const strikes = useMemo(() => [...new Set(all.map((b) => b.strike).filter(Boolean))].sort((a, b) => a - b), [all]);

  // every filter except the one being counted, so chip counts show what you would get
  const pass = (b, skip) => {
    if (skip !== 'outcome' && !match(f.outcome, b.bookStatus)) return false;
    if (skip !== 'legs' && f.legs !== 'ALL' && (f.legs === 'FUT') !== hasFuture(b)) return false;
    if (skip !== 'kind' && f.kind !== 'ALL' && b.kind !== f.kind) return false;
    if (f.day !== 'ALL' && istDate(b.trade.executedAt) !== f.day) return false;
    if (f.strike !== 'ALL' && String(b.strike) !== String(f.strike)) return false;
    if (f.minGot !== '' && b.trade.realizedNet < Number(f.minGot)) return false;
    if (f.q) {
      const hay = `${b.trade.description} ${(b.trade.legs || []).map((l) => l.symbol).join(' ')} ${b.bookStatus} ${istTime(b.trade.executedAt)}`.toLowerCase();
      if (!f.q.toLowerCase().split(/\s+/).every((w) => hay.includes(w))) return false;
    }
    return true;
  };
  // a dot clicked on the timing map must be visible: clear whatever filter hides it
  useEffect(() => {
    if (!focus) return;
    if (!pass(focus)) setF((x) => ({ ...DEFAULTS, outcome: 'ALL', sort: x.sort, group: x.group }));
    setLimit((n) => Math.max(n, all.length));
  }, [focus]); // eslint-disable-line react-hooks/exhaustive-deps
  const count = (skip, pred) => all.filter((b) => pass(b, skip) && pred(b)).length;
  const list = useMemo(() => all.filter((b) => pass(b)).sort(SORTS[f.sort]?.[1] || SORTS.NEW[1]), [all, f]); // eslint-disable-line react-hooks/exhaustive-deps

  const sum = useMemo(() => {
    const filled = list.filter((b) => b.trade.lotsFilled > 0);
    const got = filled.reduce((a, b) => a + (b.cashAtExpiry ?? b.trade.realizedNet), 0);
    return {
      n: list.length,
      lots: filled.reduce((a, b) => a + b.trade.lotsFilled, 0),
      got,
      booked: list.reduce((a, b) => a + (b.bookLots ? b.bookedCash || 0 : 0), 0),
      edge: (() => { const e = filled.filter((b) => b.edgePts != null); return e.length ? e.reduce((a, b) => a + b.edgePts, 0) / e.length : null; })(),
      perLot: filled.length ? got / Math.max(1, filled.reduce((a, b) => a + b.trade.lotsFilled, 0)) : null,
      slip: filled.length ? filled.reduce((a, b) => a + (b.trade.expectedNet - b.trade.realizedNet), 0) / filled.length : null,
      delay: list.length ? list.reduce((a, b) => a + b.trade.delayMs, 0) / list.length : null,
      wins: filled.filter((b) => b.trade.realizedNet > 0).length,
      seq: list.reduce((a, b) => a + (b.seq ? Number(b.seq.net) : 0), 0),
      closeNow: list.reduce((a, b) => a + (marks[b.trade.id]?.closeNow ?? 0), 0),
      closeN: list.filter((b) => marks[b.trade.id]?.closeNow != null).length,
      seqN: list.filter((b) => b.seq).length,
      filled: filled.length,
    };
  }, [list, marks]);

  const grouped = f.group && (f.sort === 'NEW' || f.sort === 'OLD');
  const shown = list.slice(0, limit);
  const dayTotals = useMemo(() => {
    const m = {};
    for (const b of list) {
      const d = istDate(b.trade.executedAt);
      m[d] = m[d] || { n: 0, got: 0, booked: 0 };
      m[d].n++; m[d].got += b.cashAtExpiry ?? b.trade.realizedNet; m[d].booked += b.bookLots ? b.bookedCash || 0 : 0;
    }
    return m;
  }, [list]);
  const changed = JSON.stringify({ ...f, group: DEFAULTS.group, sort: DEFAULTS.sort }) !== JSON.stringify({ ...DEFAULTS });
  const download = () => {
    const blob = new Blob([toCsv(list)], { type: 'text/csv' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = `mispricing-executions-${new Date().toISOString().slice(0, 10)}.csv`;
    a.click();
    URL.revokeObjectURL(a.href);
  };

  let lastDay = null;
  return (
    <Panel pad={false}>
      <div className="px-4 pt-4 pb-3 space-y-3" style={{ borderBottom: '1px solid var(--panel-border)' }}>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="font-bold t-text text-[15px]">Executions <span className="t-muted font-normal text-sm">· {list.length} of {all.length} · tap one for timing, payoff, legs and checks</span></div>
          <div className="flex gap-1">
            {changed && <button type="button" className="pill pill-muted" onClick={() => setF({ ...DEFAULTS, sort: f.sort, group: f.group })}>Reset filters</button>}
            <button type="button" className="pill pill-muted" onClick={download} disabled={!list.length}>⤓ CSV</button>
          </div>
        </div>

        <div className="grid gap-2 lg:grid-cols-[auto_1fr] items-center text-xs">
          <span className="t-muted font-semibold">Outcome</span>
          <Chips value={f.outcome} onChange={up('outcome')} options={FILTERS.map(([k, t]) => [k, t, count('outcome', (b) => match(k, b.bookStatus))])} />
          <span className="t-muted font-semibold">Legs</span>
          <div className="flex flex-wrap items-center gap-3">
            <Chips value={f.legs} onChange={up('legs')} options={[['ALL', 'All', count('legs', () => true)], ['FUT', 'With future', count('legs', hasFuture)], ['OPT', 'Options only', count('legs', (b) => !hasFuture(b))]]} />
            <span className="t-muted">·</span>
            <Chips value={f.kind} onChange={up('kind')} options={[['ALL', 'Any kind'], ['REVERSAL', 'Reversal', count('kind', (b) => b.kind === 'REVERSAL')], ['CONVERSION', 'Conversion', count('kind', (b) => b.kind === 'CONVERSION')], ['BUY_BOX', 'Buy box', count('kind', (b) => b.kind === 'BUY_BOX')], ['SELL_BOX', 'Sell box', count('kind', (b) => b.kind === 'SELL_BOX')]]} />
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-3">
          <Select label="Day" value={f.day} onChange={up('day')}>
            <option value="ALL">All days</option>
            {days.map((d) => <option key={d} value={d}>{istDay(d, IST_WD)}</option>)}
          </Select>
          <Select label="Strike" value={f.strike} onChange={up('strike')}>
            <option value="ALL">All strikes</option>
            {strikes.map((k) => <option key={k} value={k}>{k}</option>)}
          </Select>
          <label className="flex items-center gap-1.5 text-xs t-muted">P&L at fill ≥ ₹
            <input type="number" inputMode="numeric" value={f.minGot} onChange={(e) => up('minGot')(e.target.value)} placeholder="any"
              className="w-20 rounded-lg px-2 py-1 text-xs t-text" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }} />
          </label>
          <input type="search" value={f.q} onChange={(e) => up('q')(e.target.value)} placeholder="Search symbol, strike, time…"
            className="flex-1 min-w-[160px] rounded-lg px-3 py-1 text-xs t-text" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }} />
          <Select label="Sort" value={f.sort} onChange={up('sort')}>
            {Object.entries(SORTS).map(([k, [t]]) => <option key={k} value={k}>{t}</option>)}
          </Select>
          <label className="flex items-center gap-1.5 text-xs t-muted cursor-pointer">
            <input type="checkbox" checked={f.group} onChange={(e) => up('group')(e.target.checked)} /> Group by day
          </label>
        </div>

        <div className="grid grid-cols-3 md:grid-cols-6 xl:grid-cols-11 gap-2">
          <Stat2 label="Shown" value={sum.n} />
          <Stat2 label="Lots filled" value={sum.lots} />
          <Stat2 label="P&L at fill" value={inr(sum.got)} tone={pnlClass(sum.got)} />
          <Stat2 label={`Booked (₹${num((set.capital || 500000) / 100000, 1)}L book)`} value={inr(sum.booked)} tone={pnlClass(sum.booked)} />
          <Stat2 label="Per lot" value={sum.perLot == null ? '—' : inr(sum.perLot)} />
          <Stat2 label="Avg edge" value={sum.edge == null ? '—' : `${num(sum.edge)} pts`} />
          <Stat2 label="Avg slippage" value={sum.slip == null ? '—' : inr(sum.slip)} tone={sum.slip > 0 ? 't-amber' : 't-text'} />
          <Stat2 label="Avg seen→fill" value={sum.delay == null ? '—' : `${Math.round(sum.delay)} ms`} />
          <Stat2 label="If closed now" value={sum.closeN ? inr(sum.closeNow) : '—'} tone={sum.closeN ? pnlClass(sum.closeNow) : 't-muted'} />
          <Stat2 label="Leg by leg" value={sum.seqN ? inr(sum.seq) : '—'} tone={sum.seqN ? pnlClass(sum.seq) : 't-muted'} />
          <Stat2 label="Profitable fills" value={sum.filled ? `${Math.round((sum.wins / sum.filled) * 100)}%` : '—'} />
        </div>
      </div>

      <div className="px-4 py-2 text-[11px] t-muted grid gap-1 md:grid-cols-3" style={{ background: 'var(--panel-2)', borderTop: '1px solid var(--panel-border)' }}>
        <span><b className="t-text">Locked · max at expiry</b> — net cash the trade pays if held to its expiry (15:30), at any NIFTY level: gross locked by the fills minus every charge on all legs (brokerage, exchange, SEBI, GST, stamp, STT incl. the future) and exercise STT. This is the most it can make; below ₹1,000 net it is not booked.</span>
        <span><b className="t-text">If closed now</b> — exiting every leg at the live bid/ask after charges. Usually negative: closing pays the spread again plus STT on the future (~₹850 a lot), so these are held to expiry.</span>
        <span><b className="t-text">Red notes</b> — the gap had closed by the fill (0.7 s after seen), so entering would have locked a loss. Shown so nothing is hidden.</span>
      </div>
      {!list.length ? <Empty>No executions match these filters.</Empty> : shown.map((b) => {
        const d = istDate(b.trade.executedAt);
        const header = grouped && d !== lastDay;
        lastDay = d;
        const t = dayTotals[d];
        return (
          <div key={b.trade.id}>
            {header && (
              <div className="flex flex-wrap justify-between gap-2 px-4 py-2 text-xs font-semibold sticky top-0 z-[1]" style={{ background: 'var(--panel-2)', borderTop: '1px solid var(--panel-border)' }}>
                <span className="t-text">{istDay(d, IST_WD)}</span>
                <span className="t-muted">{t.n} execution{t.n === 1 ? '' : 's'} · at fill <b className={pnlClass(t.got)}>{inr(t.got)}</b> · booked <b className={pnlClass(t.booked)}>{inr(t.booked)}</b></span>
              </div>
            )}
            <Row b={b} mark={marks[b.trade.id]} costs={costs} lot={set.lot || 65} open={open === b.trade.id} onToggle={() => setOpen(open === b.trade.id ? null : b.trade.id)} />
            {open === b.trade.id && <Guard><Detail b={b} set={set} costs={costs} position={posByTrade[b.trade.id]} stats={stats} /></Guard>}
          </div>
        );
      })}
      {list.length > limit && (
        <div className="p-3 text-center" style={{ borderTop: '1px solid var(--panel-border)' }}>
          <button type="button" className="pill pill-accent" onClick={() => setLimit((n) => n + 60)}>Show {Math.min(60, list.length - limit)} more · {list.length - limit} hidden</button>
        </div>
      )}
    </Panel>
  );
}

export default function TradeBook({ costs }) {
  const [days, setDays] = useState(7);
  const [focus, setFocus] = useState(null);
  const [open, setOpen] = useState(null);
  const q = useQuery({ queryKey: ['mispricing-book', days], queryFn: () => client.get('/mispricing/book', { params: { days } }).then((r) => r.data), refetchInterval: 15000 });
  const set = useMemo(() => ({ ...(q.data?.settings || {}), minNet: q.data?.summary?.minNet || q.data?.settings?.minNet || {} }), [q.data]);
  const all = useMemo(() => {
    const seq = q.data?.sequential?.byTrade || {};
    const lot = q.data?.settings?.lot || 65;
    const st = q.data?.settings || {};
    return (q.data?.trades || []).map((b0) => {
      // booked lots valued in cash, charges recomputed for that size (no assumed interest)
      const b = { ...b0, bookedCash: b0.bookLots > 0 && b0.cashAtExpiry != null ? tradeMath(b0, st, b0.bookLots, costs).cash : b0.bookNet || 0 };
      if (!seq[b.trade.id]) return b;
      const x = { ...b, seq: seq[b.trade.id] };
      // one rule everywhere: cash at expiry, no assumed interest (the server's leg-by-leg figure counts it)
      const cash = seqCash(x, lot, costs);
      return cash == null ? x : { ...x, seq: { ...x.seq, net: cash } };
    });
  }, [q.data, costs]);
  const seqSummary = useMemo(() => {
    const t = all.filter((b) => b.seq);
    if (!t.length) return q.data?.sequential?.summary;
    const sim = t.reduce((a, b) => a + (b.cashAtExpiry ?? b.trade.realizedNet), 0);
    const seq = t.reduce((a, b) => a + Number(b.seq.net), 0);
    return {
      trades: t.length, simultaneousNet: sim, sequentialNet: seq, keptPct: sim > 0 ? (seq / sim) * 100 : null,
      leggingLoss: t.reduce((a, b) => a + Number(b.seq.leggingLoss || 0), 0),
      allLegsFilled: t.filter((b) => b.seq.status === 'FILLED').length,
      missed: t.filter((b) => b.seq.status === 'MISSED' || b.seq.status === 'NO_PRICE').length,
      worse: t.filter((b) => Number(b.seq.net) < (b.cashAtExpiry ?? b.trade.realizedNet) - 1).length,
    };
  }, [all, q.data]);
  const mq = useQuery({ queryKey: ['mispricing-marks', days], queryFn: () => client.get('/mispricing/marks', { params: { days } }).then((r) => r.data), refetchInterval: 5000 });
  const pq = useQuery({ queryKey: ['mispricing-positions'], queryFn: () => client.get('/mispricing/positions', { params: { days: 30 } }).then((r) => r.data), refetchInterval: 10000 });
  const posByTrade = useMemo(() => Object.fromEntries((pq.data?.positions || []).filter((p) => p.trade_id).map((p) => [p.trade_id, p])), [pq.data]);
  const pick = (b) => {
    if (!b) return;
    setFocus(b);
    setOpen(b.trade.id);
    setTimeout(() => document.getElementById(`trade-${b.trade.id}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' }), 60);
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-xl font-extrabold t-text">Trade book — validated</h2>
        <div className="flex gap-1">
          {[1, 7, 30].map((d) => <button key={d} type="button" className={`pill ${days === d ? 'pill-accent' : 'pill-muted'}`} onClick={() => setDays(d)}>{d === 1 ? 'Today' : `${d} days`}</button>)}
        </div>
      </div>
      {q.isLoading && <div className="t-muted text-sm">Checking trades…</div>}
      {q.isError && <Panel><div className="t-red text-sm">{errorText(q.error)}</div></Panel>}
      {q.data && (
        <>
          <Hero data={{ ...q.data, sequential: { ...(q.data.sequential || {}), summary: seqSummary } }} />
          <div className="grid gap-4 xl:grid-cols-2">
            <Panel title="When trades happened (IST)" right={<span className="text-[11px] t-muted">dot size = lots · colour = outcome · click a dot</span>}>
              <TimingMap trades={all} onPick={pick} />
            </Panel>
            <Panel title="Capital tied up as margin" right={<span className="text-[11px] t-muted">released only at expiry</span>}>
              <CapitalChart trades={all} set={set} />
            </Panel>
          </div>
          <Executions all={all} set={set} costs={costs} posByTrade={posByTrade} open={open} setOpen={setOpen} focus={focus} marks={mq.data?.marks || {}} />
        </>
      )}
    </div>
  );
}
