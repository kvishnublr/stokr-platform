// Validated paper trade book: every logged execution re-checked, replayed through one ₹-capital account,
// with a per-trade drill-down (IST times, legs seen vs filled, quote ages, checks, and an expiry payoff diagram).
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Area, Bar, BarChart, CartesianGrid, ComposedChart, Legend, Line, ReferenceDot, ReferenceLine, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { errorText, inr, num, pnlClass } from '../../lib/format';

// ---------------------------------------------------------------- time (always IST)

const IST_FMT = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const IST_DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });

/** Server LocalDateTime strings are already IST; anything with Z or an offset is converted. */
export function istTime(s) {
  if (!s) return '—';
  const str = String(s);
  if (/Z$|[+-]\d\d:?\d\d$/.test(str)) return IST_FMT.format(new Date(str));
  return str.slice(11, 19);
}
export function istDay(s) {
  if (!s) return '—';
  const str = String(s);
  if (/Z$|[+-]\d\d:?\d\d$/.test(str)) return IST_DAY.format(new Date(str));
  return IST_DAY.format(new Date(`${str.slice(0, 10)}T12:00:00+05:30`));
}
const ms = (v) => (v == null || v < 0 ? '—' : v < 1000 ? `${v} ms` : `${(v / 1000).toFixed(1)} s`);
const kfmt = (v) => (Math.abs(v) >= 100000 ? `₹${(v / 100000).toFixed(1)}L` : Math.abs(v) >= 1000 ? `₹${(v / 1000).toFixed(1)}k` : `₹${Math.round(v)}`);

// ---------------------------------------------------------------- status vocabulary

const BOOK = {
  TAKEN: { label: 'Taken', tone: 'green', why: 'Valid, new position, margin available.' },
  TAKEN_PARTIAL: { label: 'Taken (cut)', tone: 'amber', why: 'Valid, but only part of the lots fitted the margin left.' },
  REPEAT: { label: 'Repeat', tone: 'muted', why: 'Same strike and expiry is already held to expiry — the same lock seen again, not new money.' },
  NO_MARGIN: { label: 'No margin', tone: 'red', why: 'Valid, but the capital was already tied up as margin.' },
  INVALID: { label: 'Failed check', tone: 'red', why: 'One of the validity checks failed.' },
  NOT_FILLED: { label: 'Not filled', tone: 'muted', why: 'Gone (or no price) by the time the order would have reached the exchange.' },
};
const FILTERS = [
  ['ALL', 'All'], ['TAKEN', 'Taken'], ['REPEAT', 'Repeats'], ['NO_MARGIN', 'No margin'], ['INVALID', 'Failed checks'], ['NOT_FILLED', 'Not filled'],
];

// ---------------------------------------------------------------- payoff maths

function legType(l) {
  if (l.future) return 'FUT';
  if (/CE$/.test(l.symbol)) return 'CE';
  if (/PE$/.test(l.symbol)) return 'PE';
  return '?';
}

/** Rupee P&L of one leg at expiry settlement S, for `units` units. */
function legPayoff(l, strike, S, units) {
  const t = legType(l);
  const px = Number(l.filled || l.seen || 0);
  let v;
  if (t === 'FUT') v = S - px;
  else if (t === 'CE') v = Math.max(S - strike, 0) - px;
  else if (t === 'PE') v = Math.max(strike - S, 0) - px;
  else v = 0;
  return (l.buy ? v : -v) * units;
}

function payoffRows(b, lots, lot) {
  const legs = b.trade.legs || [];
  const strike = b.strike;
  const fut = legs.find((l) => l.future);
  const centre = Number(fut?.filled || strike);
  const units = lot * lots;
  const charges = (b.charges || 0) * (lots / Math.max(1, b.trade.lotsFilled));
  const lo = Math.floor((Math.min(centre, strike) * 0.94) / 50) * 50;
  const hi = Math.ceil((Math.max(centre, strike) * 1.06) / 50) * 50;
  const rows = [];
  for (let S = lo; S <= hi; S += 25) {
    const r = { S };
    let tot = 0;
    legs.forEach((l, i) => {
      const v = legPayoff(l, strike, S, units);
      r[`l${i}`] = Math.round(v);
      tot += v;
    });
    r.total = Math.round(tot - charges);
    rows.push(r);
  }
  return { rows, centre, lo, hi, charges };
}

