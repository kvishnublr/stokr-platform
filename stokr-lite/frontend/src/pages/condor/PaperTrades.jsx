import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import CalendarHeatmap from '../../components/condor/CalendarHeatmap';
import EquityCurve from '../../components/condor/EquityCurve';
import TradeCard from '../../components/condor/TradeCard';
import TradeDrawer from '../../components/condor/TradeDrawer';
import { statusOf } from '../../components/condor/decision';
import { Empty, Money, Panel, Pill, Stat } from '../../components/ui';
import { daysAgo, inr, todayIst } from '../../lib/format';

// Every paper trade and every expiry day the condor sat out, with drill-down.
export default function PaperTrades() {
  const [picked, setPicked] = useState(null);
  const from = daysAgo(365), to = todayIst();
  const trades = useQuery({ queryKey: ['condor-trades', from, to], queryFn: () => client.get('/condor/trades', { params: { from, to } }).then((r) => r.data) });
  const decisions = useQuery({ queryKey: ['condor-decisions', from, to], queryFn: () => client.get('/condor/decisions', { params: { from, to } }).then((r) => r.data) });
  const T = trades.data || [];
  const D = decisions.data || [];
  const skipped = D.filter((d) => d.status !== 'TRADED');
  const net = T.reduce((s, t) => s + Number(t.netPnl), 0);
  const wins = T.filter((t) => t.netPnl > 0);
  const losses = T.filter((t) => t.netPnl <= 0);
  const avg = (a) => (a.length ? a.reduce((s, t) => s + Number(t.netPnl), 0) / a.length : null);
  return (
    <div className="space-y-5">
      <div>
        <div className="label">Live prices · simulated fills · no broker orders</div>
        <h1 className="text-3xl font-extrabold t-text mt-1">Paper Trades</h1>
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-5 gap-4">
        <Stat label="Net P&L" value={<Money v={net} />} sub={`${T.length} trades`} />
        <Stat label="Win rate" value={T.length ? `${Math.round((wins.length / T.length) * 100)}%` : '—'} sub={`${wins.length} won · ${losses.length} lost`} />
        <Stat label="Avg win" value={avg(wins) == null ? '—' : inr(avg(wins))} tone="green" />
        <Stat label="Avg loss" value={avg(losses) == null ? '—' : inr(avg(losses))} tone="red" />
        <Stat label="Expiry days sat out" value={skipped.length} sub="not a quiet range day, or rules said no" />
      </div>
      <div className="grid lg:grid-cols-2 gap-5">
        <Panel title="Cumulative P&L">{T.length ? <EquityCurve trades={T} /> : <Empty>No closed paper trades yet.</Empty>}</Panel>
        <Panel title="Calendar" right={<span className="text-xs t-muted">green profit · red loss · dashed sat out</span>}>
          <CalendarHeatmap trades={T} skipped={skipped} onPick={setPicked} />
        </Panel>
      </div>
      <Panel title="Trades" right={<span className="text-xs t-muted">click a trade for the full picture</span>}>
        {T.length === 0 ? <Empty>The first paper trade comes on a quiet NIFTY expiry day (entry 09:50–10:45).</Empty> : (
          <div className="grid sm:grid-cols-2 xl:grid-cols-3 gap-3">{T.map((t) => <TradeCard key={t.id} t={t} onClick={() => setPicked(t)} />)}</div>
        )}
      </Panel>
      <Panel title="Expiry days without a trade">
        {skipped.length === 0 ? <Empty>None recorded yet.</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-sm">
              <thead><tr><th>Day</th><th>Outcome</th><th>Day type</th><th>Reason</th></tr></thead>
              <tbody>{skipped.map((d) => {
                const st = statusOf(d.status);
                return <tr key={d.day}><td className="whitespace-nowrap">{d.day}</td><td><Pill tone={st.tone}>{st.label}</Pill></td><td>{d.dayType || '—'}</td><td>{d.reason}</td></tr>;
              })}</tbody>
            </table>
          </div>
        )}
      </Panel>
      {picked && <TradeDrawer trade={picked} onClose={() => setPicked(null)} />}
    </div>
  );
}
