import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Area, AreaChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import client from '../../api/client';
import { Empty, Money, Panel, Pill, Stat } from '../../components/ui';
import { errorText, inr, isAdmin, num } from '../../lib/format';

const pct = (v, d = 1) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${Number(v).toFixed(d)}%`);

function Curve({ points, height = 240 }) {
  if (!points?.length) return <Empty>No equity history yet.</Empty>;
  return (
    <div style={{ height }}>
      <ResponsiveContainer>
        <AreaChart data={points} margin={{ top: 10, right: 10, left: 4, bottom: 0 }}>
          <defs><linearGradient id="sw" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor="var(--accent)" stopOpacity={0.4} /><stop offset="100%" stopColor="var(--accent)" stopOpacity={0.02} /></linearGradient></defs>
          <CartesianGrid stroke="var(--grid)" vertical={false} />
          <XAxis dataKey="d" interval={Math.max(0, Math.floor(points.length / 8))} />
          <YAxis width={80} domain={['auto', 'auto']} tickFormatter={(v) => inr(v)} />
          <Tooltip formatter={(v) => [inr(v), 'Equity']} />
          <Area dataKey="e" stroke="var(--accent)" strokeWidth={2} fill="url(#sw)" isAnimationActive={false} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}

function TradesTable({ trades, limit = 50 }) {
  const [page, setPage] = useState(0);
  if (!trades?.length) return <Empty>No closed trades yet.</Empty>;
  const shown = trades.slice(page * limit, page * limit + limit);
  return (
    <>
      <div className="overflow-x-auto">
        <table className="table-crystal text-xs">
          <thead><tr><th>Stock</th><th>Bought</th><th className="text-right">Price</th><th>Sold</th><th className="text-right">Price</th>
            <th className="text-right">Qty</th><th>Exit</th><th className="text-right">Days</th><th className="text-right">R</th><th className="text-right">Net</th></tr></thead>
          <tbody>{shown.map((t, i) => (
            <tr key={`${page}-${i}`}>
              <td className="font-bold">{t.symbol}</td><td className="whitespace-nowrap">{t.entryDate}</td><td className="text-right">{num(t.entry)}</td>
              <td className="whitespace-nowrap">{t.exitDate}</td><td className="text-right">{num(t.exit)}</td><td className="text-right">{t.qty}</td>
              <td>{t.exitReason}</td><td className="text-right">{t.days}</td><td className="text-right">{num(t.rMultiple)}</td>
              <td className="text-right"><Money v={t.netPnl} /></td>
            </tr>))}</tbody>
        </table>
      </div>
      {trades.length > limit && (
        <div className="flex gap-2 justify-end items-center mt-3 text-sm">
          <button className="btn" disabled={page === 0} onClick={() => setPage(page - 1)}>Prev</button>
          <span className="t-muted">{page + 1} / {Math.ceil(trades.length / limit)}</span>
          <button className="btn" disabled={(page + 1) * limit >= trades.length} onClick={() => setPage(page + 1)}>Next</button>
        </div>
      )}
    </>
  );
}

function Paper({ s }) {
  const p = s.paper;
  if (!p) return <Panel><Empty>The paper book starts after the first close once 10 years of data are loaded (runs every trading day at 16:05).</Empty></Panel>;
  const st = p.stats || {};
  const curve = (p.equityCurve || []).map((e) => ({ d: e.day, e: Math.round(e.equity) }));
  return (
    <div className="space-y-5">
      <div className="grid grid-cols-2 lg:grid-cols-5 gap-4">
        <Stat label="Equity" value={inr(p.equity)} sub={`started ${inr(p.startCapital)} · cash ${inr(p.cash)}`} />
        <Stat label="Return" value={pct((p.equity / p.startCapital - 1) * 100)} tone={p.equity >= p.startCapital ? 'green' : 'red'} sub={`as of ${p.lastDay}`} />
        <Stat label="Open positions" value={p.positions.length} sub={`${p.orders.length} buy-stops for the next session`} />
        <Stat label="Closed trades" value={st.trades ?? 0} sub={st.trades ? `${st.winRatePct}% won · PF ${st.profitFactor ?? '—'}` : 'none yet'} />
        <Stat label="Avg win / loss" value={st.trades ? `${num(st.avgWinR)}R / ${num(st.avgLossR)}R` : '—'} sub="R = the amount risked per trade" />
      </div>
      <Panel title="Open positions" right={<span className="text-xs t-muted">stops trail up after every close</span>}>
        {p.positions.length === 0 ? <Empty>No open positions.</Empty> : (
          <div className="overflow-x-auto"><table className="table-crystal text-sm">
            <thead><tr><th>Stock</th><th>Since</th><th className="text-right">Entry</th><th className="text-right">Qty</th><th className="text-right">Last</th><th className="text-right">Stop</th><th className="text-right">Value</th><th className="text-right">Open P&amp;L</th><th className="text-right">R now</th></tr></thead>
            <tbody>{p.positions.map((x) => {
              const pnl = (x.lastClose - x.entry) * x.qty; const r = (x.lastClose - x.entry) / (x.entry - x.initialStop);
              return <tr key={x.symbol}><td className="font-bold">{x.symbol}</td><td>{x.entryDate}</td><td className="text-right">{num(x.entry)}</td><td className="text-right">{x.qty}</td>
                <td className="text-right">{num(x.lastClose)}</td><td className="text-right">{num(x.stop)}</td><td className="text-right">{inr(x.qty * x.lastClose)}</td>
                <td className="text-right"><Money v={pnl} /></td><td className="text-right">{num(r)}</td></tr>;
            })}</tbody></table></div>
        )}
      </Panel>
      <Panel title="Buy-stop orders for the next session" right={<span className="text-xs t-muted">filled only if the price trades above the trigger</span>}>
        {p.orders.length === 0 ? <Empty>No setups today.</Empty> : (
          <div className="overflow-x-auto"><table className="table-crystal text-sm">
            <thead><tr><th>Stock</th><th>Setup day</th><th className="text-right">Buy above</th><th className="text-right">Stop</th><th className="text-right">Risk</th><th className="text-right">1-yr momentum</th></tr></thead>
            <tbody>{[...p.orders].sort((a, b) => b.rank - a.rank).map((o) => (
              <tr key={o.symbol}><td className="font-bold">{o.symbol}</td><td>{o.setupDay}</td><td className="text-right">{num(o.entry)}</td><td className="text-right">{num(o.stop)}</td>
                <td className="text-right">{pct(((o.entry - o.stop) / o.entry) * 100)}</td><td className="text-right">{pct(o.rank * 100, 0)}</td></tr>))}</tbody></table></div>
        )}
      </Panel>
      <Panel title="Equity"><Curve points={curve} /></Panel>
      <Panel title="Closed trades"><TradesTable trades={p.closed} /></Panel>
    </div>
  );
}

function Check({ ok, children }) {
  return <li className="flex gap-2 text-sm"><span className={ok ? 't-green' : 't-red'}>{ok ? '✔' : '✖'}</span><span className="t-2">{children}</span></li>;
}

function Backtest() {
  const qc = useQueryClient();
  const latest = useQuery({ queryKey: ['swing-bt'], queryFn: () => client.get('/swing/backtest/latest').then((r) => r.data || null) });
  const run = useMutation({
    mutationFn: () => client.post('/swing/backtest', {}, { timeout: 900000 }).then((r) => r.data),
    onSuccess: (d) => qc.setQueryData(['swing-bt'], d),
  });
  const d = latest.data;
  const m = d?.main;
  const yearsUp = m?.yearly?.filter((y) => y.trades > 0 && y.returnPct > 0).length ?? 0;
  const yearsTraded = m?.yearly?.filter((y) => y.trades > 0).length ?? 0;
  const variantsOk = d?.variants?.every((v) => (v.profitFactor ?? 0) > 1);
  return (
    <div className="space-y-5">
      <Panel title="10-year backtest" right={<button className="btn btn-primary" disabled={run.isPending} onClick={() => run.mutate()}>{run.isPending ? 'Running…' : 'Run backtest'}</button>}>
        {run.isError && <div className="t-red text-sm mb-2">{errorText(run.error)}</div>}
        {!m ? <Empty>No backtest yet. Load the data first, then run it.</Empty> : (
          <>
            <div className="text-xs t-muted mb-3">{m.stocks} stocks · {m.from} → {m.to} · ₹{num(m.startCapital, 0)} start · NIFTY buy-and-hold {pct(d.niftyBuyHold?.cagrPct)}/yr over the same years</div>
            <div className="grid grid-cols-2 lg:grid-cols-6 gap-3">
              <Stat label="Per year" value={pct(m.cagrPct)} tone={m.cagrPct > 0 ? 'green' : 'red'} sub={`net ${inr(m.netPnl)}`} />
              <Stat label="Worst fall" value={pct(m.maxDrawdownPct)} tone="red" sub={m.maxDrawdownDay} />
              <Stat label="Trades" value={m.trades} sub={`${m.tradesPerYear}/yr · held ${m.avgHoldDays} days avg`} />
              <Stat label="Win rate" value={`${m.winRatePct}%`} sub={`longest losing run ${m.longestLosingStreak}`} />
              <Stat label="Avg win / loss" value={`${num(m.avgWinR)}R / ${num(m.avgLossR)}R`} sub={`expectancy ${num(m.expectancyR)}R per trade`} />
              <Stat label="Profit factor" value={num(m.profitFactor)} sub={m.top10PctTradesShareOfProfit != null ? `top 10% of trades = ${num(m.top10PctTradesShareOfProfit, 0)}% of profit` : ''} />
            </div>
          </>
        )}
      </Panel>
      {m && (
        <>
          <div className="grid lg:grid-cols-3 gap-5">
            <Panel title="Equity" className="lg:col-span-2"><Curve points={m.equity} height={260} /></Panel>
            <Panel title="Pass checklist">
              <ul className="space-y-2">
                <Check ok={(m.profitFactor ?? 0) >= 1.3}>Profit factor ≥ 1.3 ({num(m.profitFactor)})</Check>
                <Check ok={m.maxDrawdownPct >= -15}>Worst fall within 15% ({pct(m.maxDrawdownPct)})</Check>
                <Check ok={yearsTraded > 0 && yearsUp / yearsTraded >= 0.7}>Most years profitable ({yearsUp}/{yearsTraded})</Check>
                <Check ok={!!variantsOk}>Every rule variant still profitable</Check>
                <Check ok={m.cagrPct > 6.5}>Beats the liquid ETF (6.5%/yr)</Check>
              </ul>
              <div className="text-xs t-muted mt-3">{(d.caveats || []).map((c) => <p key={c} className="mt-1">• {c}</p>)}</div>
            </Panel>
          </div>
          <div className="grid lg:grid-cols-2 gap-5">
            <Panel title="Year by year">
              <table className="table-crystal text-sm"><thead><tr><th>Year</th><th className="text-right">Return</th><th className="text-right">Trades</th></tr></thead>
                <tbody>{m.yearly.map((y) => <tr key={y.year}><td>{y.year}</td><td className={`text-right font-bold ${y.returnPct >= 0 ? 't-green' : 't-red'}`}>{pct(y.returnPct)}</td><td className="text-right">{y.trades}</td></tr>)}</tbody></table>
            </Panel>
            <Panel title="Same strategy, slightly different rules">
              <table className="table-crystal text-sm"><thead><tr><th>Variant</th><th className="text-right">Per year</th><th className="text-right">Worst fall</th><th className="text-right">PF</th><th className="text-right">Trades</th></tr></thead>
                <tbody><tr className="font-bold"><td>Main rules</td><td className="text-right">{pct(m.cagrPct)}</td><td className="text-right">{pct(m.maxDrawdownPct)}</td><td className="text-right">{num(m.profitFactor)}</td><td className="text-right">{m.trades}</td></tr>
                  {(d.variants || []).map((v) => <tr key={v.name}><td>{v.name}</td><td className={`text-right ${v.cagrPct >= 0 ? 't-green' : 't-red'}`}>{pct(v.cagrPct)}</td><td className="text-right">{pct(v.maxDrawdownPct)}</td><td className="text-right">{num(v.profitFactor)}</td><td className="text-right">{v.trades}</td></tr>)}</tbody></table>
            </Panel>
          </div>
          <Panel title={`All backtest trades (${m.trades})`}><TradesTable trades={[...(m.trades_ || [])].reverse()} /></Panel>
        </>
      )}
    </div>
  );
}

function Rotation({ s }) {
  const bt = useQuery({ queryKey: ['swing-bt'], queryFn: () => client.get('/swing/backtest/latest').then((r) => r.data || null) });
  const r = s.rotation || {};
  const b = r.book;
  const rb = bt.data?.rotation;
  return (
    <div className="space-y-5">
      <Panel title="How it works">
        <p className="text-sm t-2">Buy NIFTYBEES with ₹3,00,000 at the close of the <b>5th-last trading day</b> of each month and sell at the close of the <b>3rd trading day</b> of the next month (SIP, salary and fund money arrives then). The rest of the time the money sits in the liquid ETF. Paper only.</p>
      </Panel>
      <div className="grid lg:grid-cols-2 gap-5">
        <Panel title="Next windows">
          <table className="table-crystal text-sm"><thead><tr><th>Buy at close</th><th>Sell at close</th></tr></thead>
            <tbody>{(r.upcoming || []).map((w) => <tr key={w.buy}><td>{w.buy}</td><td>{w.sell}</td></tr>)}</tbody></table>
        </Panel>
        <Panel title="Paper position">
          {b?.qty > 0 ? <div className="text-sm t-2">Holding <b>{b.qty}</b> NIFTYBEES bought {b.buyDate} at {num(b.buyPrice)}, selling at the close on {b.sellDate}.</div> : <Empty>Not holding: waiting for the next window.</Empty>}
        </Panel>
      </div>
      <Panel title="Paper results">
        {!b?.trades?.length ? <Empty>No completed windows yet.</Empty> : (
          <table className="table-crystal text-sm"><thead><tr><th>Bought</th><th>Sold</th><th className="text-right">Qty</th><th className="text-right">Net</th><th className="text-right">Liquid ETF would have made</th></tr></thead>
            <tbody>{[...b.trades].reverse().map((t) => <tr key={t.buyDate}><td>{t.buyDate} @ {num(t.buyPrice)}</td><td>{t.sellDate} @ {num(t.sellPrice)}</td><td className="text-right">{t.qty}</td><td className="text-right"><Money v={t.netPnl} /></td><td className="text-right">{inr(t.liquidAlternative)}</td></tr>)}</tbody></table>
        )}
      </Panel>
      <Panel title="Backtest (₹3,00,000 per window)">
        {!rb ? <Empty>Run the backtest on the Backtest tab.</Empty> : (
          <>
            <div className="text-sm t-2 mb-3">{rb.windows} windows · beat the liquid ETF in {rb.beatLiquid} · total net {inr(rb.totalNet)} · worst window {inr(rb.worstWindow)}</div>
            <table className="table-crystal text-sm"><thead><tr><th>Year</th><th className="text-right">Windows</th><th className="text-right">Net</th><th className="text-right">Liquid ETF instead</th><th className="text-right">Extra</th></tr></thead>
              <tbody>{rb.yearly.map((y) => <tr key={y.year}><td>{y.year}</td><td className="text-right">{y.windows}</td><td className="text-right"><Money v={y.net} /></td><td className="text-right">{inr(y.liquidAlternative)}</td><td className="text-right"><Money v={y.extraOverLiquid} /></td></tr>)}</tbody></table>
          </>
        )}
      </Panel>
    </div>
  );
}

export default function Swing() {
  const [tab, setTab] = useState('paper');
  const qc = useQueryClient();
  const st = useQuery({ queryKey: ['swing-status'], queryFn: () => client.get('/swing/status').then((r) => r.data), refetchInterval: 60000 });
  const load = useMutation({ mutationFn: () => client.post('/swing/data/load', null, { params: { years: 10 } }), onSuccess: () => qc.invalidateQueries({ queryKey: ['swing-status'] }) });
  const runPaper = useMutation({ mutationFn: () => client.post('/swing/paper/run', null, { timeout: 1800000 }), onSuccess: () => qc.invalidateQueries({ queryKey: ['swing-status'] }) });
  if (st.isLoading) return <div className="t-muted">Loading…</div>;
  if (st.isError) return <Panel><div className="t-red">{errorText(st.error)}</div></Panel>;
  const s = st.data;
  const dataSt = s.data || {};
  const tabBtn = (k, label) => <button key={k} onClick={() => setTab(k)} className={`btn ${tab === k ? 'btn-primary' : ''}`}>{label}</button>;
  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <div className="label">Stocks in an uptrend, bought on a dip · cash delivery · long only</div>
          <h1 className="text-3xl font-extrabold t-text mt-1">Triple Screen Swing</h1>
        </div>
        <div className="flex flex-wrap gap-2 items-center">
          <Pill tone="accent">PAPER</Pill>
          <Pill tone={dataSt.state === 'RUNNING' ? 'amber' : 'muted'} live={dataSt.state === 'RUNNING'}>
            Data {dataSt.state === 'RUNNING' ? `loading ${dataSt.done ?? 0}/${dataSt.total ?? '…'}` : `${dataSt.symbols ?? 0} symbols · ${dataSt.earliest ?? '—'} → ${dataSt.latest ?? '—'}`}
          </Pill>
          <Pill tone={s.lastRun?.state === 'ERROR' ? 'red' : 'muted'}>Last run {s.lastRun?.at ? String(s.lastRun.at).slice(0, 16).replace('T', ' ') : 'not yet'}</Pill>
          {isAdmin() && <button className="btn" disabled={load.isPending || dataSt.state === 'RUNNING'} onClick={() => load.mutate()}>Load 10y data</button>}
          {isAdmin() && <button className="btn" disabled={runPaper.isPending} onClick={() => runPaper.mutate()}>{runPaper.isPending ? 'Running…' : 'Run paper now'}</button>}
        </div>
      </div>
      {s.lastRun?.problem && <div className="panel panel-pad t-amber text-sm">⚠️ {s.lastRun.problem}</div>}
      <div className="flex gap-2">{tabBtn('paper', 'Paper')}{tabBtn('backtest', 'Backtest')}{tabBtn('rotation', 'Month-end rotation')}</div>
      {tab === 'paper' && <Paper s={s} />}
      {tab === 'backtest' && <Backtest />}
      {tab === 'rotation' && <Rotation s={s} />}
      <Panel title="The rules">
        <ol className="text-sm t-2 list-decimal ml-5 space-y-1">
          <li><b>Tide (monthly):</b> close above the 10-month average and the 1-year high made in the last 6 months.</li>
          <li><b>Wave (weekly):</b> slow Stochastic ({s.rules.stochPeriod},{s.rules.stochSmooth}) dipped below {s.rules.oversold} in the last {s.rules.setupDays} sessions.</li>
          <li><b>Ripple (daily):</b> a bullish candle (closes in the top 40% of its range, green or long lower wick) → buy-stop just above its high for the next session.</li>
          <li><b>Stop:</b> below the lowest low of the last {s.rules.swingLowDays} days; trails at the highest close − {s.rules.trailAtr}× ATR({s.rules.atrDays}). No target.</li>
          <li><b>Size:</b> {s.rules.riskPct}% of equity at risk per trade, at most {s.rules.maxPositions} positions and {s.rules.maxPositionPct}% of equity in one stock; idle cash earns {s.rules.liquidYieldPct}%/yr.</li>
        </ol>
      </Panel>
    </div>
  );
}
