// Validated paper trade book. Every logged execution is re-checked and replayed through one ₹-capital account
// (minimum net at the fill, one position per strike/expiry, margin must fit). Shows why the raw log shrinks,
// how capital is tied up over time, when trades happened, and per trade: timing, P&L build-up, payoff, checks, legs.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Area, AreaChart, CartesianGrid, ComposedChart, Line, ReferenceDot, ReferenceLine, ResponsiveContainer, Scatter, ScatterChart, Tooltip, XAxis, YAxis, ZAxis, Cell,
} from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { errorText, inr, num, pnlClass } from '../../lib/format';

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
  if (l.future) return 'FUT';
  if (/CE$/.test(l.symbol)) return 'CE';
  if (/PE$/.test(l.symbol)) return 'PE';
  return '?';
}

/** Rupee P&L of one leg at expiry settlement S, for `units` units. */
function legPayoff(l, strike, S, units) {
  const t = legType(l);
  const px = Number(l.filled || l.seen || 0);
  let v = 0;
  if (t === 'FUT') v = S - px;
  else if (t === 'CE') v = Math.max(S - strike, 0) - px;
  else if (t === 'PE') v = Math.max(strike - S, 0) - px;
  return (l.buy ? v : -v) * units;
}

function payoffRows(b, lots, lot) {
  const legs = b.trade.legs || [];
  const strike = b.strike;
  const fut = legs.find((l) => l.future);
  const centre = Number(fut?.filled || strike);
  const units = lot * lots;
  const charges = (b.charges || 0) * (lots / Math.max(1, b.trade.lotsFilled));
  const lo = Math.floor((Math.min(centre, strike) * 0.95) / 50) * 50;
  const hi = Math.ceil((Math.max(centre, strike) * 1.05) / 50) * 50;
  const rows = [];
  for (let S = lo; S <= hi; S += 25) {
    const r = { S };
    let tot = 0;
    legs.forEach((l, i) => {
      const v = legPayoff(l, strike, S, units);
      r[`l${i}`] = Math.round(v);
      tot += v;
    });
    r.gross = Math.round(tot);
    r.total = Math.round(tot - charges);
    rows.push(r);
  }
  return { rows, centre, charges };
}

const LEG_COLORS = ['var(--accent)', 'var(--amber)', 'var(--accent-2)', 'var(--muted)'];
const legLabel = (l) => `${l.buy ? 'Long' : 'Short'} ${legType(l)} @ ${num(l.filled)}`;

