import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import PageHeader from './PageHeader';
import { inr, pnlClass, when, todayIst, daysAgo } from '../../lib/format';

const STATE_STYLE = {
  RUNNING: 'bg-emerald-50 text-emerald-700 border-emerald-200',
  ENTRIES_BLOCKED: 'bg-amber-50 text-amber-800 border-amber-200',
  ERROR: 'bg-rose-50 text-rose-700 border-rose-200',
  NOT_STARTED: 'bg-slate-50 text-slate-600 border-slate-200',
};

function Stat({ label, value, className = '' }) {
  return (
    <div className="card-crystal p-4">
      <div className="text-xs font-semibold uppercase tracking-wide text-slate-500">{label}</div>
      <div className={`text-2xl font-bold mt-1 ${className}`}>{value}</div>
    </div>
  );
}

export default function Overview() {
  const status = useQuery({ queryKey: ['core-status'], queryFn: () => client.get('/core/status').then((r) => r.data), refetchInterval: 30000 });
  const positions = useQuery({ queryKey: ['core-positions'], queryFn: () => client.get('/core/positions').then((r) => r.data), refetchInterval: 30000 });
  const week = useQuery({
    queryKey: ['core-trades-week'],
    queryFn: () => client.get('/core/trades', { params: { from: daysAgo(6), to: todayIst(), coreOnly: true } }).then((r) => r.data),
    refetchInterval: 60000,
  });

  const s = status.data || {};
  const open = positions.data || [];
  const today = todayIst();
  const closed = week.data || [];
  const todayPnl = closed.filter((t) => String(t.exited_at).startsWith(today)).reduce((a, t) => a + Number(t.pnl || 0), 0)
    + open.reduce((a, p) => a + Number(p.pnl || 0), 0);
  const weekPnl = closed.reduce((a, t) => a + Number(t.pnl || 0), 0) + open.reduce((a, p) => a + Number(p.pnl || 0), 0);
  const unmanaged = s.unmanagedOpenPositions || [];

  return (
    <div>
      <PageHeader title="Overview" subtitle="Live strategies run in PAPER mode: real prices, simulated fills, no broker orders." />

      <div className={`border rounded-xl px-4 py-3 mb-5 text-sm ${STATE_STYLE[s.state] || STATE_STYLE.NOT_STARTED}`}>
        <span className="font-bold">{s.state || 'NOT_STARTED'}</span>
        {s.lastStepAt && <span> · last step {when(s.lastStepAt)}</span>}
        {s.problem && <span> · {s.problem}</span>}
        {!s.lastStepAt && <span> · runs every minute from 09:16 to 15:30 on trading days</span>}
      </div>

      {unmanaged.length > 0 && (
        <div className="border border-rose-200 bg-rose-50 text-rose-800 rounded-xl px-4 py-3 mb-5 text-sm">
          <div className="font-bold mb-1">{unmanaged.length} open position(s) from the old system are not managed by v10</div>
          <div>Close them from the broker or let them expire before relying on v10. No stop or exit runs on these.</div>
          <ul className="mt-2 list-disc ml-5">
            {unmanaged.slice(0, 10).map((u) => (
              <li key={`${u.strategy_type}-${u.id}`}>{u.strategy_type} · {u.instrument} · {u.broker} · since {when(u.entered_at)}</li>
            ))}
          </ul>
        </div>
      )}

      <div className="grid grid-cols-2 md:grid-cols-4 gap-4 mb-6">
        <Stat label="Today (net)" value={inr(todayPnl)} className={pnlClass(todayPnl)} />
        <Stat label="Last 7 days (net)" value={inr(weekPnl)} className={pnlClass(weekPnl)} />
        <Stat label="Open positions" value={open.length} />
        <Stat label="Strategies running" value={(s.strategies || []).length || '0'} />
      </div>

      {s.month && (
        <div className="card-crystal p-5 mb-6">
          <h2 className="font-bold text-slate-800">This month ({s.month.month})</h2>
          <div className="grid grid-cols-2 md:grid-cols-4 gap-4 mt-3">
            <div><div className="text-xs font-semibold uppercase text-slate-500">Trading P&L</div><div className={`text-xl font-bold ${pnlClass(s.month.tradingPnl)}`}>{inr(s.month.tradingPnl)}</div></div>
            <div><div className="text-xs font-semibold uppercase text-slate-500">Collateral yield ({s.month.collateralYieldPctPerYear}%/yr)</div><div className="text-xl font-bold text-emerald-700">{inr(s.month.collateralYield)}</div></div>
            <div><div className="text-xs font-semibold uppercase text-slate-500">Total</div><div className={`text-xl font-bold ${pnlClass(s.month.total)}`}>{inr(s.month.total)}</div></div>
            <div><div className="text-xs font-semibold uppercase text-slate-500">Monthly loss limit used</div><div className={`text-xl font-bold ${s.month.limitUsedPct >= 75 ? 'text-rose-700' : 'text-slate-800'}`}>{s.month.limitUsedPct}% of {inr(s.month.monthlyLossLimit)}</div></div>
          </div>
          <p className="text-xs text-slate-500 mt-2">Collateral yield assumes the capital ({inr(s.month.capital)}) sits pledged in a liquid ETF; it is an estimate, not a broker figure. At the monthly loss limit, open trades close and entries stop until next month.</p>
        </div>
      )}

      <div className="card-crystal p-5 mb-6">
        <h2 className="font-bold text-slate-800 mb-3">Open positions</h2>
        {open.length === 0 ? (
          <p className="text-sm text-slate-500">No open positions.</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal w-full text-sm">
              <thead><tr><th>Strategy</th><th>Instrument</th><th>Legs</th><th>Since</th><th className="text-right">P&amp;L (after charges)</th><th>Exits</th></tr></thead>
              <tbody>
                {open.map((p) => (
                  <tr key={p.id}>
                    <td className="font-semibold">{p.strategy}</td>
                    <td>{p.instrument}</td>
                    <td className="text-xs">{(p.legs || []).map((l) => <div key={l}>{l}</div>)}</td>
                    <td>{when(p.entryTime)}</td>
                    <td className={`text-right font-bold ${pnlClass(p.pnl)}`}>{inr(p.pnl)}{p.estimatedMark && <span title="Marked on a model price (no live quote)" className="ml-1 text-amber-600">*</span>}</td>
                    <td className="text-xs text-slate-600">
                      {p.rules?.priceStopBelow != null && <div>stop below {Math.round(p.rules.priceStopBelow)}</div>}
                      {p.rules?.priceStopAbove != null && <div>stop above {Math.round(p.rules.priceStopAbove)}</div>}
                      {p.rules?.maxLoss != null && <div>max loss {inr(p.rules.maxLoss)}</div>}
                      {p.rules?.target != null && <div>target {inr(p.rules.target)}</div>}
                      {p.rules?.timeExit && <div>out by {String(p.rules.timeExit).slice(0, 5)}</div>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <div className="card-crystal p-5">
        <h2 className="font-bold text-slate-800 mb-3">Recent engine events</h2>
        {(s.recentEvents || []).length === 0 ? (
          <p className="text-sm text-slate-500">Nothing yet today. Entries, exits, skipped setups and rejections appear here.</p>
        ) : (
          <div className="max-h-96 overflow-y-auto">
            <table className="table-crystal w-full text-sm">
              <thead><tr><th>Time</th><th>Type</th><th>Strategy</th><th>Detail</th></tr></thead>
              <tbody>
                {s.recentEvents.map((e, i) => (
                  <tr key={i}>
                    <td className="whitespace-nowrap">{when(e.at)}</td>
                    <td><span className={`badge-crystal ${e.type === 'ERROR' || e.type === 'REJECTED' ? 'text-rose-600' : e.type === 'CLOSE' ? 'text-indigo-600' : 'text-slate-600'}`}>{e.type}</span></td>
                    <td>{e.strategy}</td>
                    <td>{e.message}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
}
