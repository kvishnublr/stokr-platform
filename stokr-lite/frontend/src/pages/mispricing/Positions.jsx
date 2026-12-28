// Live paper positions with early unwind: each open lock shows what it pays at expiry vs what unwinding pays right now,
// and how close it is to the unwind trigger. Closed ones show entry → exit timing, actual vs hold-to-expiry, and why.
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from './MonitorVisuals';
import { istDay, istTime } from './TradeBook';

const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const kindName = (k) => (k === 'REVERSAL' ? 'Reversal' : k === 'CONVERSION' ? 'Conversion' : k);
const held = (a, b) => {
  const h = (new Date(`${String(b).slice(0, 19)}+05:30`) - new Date(`${String(a).slice(0, 19)}+05:30`)) / 3600000;
  return h < 24 ? `${num(h, 1)} h` : `${num(h / 24, 1)} days`;
};

function OpenCard({ p, live }) {
  const v = live || {};
  const now = v.unwindNow;
  const hold = v.holdCash ?? p.hold_cash;
  const trigger = v.unwindAt ?? hold;
  const lo = Math.min(hold - Math.abs(hold), now ?? hold);
  const pos = now == null ? null : Math.max(0, Math.min(100, ((now - lo) / Math.max(1, trigger - lo)) * 100));
  return (
    <div className="panel panel-pad mp-up stokr-card-lift" style={{ borderLeft: `4px solid ${v.confirming ? 'var(--amber)' : 'var(--green)'}` }}>
      <div className="flex items-start justify-between gap-3">
        <div>
          <div className="font-bold t-text"><span className="t-green">{kindName(p.kind)}</span> {p.strike} <span className="t-muted font-normal text-sm">× {p.lots} lots</span></div>
          <div className="text-[11px] t-muted">entered {istDay(p.entry_at, WD)} {istTime(p.entry_at)} IST · expiry {istDay(p.expiry)} · {v.daysLeft != null ? `${num(v.daysLeft, 1)} days left` : ''}{p.source === 'replay' ? ' · carried from the replay' : ''}</div>
        </div>
        {v.confirming ? <Pill tone="amber" live>Unwinding…</Pill> : <Pill tone="green">Holding</Pill>}
      </div>
      <div className="grid grid-cols-3 gap-2 mt-3 text-center">
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] t-muted uppercase font-bold">Hold to expiry</div><div className="font-extrabold t-green num">{inr(hold)}</div></div>
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] t-muted uppercase font-bold">Unwind now</div><div className={`font-extrabold num ${now == null ? 't-muted' : pnlClass(now)}`}>{now == null ? '—' : inr(now)}</div></div>
        <div className="rounded-lg p-2" style={{ background: 'var(--panel-2)' }}><div className="text-[10px] t-muted uppercase font-bold">Unwinds at</div><div className="font-extrabold t-text num">{inr(trigger)}</div></div>
      </div>
      <div className="mt-3">
        <div className="h-2 rounded-full relative overflow-hidden" style={{ background: 'var(--panel-2)' }}>
          {pos != null && <div className="h-2 rounded-full mp-grow" style={{ width: `${pos}%`, background: pos >= 100 ? 'var(--green)' : 'linear-gradient(90deg,var(--muted),var(--accent))' }} />}
        </div>
        <div className="flex justify-between text-[11px] t-muted mt-1">
          <span>{now == null ? 'live value appears while the market is open' : `${Math.round(pos)}% of the way to an early exit`}</span>
          <span>best seen {inr(v.bestUnwind ?? p.best_unwind)}</span>
        </div>
      </div>
      <div className="text-[11px] t-muted mt-1">margin blocked {inr(p.margin)}</div>
    </div>
  );
}

