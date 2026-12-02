import PayoffChart from './PayoffChart';
import PnlGauge from './PnlGauge';
import { Money, Pill } from '../ui';
import { inr, num } from '../../lib/format';

// The open condor: live P&L between stop and target, legs, payoff with NIFTY marked.
export default function PositionCard({ p, spot }) {
  const legs = (p.legs || []).map((l) => ({ ...l, strike: Number(l.strike) }));
  const shortCall = legs.find((l) => l.side === 'SELL' && l.type === 'CE')?.strike;
  const shortPut = legs.find((l) => l.side === 'SELL' && l.type === 'PE')?.strike;
  const room = (x) => (x != null && spot ? Math.round(Math.abs(x - spot)) : null);
  return (
    <section className="panel panel-pad">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <h3 className="font-bold t-text text-[15px]">Open condor · {p.underlying}</h3>
          <Pill tone="green" live>LIVE PAPER</Pill>
          {p.estimatedMark && <Pill tone="amber">estimated mark</Pill>}
        </div>
        <div className="text-right">
          <div className="label">P&amp;L now</div>
          <Money v={p.pnl} className="text-2xl" />
        </div>
      </div>
      <div className="mt-4"><PnlGauge pnl={p.pnl} maxLoss={p.rules?.maxLoss} target={p.rules?.target} /></div>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mt-4 text-sm">
        <div className="panel-2 p-3"><div className="label">Opened</div><div className="t-text num">{String(p.entryTime).slice(11, 16)}</div></div>
        <div className="panel-2 p-3"><div className="label">Time exit</div><div className="t-text num">{p.rules?.timeExit?.slice(0, 5) || '—'}</div></div>
        <div className="panel-2 p-3"><div className="label">Room to call</div><div className="t-text num">{room(shortCall) ?? '—'} pts</div></div>
        <div className="panel-2 p-3"><div className="label">Room to put</div><div className="t-text num">{room(shortPut) ?? '—'} pts</div></div>
      </div>
      <div className="overflow-x-auto mt-4">
        <table className="table-crystal text-sm">
          <thead><tr><th>Leg</th><th className="text-right">Qty</th><th className="text-right">Entry</th><th className="text-right">Now</th><th className="text-right">P&amp;L</th></tr></thead>
          <tbody>
            {legs.map((l) => (
              <tr key={`${l.side}${l.strike}${l.type}`}>
                <td><span className={l.side === 'SELL' ? 't-red font-bold' : 't-green font-bold'}>{l.side}</span> {l.strike} {l.type}</td>
                <td className="text-right">{l.qty}</td>
                <td className="text-right">{num(l.entry)}</td>
                <td className="text-right">{l.now == null ? '—' : num(l.now)}</td>
                <td className="text-right">{l.pnl == null ? '—' : <Money v={l.pnl} />}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="mt-4">
        <div className="label mb-1">Payoff at expiry</div>
        <PayoffChart legs={legs} spot={spot} />
      </div>
      <div className="text-xs t-muted mt-2">Worst so far {inr(p.worstPnl)} · best {inr(p.bestPnl)} · planned max risk {inr(p.plannedRisk)}</div>
    </section>
  );
}
