// Payoff of a conversion / reversal explained three ways (locked line, leg by leg, settlement scenarios), the full leg
// sheet (contract, expiry, side, qty, seen / entry / exit price, premium, charges) and an independent arithmetic check
// that recomputes everything in the browser and compares it with the server.
import { useMemo, useState } from 'react';
import { Area, AreaChart, CartesianGrid, ComposedChart, Line, ReferenceLine, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { inr, num, pnlClass } from '../../lib/format';

const IST_DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', year: 'numeric' });
const IST_T = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const day = (d) => (d ? IST_DAY.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const at = (s) => (s ? IST_T.format(new Date(/Z$|[+-]\d\d:?\d\d$/.test(String(s)) ? String(s) : `${String(s).slice(0, 23)}+05:30`)) : '—');
const kfmt = (v) => (Math.abs(v) >= 100000 ? `₹${(v / 100000).toFixed(1)}L` : Math.abs(v) >= 1000 ? `₹${(v / 1000).toFixed(1)}k` : `₹${Math.round(v)}`);
const rs = (v) => `${v < 0 ? '−' : ''}₹${Math.abs(v).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
const pts = (v) => `${v < 0 ? '−' : ''}${Math.abs(v).toFixed(2)}`;

export function legType(l) {
  const sym = String(l?.symbol || '').toUpperCase();
  if (l?.future || /FUT$/.test(sym)) return 'FUT';
  if (/CE$/.test(sym)) return 'CE';
  if (/PE$/.test(sym)) return 'PE';
  return '?';
}
const NAME = { FUT: 'Future', CE: 'Call', PE: 'Put', '?': 'Leg' };
const COLOR = { FUT: 'var(--accent)', CE: 'var(--amber)', PE: 'var(--accent-2)' };

/** Rupee P&L of one leg held to expiry if NIFTY settles at S. */
function legAt(l, strike, S, units) {
  const t = legType(l);
  const px = Number(l.filled ?? l.entry ?? 0);
  const v = t === 'FUT' ? S - px : t === 'CE' ? Math.max(S - strike, 0) - px : t === 'PE' ? Math.max(strike - S, 0) - px : 0;
  return (l.buy ? v : -v) * units;
}

/** Same formulas as the server's OptionCosts, so charges can be checked independently. */
function costsOf(c) {
  if (!c) return null;
  return {
    option: (buy, prem, qty) => {
      const t = prem * qty;
      const base = c.brokeragePerOrder + c.exchangeOption * t + c.sebi * t;
      return base + c.gst * base + (buy ? c.stampOptionBuy * t : c.sttOptionSell * t);
    },
    future: (buy, px, qty) => {
      const t = px * qty;
      const base = Math.min(c.brokeragePerOrder, 0.0003 * t) + c.exchangeFuture * t + c.sebi * t;
      return base + c.gst * base + (buy ? c.stampFutureBuy * t : c.sttFutureSell * t);
    },
    exercise: (intrinsic, qty) => c.sttExercise * Math.max(0, intrinsic) * qty,
  };
}

/**
 * Each leg's charges at `units`: the server's figure when it is the size that filled, else recomputed from the fee
 * schedule (brokerage is flat per order, so charges do not scale with size). Falls back to scaling if no schedule.
 */
export function legChargesAt(b, units, lot, costs) {
  const legs = b.trade.legs || [];
  const serverLeg = b.legCharges || {};
  const filledUnits = lot * Math.max(1, b.trade.lotsFilled);
  const k = costsOf(costs);
  if (units === filledUnits || !k) return legs.map((l) => Number(serverLeg[l.symbol] ?? 0) * (units / filledUnits));
  return legs.map((l) => (legType(l) === 'FUT' ? k.future(l.buy, Number(l.filled), units) : k.option(l.buy, Number(l.filled), units)));
}

const kfRaw = (rev, K, F) => (rev ? K - F : F - K);

/** Exercise STT at settlement S: charged on each LONG option that finishes in the money, on its intrinsic value. */
function exerciseAt(legs, ks, S, units, rate) {
  let v = 0;
  for (const l of legs) {
    if (!l.buy || legType(l) === 'FUT') continue;
    const K = ks(l);
    v += rate * Math.max(0, legType(l) === 'CE' ? S - K : K - S) * units;
  }
  return v;
}

function useModel(b, lot, lots, costs) {
  return useMemo(() => {
    const legs = b.trade.legs || [];
    const units = lot * lots;
    const scale = lots / Math.max(1, b.trade.lotsFilled);
    const fut = legs.find((l) => legType(l) === 'FUT');
    const call = legs.find((l) => legType(l) === 'CE');
    const put = legs.find((l) => legType(l) === 'PE');
    const rev = b.kind === 'REVERSAL';
    const box = /_BOX$/.test(b.kind || '');
    const buyBox = b.kind === 'BUY_BOX';
    const F = Number(fut?.filled), C = Number(call?.filled), P = Number(put?.filled), K = Number(b.strike);
    const K2 = b.strike2 != null ? Number(b.strike2) : null;
    const ks = (l) => Number(b.legStrikes?.[l.symbol] ?? K);
    // box: legs in detector order K1 call, K2 call, K2 put, K1 put; debit of the buy side
    const w = box ? K2 - K : null;
    const prem = box && legs.length === 4 ? Number(legs[0].filled) - Number(legs[1].filled) + Number(legs[2].filled) - Number(legs[3].filled) : null;
    const kf = rev ? K - F : F - K;
    const cp = rev ? C - P : P - C;
    const lockedPts = box ? (buyBox ? w - prem : prem - w) : kf + cp;
    const serverLeg = b.legCharges || {};
    const legCharges = legChargesAt(b, units, lot, costs);
    const exercise = Number(b.exerciseStt ?? 0) * scale;
    const tradeCharges = legCharges.reduce((a, x) => a + x, 0);
    const charges = tradeCharges + exercise;
    // exercise STT rate: from the fee schedule, else implied by the server's figure, else the default 0.15%
    const basis = box ? (buyBox ? w : 0) : Math.abs(kfRaw(rev, K, F));
    const implied = basis > 0 ? exercise / (basis * units) : null;
    const sttRate = costs?.sttExercise ?? (implied && Number.isFinite(implied) ? implied : 0.0015);
    const gross = lockedPts * units;
    const keep = gross - charges;
    const ref = box ? [K, K2] : [F, K];
    const lo = Math.floor((Math.min(...ref) * 0.95) / 50) * 50;
    const hi = Math.ceil((Math.max(...ref) * 1.05) / 50) * 50;
    const rows = [];
    for (let S = lo; S <= hi; S += 25) {
      const r = { S };
      let tot = 0;
      legs.forEach((l, i) => { r[`l${i}`] = Math.round(legAt(l, ks(l), S, units)); tot += legAt(l, ks(l), S, units); });
      r.stt = Math.round(exerciseAt(legs, ks, S, units, sttRate));
      r.total = Math.round(tot - tradeCharges - r.stt);
      rows.push(r);
    }
    const minKeep = Math.min(...rows.map((r) => r.total)), maxKeep = Math.max(...rows.map((r) => r.total));
    return { legs, units, F, C, P, K, K2, ks, box, buyBox, w, prem, rev, kf, cp, lockedPts, legCharges, tradeCharges, exercise, charges, gross, keep, rows, lo, hi, sttRate, minKeep, maxKeep };
  }, [b, lot, lots, costs]);
}

// ---------------------------------------------------------------- views

function Locked({ m, b }) {
  const tone = m.keep >= 0 ? 'var(--green)' : 'var(--red)';
  const span = Math.max(Math.abs(m.gross), 1);
  return (
    <div style={{ height: 250 }}>
      <ResponsiveContainer>
        <AreaChart data={m.rows} margin={{ top: 24, right: 18, bottom: 4, left: 6 }}>
          <defs><linearGradient id={`k-${b.trade.id}`} x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor={tone} stopOpacity={0.45} /><stop offset="100%" stopColor={tone} stopOpacity={0.04} /></linearGradient></defs>
          <CartesianGrid stroke="var(--panel-border)" strokeDasharray="3 3" />
          <XAxis dataKey="S" type="number" domain={['dataMin', 'dataMax']} stroke="var(--muted)" fontSize={11} tickFormatter={(v) => v.toLocaleString('en-IN')} />
          <YAxis stroke="var(--muted)" fontSize={11} tickFormatter={kfmt} width={60} domain={[Math.min(0, m.keep) - span * 0.4, Math.max(0, m.gross) + span * 0.4]} allowDataOverflow />
          <ReferenceLine y={0} stroke="var(--muted)" />
          <ReferenceLine y={m.gross} stroke="var(--muted)" strokeDasharray="6 4" label={{ value: `before charges ${inr(m.gross)}`, fill: 'var(--muted)', fontSize: 11, position: 'insideTopRight' }} />
          <ReferenceLine x={m.K} stroke="var(--text-2)" strokeDasharray="4 4" label={{ value: `strike ${m.K}`, fill: 'var(--text-2)', fontSize: 11, position: 'insideBottomLeft' }} />
          {m.K2 != null && <ReferenceLine x={m.K2} stroke="var(--text-2)" strokeDasharray="4 4" label={{ value: `strike ${m.K2}`, fill: 'var(--text-2)', fontSize: 11, position: 'insideBottomRight' }} />}
          <Tooltip formatter={(v) => [inr(v), 'You keep']} labelFormatter={(S) => `NIFTY settles at ${Number(S).toLocaleString('en-IN')}`} contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', fontSize: 12 }} />
          <Area dataKey="total" stroke={tone} strokeWidth={3} fill={`url(#k-${b.trade.id})`} baseValue={0} isAnimationActive={false} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}

function legSentence(l, K, units) {
  // K is this leg's own strike
  const t = legType(l);
  const px = num(l.filled);
  if (t === 'FUT') return l.buy ? `Bought at ${px}: makes ₹${units} for every point NIFTY settles above ${px}, loses below.` : `Sold at ${px}: makes ₹${units} per point below ${px}, loses above.`;
  if (t === 'CE') return l.buy ? `Paid ${px}: worth NIFTY − ${K} if above ${K}, else expires worthless.` : `Received ${px}: keep it all if NIFTY ends below ${K}; above ${K}, pay ₹${units} per point.`;
  return l.buy ? `Paid ${px}: worth ${K} − NIFTY if below ${K}; above ${K} it expires worthless.` : `Received ${px}: keep it if NIFTY ends above ${K}; below, pay ₹${units} per point.`;
}

/** One small chart per leg, then their sum: shows how the three swings cancel into the flat line. */
function LegByLeg({ m }) {
  const panels = [
    ...m.legs.map((l, i) => ({ key: `l${i}`, title: `${l.buy ? 'Long' : 'Short'} ${NAME[legType(l)] || legType(l)}${legType(l) === 'FUT' ? '' : ` ${m.ks(l)}`} @ ${num(l.filled)}`, color: COLOR[legType(l)], text: legSentence(l, m.ks(l), m.units) })),
    { key: 'total', title: `All ${m.legs.length} together, after charges`, color: m.keep >= 0 ? 'var(--green)' : 'var(--red)', text: m.box
      ? `The two calls and two puts offset each other: together they always pay the ${m.w}-point width${m.buyBox ? '' : ' (owed, as a sell box)'}. Only exercise STT moves the result: ${inr(m.minKeep)} to ${inr(m.maxKeep)} across this range.`
      : `The future's gain or loss is offset by the call and put. Only the exercise STT on the long ${m.rev ? 'put (below' : 'call (above'} ${m.K}) moves it: ${inr(m.minKeep)} to ${inr(m.maxKeep)} across this range.` },
  ];
  const yMax = Math.max(...m.rows.flatMap((r) => m.legs.map((_, i) => Math.abs(r[`l${i}`])))) * 1.05;
  return (
    <div className="grid gap-3 sm:grid-cols-2">
      {panels.map((p, i) => (
        <div key={p.key} className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: i === panels.length - 1 ? `1px solid ${p.color}` : 'none' }}>
          <div className="flex items-center justify-between gap-2">
            <div className="text-xs font-bold" style={{ color: p.color }}>{i < panels.length - 1 ? `${i + 1}. ` : '= '}{p.title}</div>
          </div>
          <div style={{ height: 120 }}>
            <ResponsiveContainer>
              <ComposedChart data={m.rows} margin={{ top: 6, right: 6, bottom: 0, left: 0 }}>
                <XAxis dataKey="S" type="number" domain={['dataMin', 'dataMax']} hide />
                <YAxis hide domain={[-yMax, yMax]} />
                <ReferenceLine y={0} stroke="var(--muted)" />
                <ReferenceLine x={m.K} stroke="var(--panel-border)" strokeDasharray="3 3" />
                <Tooltip formatter={(v) => [inr(v), 'P&L']} labelFormatter={(S) => `NIFTY ${Number(S).toLocaleString('en-IN')}`} contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', fontSize: 11 }} />
                <Line dataKey={p.key} stroke={p.color} strokeWidth={p.key === 'total' ? 3 : 2} dot={false} isAnimationActive={false} />
              </ComposedChart>
            </ResponsiveContainer>
          </div>
          <div className="flex justify-between text-[10px] font-mono t-muted">
            <span>NIFTY {m.lo.toLocaleString('en-IN')}: <b className={pnlClass(m.rows[0][p.key])}>{inr(m.rows[0][p.key])}</b></span>
            <span>{m.hi.toLocaleString('en-IN')}: <b className={pnlClass(m.rows[m.rows.length - 1][p.key])}>{inr(m.rows[m.rows.length - 1][p.key])}</b></span>
          </div>
          <div className="text-[11px] t-muted mt-1">{p.text}</div>
        </div>
      ))}
    </div>
  );
}

/** Where NIFTY might settle, and what each leg and the whole position pay. */
function Scenarios({ m }) {
  const levels = m.box
    ? [...new Set([m.K - 500, m.K, Math.round((m.K + m.K2) / 2), m.K2, m.K2 + 500])].sort((a, c) => a - c)
    : [...new Set([m.K - 1000, m.K - 500, Math.round(m.F), m.K, m.K + 500, m.K + 1000])].sort((a, c) => a - c);
  const rowAt = (S) => {
    const legs = m.legs.map((l) => legAt(l, m.ks(l), S, m.units));
    const stt = exerciseAt(m.legs, m.ks, S, m.units, m.sttRate);
    return { S, legs, stt, keep: legs.reduce((a, x) => a + x, 0) - m.tradeCharges - stt };
  };
  const rows = levels.map(rowAt);
  const lo = Math.min(...rows.map((r) => r.keep)), hi = Math.max(...rows.map((r) => r.keep));
  return (
    <div className="overflow-x-auto">
      <table className="table-crystal text-xs whitespace-nowrap">
        <thead><tr><th>NIFTY settles at</th>{m.legs.map((l, i) => <th key={i} className="text-right" style={{ color: COLOR[legType(l)] }}>{l.buy ? 'Long' : 'Short'} {legType(l) === 'FUT' ? 'FUT' : `${m.ks(l)} ${legType(l)}`}</th>)}<th className="text-right">Charges</th><th className="text-right">Ex. STT</th><th className="text-right">You keep</th></tr></thead>
        <tbody>{rows.map((r) => (
          <tr key={r.S}>
            <td className="font-mono t-text">{r.S.toLocaleString('en-IN')}{r.S === m.K || r.S === m.K2 ? ' · strike' : !m.box && r.S === Math.round(m.F) ? ' · entry' : ''}</td>
            {r.legs.map((v, i) => <td key={i} className={`text-right font-mono ${pnlClass(v)}`}>{inr(v)}</td>)}
            <td className="text-right font-mono t-muted">−{inr(m.tradeCharges)}</td>
            <td className="text-right font-mono t-muted">{r.stt >= 0.5 ? `−${inr(r.stt)}` : '₹0'}</td>
            <td className={`text-right font-mono font-extrabold ${pnlClass(r.keep)}`}>{inr(r.keep)}</td>
          </tr>
        ))}</tbody>
      </table>
      <div className={`text-xs mt-2 font-semibold ${lo > 0 ? 't-green' : 't-red'}`}>
        {lo > 0 ? `✓ Profit in every scenario: ${inr(lo)} to ${inr(hi)}.` : `✕ Loses in some scenarios (worst ${inr(lo)}).`}
        <span className="t-muted font-normal"> The legs themselves cancel exactly; the only difference is exercise STT ({num(m.sttRate * 100, 3)}% of the long option's in-the-money value at settlement). Squaring that option off on expiry day instead of letting it exercise avoids it, for normal sell charges.</span>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- leg sheet + math check

const IST_FULL = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit', fractionalSecondDigits: 3, hour12: false });
/** "07 Dec, 12:32:52.598" in IST; server LocalDateTime strings are already IST. */
function stamp(s) {
  if (!s) return '—';
  const str = String(s);
  if (/Z$|[+-]\d\d:?\d\d$/.test(str)) return IST_FULL.format(new Date(str));
  const d = IST_DAY.format(new Date(`${str.slice(0, 10)}T12:00:00+05:30`)).slice(0, 6);
  const t = str.slice(11, 23);
  return `${d}, ${t.length > 8 ? t : `${t}.000`}`;
}

function LegSheet({ m, b, lots, lot, position }) {
  const exitLegs = useMemo(() => {
    try { return position?.exit_legs ? JSON.parse(position.exit_legs) : null; } catch { return null; }
  }, [position]);
  const unwound = position?.status === 'UNWOUND' && exitLegs;
  const t = b.trade;
  const exitAt = unwound ? stamp(position.exit_at) : `${day(b.expiry).slice(0, 6)}, 15:30:00 · expiry`;
  const totalPrem = m.legs.reduce((a, l) => a + (legType(l) === 'FUT' ? 0 : (l.buy ? -1 : 1) * Number(l.filled) * m.units), 0);
  const totalSlip = m.legs.reduce((a, l) => a + (l.buy ? -1 : 1) * (Number(l.filled) - Number(l.seen)) * m.units, 0);
  const steps = [
    { k: 'Seen', v: stamp(t.detectedAt), sub: `gap held ≥1.5 s on fresh quotes · ${t.lotsSeen} lots on the book`, c: 'var(--accent)' },
    { k: 'Entry · all legs filled', v: stamp(t.executedAt), sub: `+${t.delayMs} ms · ${t.lotsFilled} of ${t.lotsSeen} lots · buys at ask, sells at bid`, c: 'var(--green)' },
    { k: unwound ? 'Exit · unwound early' : 'Exit · expiry settlement', v: exitAt, sub: unwound ? 'legs closed at the live bid/ask' : 'cash-settled at NIFTY\'s final settlement price, no order needed', c: 'var(--amber)' },
  ];
  return (
    <div className="space-y-3">
      <div className="grid gap-2 md:grid-cols-3">
        {steps.map((x) => (
          <div key={x.k} className="rounded-lg p-3" style={{ background: 'var(--panel-2)', borderLeft: `3px solid ${x.c}` }}>
            <div className="text-[10px] uppercase font-bold tracking-wider t-muted">{x.k}</div>
            <div className="font-mono font-bold t-text">{x.v} <span className="text-[10px] t-muted font-normal">IST</span></div>
            <div className="text-[11px] t-muted">{x.sub}</div>
          </div>
        ))}
      </div>
      <div className="overflow-x-auto">
        <table className="table-crystal text-xs whitespace-nowrap">
          <thead><tr>
            <th>#</th><th>Leg</th><th>Contract</th><th>Side</th><th className="text-right">Qty</th>
            <th className="text-right">Seen @</th><th className="text-right">Entry @</th><th className="text-right">Slip</th><th>Entry time</th>
            <th className="text-right">Exit @</th><th>Exit time</th><th className="text-right">Quote age at fill</th>
            <th className="text-right">Premium</th><th className="text-right">Charges</th>
          </tr></thead>
          <tbody>{m.legs.map((l, i) => {
            const ty = legType(l);
            const ex = unwound ? exitLegs.find((e) => e.symbol === l.symbol) : null;
            const cash = (l.buy ? -1 : 1) * Number(l.filled) * m.units;
            const slip = (l.buy ? -1 : 1) * (Number(l.filled) - Number(l.seen)) * m.units;
            return (
              <tr key={i}>
                <td className="t-muted">{i + 1}</td>
                <td className="font-semibold" style={{ color: COLOR[ty] }}>{NAME[ty] || ty}{ty !== 'FUT' ? ` ${m.ks(l)}` : ''}<div className="t-muted font-normal">exp {day(b.expiry).slice(0, 6)}</div></td>
                <td className="t-text font-mono">{l.symbol}</td>
                <td><span className={`font-bold ${l.buy ? 't-green' : 't-red'}`}>{l.buy ? 'BUY' : 'SELL'}</span></td>
                <td className="text-right font-mono">{lots}×{lot} = {m.units}</td>
                <td className="text-right font-mono t-muted">{num(l.seen)}</td>
                <td className="text-right font-mono font-bold t-text">{num(l.filled)}</td>
                <td className={`text-right font-mono ${Math.abs(slip) < 0.5 ? 't-muted' : pnlClass(slip)}`}>{Math.abs(slip) < 0.5 ? '₹0' : inr(slip)}</td>
                <td className="font-mono">{stamp(t.executedAt).split(', ')[1]}</td>
                <td className="text-right font-mono">{ex ? <b className="t-text">{num(ex.exit)}</b> : <span className="t-muted">settlement</span>}</td>
                <td className="font-mono">{unwound ? stamp(position.exit_at).split(', ')[1] : <span className="t-muted">{day(b.expiry).slice(0, 6)} 15:30</span>}</td>
                <td className={`text-right font-mono ${l.ageFilledMs > 1500 ? 't-red' : l.ageFilledMs > 900 ? 't-amber' : ''}`}>{l.ageFilledMs == null || l.ageFilledMs < 0 ? '—' : `${l.ageFilledMs} ms`}</td>
                <td className={`text-right font-mono ${ty === 'FUT' ? 't-muted' : pnlClass(cash)}`}>{ty === 'FUT' ? `${inr(Number(l.filled) * m.units)} notional` : `${cash > 0 ? '+' : '−'}${inr(Math.abs(cash))}`}</td>
                <td className="text-right font-mono">{rs(m.legCharges[i])}</td>
              </tr>
            );
          })}</tbody>
          <tfoot><tr className="font-bold">
            <td colSpan={7} className="t-text">Totals</td>
            <td className={`text-right font-mono ${pnlClass(totalSlip)}`}>{Math.abs(totalSlip) < 0.5 ? '₹0' : inr(totalSlip)}</td>
            <td colSpan={4} className="t-muted font-normal">{m.exercise > 0 ? `+ exercise STT ${rs(m.exercise)} at settlement` : ''}</td>
            <td className={`text-right font-mono ${pnlClass(totalPrem)}`}>{totalPrem >= 0 ? `+${inr(totalPrem)} net received` : `−${inr(-totalPrem)} net paid`}</td>
            <td className="text-right font-mono">{rs(m.tradeCharges)}</td>
          </tr></tfoot>
        </table>
      </div>
      <div className="text-[11px] t-muted">
        Slip = what the fill cost versus the price when seen (negative = worse). All legs are priced at the same paper fill moment; a real order sends them one after another (see Risks).
        {unwound ? <> Unwound early: {position.exit_reason}.</> : <> Held to expiry: every leg is cash-settled at 15:30 IST on {day(b.expiry)}. {m.box ? 'Boxes are held to expiry.' : 'If an early unwind pays more, the live positions panel closes it sooner.'}</>}
      </div>
    </div>
  );
}

/** Net after charges for 1..N lots: brokerage is flat per order, so small sizes can be wiped out. */
function LotEconomics({ m, costs, lot, minNet, filledLots }) {
  const k = costsOf(costs);
  if (!k) return <div className="text-xs t-muted">Fee schedule not loaded yet.</div>;
  const exBasis = m.box ? (m.buyBox ? m.w : 0) : Math.abs(m.rev ? m.K - m.F : m.F - m.K);
  const rows = [];
  const maxN = Math.max(10, filledLots || 0);
  for (let n = 1; n <= maxN; n++) {
    const units = lot * n;
    const gross = m.lockedPts * units;
    const charges = m.legs.reduce((a, l) => a + (legType(l) === 'FUT' ? k.future(l.buy, Number(l.filled), units) : k.option(l.buy, Number(l.filled), units)), 0);
    const ex = k.exercise(exBasis, lot) * n;
    rows.push({ n, gross, charges: charges + ex, net: gross - charges - ex });
  }
  const be = rows.find((r) => r.net > 0)?.n;
  const ok = rows.find((r) => r.net >= (minNet || 0))?.n;
  const fixed = m.legs.length * (costs.brokeragePerOrder || 20) * (1 + (costs.gst || 0.18));
  const perLot = rows.length > 1 ? rows[1].net - rows[0].net : null;
  return (
    <div className="space-y-2">
      <div className="text-xs t-text">
        {m.legs.length} orders cost about <b>{inr(fixed)}</b> in flat brokerage + GST whatever the size, so each extra lot adds about <b>{inr(perLot)}</b>.{' '}
        {rows[0].net > 0 ? <>1 lot keeps <b className={pnlClass(rows[0].net)}>{inr(rows[0].net)}</b>.</> : <>1 lot <b className="t-red">loses {inr(-rows[0].net)}</b>.</>}{' '}
        {be ? <>Break-even at <b>{be} lot{be > 1 ? 's' : ''}</b>; </> : <>Not profitable at any size up to {maxN} lots; </>}
        {ok ? <>clears the {inr(minNet)} minimum from <b>{ok} lots</b>.</> : <>never clears the {inr(minNet)} minimum within {maxN} lots.</>}
      </div>
      <div className="overflow-x-auto">
        <table className="table-crystal text-xs whitespace-nowrap">
          <thead><tr><th>Lots</th><th className="text-right">Locked</th><th className="text-right">Charges + STT</th><th className="text-right">You keep</th><th className="text-right">Per lot</th><th /></tr></thead>
          <tbody>{rows.map((r) => (
            <tr key={r.n} style={r.n === filledLots ? { background: 'var(--accent-soft)' } : undefined}>
              <td className="font-mono">{r.n}</td>
              <td className="text-right font-mono">{inr(r.gross)}</td>
              <td className="text-right font-mono t-muted">−{inr(r.charges)}</td>
              <td className={`text-right font-mono font-bold ${pnlClass(r.net)}`}>{inr(r.net)}</td>
              <td className="text-right font-mono t-muted">{inr(r.net / r.n)}</td>
              <td className="text-[10px]">{r.n === filledLots ? <span className="t-accent font-bold">filled</span> : r.n === ok ? <span className="t-green font-bold">minimum</span> : r.n === be ? <span className="t-amber font-bold">break-even</span> : ''}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
    </div>
  );
}

function MathCheck({ m, b, costs, lots, lot }) {
  const k = costsOf(costs);
  const indep = k ? m.legs.map((l) => (legType(l) === 'FUT' ? k.future(l.buy, Number(l.filled), m.units) : k.option(l.buy, Number(l.filled), m.units))) : null;
  const exBasis = m.box ? (m.buyBox ? m.w : 0) : m.rev ? m.K - m.F : m.F - m.K;
  const indepEx = k ? k.exercise(exBasis, lot) * lots : null;
  const indepKeep = indep ? m.gross - indep.reduce((a, x) => a + x, 0) - indepEx : null;
  const atFill = lots === b.trade.lotsFilled;
  const server = b.cashAtExpiry != null && atFill ? b.cashAtExpiry : null;
  const fut = m.legs.find((l) => legType(l) === 'FUT'), call = m.legs.find((l) => legType(l) === 'CE'), put = m.legs.find((l) => legType(l) === 'PE');
  const sameStrike = call && put && call.symbol.endsWith(`${m.K}CE`) && put.symbol.endsWith(`${m.K}PE`);
  const L = m.legs;
  const stem = (l) => String(l.symbol).slice(0, -2);
  const legsOk = m.box
    ? L.length === 4 && legType(L[0]) === 'CE' && legType(L[1]) === 'CE' && legType(L[2]) === 'PE' && legType(L[3]) === 'PE'
      && stem(L[0]) === stem(L[3]) && stem(L[1]) === stem(L[2]) && L[0].buy === L[2].buy && L[1].buy === L[3].buy && L[0].buy !== L[1].buy && L[0].buy === m.buyBox
    : L.length === 3 && fut && sameStrike && (m.rev ? fut.buy && !call.buy && put.buy : !fut.buy && call.buy && !put.buy);
  const legsCancel = m.rows.every((r) => Math.abs(m.legs.reduce((a, _, i) => a + r[`l${i}`], 0) - m.gross) < m.legs.length);
  const line = (label, formula, value, bold) => (
    <div className={`flex justify-between gap-3 py-1 ${bold ? 'border-t font-bold' : ''}`} style={{ borderColor: 'var(--panel-border)' }}>
      <span className={bold ? 't-text' : 't-muted'}>{label} <span className="font-mono text-[11px]">{formula}</span></span><span className="font-mono t-text">{value}</span>
    </div>
  );
  const checks = [
    { ok: server == null || Math.abs(m.keep - server) < 1, t: 'Locked profit: browser maths matches the server',
      d: server == null ? `server figure is for the ${b.trade.lotsFilled} lots filled — switch to "Filled" to compare` : `${rs(m.keep)} vs ${rs(server)}` },
    ...(indep ? [
      { ok: indep.every((v, i) => Math.abs(v - m.legCharges[i]) < 0.5), t: 'Each leg\'s charges recomputed from the fee schedule', d: indep.map((v) => rs(v)).join(' · ') },
      { ok: Math.abs(indepEx - m.exercise) < 0.5, t: 'Exercise STT on the in-the-money option', d: `${rs(indepEx)} (${num((costs.sttExercise || 0) * 100, 3)}% of intrinsic ${num(Math.abs(exBasis))} × ${lot} × ${lots})` },
      { ok: Math.abs(indepKeep - m.keep) < 1, t: 'Profit with independently computed charges', d: rs(indepKeep) },
    ] : []),
    { ok: legsCancel, t: 'Legs cancel at every settlement level', d: `${m.rows.length} levels from ${m.lo.toLocaleString('en-IN')} to ${m.hi.toLocaleString('en-IN')}: legs always sum to ${rs(m.gross)}` },
    { ok: m.minKeep > 0, t: 'Profitable at every settlement level, after exercise STT', d: `${inr(m.minKeep)} to ${inr(m.maxKeep)}` },
    { ok: m.units === lots * lot, t: 'Quantity = lots × lot size', d: `${lots} × ${lot} = ${m.units}` },
    { ok: legsOk, t: 'Legs form a proper ' + (m.box ? (m.buyBox ? 'buy box' : 'sell box') : m.rev ? 'reversal' : 'conversion'),
      d: m.box ? (m.buyBox ? `buy ${m.K} call · sell ${m.K2} call · buy ${m.K2} put · sell ${m.K} put` : `sell ${m.K} call · buy ${m.K2} call · sell ${m.K2} put · buy ${m.K} put`)
        : m.rev ? 'buy future · sell call · buy put, call and put on the same strike' : 'sell future · buy call · sell put, call and put on the same strike' },
  ];
  return (
    <div className="grid gap-4 lg:grid-cols-2">
      <div className="text-xs">
        {m.box ? <>
          {line('Width at expiry', `${m.K2} − ${m.K}`, pts(m.w))}
          {line(m.buyBox ? 'Debit paid' : 'Credit received', `${num(L[0].filled)} − ${num(L[1].filled)} + ${num(L[2].filled)} − ${num(L[3].filled)}`, pts(m.prem))}
          <div className="text-[11px] t-muted">{m.buyBox ? 'A buy box receives the width at expiry for the debit paid today.' : 'A sell box is paid the credit today and owes the width at expiry.'}</div>
        </> : <>
          {line(m.rev ? 'Strike − future' : 'Future − strike', m.rev ? `${m.K} − ${num(m.F)}` : `${num(m.F)} − ${m.K}`, pts(m.kf))}
          {line(m.rev ? 'Call received − put paid' : 'Put received − call paid', m.rev ? `${num(m.C)} − ${num(m.P)}` : `${num(m.P)} − ${num(m.C)}`, pts(m.cp))}
        </>}
        {line('Locked per unit', '', `${pts(m.lockedPts)} pts`, true)}
        {line('× quantity', `${pts(m.lockedPts)} × ${m.units}`, rs(m.gross))}
        {m.legs.map((l, i) => line(`− charges, ${l.buy ? 'buy' : 'sell'} ${legType(l) === 'FUT' ? '' : `${m.ks(l)} `}${(NAME[legType(l)] || legType(l)).toLowerCase()}`, '', `−${rs(m.legCharges[i])}`))}
        {line('− exercise STT', m.box ? (m.buyBox ? `if NIFTY settles between ${m.K} and ${m.K2}` : 'none if NIFTY settles between the strikes') : `if NIFTY settles at ${num(m.F)} (entry future)`, `−${rs(m.exercise)}`)}
        {line('You keep at expiry', '', <span className={pnlClass(m.keep)}>{rs(m.keep)}</span>, true)}
        <div className="text-[11px] t-muted mt-1">Exercise STT depends on where NIFTY settles, so the result ranges {inr(m.minKeep)}–{inr(m.maxKeep)} over {m.lo.toLocaleString('en-IN')}–{m.hi.toLocaleString('en-IN')}.</div>
      </div>
      <div className="space-y-1.5">
        {checks.map((c) => (
          <div key={c.t} className="flex items-start gap-2 text-xs">
            <span className={`inline-flex w-5 h-5 shrink-0 items-center justify-center rounded-full font-bold ${c.ok ? 't-green' : 't-red'}`} style={{ background: c.ok ? 'var(--green-soft)' : 'var(--red-soft)' }}>{c.ok ? '✓' : '✕'}</span>
            <div><div className="t-text font-semibold">{c.t}</div><div className="t-muted font-mono text-[11px]">{c.d}</div></div>
          </div>
        ))}
        {!k && <div className="text-[11px] t-muted">Fee schedule not loaded yet — independent charge check skipped.</div>}
      </div>
    </div>
  );
}

export default function Payoff({ b, lot, lots, costs, position, part = 'all', minNet }) {
  const [view, setView] = useState('locked');
  const m = useModel(b, lot, lots, costs);
  if (!m.legs.length || !b.strike) return <div className="text-xs t-muted">No leg prices recorded for this trade.</div>;
  return (
    <div className="space-y-4">
      {part !== 'details' && <div className="panel panel-pad">
        <div className="flex flex-wrap items-center justify-between gap-2 mb-3">
          <div>
            <div className="label">Payoff at expiry · {day(b.expiry)} 15:30 IST</div>
            <div className="text-sm t-text mt-0.5">{m.box ? `${m.buyBox ? 'Buy' : 'Sell'} box ${m.K}/${m.K2}` : `${m.rev ? 'Reversal' : 'Conversion'} ${m.K}`} × {lots} lot{lots > 1 ? 's' : ''}: you keep <b className={pnlClass(m.keep)}>{inr(m.keep)}</b>{m.maxKeep - m.minKeep >= 1 ? <span className="t-muted"> ({inr(m.minKeep)}–{inr(m.maxKeep)} depending on exercise STT)</span> : ' wherever NIFTY settles'}</div>
          </div>
          <div className="flex gap-1">
            {[['locked', 'Locked profit'], ['legs', 'Leg by leg'], ['table', 'Scenarios']].map(([k, t]) => (
              <button key={k} type="button" className={`pill ${view === k ? 'pill-accent' : 'pill-muted'}`} onClick={() => setView(k)}>{t}</button>
            ))}
          </div>
        </div>
        {view === 'locked' && <Locked m={m} b={b} />}
        {view === 'legs' && <LegByLeg m={m} />}
        {view === 'table' && <Scenarios m={m} />}
      </div>}
      {part !== 'chart' && <>
        {part !== 'analysis' && <div className="panel panel-pad"><div className="label mb-2">Legs — entry and exit, price and time</div><LegSheet m={m} b={b} lots={lots} lot={lot} position={position} /></div>}
        <div className="panel panel-pad"><div className="label mb-2">Does it work on fewer lots?</div><LotEconomics m={m} costs={costs} lot={lot} minNet={minNet} filledLots={b.trade.lotsFilled} /></div>
        <div className="panel panel-pad"><div className="label mb-2">Check the maths</div><MathCheck m={m} b={b} costs={costs} lots={lots} lot={lot} /></div>
      </>}
    </div>
  );
}