function PayoffChart({ b, lot, lots }) {
  const [view, setView] = useState('locked');
  const { rows, centre, charges } = useMemo(() => payoffRows(b, Math.max(lots, 1), lot), [b, lots, lot]);
  const legs = b.trade.legs || [];
  const total = rows.length ? rows[Math.floor(rows.length / 2)].total : 0;
  const gross = rows.length ? rows[Math.floor(rows.length / 2)].gross : 0;
  const good = total >= 0;
  const tone = good ? 'var(--green)' : 'var(--red)';
  const span = Math.max(Math.abs(gross), Math.abs(total), 1);
  const lockedDomain = [Math.min(0, total) - span * 0.35, Math.max(0, gross) + span * 0.35];
  return (
    <div>
      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
        <div className="flex gap-1">
          {[['locked', 'Locked profit'], ['legs', 'With each leg']].map(([k, t]) => (
            <button key={k} type="button" className={`pill ${view === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setView(k)}>{t}</button>
          ))}
        </div>
        <div className="text-xs t-muted">NIFTY at expiry {istDay(b.expiry)} 15:30 →</div>
      </div>
      <div style={{ height: 290 }}>
        <ResponsiveContainer>
          <ComposedChart data={rows} margin={{ top: 22, right: 18, bottom: 4, left: 6 }}>
            <defs>
              <linearGradient id={`lock-${b.trade.id}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="0%" stopColor={tone} stopOpacity={0.45} />
                <stop offset="100%" stopColor={tone} stopOpacity={0.04} />
              </linearGradient>
            </defs>
            <CartesianGrid stroke="var(--panel-border)" strokeDasharray="3 3" />
            <XAxis dataKey="S" type="number" domain={['dataMin', 'dataMax']} stroke="var(--muted)" fontSize={11} tickFormatter={(v) => v.toLocaleString('en-IN')} />
            <YAxis stroke="var(--muted)" fontSize={11} tickFormatter={kfmt} width={64} domain={view === 'locked' ? lockedDomain : ['auto', 'auto']} allowDataOverflow={view === 'locked'} />
            <ReferenceLine y={0} stroke="var(--muted)" />
            <ReferenceLine x={b.strike} stroke="var(--text-2)" strokeDasharray="4 4" label={{ value: `Strike ${b.strike}`, fill: 'var(--text-2)', fontSize: 11, position: 'insideBottomLeft' }} />
            <ReferenceLine x={Math.round(centre)} stroke="var(--accent)" strokeDasharray="2 4" label={{ value: `Fut ${num(centre, 1)}`, fill: 'var(--accent)', fontSize: 11, position: 'top' }} />
            {view === 'locked' && <ReferenceLine y={gross} stroke="var(--muted)" strokeDasharray="6 4" label={{ value: `before charges ${inr(gross)}`, fill: 'var(--muted)', fontSize: 11, position: 'insideTopRight' }} />}
            <Tooltip
              content={({ payload, label: S }) => {
                if (!payload?.length) return null;
                const r = payload[0].payload;
                return (
                  <div className="panel panel-pad text-xs" style={{ minWidth: 220 }}>
                    <div className="font-bold t-text mb-1">If NIFTY settles at {Number(S).toLocaleString('en-IN')}</div>
                    {legs.map((l, i) => (
                      <div key={i} className="flex justify-between gap-3"><span style={{ color: LEG_COLORS[i] }}>{legLabel(l)}</span><span className={`font-mono ${pnlClass(r[`l${i}`])}`}>{inr(r[`l${i}`])}</span></div>
                    ))}
                    <div className="flex justify-between gap-3 t-muted"><span>Charges + exercise STT</span><span className="font-mono">-{inr(charges)}</span></div>
                    <div className="flex justify-between gap-3 border-t mt-1 pt-1 font-bold" style={{ borderColor: 'var(--panel-border)' }}><span>You keep</span><span className={pnlClass(r.total)}>{inr(r.total)}</span></div>
                  </div>
                );
              }}
            />
            {view === 'legs' && legs.map((l, i) => (
              <Line key={i} dataKey={`l${i}`} name={legLabel(l)} stroke={LEG_COLORS[i]} strokeWidth={1.6} strokeDasharray="5 4" dot={false} isAnimationActive={false} />
            ))}
            <Area dataKey="total" name="You keep" stroke={tone} strokeWidth={3} fill={`url(#lock-${b.trade.id})`} baseValue={0} isAnimationActive={false} />
            <ReferenceDot x={rows[Math.floor(rows.length * 0.2)]?.S} y={total} r={0} label={{ value: `${inr(total)} locked`, fill: tone, fontSize: 13, fontWeight: 800, position: 'top' }} />
          </ComposedChart>
        </ResponsiveContainer>
      </div>
      {view === 'legs' ? (
        <div className="flex flex-wrap gap-3 text-[11px] mt-1">
          {legs.map((l, i) => <span key={i} style={{ color: LEG_COLORS[i] }}>– – {legLabel(l)}</span>)}
          <span style={{ color: tone }}>━ whole position</span>
        </div>
      ) : (
        <div className="text-[11px] t-muted mt-1">
          Flat line = the result is fixed when all three legs fill: the future's move is cancelled by the call and put, so wherever NIFTY settles you keep the same amount. No stop-loss, no early exit — it settles at the expiry close.
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- per-trade numbers

function tradeMath(b, set, lots) {
  const scale = lots / Math.max(1, b.trade.lotsFilled);
  const cash = b.cashAtExpiry != null ? b.cashAtExpiry * scale : b.trade.realizedNet * scale;
  const charges = (b.charges || 0) * scale;
  const logged = (b.recomputedNet ?? b.trade.realizedNet) * scale;
  const margin = (set.marginPerLot || 0) * lots;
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

/** Seen → filled → held → settled, drawn to scale on a log-ish track. */
function TimingTrack({ b, m }) {
  const t = b.trade;
  const ageMax = Math.max(...(t.legs || []).map((l) => l.ageFilledMs ?? 0), 0);
  return (
    <div className="panel panel-pad">
      <div className="label mb-3">Timing</div>
      <div className="relative">
        <div className="flex items-center">
          <Dot color="var(--accent)" />
          <div className="h-1 rounded" style={{ width: '18%', background: 'linear-gradient(90deg,var(--accent),var(--green))' }} />
          <Dot color="var(--green)" />
          <div className="h-1 rounded flex-1" style={{ background: 'repeating-linear-gradient(90deg,var(--green) 0 8px,transparent 8px 12px)' }} />
          <Dot color="var(--amber)" />
        </div>
        <div className="grid grid-cols-3 mt-2 text-xs">
          <div>
            <div className="t-muted">{istDay(t.detectedAt, IST_WD)}</div>
            <div className="font-mono font-bold t-text text-base">{istTime(t.detectedAt)}</div>
            <div className="t-muted">seen · held ≥1.5 s on fresh quotes · {t.lotsSeen} lots shown</div>
          </div>
          <div className="text-center">
            <div className="t-muted">+{t.delayMs} ms later</div>
            <div className="font-mono font-bold t-green text-base">{istTime(t.executedAt)}</div>
            <div className="t-muted">entry · {t.lotsFilled} lots at ask/bid · oldest quote {ms(ageMax)}</div>
          </div>
          <div className="text-right">
            <div className="t-muted">{istDay(b.expiry, IST_WD)}</div>
            <div className="font-mono font-bold t-amber text-base">15:30</div>
            <div className="t-muted">exit · settles at expiry · held {m.days ? `${num(m.days, 1)} days` : '—'}</div>
          </div>
        </div>
      </div>
    </div>
  );
}
const Dot = ({ color }) => <span className="w-3.5 h-3.5 rounded-full shrink-0" style={{ background: color, boxShadow: `0 0 0 4px color-mix(in srgb, ${color} 25%, transparent)` }} />;

/** Gross edge → charges → what you keep, as proportional bars. */
function Buildup({ m }) {
  const rows = [
    { k: 'Edge locked by the three fills', v: m.gross, c: 'var(--accent)' },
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
              <td className={`text-right font-mono ${pnlClass(slip)}`}>{Math.abs(slip) < 0.005 ? '0' : num(slip)}</td>
              <td className="text-right font-mono">{ms(l.ageSeenMs)}</td>
              <td className={`text-right font-mono ${l.ageFilledMs > 1500 ? 't-red' : ''}`}>{ms(l.ageFilledMs)}</td>
            </tr>
          );
        })}</tbody>
      </table>
    </div>
  );
}

function Detail({ b, set }) {
  const lot = set.lot || 65;
  const [mode, setMode] = useState(b.bookLots > 0 ? 'book' : 'filled');
  const lots = Math.max(1, mode === 'lot' ? 1 : mode === 'book' ? b.bookLots || 1 : b.trade.lotsFilled || 1);
  const m = tradeMath(b, set, lots);
  const s = BOOK[b.bookStatus] || {};
  const min = (set.minNet || {})[b.trade.detector];
  return (
    <div className="p-4 space-y-4" style={{ background: 'var(--bg)', borderTop: '1px solid var(--panel-border)' }}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="text-xs t-muted"><Pill tone={s.tone}>{s.label}</Pill> <span className="ml-1">{s.why}</span></div>
        <div className="flex gap-1">
          {[['lot', '1 lot'], ['filled', `Filled ${b.trade.lotsFilled}`], ...(b.bookLots > 0 ? [['book', `Booked ${b.bookLots}`]] : [])].map(([k, t]) => (
            <button key={k} type="button" className={`pill ${mode === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setMode(k)}>{t}</button>
          ))}
        </div>
      </div>
      <div className="grid grid-cols-2 md:grid-cols-3 xl:grid-cols-6 gap-2">
        <Kpi label="You keep at expiry" value={inr(m.cash)} tone={pnlClass(m.cash)} sub={min ? `minimum ${inr(min)}` : `${lots} lot${lots > 1 ? 's' : ''}`} />
        <Kpi label="Per lot" value={inr(m.cash / lots)} sub={`${num(b.edgePts)} pts edge`} />
        <Kpi label="Charges" value={inr(m.charges)} sub={`${m.gross ? Math.round((m.charges / m.gross) * 100) : 0}% of the edge`} />
        <Kpi label="Margin blocked" value={inr(m.margin)} sub={`${num(m.days, 1)} days to expiry`} />
        <Kpi label="Return on margin" value={pct(m.rom)} sub={`${pct(m.annual, 1)} a year`} tone={m.annual > 6.5 ? 't-green' : 't-amber'} />
        <Kpi label="Fill vs seen" value={inr(b.trade.realizedNet)} sub={`expected ${inr(b.trade.expectedNet)}`} />
      </div>
      <TimingTrack b={b} m={m} />
      <div className="grid gap-4 xl:grid-cols-5">
        <div className="xl:col-span-3 panel panel-pad"><div className="label mb-2">Payoff at expiry</div><PayoffChart b={b} lot={lot} lots={lots} /></div>
        <div className="xl:col-span-2 space-y-4">
          <div className="panel panel-pad"><div className="label mb-2">Where the money comes from</div><Buildup m={m} /></div>
          <div className="panel panel-pad"><div className="label mb-2">Validation</div><Checks b={b} /></div>
        </div>
      </div>
      <div className="panel panel-pad"><div className="label mb-2">Legs — seen vs filled</div><LegsTable b={b} /></div>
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
      <Bar2 label="Achievable with your capital" v={s.feasibleNet} from={0} to={Number(s.feasibleNet || 0)} max={max} color="var(--green)" bold />
      {s.feasibleCashAtExpiry != null && <div className="text-[11px] t-muted">of which cash at expiry, no interest assumed: <b className={pnlClass(s.feasibleCashAtExpiry)}>{inr(s.feasibleCashAtExpiry)}</b></div>}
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

function Row({ b, open, onToggle }) {
  const t = b.trade;
  const s = BOOK[b.bookStatus] || { label: b.bookStatus, tone: 'muted' };
  const failed = (b.checks || []).filter((c) => c.ok === false).length;
  const kind = b.kind === 'REVERSAL' ? 'Reversal' : b.kind === 'CONVERSION' ? 'Conversion' : t.detector;
  return (
    <button type="button" id={`trade-${t.id}`} onClick={onToggle}
      className="w-full text-left grid items-center gap-3 px-4 py-3 hover:opacity-90 grid-cols-[auto_1fr_auto_14px] sm:grid-cols-[minmax(92px,auto)_1fr_auto_auto_auto_20px]"
      style={{ background: open ? 'var(--accent-soft)' : 'transparent', borderTop: '1px solid var(--panel-border)', borderLeft: `3px solid ${s.color || 'transparent'}` }}>
      <div>
        <div className="font-mono font-bold t-text">{istTime(t.executedAt)}</div>
        <div className="text-[11px] t-muted">{istDay(t.executedAt, IST_WD)}</div>
      </div>
      <div className="min-w-0">
        <div className="t-text font-semibold truncate"><span className={b.kind === 'REVERSAL' ? 't-green' : 't-amber'}>{kind}</span> {b.strike ?? t.description}</div>
        <div className="text-[11px] t-muted truncate">
          exp {b.expiry ? istDay(b.expiry) : '—'} · {num(b.edgePts)} pts · <span className="sm:hidden">{t.lotsFilled}/{t.lotsSeen} lots · </span>seen→fill {t.delayMs} ms
        </div>
      </div>
      <div className="text-right text-xs hidden sm:block">
        <div className="t-text font-semibold">{t.lotsFilled}/{t.lotsSeen}</div>
        <div className="t-muted">lots</div>
      </div>
      <div className="text-right">
        <div className={`font-mono font-bold ${pnlClass(t.realizedNet)}`}>{inr(t.realizedNet)}</div>
        <div className={`text-[11px] font-mono ${b.bookNet ? pnlClass(b.bookNet) : 't-muted'}`}>{b.bookLots ? `booked ${inr(b.bookNet)}` : 'not booked'}</div>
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
  const min = set.minNet || {};
  const raw = Number(s.rawRealized || 0);
  const feas = Number(s.feasibleNet || 0);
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
        </div>
      </div>
    </div>
  );
}

export default function TradeBook() {
  const [days, setDays] = useState(7);
  const [filter, setFilter] = useState('QUALIFYING');
  const [open, setOpen] = useState(null);
  const q = useQuery({ queryKey: ['mispricing-book', days], queryFn: () => client.get('/mispricing/book', { params: { days } }).then((r) => r.data), refetchInterval: 15000 });
  const set = useMemo(() => ({ ...(q.data?.settings || {}), minNet: q.data?.summary?.minNet || q.data?.settings?.minNet || {} }), [q.data]);
  const all = q.data?.trades || [];
  const list = useMemo(() => all.filter((b) => match(filter, b.bookStatus)), [all, filter]);
  const pick = (b) => {
    if (!b) return;
    if (!match(filter, b.bookStatus)) setFilter('ALL');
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
          <Hero data={q.data} />
          <div className="grid gap-4 xl:grid-cols-2">
            <Panel title="When trades happened (IST)" right={<span className="text-[11px] t-muted">dot size = lots · colour = outcome · click a dot</span>}>
              <TimingMap trades={all} onPick={pick} />
            </Panel>
            <Panel title="Capital tied up as margin" right={<span className="text-[11px] t-muted">released only at expiry</span>}>
              <CapitalChart trades={all} set={set} />
            </Panel>
          </div>
          <Panel pad={false}>
            <div className="flex flex-wrap items-center justify-between gap-2 px-4 pt-4 pb-3">
              <div className="font-bold t-text text-[15px]">Executions <span className="t-muted font-normal text-sm">· {list.length} shown · tap for timing, payoff, checks and legs</span></div>
              <div className="flex flex-wrap gap-1">
                {FILTERS.map(([k, t]) => <button key={k} type="button" className={`pill ${filter === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setFilter(k)}>{t}</button>)}
              </div>
            </div>
            {!list.length ? <Empty>No executions in this view.</Empty> : list.map((b) => (
              <div key={b.trade.id}>
                <Row b={b} open={open === b.trade.id} onToggle={() => setOpen(open === b.trade.id ? null : b.trade.id)} />
                {open === b.trade.id && <Detail b={b} set={set} />}
              </div>
            ))}
          </Panel>
        </>
      )}
    </div>
  );
}