const LEG_COLORS = ['var(--accent)', 'var(--amber)', 'var(--accent-2)', 'var(--muted)'];

function PayoffChart({ b, lot }) {
  const [mode, setMode] = useState(b.bookLots > 0 ? 'book' : 'filled');
  const lots = mode === 'lot' ? 1 : mode === 'book' ? b.bookLots || 0 : b.trade.lotsFilled;
  const { rows, centre, charges } = useMemo(() => payoffRows(b, Math.max(lots, 1), lot), [b, lots, lot]);
  const legs = b.trade.legs || [];
  const total = rows.length ? rows[Math.floor(rows.length / 2)].total : 0;
  const flat = rows.length && Math.max(...rows.map((r) => r.total)) - Math.min(...rows.map((r) => r.total)) < 1;
  const scale = lots / Math.max(1, b.trade.lotsFilled);
  const logged = b.recomputedNet != null ? b.recomputedNet * scale : null;
  const label = (l) => `${l.buy ? 'Long' : 'Short'} ${legType(l)} @ ${num(l.filled)}`;
  return (
    <div>
      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
        <div className="text-sm">
          <span className="t-muted">At expiry ({istDay(b.expiry)} 15:30) the position pays </span>
          <b className={pnlClass(total)}>{inr(total)}</b>
          <span className="t-muted"> in cash {flat ? 'wherever NIFTY settles' : 'at the middle of the range'}</span>
          {logged != null && Math.abs(logged - total) >= 1 && (
            <div className="text-xs t-muted mt-0.5">
              The logged {inr(logged)} also counts {inr(logged - total)} of 6.5%-a-year interest on the net option premium received — real only if that cash is actually put to work.
            </div>
          )}
        </div>
        <div className="flex gap-1">
          {[['lot', '1 lot'], ['filled', `Filled ${b.trade.lotsFilled}`], ...(b.bookLots > 0 ? [['book', `Book ${b.bookLots}`]] : [])].map(([k, t]) => (
            <button key={k} type="button" className={`pill ${mode === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setMode(k)}>{t}</button>
          ))}
        </div>
      </div>
      <div style={{ height: 300 }}>
        <ResponsiveContainer>
          <ComposedChart data={rows} margin={{ top: 12, right: 18, bottom: 4, left: 6 }}>
            <defs>
              <linearGradient id={`lock-${b.trade.id}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="0%" stopColor={total >= 0 ? 'var(--green)' : 'var(--red)'} stopOpacity={0.35} />
                <stop offset="100%" stopColor={total >= 0 ? 'var(--green)' : 'var(--red)'} stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <CartesianGrid stroke="var(--panel-border)" strokeDasharray="3 3" />
            <XAxis dataKey="S" type="number" domain={['dataMin', 'dataMax']} stroke="var(--muted)" fontSize={11} tickFormatter={(v) => v.toLocaleString('en-IN')} />
            <YAxis stroke="var(--muted)" fontSize={11} tickFormatter={kfmt} width={64} />
            <ReferenceLine y={0} stroke="var(--muted)" />
            <ReferenceLine x={b.strike} stroke="var(--text-2)" strokeDasharray="4 4" label={{ value: `K ${b.strike}`, fill: 'var(--text-2)', fontSize: 11, position: 'insideBottomLeft' }} />
            <ReferenceLine x={Math.round(centre)} stroke="var(--accent)" strokeDasharray="2 4" label={{ value: `Fut ${num(centre, 1)}`, fill: 'var(--accent)', fontSize: 11, position: 'insideTopRight' }} />
            <Tooltip
              content={({ payload, label: S }) => {
                if (!payload?.length) return null;
                const r = payload[0].payload;
                return (
                  <div className="panel panel-pad text-xs" style={{ minWidth: 200 }}>
                    <div className="font-bold t-text mb-1">NIFTY settles at {Number(S).toLocaleString('en-IN')}</div>
                    {legs.map((l, i) => (
                      <div key={i} className="flex justify-between gap-3"><span style={{ color: LEG_COLORS[i] }}>{label(l)}</span><span className={`font-mono ${pnlClass(r[`l${i}`])}`}>{inr(r[`l${i}`])}</span></div>
                    ))}
                    <div className="flex justify-between gap-3 t-muted"><span>Charges + exercise STT</span><span className="font-mono">-{inr(charges)}</span></div>
                    <div className="flex justify-between gap-3 border-t mt-1 pt-1 font-bold" style={{ borderColor: 'var(--panel-border)' }}><span>Position</span><span className={pnlClass(r.total)}>{inr(r.total)}</span></div>
                  </div>
                );
              }}
            />
            <Legend wrapperStyle={{ fontSize: 11 }} />
            {legs.map((l, i) => (
              <Line key={i} dataKey={`l${i}`} name={label(l)} stroke={LEG_COLORS[i]} strokeWidth={1.5} strokeDasharray="5 4" dot={false} isAnimationActive={false} />
            ))}
            <Area dataKey="total" name="Whole position (net)" stroke={total >= 0 ? 'var(--green)' : 'var(--red)'} strokeWidth={3} fill={`url(#lock-${b.trade.id})`} isAnimationActive={false} />
            <ReferenceDot x={b.strike} y={total} r={5} fill={total >= 0 ? 'var(--green)' : 'var(--red)'} stroke="var(--panel)" />
          </ComposedChart>
        </ResponsiveContainer>
      </div>
      <div className="text-xs t-muted mt-1">
        Dashed lines are each leg on its own — they swing by lakhs. Together they cancel into the flat line: the future's move is offset by the call and put, so the result is fixed the moment all three legs fill. Settled at the expiry close; no early exit is needed or assumed.
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- detail drawer

function Journey({ b }) {
  const t = b.trade;
  const steps = [
    { at: istTime(t.detectedAt), day: istDay(t.detectedAt), title: 'Seen & confirmed', sub: `held ≥1.5 s on fresh quotes · ${t.lotsSeen} lots on the book`, tone: 'var(--accent)' },
    { at: istTime(t.executedAt), day: `+${t.delayMs} ms`, title: 'Entry (paper fill)', sub: `buys at ask, sells at bid · ${t.lotsFilled} lots filled`, tone: 'var(--green)' },
    { at: '15:30', day: istDay(b.expiry), title: 'Exit at expiry', sub: 'cash-settled at the closing price; nothing to manage', tone: 'var(--amber)' },
  ];
  return (
    <div className="grid grid-cols-3 gap-2">
      {steps.map((s, i) => (
        <div key={i} className="relative rounded-lg p-3" style={{ background: 'var(--panel-2)', borderTop: `3px solid ${s.tone}` }}>
          <div className="text-[11px] t-muted">{s.day}</div>
          <div className="font-mono font-bold t-text text-lg leading-tight">{s.at}</div>
          <div className="text-xs font-semibold t-text mt-1">{s.title}</div>
          <div className="text-[11px] t-muted">{s.sub}</div>
        </div>
      ))}
    </div>
  );
}

function LegsTable({ b }) {
  return (
    <div className="overflow-x-auto">
      <table className="table-crystal text-xs">
        <thead><tr><th>Side</th><th>Contract</th><th className="text-right">Seen</th><th className="text-right">Filled</th><th className="text-right">Slip</th><th className="text-right">Quote age seen</th><th className="text-right">Quote age at fill</th></tr></thead>
        <tbody>{(b.trade.legs || []).map((l, i) => {
          const slip = (l.buy ? -1 : 1) * (Number(l.filled) - Number(l.seen));
          return (
            <tr key={i}>
              <td><span className={`font-bold ${l.buy ? 't-green' : 't-red'}`}>{l.buy ? 'BUY' : 'SELL'}</span></td>
              <td className="t-text">{l.symbol} <span className="t-muted">{l.future ? 'future' : legType(l)}</span></td>
              <td className="text-right font-mono">{num(l.seen)}</td>
              <td className="text-right font-mono t-text font-bold">{num(l.filled)}</td>
              <td className={`text-right font-mono ${pnlClass(slip)}`}>{slip === 0 ? '0' : num(slip)}</td>
              <td className="text-right font-mono">{ms(l.ageSeenMs)}</td>
              <td className={`text-right font-mono ${l.ageFilledMs > 1500 ? 't-red' : ''}`}>{ms(l.ageFilledMs)}</td>
            </tr>
          );
        })}</tbody>
      </table>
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

function Detail({ b, lot }) {
  const s = BOOK[b.bookStatus] || {};
  return (
    <div className="p-4 space-y-4" style={{ background: 'var(--bg)', borderTop: '1px solid var(--panel-border)' }}>
      <Journey b={b} />
      <div className="grid gap-4 xl:grid-cols-5">
        <div className="xl:col-span-3 panel panel-pad"><div className="label mb-2">Payoff at expiry</div><PayoffChart b={b} lot={lot} /></div>
        <div className="xl:col-span-2 space-y-4">
          <div className="panel panel-pad">
            <div className="label mb-2">Validation</div>
            <Checks b={b} />
          </div>
          <div className="panel panel-pad text-xs space-y-1">
            <div className="label mb-1">In the ₹ book</div>
            <div className="flex justify-between"><span className="t-muted">Decision</span><Pill tone={s.tone}>{s.label}</Pill></div>
            <div className="t-muted">{s.why}</div>
            <div className="flex justify-between"><span className="t-muted">Lots taken</span><b className="t-text">{b.bookLots} of {b.trade.lotsFilled}</b></div>
            <div className="flex justify-between"><span className="t-muted">Counted P&L</span><b className={pnlClass(b.bookNet)}>{inr(b.bookNet)}</b></div>
            <div className="flex justify-between"><span className="t-muted">Margin in use after</span><b className="t-text">{inr(b.marginAfter)}</b></div>
            <div className="flex justify-between"><span className="t-muted">Edge</span><b className="t-text">{num(b.edgePts)} pts / unit</b></div>
            <div className="flex justify-between"><span className="t-muted">Expected when seen → got</span><b className="t-text">{inr(b.trade.expectedNet)} → {inr(b.trade.realizedNet)}</b></div>
          </div>
        </div>
      </div>
      <div className="panel panel-pad"><div className="label mb-2">Legs — seen vs filled</div><LegsTable b={b} /></div>
    </div>
  );
}

// ---------------------------------------------------------------- list + hero

function Row({ b, open, onToggle }) {
  const t = b.trade;
  const s = BOOK[b.bookStatus] || { label: b.bookStatus, tone: 'muted' };
  const failed = (b.checks || []).filter((c) => c.ok === false).length;
  return (
    <button type="button" onClick={onToggle} className="w-full text-left grid items-center gap-3 px-4 py-3 hover:opacity-90 grid-cols-[auto_1fr_auto_14px] sm:grid-cols-[minmax(84px,auto)_1fr_auto_auto_auto_20px]"
      style={{ background: open ? 'var(--accent-soft)' : 'transparent', borderTop: '1px solid var(--panel-border)' }}>
      <div>
        <div className="font-mono font-bold t-text">{istTime(t.executedAt)}</div>
        <div className="text-[11px] t-muted">{istDay(t.executedAt)} · IST</div>
      </div>
      <div className="min-w-0">
        <div className="t-text font-semibold truncate">
          <span className={b.kind === 'REVERSAL' ? 't-green' : 't-amber'}>{b.kind === 'REVERSAL' ? 'Reversal' : b.kind === 'CONVERSION' ? 'Conversion' : t.detector}</span>{' '}
          {b.strike ?? t.description}
        </div>
        <div className="text-[11px] t-muted truncate">exp {b.expiry ? istDay(b.expiry) : '—'} · {num(b.edgePts)} pts · <span className="sm:hidden">{t.lotsFilled}/{t.lotsSeen} lots · </span>+{t.delayMs} ms</div>
      </div>
      <div className="text-right text-xs hidden sm:block">
        <div className="t-text font-semibold">{t.lotsFilled}/{t.lotsSeen}</div>
        <div className="t-muted">lots</div>
      </div>
      <div className="text-right">
        <div className={`font-mono font-bold ${pnlClass(t.realizedNet)}`}>{inr(t.realizedNet)}</div>
        <div className={`text-[11px] font-mono ${b.bookNet ? pnlClass(b.bookNet) : 't-muted'}`}>book {inr(b.bookNet)}</div>
        <div className="sm:hidden mt-1"><Pill tone={s.tone}>{s.label}</Pill></div>
      </div>
      <div className="hidden sm:flex flex-col items-end gap-1">
        <Pill tone={s.tone}>{s.label}</Pill>
        {failed > 0 && <span className="text-[10px] t-red">{failed} check{failed > 1 ? 's' : ''} failed</span>}
      </div>
      <span className="t-muted text-lg">{open ? '▾' : '▸'}</span>
    </button>
  );
}

function Hero({ data }) {
  const s = data.summary || {};
  const set = data.settings || {};
  const c = s.counts || {};
  const raw = Number(s.rawRealized || 0);
  const feas = Number(s.feasibleNet || 0);
  const share = raw > 0 ? Math.max(0, Math.min(100, (feas / raw) * 100)) : 0;
  const peakPct = set.capital ? Math.min(100, (Number(s.peakMargin || 0) / set.capital) * 100) : 0;
  return (
    <div className="panel panel-pad" style={{ background: 'linear-gradient(135deg, var(--green-soft), transparent 55%)' }}>
      <div className="flex flex-wrap justify-between gap-3">
        <div>
          <div className="label">Validated paper book · since {istDay(data.from)}</div>
          <div className="flex flex-wrap items-baseline gap-x-4 gap-y-1 mt-1">
            <div className="text-4xl font-extrabold num"><span className={pnlClass(feas)}>{inr(feas)}</span></div>
            <div className="text-sm t-muted">achievable with <b className="t-text">{inr(set.capital)}</b> capital ({num(s.feasiblePctOfCapital, 2)}%)</div>
          </div>
          <div className="text-xs t-muted mt-1">
            Cash at expiry for these positions <b className={pnlClass(s.feasibleCashAtExpiry)}>{inr(s.feasibleCashAtExpiry)}</b> (no interest assumed) · raw log says <b className="t-text">{inr(raw)}</b> — every sighting at full book size with unlimited margin.
          </div>
        </div>
        <div className="text-xs t-muted text-right">
          margin {inr(set.marginPerLot)} / lot <Pill tone={data.marginSource?.startsWith('zerodha') ? 'green' : 'amber'}>{data.marginSource}</Pill>
          <div className="mt-1">re-priced · quotes ≤ {set.maxLegAgeMs} ms · edge ≤ {set.maxPlausibleEdgePts} pts</div>
        </div>
      </div>

      <div className="mt-4">
        <div className="flex justify-between text-[11px] t-muted mb-1"><span>Achievable share of the raw log</span><span>{Math.round(share)}%</span></div>
        <div className="h-3 rounded-full overflow-hidden" style={{ background: 'var(--panel-2)' }}>
          <div className="h-full rounded-full" style={{ width: `${share}%`, background: 'linear-gradient(90deg, var(--green), var(--accent))' }} />
        </div>
        <div className="flex justify-between text-[11px] t-muted mt-3 mb-1"><span>Peak margin used</span><span>{inr(s.peakMargin)} of {inr(set.capital)}</span></div>
        <div className="h-2 rounded-full overflow-hidden" style={{ background: 'var(--panel-2)' }}>
          <div className="h-full rounded-full" style={{ width: `${peakPct}%`, background: peakPct > 90 ? 'var(--amber)' : 'var(--accent)' }} />
        </div>
      </div>

      <div className="grid grid-cols-3 md:grid-cols-6 gap-2 mt-4">
        {Object.entries(BOOK).map(([k, v]) => (
          <div key={k} className="rounded-lg p-2 text-center" style={{ background: 'var(--panel)' }} title={v.why}>
            <div className={`text-xl font-extrabold ${v.tone === 'green' ? 't-green' : v.tone === 'red' ? 't-red' : v.tone === 'amber' ? 't-amber' : 't-text'}`}>{c[k] ?? 0}</div>
            <div className="text-[11px] t-muted">{v.label}</div>
          </div>
        ))}
      </div>
    </div>
  );
}

function Daily({ rows }) {
  if (!rows?.length) return null;
  const data = rows.map((r) => ({ ...r, label: istDay(r.day) }));
  return (
    <div style={{ height: 200 }}>
      <ResponsiveContainer>
        <BarChart data={data} margin={{ top: 8, right: 8, bottom: 0, left: 0 }}>
          <CartesianGrid stroke="var(--panel-border)" vertical={false} />
          <XAxis dataKey="label" stroke="var(--muted)" fontSize={11} />
          <YAxis stroke="var(--muted)" fontSize={11} tickFormatter={kfmt} width={56} />
          <Tooltip formatter={(v, n) => [inr(v), n]} contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', fontSize: 12 }} />
          <Legend wrapperStyle={{ fontSize: 11 }} />
          <Bar dataKey="raw" name="Raw log" fill="var(--muted)" fillOpacity={0.35} radius={[4, 4, 0, 0]} isAnimationActive={false} />
          <Bar dataKey="feasible" name="Achievable" fill="var(--green)" radius={[4, 4, 0, 0]} isAnimationActive={false} />
        </BarChart>
      </ResponsiveContainer>
    </div>
  );
}

export default function TradeBook() {
  const [days, setDays] = useState(7);
  const [filter, setFilter] = useState('ALL');
  const [open, setOpen] = useState(null);
  const q = useQuery({ queryKey: ['mispricing-book', days], queryFn: () => client.get('/mispricing/book', { params: { days } }).then((r) => r.data), refetchInterval: 15000 });
  const lot = q.data?.settings?.lot || 65;
  const list = useMemo(() => (q.data?.trades || []).filter((b) => filter === 'ALL' || b.bookStatus === filter || (filter === 'TAKEN' && b.bookStatus === 'TAKEN_PARTIAL')), [q.data, filter]);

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
          <Hero data={q.data} />
          {q.data.byDay?.length > 0 && <Panel title="Per day — raw log vs achievable"><Daily rows={q.data.byDay} /></Panel>}
          <Panel pad={false} title={null}>
            <div className="flex flex-wrap items-center justify-between gap-2 px-4 pt-4 pb-3">
              <div className="font-bold t-text text-[15px]">Executions <span className="t-muted font-normal text-sm">· tap one for entry/exit, legs, checks and payoff</span></div>
              <div className="flex flex-wrap gap-1">
                {FILTERS.map(([k, t]) => <button key={k} type="button" className={`pill ${filter === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setFilter(k)}>{t}</button>)}
              </div>
            </div>
            {!list.length ? <Empty>No executions in this view.</Empty> : list.map((b) => (
              <div key={b.trade.id}>
                <Row b={b} open={open === b.trade.id} onToggle={() => setOpen(open === b.trade.id ? null : b.trade.id)} />
                {open === b.trade.id && <Detail b={b} lot={lot} />}
              </div>
            ))}
          </Panel>
        </>
      )}
    </div>
  );
}
