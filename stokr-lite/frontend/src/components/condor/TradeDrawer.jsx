import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import NiftyChart from './NiftyChart';
import PayoffChart from './PayoffChart';
import { exitLabel } from './TradeCard';
import { Money, Pill } from '../ui';
import { inr, num } from '../../lib/format';

// Full detail of one trade: NIFTY that day with strikes and stops, legs, payoff, numbers and why it traded.
export default function TradeDrawer({ trade, onClose }) {
  const paper = trade && !trade.backtest;
  const detail = useQuery({
    queryKey: ['condor-trade', trade?.id],
    queryFn: () => client.get(`/condor/trades/${trade.id}`).then((r) => r.data),
    enabled: !!paper,
  });
  const day = trade ? String(trade.entryTime).slice(0, 10) : null;
  const btBars = useQuery({
    queryKey: ['condor-bars', day],
    queryFn: () => client.get('/condor/bars', { params: { day } }).then((r) => r.data),
    enabled: !!trade && !paper,
  });
  if (!trade) return null;
  const t = paper && detail.data ? { ...trade, ...detail.data } : trade;
  const bars = paper ? detail.data?.bars : btBars.data;
  const legs = (t.legs || []).map((l) => ({ ...l, strike: Number(l.strike), qty: Number(l.qty), entry: Number(l.entry) }));
  const m = t.meta || {};
  const shortCall = legs.find((l) => l.side === 'SELL' && l.type === 'CE')?.strike;
  const shortPut = legs.find((l) => l.side === 'SELL' && l.type === 'PE')?.strike;
  const [label, tone] = exitLabel(t.exitReason);
  const credit = legs.reduce((s, l) => s + (l.side === 'SELL' ? 1 : -1) * l.entry, 0);
  const closeCost = legs.every((l) => l.exit != null) ? legs.reduce((s, l) => s + (l.side === 'SELL' ? 1 : -1) * Number(l.exit), 0) : null;
  return (
    <>
      <div className="drawer-backdrop" onClick={onClose} />
      <aside className="drawer p-5 md:p-7">
        <div className="flex items-start justify-between gap-3">
          <div>
            <div className="label">{t.backtest ? 'Backtest trade' : 'Paper trade'} · {t.underlying}</div>
            <h2 className="text-2xl font-extrabold t-text mt-1">{day}</h2>
            <div className="flex flex-wrap items-center gap-2 mt-2"><Pill tone={tone}>{label}</Pill><span className="text-sm t-muted num">{String(t.entryTime).slice(11, 16)} → {String(t.exitTime).slice(11, 16)}</span></div>
          </div>
          <div className="text-right">
            <Money v={t.netPnl} className="text-3xl" />
            <div className="mt-2"><button className="btn" onClick={onClose}>Close ✕</button></div>
          </div>
        </div>

        <section className="panel panel-pad mt-5">
          <div className="label mb-2">NIFTY that day</div>
          <NiftyChart bars={bars || []} orHigh={m.orHigh} orLow={m.orLow} shortCall={shortCall} shortPut={shortPut}
            stopAbove={t.rules?.stopAbove} stopBelow={t.rules?.stopBelow}
            entry={String(t.entryTime).slice(11, 16)} exit={String(t.exitTime).slice(11, 16)} />
        </section>

        <div className="grid md:grid-cols-2 gap-4 mt-4">
          <section className="panel panel-pad">
            <div className="label mb-2">Legs</div>
            <table className="table-crystal text-sm">
              <thead><tr><th>Leg</th><th className="text-right">Qty</th><th className="text-right">Entry</th><th className="text-right">Exit</th></tr></thead>
              <tbody>{legs.map((l) => (
                <tr key={`${l.side}${l.strike}${l.type}`}><td><span className={l.side === 'SELL' ? 't-red font-bold' : 't-green font-bold'}>{l.side}</span> {l.strike} {l.type}</td>
                  <td className="text-right">{l.qty}</td><td className="text-right">{num(l.entry)}</td><td className="text-right">{l.exit == null ? '—' : num(l.exit)}</td></tr>
              ))}</tbody>
            </table>
            <div className="grid grid-cols-2 gap-y-1 text-sm mt-3 num">
              <span className="t-muted">Credit collected</span><span className="text-right t-text">₹{num(credit)} per unit</span>
              {closeCost != null && <><span className="t-muted">Cost to close</span><span className="text-right t-text">₹{num(closeCost)} per unit</span></>}
              {t.charges != null && <><span className="t-muted">Charges</span><span className="text-right t-text">{inr(t.charges)}</span></>}
              <span className="t-muted">Planned max risk</span><span className="text-right t-text">{inr(t.plannedRisk)}</span>
              <span className="t-muted">Worst / best while open</span><span className="text-right"><span className="t-red">{inr(t.worstPnl)}</span> / <span className="t-green">{inr(t.bestPnl)}</span></span>
            </div>
          </section>
          <section className="panel panel-pad">
            <div className="label mb-2">Payoff at expiry</div>
            <PayoffChart legs={legs} spot={m.close} height={240} />
          </section>
        </div>

        <section className="panel panel-pad mt-4">
          <div className="label mb-2">Why it traded</div>
          <div className="text-sm t-2">{t.reason}</div>
          <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mt-3 text-sm num">
            {[['Opening gap', m.gapPct != null ? `${m.gapPct}%` : '—'], ['Range vs ATR', m.orToAtr != null ? `${m.orToAtr}x` : '—'],
              ['VIX change', m.vixRisePct != null ? `${m.vixRisePct}%` : '—'], ['VWAP slope', m.vwapSlopePct != null ? `${m.vwapSlopePct}%` : '—'],
              ['Opening range', m.orLow ? `${Math.round(m.orLow)}–${Math.round(m.orHigh)}` : '—'], ['NIFTY at entry', m.close ? Math.round(m.close) : '—'],
              ['Straddle', m.straddle ?? '—'], ['Lots', m.lots ?? '—']].map(([k, v]) => (
              <div key={k} className="panel-2 p-3"><div className="label">{k}</div><div className="t-text font-semibold mt-0.5">{v}</div></div>
            ))}
          </div>
          {t.backtest && <div className="text-xs t-muted mt-3">Backtest prices are model estimates corrected to NSE closes; paper trades use live quotes.</div>}
        </section>
      </aside>
    </>
  );
}
