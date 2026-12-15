// One paper trade shown the way a live account would see it: an honest headline (the leg-by-leg fill when measured,
// never the price at sighting), a timeline (seen -> each leg -> exit) and a contract note with every charge itemised.
import { useMemo, useState } from 'react';
import { Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { legType } from './Payoff';

// ---------------------------------------------------------------- time

const F_DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const F_TIME = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', second: '2-digit', fractionalSecondDigits: 3, hour12: false });
const zoned = (s) => /Z$|[+-]\d\d:?\d\d$/.test(String(s));
/** epoch ms of a server timestamp (LocalDateTime strings are IST wall time) */
export const ms = (s) => (s == null ? null : new Date(zoned(s) ? String(s) : `${String(s).slice(0, 23)}+05:30`).getTime());
const dayOf = (t) => (t == null ? '—' : F_DAY.format(new Date(t)));
const timeOf = (t) => (t == null ? '—' : F_TIME.format(new Date(t)));
const expiryMs = (d) => (d ? new Date(`${String(d).slice(0, 10)}T15:30:00+05:30`).getTime() : null);
function span(a, b) {
  if (a == null || b == null) return '—';
  const s = Math.max(0, b - a) / 1000;
  if (s < 60) return `${s < 10 ? s.toFixed(2) : Math.round(s)} s`;
  if (s < 3600) return `${Math.round(s / 60)} min`;
  if (s < 86400) return `${(s / 3600).toFixed(1)} h`;
  return `${(s / 86400).toFixed(1)} days`;
}
const rs = (v) => (v == null ? '—' : `₹${Number(v).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`);

// ---------------------------------------------------------------- charges, itemised like a contract note

/** Every charge of one order, from the same fee schedule the server uses. */
export function chargeItems(c, { future, buy, price, qty }) {
  const t = price * qty;
  const brokerage = future ? Math.min(c.brokeragePerOrder, 0.0003 * t) : c.brokeragePerOrder;
  const exchange = (future ? c.exchangeFuture : c.exchangeOption) * t;
  const sebi = c.sebi * t;
  const gst = c.gst * (brokerage + exchange + sebi);
  const stamp = buy ? (future ? c.stampFutureBuy : c.stampOptionBuy) * t : 0;
  const stt = buy ? 0 : (future ? c.sttFutureSell : c.sttOptionSell) * t;
  return { brokerage, exchange, sebi, gst, stamp, stt, total: brokerage + exchange + sebi + gst + stamp + stt, value: t };
}
const COLS = [['brokerage', 'Brokerage'], ['exchange', 'Exchange'], ['sebi', 'SEBI'], ['gst', 'GST'], ['stamp', 'Stamp'], ['stt', 'STT']];

/** Payoff at expiry of one leg if NIFTY settles at S (per unit). */
function payoffAt(l, K, S) {
  const t = legType(l);
  const v = t === 'FUT' ? S - l.price : t === 'CE' ? Math.max(S - K, 0) - l.price : Math.max(K - S, 0) - l.price;
  return l.buy ? v : -v;
}

/**
 * The fills to show: 'paper' = all legs at the same instant (the original paper fill), 'seq' = one leg after another
 * at each leg's own price (closest to a live account), with the extra lots that had to be closed again.
 */
function fillsOf(b, which, lot) {
  const t = b.trade;
  const seen = ms(t.detectedAt);
  if (which === 'seq' && b.seq) {
    const legs = Array.isArray(b.seq.legs) ? b.seq.legs : [];
    return {
      lots: Number(b.seq.lots) || 0,
      rows: legs.map((l) => ({ symbol: l.symbol, buy: l.buy, future: l.future || legType(l) === 'FUT', price: l.price, lots: l.lots, at: seen + Number(l.afterMs || 0), unwound: l.unwound || 0, unwindPrice: l.unwindPrice })),
      serverNet: b.seq.net,
      serverLabel: 'server leg-by-leg figure (counts 6.5% interest on the premium, as logged)',
    };
  }
  const at = ms(t.executedAt);
  return {
    lots: t.lotsFilled,
    rows: (t.legs || []).map((l) => ({ symbol: l.symbol, buy: l.buy, future: legType(l) === 'FUT', price: l.filled, lots: t.lotsFilled, at, unwound: 0, seen: l.seen })),
    serverNet: b.cashAtExpiry,
    serverLabel: 'server cash figure',
  };
}

/** Builds the contract note and P&L statement of one fill version. */
function useNote(b, which, lot, costs, position) {
  return useMemo(() => noteOf(b, which, lot, costs, position), [b, which, lot, costs, position]);
}

/** Cash result of the leg-by-leg fill (no assumed interest), or null if not measured / no fee schedule. */
export function seqCash(b, lot, costs) {
  if (!b.seq || !costs) return null;
  const n = noteOf(b, 'seq', lot, costs, null);
  return n ? n.net : null;
}

/** Contract note + P&L of one fill version, computed from the fills and the fee schedule. */
export function noteOf(b, which, lot, costs, position) {
  {
    if (!costs) return null;
    const f = fillsOf(b, which, lot);
    const K = Number(b.strike);
    const ks = (l) => Number(b.legStrikes?.[l.symbol] ?? K);
    const units = f.lots * lot;
    const entry = [], exits = [];
    let legging = 0;
    const lastAt = Math.max(...f.rows.map((r) => r.at || 0));
    for (const r of f.rows) {
      if (r.price == null) { entry.push({ ...r, missing: true }); continue; }
      const kept = { ...r, qty: units, items: chargeItems(costs, { future: r.future, buy: r.buy, price: r.price, qty: (r.lots || 0) * lot }) };
      entry.push(kept);
      if (r.unwound > 0 && r.unwindPrice != null) {
        const q = r.unwound * lot;
        const items = chargeItems(costs, { future: r.future, buy: !r.buy, price: r.unwindPrice, qty: q });
        const pnl = (r.buy ? r.unwindPrice - r.price : r.price - r.unwindPrice) * q;
        exits.push({ ...r, kind: 'legging', at: lastAt, qty: q, price: r.unwindPrice, buy: !r.buy, items, pnl });
        legging += -pnl;
      }
    }
    // held position: everything locked by the final lots
    const priced = entry.filter((r) => !r.missing);
    const mid = K + (b.strike2 ? (Number(b.strike2) - K) / 2 : 0);
    const locked = units > 0 ? priced.reduce((a, r) => a + payoffAt(r, ks(r), mid), 0) * units : 0;
    const fut = priced.find((r) => r.future);
    const box = /_BOX$/.test(b.kind || '');
    const basis = box ? (b.kind === 'BUY_BOX' ? Number(b.strike2) - K : 0)
      : fut ? Math.max(0, b.kind === 'REVERSAL' ? K - fut.price : fut.price - K) : 0;
    const exercise = units > 0 ? costs.sttExercise * basis * units : 0;
    const entryCharges = priced.reduce((a, r) => a + r.items.total, 0);
    const legCharges = exits.reduce((a, r) => a + r.items.total, 0);
    // early unwind of the position (paper positions panel): real exit prices and time
    let unwind = null;
    if (position && ['UNWOUND', 'SWAPPED', 'TRIMMED'].includes(position.status) && position.exit_legs && which === 'paper') {
      try {
        const xl = JSON.parse(position.exit_legs);
        const pu = Number(position.lots) * lot;
        unwind = { at: ms(position.exit_at), net: Number(position.exit_net), rows: xl.map((x) => ({ symbol: x.symbol, buy: x.buy, price: x.exit, qty: pu, future: /FUT$/.test(x.symbol), items: chargeItems(costs, { future: /FUT$/.test(x.symbol), buy: x.buy, price: x.exit, qty: pu }) })) };
      } catch { unwind = null; }
    }
    const totals = {};
    for (const [k] of [...COLS, ['total'], ['value']]) totals[k] = [...priced, ...exits].reduce((a, r) => a + r.items[k], 0);
    const net = locked - entryCharges - exercise - legCharges - legging;
    return { f, entry, exits, locked, exercise, entryCharges, legCharges, legging, totals, net, unwind, units, basis };
  }
}

// ---------------------------------------------------------------- pieces

/** Live-realistic headline: leg-by-leg first, then the all-at-once paper fill, then what was seen. Never promises the seen price. */
export function Honest({ b, lot, costs }) {
  const t = b.trade;
  const seq = b.seq;
  const seqNote = useNote(b, 'seq', lot, seq ? costs : null, null);
  const cards = [
    seq && { k: 'Leg by leg', sub: `${seq.lots} lots · ${seq.status === 'FILLED' ? 'all legs filled' : seq.status.toLowerCase()} · closest to a live account`, v: seqNote ? seqNote.net : seq.net, main: true },
    { k: 'All legs at once', sub: `${t.lotsFilled} lots · paper fill 0.7 s after seen · best case`, v: b.cashAtExpiry ?? t.realizedNet, main: !seq },
    { k: 'When seen', sub: `${t.lotsSeen} lots on the book · gone before an order could reach it`, v: t.expectedNet, muted: true },
  ].filter(Boolean);
  return (
    <div className="rounded-2xl p-4" style={{ background: 'linear-gradient(135deg, var(--panel), var(--panel-2))', border: '1px solid var(--panel-border)' }}>
      <div className="flex flex-wrap items-center gap-2 mb-3">
        <Pill tone="accent">PAPER</Pill>
        <span className="text-xs t-muted">No real order was placed. Prices are the live NSE bid/ask at the times shown; queue position and API delays are not modelled, so a real account can get less.</span>
      </div>
      <div className={`grid gap-3 ${cards.length === 3 ? 'md:grid-cols-3' : 'md:grid-cols-2'}`}>
        {cards.map((c) => (
          <div key={c.k} className="rounded-xl p-3" style={{ background: c.main ? 'var(--green-soft)' : 'var(--panel)', border: c.main ? '1px solid var(--green)' : '1px solid var(--panel-border)', opacity: c.muted ? 0.75 : 1 }}>
            <div className="text-[10px] uppercase font-bold tracking-wider t-muted">{c.k}{c.main && ' · headline'}</div>
            <div className={`text-2xl font-extrabold num ${c.muted ? 't-muted' : pnlClass(c.v)}`}>{inr(c.v)}</div>
            <div className="text-[11px] t-muted">{c.sub}</div>
          </div>
        ))}
      </div>
      {!seq && <div className="text-[11px] t-amber mt-2">Not tested leg by leg (trades before 8 Dec). Treat the all-at-once figure as the most it could have made.</div>}
    </div>
  );
}

/** Seen -> entry -> exit, each with date, time to the millisecond and the time between. */
export function Timeline({ b, position }) {
  const t = b.trade;
  const seen = ms(t.detectedAt), entry = ms(t.executedAt);
  const unwound = position && ['UNWOUND', 'SWAPPED', 'TRIMMED'].includes(position.status);
  const exit = unwound ? ms(position.exit_at) : expiryMs(b.expiry);
  const seqLast = b.seq && Array.isArray(b.seq.legs) && b.seq.legs.length ? seen + Math.max(...b.seq.legs.map((l) => Number(l.afterMs || 0))) : null;
  const nodes = [
    { k: 'Seen', at: seen, c: 'var(--accent)', sub: `gap held ≥ 1.5 s on fresh quotes · ${t.lotsSeen} lots shown` },
    { k: 'Entry', at: entry, c: 'var(--green)', sub: b.seq ? `all at once +${t.delayMs} ms · leg by leg done +${span(seen, seqLast)}` : `all legs +${t.delayMs} ms after seen` },
    { k: unwound ? (position.status === 'SWAPPED' ? 'Exit · swapped' : position.status === 'TRIMMED' ? 'Exit · trimmed to margin cap' : 'Exit · unwound') : 'Exit · expiry', at: exit, c: 'var(--amber)', sub: unwound ? 'legs closed at the live bid/ask' : 'cash-settled at NIFTY final settlement; no order', future: !unwound && exit > Date.now() },
  ];
  return (
    <div className="rounded-2xl p-4" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="grid grid-cols-[1fr_auto_1fr_auto_1fr] items-start gap-2">
        {nodes.map((n, i) => [
          <div key={n.k} className="min-w-0">
            <div className="flex items-center gap-2"><span className="w-3 h-3 rounded-full" style={{ background: n.c, boxShadow: `0 0 0 4px color-mix(in srgb, ${n.c} 22%, transparent)` }} /><span className="text-[10px] uppercase font-bold tracking-wider t-muted">{n.k}{n.future ? ' · scheduled' : ''}</span></div>
            <div className="mt-1 text-xs t-muted">{dayOf(n.at)}</div>
            <div className="font-mono font-extrabold t-text text-lg leading-tight">{timeOf(n.at)}</div>
            <div className="text-[11px] t-muted">{n.sub}</div>
          </div>,
          i < nodes.length - 1 && (
            <div key={`g${i}`} className="pt-5 text-center">
              <div className="text-[10px] font-bold t-muted whitespace-nowrap">{span(n.at, nodes[i + 1].at)}</div>
              <div className="h-0.5 w-12 sm:w-20 mt-1 rounded" style={{ background: `linear-gradient(90deg, ${n.c}, ${nodes[i + 1].c})` }} />
            </div>
          ),
        ])}
      </div>
      <div className="text-[10px] t-muted mt-2">All times IST.</div>
    </div>
  );
}

/** Where the charges go, by type, as bars. */
function ChargesByType({ totals, exercise }) {
  const items = [...COLS.map(([k, t]) => [t, totals[k] + (k === 'stt' ? exercise : 0)])].filter(([, v]) => v > 0.004);
  const all = items.reduce((a, [, v]) => a + v, 0);
  const max = Math.max(...items.map(([, v]) => v), 1);
  const color = { STT: 'var(--red)', Brokerage: 'var(--accent)', GST: 'var(--amber)', Exchange: 'var(--accent-2)', Stamp: 'var(--muted)', SEBI: 'var(--muted)' };
  return (
    <div className="rounded-xl p-4" style={{ background: 'var(--panel-2)' }}>
      <div className="label mb-2">Charges by type · {rs(all)}</div>
      <div className="space-y-2">
        {items.sort((a, b) => b[1] - a[1]).map(([t, v]) => (
          <div key={t}>
            <div className="flex justify-between text-xs"><span className="t-text">{t}{t === 'STT' && exercise > 0 ? ' (incl. exercise)' : ''}</span><span className="font-mono">{rs(v)} <span className="t-muted">{all ? Math.round((v / all) * 100) : 0}%</span></span></div>
            <div className="h-1.5 rounded-full mt-1" style={{ background: 'var(--panel)' }}><div className="h-1.5 rounded-full" style={{ width: `${(v / max) * 100}%`, background: color[t] || 'var(--accent)' }} /></div>
          </div>
        ))}
      </div>
    </div>
  );
}

/** Zerodha-style contract note for one fill version, then the P&L statement built from it. */
export function ContractNote({ b, lot, costs, position }) {
  const [which, setWhich] = useState(b.seq ? 'seq' : 'paper');
  const n = useNote(b, which, lot, costs, position);
  if (!costs) return <div className="text-xs t-muted">Fee schedule not loaded yet.</div>;
  if (!n) return null;
  const ks = (r) => Number(b.legStrikes?.[r.symbol] ?? b.strike);
  const label = (r) => `${legType(r) === 'FUT' ? 'Future' : `${ks(r)} ${legType(r)}`}`;
  const row = (r, i, tag) => (
    <tr key={`${tag}${i}`} style={tag === 'x' ? { background: 'var(--red-soft)' } : undefined}>
      <td className="font-mono">{timeOf(r.at ?? n.unwind?.at)}</td>
      <td className="t-text font-semibold">{label(r)}<div className="t-muted font-normal font-mono text-[10px]">{r.symbol}</div></td>
      <td><b className={r.buy ? 't-green' : 't-red'}>{r.buy ? 'BUY' : 'SELL'}</b>{tag === 'x' && <div className="text-[10px] t-red">closed again</div>}</td>
      <td className="text-right font-mono">{r.missing ? '—' : (tag === 'e' ? (r.lots || 0) * lot : r.qty)}</td>
      <td className="text-right font-mono font-bold t-text">{r.missing ? <span className="t-red">no fill</span> : num(r.price, 2)}</td>
      <td className="text-right font-mono">{r.missing ? '—' : inr(r.items.value)}</td>
      <td className="text-right">
        {r.missing ? '—' : <>
          <div className="font-mono font-bold">{rs(r.items.total)}</div>
          <div className="text-[10px] t-muted font-mono">{COLS.filter(([k]) => r.items[k] >= 0.005).map(([k, t]) => `${t} ${num(r.items[k], 2)}`).join(' · ')}</div>
        </>}
      </td>
    </tr>
  );
  const tol = which === 'seq' ? Math.max(50, Math.abs(n.net) * 0.1) : 2;
  const check = n.f.serverNet != null && Math.abs(n.net - n.f.serverNet) < tol;
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="text-xs t-muted">Every order with its charges. STT on sells, stamp duty on buys, GST 18% on brokerage + exchange + SEBI.</div>
        <div className="flex gap-1">
          {b.seq && <button type="button" className={`pill ${which === 'seq' ? 'pill-accent' : 'pill-muted'}`} onClick={() => setWhich('seq')}>Leg by leg (live-like)</button>}
          <button type="button" className={`pill ${which === 'paper' ? 'pill-accent' : 'pill-muted'}`} onClick={() => setWhich('paper')}>All at once</button>
        </div>
      </div>
      <div className="overflow-x-auto rounded-xl" style={{ border: '1px solid var(--panel-border)' }}>
        <table className="table-crystal text-xs whitespace-nowrap">
          <thead><tr>
            <th>Time (IST)</th><th>Contract</th><th>Side</th><th className="text-right">Qty</th><th className="text-right">Price</th><th className="text-right">Value</th><th className="text-right">Charges</th>
          </tr></thead>
          <tbody>
            <tr><td colSpan={7} className="text-[10px] uppercase font-bold tracking-wider t-muted" style={{ background: 'var(--panel-2)' }}>Entry · {dayOf(ms(b.trade.executedAt))}</td></tr>
            {n.entry.map((r, i) => row(r, i, 'e'))}
            {n.exits.length > 0 && <tr><td colSpan={7} className="text-[10px] uppercase font-bold tracking-wider t-red" style={{ background: 'var(--panel-2)' }}>Legging · extra lots closed straight away</td></tr>}
            {n.exits.map((r, i) => row(r, i, 'x'))}
            <tr><td colSpan={7} className="text-[10px] uppercase font-bold tracking-wider t-muted" style={{ background: 'var(--panel-2)' }}>
              Exit · {n.unwind ? `unwound ${dayOf(n.unwind.at)}` : `expiry ${dayOf(expiryMs(b.expiry))} 15:30`}
            </td></tr>
            {n.unwind ? n.unwind.rows.map((r, i) => row({ ...r, at: n.unwind.at }, i, 'u')) : (
              <tr>
                <td className="font-mono">15:30:00.000</td>
                <td colSpan={5} className="t-muted whitespace-normal">All {n.entry.length} legs cash-settled at NIFTY's final settlement price — no order, no brokerage. In-the-money long options pay exercise STT: {num((costs.sttExercise || 0) * 100, 3)}% × {num(n.basis, 2)} pts × {n.units} (if NIFTY settles at the entry future price).</td>
                <td className="text-right"><div className="font-mono font-bold">{rs(n.exercise)}</div><div className="text-[10px] t-muted">exercise STT</div></td>
              </tr>
            )}
          </tbody>
          <tfoot><tr className="font-bold">
            <td colSpan={5} className="t-text">Total</td>
            <td className="text-right font-mono">{inr(n.totals.value)}</td>
            <td className="text-right font-mono">{rs(n.totals.total + (n.unwind ? 0 : n.exercise))}</td>
          </tr></tfoot>
        </table>
      </div>
      <div className="grid gap-4 lg:grid-cols-3">
        <ChargesByType totals={n.totals} exercise={n.unwind ? 0 : n.exercise} />
        <div className="rounded-xl p-4" style={{ background: 'var(--panel-2)' }}>
          <div className="label mb-2">P&L statement · {which === 'seq' ? 'leg by leg' : 'all at once'} · {n.f.lots} lots</div>
          {[
            ['Locked by the fills (paid at expiry, any NIFTY level)', n.locked],
            ['Entry charges', -n.entryCharges],
            n.legging || n.legCharges ? ['Legging: price lost closing extra lots', -n.legging] : null,
            n.legCharges ? ['Legging: charges on those orders', -n.legCharges] : null,
            ['Exercise STT at settlement', -n.exercise],
          ].filter(Boolean).map(([k, v]) => (
            <div key={k} className="flex justify-between text-xs py-1"><span className="t-muted">{k}</span><span className={`font-mono ${pnlClass(v)}`}>{rs(v)}</span></div>
          ))}
          <div className="flex justify-between text-sm font-extrabold pt-2 mt-1" style={{ borderTop: '1px solid var(--panel-border)' }}>
            <span className="t-text">You keep at expiry</span><span className={`font-mono ${pnlClass(n.net)}`}>{rs(n.net)}</span>
          </div>
          {n.f.serverNet != null && (
            <div className={`text-[11px] mt-1 ${check ? 't-green' : 't-amber'}`}>{check ? '✓' : '≠'} {n.f.serverLabel}: {rs(n.f.serverNet)}</div>
          )}
        </div>
        <div className="rounded-xl p-4 text-xs t-muted space-y-1" style={{ background: 'var(--panel-2)' }}>
          <div className="label mb-1">What this assumes</div>
          <div>• Fills at the best bid/ask shown on NSE at each time, for no more than the size shown.</div>
          <div>• {which === 'seq' ? 'One order per leg, options first, future last, 250 ms apart; extra lots closed at once.' : 'All legs filled at the same instant — a real account cannot do this.'}</div>
          <div>• Not modelled: your place in the queue, order rejections, API rate limits, network delay.</div>
          <div>• Held to expiry: the result does not depend on where NIFTY settles, except exercise STT on an in-the-money long option.</div>
          <div>• Fee rates: brokerage ₹{costs.brokeragePerOrder}/order, STT {num(costs.sttOptionSell * 100, 3)}% option sell / {num(costs.sttFutureSell * 100, 3)}% future sell / {num(costs.sttExercise * 100, 3)}% exercise.</div>
        </div>
      </div>
    </div>
  );
}
