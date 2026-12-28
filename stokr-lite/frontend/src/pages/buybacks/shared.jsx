// Shared pieces for buyback offers and their paper positions: dates, the phase an offer is in, its timeline, and one
// position card. Used by the Buybacks page and the Positions › Buybacks tab.
import { inr, num } from '../../lib/format';

const SD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });
const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const at = (d) => new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`);
export const short = (d) => (d ? SD.format(at(d)) : '—');
export const dayName = (d) => (d ? WD.format(at(d)) : '—');
export const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);
export const tone = (v) => (v == null || Number(v) === 0 ? 'var(--muted)' : Number(v) > 0 ? 'var(--green)' : 'var(--red)');
export const pctOf = (v) => (v == null ? '—' : `${num(Number(v) * 100, 0)}%`);
const today = () => new Date(new Date().toLocaleString('en-US', { timeZone: 'Asia/Kolkata' })).toISOString().slice(0, 10);
export const daysTo = (d) => (d ? Math.round((at(d) - at(today())) / 86400000) : null);

export const PHASE = {
  BEFORE: { label: 'Buy day ahead', color: '#0ea5e9', hint: 'Bought on paper automatically on the buy day if it still pays.' },
  BUY_DAY: { label: 'Buy today', color: '#10b981', hint: 'Bought on paper automatically 15:15–15:25 if it still pays.' },
  MISSED: { label: 'Missed', color: '#64748b', hint: 'The last day to buy has passed. Below: what it would have made on real prices.' },
  SKIPPED: { label: 'Skipped', color: '#f59e0b', hint: 'The automatic buy declined: it did not pay at the expected acceptance.' },
  HOLDING: { label: 'Holding', color: '#6366f1', hint: 'Held on paper; tendered. Waiting for the result and for the rest to come back.' },
  SELL_DUE: { label: 'Sell due', color: '#f59e0b', hint: 'The unaccepted shares are back. Settles once the acceptance ratio is entered.' },
  SETTLED: { label: 'Settled', color: '#10b981', hint: 'Booked: accepted part at the buyback price, the rest sold.' },
  DATES_MISSING: { label: 'Dates missing', color: '#f43f5e', hint: 'Enter the record date to plan this one.' },
};

/** Buy → record → tender → sell, with today's position on it. */
export function Timeline({ o, dark }) {
  const steps = [
    ['Buy by', o.buyBy],
    ['Record', o.record_date],
    ['Tender', o.open_date, o.close_date],
    ['Sell rest', o.sellDay],
  ];
  const t = today();
  const muted = dark ? 'rgba(255,255,255,0.6)' : 'var(--muted)';
  const line = dark ? 'rgba(255,255,255,0.25)' : 'var(--panel-border)';
  return (
    <div className="grid grid-cols-4 gap-1 mt-4">
      {steps.map(([k, d, d2], i) => {
        const end = d2 || d;
        const done = end && String(end).slice(0, 10) < t;
        const now = d && String(d).slice(0, 10) <= t && (!end || String(end).slice(0, 10) >= t);
        const c = now ? '#fbbf24' : done ? '#34d399' : line;
        return (
          <div key={k} className="relative">
            <div className="flex items-center">
              <span className="w-3 h-3 rounded-full shrink-0 z-10" style={{ background: c, boxShadow: now ? '0 0 0 4px rgba(251,191,36,0.25)' : 'none' }} />
              {i < steps.length - 1 && <span className="h-[2px] flex-1" style={{ background: done ? '#34d399' : line }} />}
            </div>
            <div className="text-[10px] uppercase tracking-wider mt-1.5" style={{ color: muted }}>{k}</div>
            <div className="text-xs font-extrabold num">{d ? (d2 ? `${short(d)}–${short(d2)}` : short(d)) : '—'}</div>
          </div>
        );
      })}
    </div>
  );
}

/** One paper position: open ones with the live mark, settled ones with the split. */
export function PositionCard({ p, compact }) {
  const open = p.status === 'OPEN', skipped = p.status === 'SKIPPED';
  const cost = Number(p.shares || 0) * Number(p.buy_price || 0);
  const net = open ? p.markNet : p.net;
  const acc = open ? p.markAcceptance : p.acceptance;
  const accent = skipped ? '#f59e0b' : open ? '#6366f1' : '#10b981';
  return (
    <div className="rounded-2xl p-4 mp-up stokr-card-lift" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderLeft: `4px solid ${accent}` }}>
      <div className="flex flex-wrap items-center gap-2">
        {!compact && <span className="font-extrabold t-text">{p.company}</span>}
        {!compact && <span className="text-[11px] t-muted">{p.exchange}:{p.symbol}</span>}
        <span className="text-[10px] font-extrabold px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${skipped ? '#f59e0b' : open ? '#6366f1' : '#10b981'} 15%, transparent)`, color: skipped ? '#f59e0b' : open ? '#6366f1' : '#10b981' }}>
          {skipped ? 'SKIPPED' : open ? 'OPEN' : 'SETTLED'}
        </span>
        <span className="text-[10px] font-bold px-2 py-0.5 rounded-full t-muted" style={{ background: 'var(--panel)' }}>{p.source === 'AUTO' ? 'auto' : 'by hand'}</span>
        <span className="ml-auto text-xl font-black num" style={{ color: tone(net) }}>{skipped ? '—' : signed(net)}</span>
      </div>
      {skipped ? <div className="text-xs t-muted mt-2">{p.notes}</div> : (
        <>
          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 mt-3 text-xs">
            <div><div className="t-muted text-[10px] uppercase">Bought</div><b className="t-text num">{p.shares} @ ₹{num(p.buy_price, 2)}</b><div className="t-muted">{dayName(p.buy_date)} · {inr(cost)}</div></div>
            <div><div className="t-muted text-[10px] uppercase">Accepted</div><b className="t-text num">{open ? `~${pctOf(acc)}` : `${p.accepted_shares} (${pctOf(acc)})`}</b>
              <div className="t-muted">{open ? (p.markAcceptanceActual ? 'actual ratio' : 'plan, result not in') : `at ₹${num(p.buyback_price, 2)}`}</div></div>
            <div><div className="t-muted text-[10px] uppercase">{open ? 'Now' : 'Rest sold'}</div><b className="t-text num">₹{num(open ? p.ltp : p.exit_price, 2)}</b>
              <div className="t-muted">{open ? `sell day ${short(p.sell_date)}` : dayName(p.sell_date)}</div></div>
            <div><div className="t-muted text-[10px] uppercase">{open ? 'Worst from here' : 'Charges + tax'}</div>
              <b className="num" style={{ color: open ? tone(p.worstFromHere) : 'var(--muted)' }}>{open ? signed(p.worstFromHere) : inr(Number(p.charges || 0) + Number(p.tax || 0))}</b>
              <div className="t-muted">{open ? 'floor accepted, rest 10% lower' : `gross ${signed(p.gross)}`}</div></div>
          </div>
          {open && <div className="text-[11px] t-muted mt-2">Marked as if settled now: the accepted part at ₹{num(p.buyback_price, 2)}, the rest at today's bid, after charges and tax.</div>}
        </>
      )}
    </div>
  );
}