export default function Positions({ live }) {
  const q = useQuery({ queryKey: ['mispricing-positions'], queryFn: () => client.get('/mispricing/positions', { params: { days: 30 } }).then((r) => r.data), refetchInterval: 10000 });
  const d = q.data;
  if (!d) return null;
  const s = d.summary || {};
  const book = live?.positions || d.book || {};
  const byId = Object.fromEntries((book.open || []).map((o) => [o.id, o]));
  const open = (d.positions || []).filter((p) => p.status === 'OPEN');
  const closed = (d.positions || []).filter((p) => p.status !== 'OPEN');
  const used = Number(book.marginUsed || 0);
  const cap = Number(book.capital || 0);
  return (
    <Panel title="Live paper positions — early unwind" right={<Pill tone="accent">PAPER</Pill>}>
      <div className="text-xs t-muted mb-4">
        Qualifying trades open here within {inr(cap)} of margin. Every check (4× a second) prices closing all three legs at the live bid/ask after charges.
        When that beats holding to expiry by {inr(book.unwindMinGain)} on fresh quotes for 1.5 s, it is re-priced 0.7 s later and closed — profit booked now and the margin freed for the next trade.
        When margin is full and a better trade fills, the open position that costs least to close is swapped out if the swap adds at least ₹300 over holding.
        Closing early is expensive: selling the future pays 0.05% STT on its full value (about ₹850 a lot), which holding to expiry avoids — so early exits only happen when a gap flips a lot.
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-6 gap-2 mb-4">
        <K i={0} label="Booked" v={<span className={pnlClass(s.realized)}><AnimatedNumber value={Number(s.realized || 0)} format={(x) => inr(Math.round(x))} /></span>} sub={`${(s.unwound ?? 0) - (s.swapped ?? 0)} unwound · ${s.swapped ?? 0} swapped · ${s.expired ?? 0} expired`} />
        <K i={1} label="Gain from unwinding" v={<span className={pnlClass(s.gainFromUnwinding)}><AnimatedNumber value={Number(s.gainFromUnwinding || 0)} format={(x) => inr(Math.round(x))} /></span>} sub="vs holding the same to expiry" />
        <K i={2} label="Locked in open" v={<span className="t-green"><AnimatedNumber value={Number(s.openLockedAtExpiry || 0)} format={(x) => inr(Math.round(x))} /></span>} sub={`${open.length} open · paid at expiry if held`} />
        <K i={3} label="Margin in use" v={<AnimatedNumber value={used} format={(x) => inr(Math.round(x))} />} sub={`${cap ? Math.round((used / cap) * 100) : 0}% of ${inr(cap)} · ${inr(book.marginPerLot)}/lot`} />
        <K i={4} label="Return on margin" v={s.annualReturnOnMarginPct == null ? '—' : `${num(s.annualReturnOnMarginPct, 1)}%/yr`} sub="closed positions, by days held" />
        <K i={5} label="Liquid ETF on blocked margin" v={<span className="t-green"><AnimatedNumber value={Number(s.liquidInterestOnBlockedMargin || 0)} format={(x) => inr(Math.round(x))} /></span>} sub={`${num(s.liquidRatePct, 1)}%/yr if the margin is pledged LIQUIDBEES`} />
      </div>
      {open.length ? (
        <div className="grid gap-3 lg:grid-cols-2 mb-4">{open.map((p) => <OpenCard key={p.id} p={p} live={byId[p.id]} />)}</div>
      ) : <Empty>No open position. The next qualifying execution opens one.</Empty>}
      {closed.length > 0 && (
        <div className="overflow-x-auto">
          <table className="table-crystal text-xs">
            <thead><tr><th>Position</th><th>Entry (IST)</th><th>Exit (IST)</th><th className="text-right">Held</th><th className="text-right">Hold value</th><th className="text-right">Booked</th><th>How</th></tr></thead>
            <tbody>{closed.map((p) => (
              <tr key={p.id}>
                <td className="t-text font-semibold">{kindName(p.kind)} {p.strike} × {p.lots}<div className="t-muted font-normal">exp {istDay(p.expiry)}</div></td>
                <td className="font-mono">{istDay(p.entry_at)} {istTime(p.entry_at)}</td>
                <td className="font-mono">{istDay(p.exit_at)} {istTime(p.exit_at)}</td>
                <td className="text-right">{held(p.entry_at, p.exit_at)}</td>
                <td className="text-right font-mono">{inr(p.hold_cash)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(p.exit_net)}`}>{inr(p.exit_net)}</td>
                <td><Pill tone={p.status === 'UNWOUND' ? 'green' : p.status === 'SWAPPED' ? 'accent' : p.status === 'TRIMMED' ? 'amber' : 'muted'}>{p.status === 'UNWOUND' ? 'Unwound early' : p.status === 'SWAPPED' ? 'Swapped for better' : p.status === 'TRIMMED' ? 'Trimmed to margin cap' : 'Expired'}</Pill><div className="t-muted mt-0.5">{p.exit_reason}</div></td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </Panel>
  );
}

function K({ label, v, sub, i = 0 }) {
  return (
    <div className="rounded-xl p-3 mp-up stokr-card-lift" style={{ animationDelay: `${i * 55}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="text-[10px] font-bold uppercase tracking-wider t-muted">{label}</div>
      <div className="text-lg font-extrabold num mt-0.5">{v}</div>
      <div className="text-[11px] t-muted">{sub}</div>
    </div>
  );
}
