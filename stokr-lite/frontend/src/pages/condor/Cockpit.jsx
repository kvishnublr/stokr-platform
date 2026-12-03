import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import client from '../../api/client';
import DecisionPanel from '../../components/condor/DecisionPanel';
import NiftyChart from '../../components/condor/NiftyChart';
import PositionCard from '../../components/condor/PositionCard';
import { Empty, Money, Panel, Pill, Progress, Stat } from '../../components/ui';
import { inr, when } from '../../lib/format';

const pctOf = (v) => (v == null ? '—' : `${Math.round(Number(v))}%`);

function daysUntil(date) {
  const d = new Date(`${date}T15:30:00+05:30`).getTime() - Date.now();
  return Math.max(0, Math.ceil(d / 86400000));
}

// The condor's live cockpit: status, today's decision, NIFTY, open position, month and paper vs backtest.
export default function Cockpit() {
  const live = useQuery({
    queryKey: ['condor-live'],
    queryFn: () => client.get('/condor/live').then((r) => r.data),
    refetchInterval: (q) => (q.state.data?.market?.open ? 15000 : 60000),
  });
  const stats = useQuery({ queryKey: ['condor-stats'], queryFn: () => client.get('/condor/stats').then((r) => r.data), refetchInterval: 300000 });
  if (live.isLoading) return <div className="t-muted">Loading cockpit…</div>;
  if (live.isError) return <Panel><div className="t-red">Could not load the cockpit: {String(live.error?.message)}</div></Panel>;
  const L = live.data;
  const engine = L.engine || {};
  const bars = L.nifty?.bars || [];
  const spot = bars.length ? bars[bars.length - 1].c : null;
  const open = bars.length ? bars[0].o : null;
  const chg = spot && open ? ((spot / open - 1) * 100).toFixed(2) : null;
  const d = L.decision || {};
  const f = d.features || {};
  const pos = (L.positions || [])[0];
  const pShortCall = pos?.legs?.find((l) => l.side === 'SELL' && l.type === 'CE')?.strike;
  const pShortPut = pos?.legs?.find((l) => l.side === 'SELL' && l.type === 'PE')?.strike;
  const cand = d.candidate;
  const month = L.month || {};
  const paper = stats.data?.paper || {};
  const bt = stats.data?.backtest?.metrics;
  const expiryIn = L.nextExpiry ? daysUntil(L.nextExpiry.date) : null;
  const vix = L.vix || {};
  const vixChg = vix.now && vix.prevClose ? ((vix.now / vix.prevClose - 1) * 100).toFixed(1) : null;
  const engineTone = engine.state === 'RUNNING' ? 'green' : engine.state === 'ERROR' ? 'red' : engine.state === 'ENTRIES_BLOCKED' ? 'amber' : 'muted';

  return (
    <div className="space-y-5">
      {/* header */}
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <div className="label">NIFTY range-day expiry condor</div>
          <h1 className="text-3xl font-extrabold t-text mt-1">Condor Cockpit</h1>
        </div>
        <div className="flex flex-wrap gap-2">
          <Pill tone="accent">PAPER</Pill>
          <Pill tone={L.market?.open ? 'green' : 'muted'} live={L.market?.open}>{L.market?.open ? 'Market open' : L.market?.tradingDay ? 'Market closed' : 'Holiday / weekend'}</Pill>
          <Pill tone={engineTone} live={engine.state === 'RUNNING'}>Engine {engine.state || '—'}{engine.lastStepAt ? ` · ${String(engine.lastStepAt).slice(11, 16)}` : ''}</Pill>
          <Pill tone={L.zerodhaConnected ? 'green' : 'red'}>{L.zerodhaConnected ? 'Zerodha connected' : 'Zerodha offline'}</Pill>
          {L.killSwitch && <Pill tone="red">KILL SWITCH ON</Pill>}
        </div>
      </div>
      {engine.problem && <div className="panel panel-pad t-amber text-sm">⚠️ {engine.problem}</div>}

      {/* key numbers */}
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
        <Stat label="Next expiry" value={L.nextExpiry ? new Date(`${L.nextExpiry.date}T00:00:00`).toLocaleDateString('en-IN', { weekday: 'short', day: 'numeric', month: 'short' }) : '—'}
          sub={expiryIn === 0 ? 'Today: the condor can trade' : `in ${expiryIn} day${expiryIn === 1 ? '' : 's'}`} tone={expiryIn === 0 ? 'green' : undefined} />
        <Stat label="This month (trading)" value={<Money v={month.tradingPnl || 0} />} sub={`+ ${inr(month.collateralYield)} collateral yield = ${inr(month.total)}`} />
        <Stat label="Paper trades" value={paper.trades ?? 0} sub={paper.trades ? `${pctOf(paper.winRatePct)} won · net ${inr(paper.netPnl)}` : 'First trade on the next quiet expiry day'} />
        <Stat label="NIFTY" value={spot ? spot.toFixed(1) : '—'} sub={chg != null ? `${chg > 0 ? '+' : ''}${chg}% today · VIX ${vix.now ? Number(vix.now).toFixed(2) : '—'}${vixChg ? ` (${vixChg > 0 ? '+' : ''}${vixChg}%)` : ''}` : `VIX ${vix.now ?? '—'}`}
          tone={chg > 0 ? 'green' : chg < 0 ? 'red' : undefined} />
      </div>

      <div className="grid lg:grid-cols-3 gap-5">
        <div className="lg:col-span-2 space-y-5 min-w-0">
          <Panel title={`NIFTY · ${L.nifty?.day || ''}`} right={<span className="text-xs t-muted">1-minute · opening range shaded{pos || cand ? ' · strikes in red, stops dashed' : ''}</span>}>
            <NiftyChart bars={bars} orHigh={f.orHigh} orLow={f.orLow}
              shortCall={pShortCall ?? cand?.shortCall} shortPut={pShortPut ?? cand?.shortPut}
              stopAbove={pos?.rules?.stopAbove ?? cand?.stopAbove} stopBelow={pos?.rules?.stopBelow ?? cand?.stopBelow}
              entry={pos ? String(pos.entryTime).slice(11, 16) : undefined} height={320} />
          </Panel>
          {pos ? <PositionCard p={pos} spot={spot} /> : (
            <Panel title="Position">
              <Empty>
                No open condor. {expiryIn === 0 ? 'It enters between 09:50 and 10:45 only if today is a quiet range day.' : `The next chance is on expiry day (${L.nextExpiry?.date}).`}
              </Empty>
            </Panel>
          )}
          <Panel title="Recent engine events" right={<Link to="/paper" className="text-xs t-accent font-bold">All paper trades →</Link>}>
            {(engine.recentEvents || []).length === 0 ? <Empty>Nothing yet today. Entries, exits, skipped setups and refusals appear here.</Empty> : (
              <ul className="space-y-2 text-sm">
                {engine.recentEvents.slice(0, 12).map((e, i) => (
                  <li key={i} className="flex gap-3"><span className="t-muted num w-12 shrink-0">{String(e.at).slice(11, 16)}</span>
                    <Pill tone={e.type === 'OPEN' ? 'green' : e.type === 'CLOSE' ? 'accent' : e.type === 'REJECTED' || e.type === 'ERROR' ? 'red' : 'muted'}>{e.type}</Pill>
                    <span className="t-2 min-w-0">{e.message}</span></li>
                ))}
              </ul>
            )}
          </Panel>
        </div>

        <div className="space-y-5 min-w-0 order-first lg:order-none">
          <DecisionPanel decision={d} nextExpiry={L.nextExpiry} />
          <Panel title={`Month · ${month.month || ''}`}>
            <div className="grid grid-cols-3 gap-2 text-center">
              <div><div className="label">Trading</div><Money v={month.tradingPnl || 0} /></div>
              <div><div className="label">Yield</div><span className="num font-bold t-green">{inr(month.collateralYield)}</span></div>
              <div><div className="label">Total</div><Money v={month.total || 0} /></div>
            </div>
            <div className="mt-4">
              <div className="flex justify-between text-xs mb-1"><span className="t-muted">Monthly loss limit used</span><span className="num t-text">{month.limitUsedPct ?? 0}% of {inr(month.monthlyLossLimit)}</span></div>
              <Progress value={month.limitUsedPct || 0} max={100} tone={(month.limitUsedPct || 0) >= 75 ? 'red' : (month.limitUsedPct || 0) >= 40 ? 'amber' : 'green'} />
            </div>
            <div className="text-xs t-muted mt-3">Risk per trade {inr((L.risk?.capital || 0) * (L.risk?.riskPerTradePct || 0))} · capital {inr(L.risk?.capital)} · <Link to="/strategies" className="t-accent">settings</Link></div>
          </Panel>
          <Panel title="Paper vs backtest">
            {bt ? (
              <table className="table-crystal text-sm">
                <thead><tr><th></th><th className="text-right">Paper</th><th className="text-right">Backtest</th></tr></thead>
                <tbody>
                  <tr><td>Trades</td><td className="text-right">{paper.trades ?? 0}</td><td className="text-right">{bt.trades}</td></tr>
                  <tr><td>Win rate</td><td className="text-right">{pctOf(paper.winRatePct)}</td><td className="text-right">{pctOf(bt.winRatePct)}</td></tr>
                  <tr><td>Avg win</td><td className="text-right">{inr(paper.avgWin)}</td><td className="text-right">{inr(bt.avgWin)}</td></tr>
                  <tr><td>Avg loss</td><td className="text-right">{inr(paper.avgLoss)}</td><td className="text-right">{inr(Math.abs(bt.avgLoss || 0))}</td></tr>
                  <tr><td>Net</td><td className="text-right"><Money v={paper.netPnl || 0} /></td><td className="text-right"><Money v={bt.netPnl} /></td></tr>
                </tbody>
              </table>
            ) : <Empty>Run a 1-year condor backtest to compare.</Empty>}
            <div className="text-xs t-muted mt-2">Go live only once ~15–20 paper trades track the backtest within ~30%.{stats.data?.backtest ? ` Backtest ${stats.data.backtest.from} → ${stats.data.backtest.to}.` : ''}</div>
          </Panel>
        </div>
      </div>
      <div className="text-xs t-muted">Updated {when(L.market?.now)} IST · refreshes every {L.market?.open ? '15 s' : 'minute'}</div>
    </div>
  );
}
