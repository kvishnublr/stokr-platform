import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Money, Panel, Pill, Stat } from '../../components/ui';
import { errorText, inr, isAdmin, num } from '../../lib/format';

export default function Rotation() {
  const qc = useQueryClient();
  const st = useQuery({ queryKey: ['rotation'], queryFn: () => client.get('/rotation/status').then((r) => r.data), refetchInterval: 60000 });
  const refresh = () => qc.invalidateQueries({ queryKey: ['rotation'] });
  const load = useMutation({ mutationFn: () => client.post('/rotation/data/load', null, { params: { years: 10 }, timeout: 120000 }), onSuccess: refresh });
  const run = useMutation({ mutationFn: () => client.post('/rotation/run', null, { timeout: 120000 }), onSuccess: refresh });
  if (st.isLoading) return <div className="t-muted">Loading…</div>;
  if (st.isError) return <Panel><div className="t-red">{errorText(st.error)}</div></Panel>;
  const s = st.data;
  const b = s.book;
  const bt = s.backtest || {};
  const next = (s.upcoming || [])[0];
  const paperNet = (b?.trades || []).reduce((a, t) => a + t.netPnl, 0);
  const paperLiquid = (b?.trades || []).reduce((a, t) => a + t.liquidAlternative, 0);
  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <div className="label">NIFTYBEES around the turn of the month · cash delivery · long only</div>
          <h1 className="text-3xl font-extrabold t-text mt-1">Month-end rotation</h1>
        </div>
        <div className="flex flex-wrap gap-2 items-center">
          <Pill tone="accent">PAPER</Pill>
          {s.regime && <Pill tone={s.regime.allowed ? 'green' : 'amber'}>{s.regime.allowed ? `Regime OK (${s.regime.smaPeriod}-DMA & VIX ≤ ${s.regime.maxVix})` : `Regime pause: ${s.regime.reason}`}</Pill>}
          <Pill tone="muted">Data {s.data?.bars || 0} days · {s.data?.from || '—'} → {s.data?.to || '—'}</Pill>
          <Pill tone={s.lastRun?.state === 'ERROR' ? 'red' : 'muted'}>Last run {s.lastRun?.at ? String(s.lastRun.at).slice(0, 16).replace('T', ' ') : 'not yet'}</Pill>
          {isAdmin() && <button className="btn" disabled={load.isPending} onClick={() => load.mutate()}>{load.isPending ? 'Loading…' : 'Load 10y data'}</button>}
          {isAdmin() && <button className="btn" disabled={run.isPending} onClick={() => run.mutate()}>{run.isPending ? 'Running…' : 'Run paper now'}</button>}
        </div>
      </div>
      {s.lastRun?.problem && <div className="panel panel-pad t-amber text-sm">⚠️ {s.lastRun.problem}</div>}

      <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
        <Stat label="Next window" value={next ? `${next.buy.slice(5)} → ${next.sell.slice(5)}` : '—'} sub="buy at close → sell at close" />
        <Stat label="Paper position" value={b?.qty > 0 ? `${b.qty} units` : 'In liquid ETF'} sub={b?.qty > 0 ? `bought ${b.buyDate} @ ${num(b.buyPrice)}` : 'waiting for the next window'} />
        <Stat label="Paper net" value={<Money v={paperNet} />} sub={`${b?.trades?.length || 0} windows · liquid ETF would have made ${inr(paperLiquid)}`} />
        <Stat label="Backtest per year" value={bt.yearlyReturnPct == null ? '—' : `${bt.yearlyReturnPct}%`} sub={`vs ${bt.liquidYieldPct}% liquid ETF all year`} />
      </div>

      <Panel title="How it works">
        <p className="text-sm t-2">Buy NIFTYBEES with {inr(s.capital)} at the close of the <b>5th-last trading day</b> of each month and sell at the close of the <b>3rd trading day</b> of the next month, when SIP, salary and fund money arrives. The rest of the month the money sits in the liquid ETF and keeps backing F&amp;O margin. About 8 trading days a month in the market. Paper only: no orders are sent.</p>
      </Panel>

      <div className="grid lg:grid-cols-2 gap-5">
        <Panel title="Next windows">
          {!s.upcoming?.length ? <Empty>No windows found.</Empty> : (
            <table className="table-crystal text-sm"><thead><tr><th>Buy at close</th><th>Sell at close</th></tr></thead>
              <tbody>{s.upcoming.map((w) => <tr key={w.buy}><td>{w.buy}</td><td>{w.sell}</td></tr>)}</tbody></table>
          )}
        </Panel>
        <Panel title="Paper results">
          {!b?.trades?.length ? <Empty>No completed windows yet.</Empty> : (
            <table className="table-crystal text-sm"><thead><tr><th>Bought</th><th>Sold</th><th className="text-right">Qty</th><th className="text-right">Net</th><th className="text-right">Liquid ETF</th></tr></thead>
              <tbody>{[...b.trades].reverse().map((t) => <tr key={t.buyDate}><td>{t.buyDate} @ {num(t.buyPrice)}</td><td>{t.sellDate} @ {num(t.sellPrice)}</td><td className="text-right">{t.qty}</td><td className="text-right"><Money v={t.netPnl} /></td><td className="text-right">{inr(t.liquidAlternative)}</td></tr>)}</tbody></table>
          )}
        </Panel>
      </div>

      <Panel title={`Backtest · ${bt.from || '—'} → ${bt.to || '—'} · ${inr(s.capital)} per window`}>
        {!bt.windows ? <Empty>No NIFTYBEES history yet: load the data.</Empty> : (
          <>
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 mb-4">
              <Stat label="Windows" value={bt.windows} sub={`beat liquid in ${bt.beatLiquid} (${Math.round((bt.beatLiquid / bt.windows) * 100)}%)${bt.skippedRegime ? ` · ${bt.skippedRegime} skipped by regime` : ''}`} />
              <Stat label="Total net" value={<Money v={bt.totalNet} />} sub="from the windows, after charges" />
              <Stat label="Worst window" value={<Money v={bt.worstWindow} />} sub={`${((bt.worstWindow / s.capital) * 100).toFixed(1)}% of the money in it`} />
              <Stat label="Per year, all in" value={bt.yearlyReturnPct == null ? '—' : `${bt.yearlyReturnPct}%`} sub="windows + liquid ETF the rest of the time" />
            </div>
            <table className="table-crystal text-sm"><thead><tr><th>Year</th><th className="text-right">Windows</th><th className="text-right">Net</th><th className="text-right">Liquid ETF instead</th><th className="text-right">Extra</th></tr></thead>
              <tbody>{bt.yearly.map((y) => <tr key={y.year}><td>{y.year}</td><td className="text-right">{y.windows}</td><td className="text-right"><Money v={y.net} /></td><td className="text-right">{inr(y.liquidAlternative)}</td><td className="text-right"><Money v={y.extraOverLiquid} /></td></tr>)}</tbody></table>
            <div className="mt-4 label">Last 12 windows</div>
            <table className="table-crystal text-sm mt-2"><thead><tr><th>Buy</th><th>Sell</th><th className="text-right">Change</th><th className="text-right">Net</th></tr></thead>
              <tbody>{bt.windowsList.slice(-12).reverse().map((w) => <tr key={w.buy}><td>{w.buy} @ {num(w.buyPrice)}</td><td>{w.sell} @ {num(w.sellPrice)}</td><td className="text-right">{((w.sellPrice / w.buyPrice - 1) * 100).toFixed(2)}%</td><td className="text-right"><Money v={w.net} /></td></tr>)}</tbody></table>
          </>
        )}
      </Panel>
    </div>
  );
}
