import { useEffect, useMemo, useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { ResponsiveContainer, AreaChart, Area, XAxis, YAxis, Tooltip, CartesianGrid } from 'recharts';
import client from '../../api/client';
import PageHeader from './PageHeader';
import DataReadiness from './DataReadiness';
import { inr, num, pnlClass, when, daysAgo, todayIst, errorText } from '../../lib/format';
import CalendarHeatmap from '../../components/condor/CalendarHeatmap';
import TradeCard from '../../components/condor/TradeCard';
import TradeDrawer from '../../components/condor/TradeDrawer';
import { fromBacktestTrade } from '../../components/condor/decision';
import { Panel } from '../../components/ui';

const QUALITY_NOTE = {
  EXACT: 'Option prices came from recorded real quotes.',
  MIXED: 'Some option prices came from recorded quotes, the rest from the pricing model.',
  ESTIMATED: 'Option prices came from the pricing model (India VIX + skew), not real quotes. Treat results as an estimate and confirm in paper trading. Check the model error on the Market Data page.',
  NO_DATA: 'No market data in this range. Load history on the Market Data page first.',
};

function paramsToText(p) {
  const out = {};
  Object.entries(p || {}).forEach(([k, v]) => { out[k] = Array.isArray(v) ? v.join(',') : String(v); });
  return out;
}

function textToParams(t) {
  const out = {};
  Object.entries(t || {}).forEach(([k, v]) => {
    const s = String(v).trim();
    if (s === '') return;
    if (s === 'true' || s === 'false') out[k] = s === 'true';
    else if (!Number.isNaN(Number(s)) && !s.includes(',')) out[k] = Number(s);
    else out[k] = s;
  });
  return out;
}

function downloadCsv(name, rows) {
  if (!rows?.length) return;
  const cols = ['entryTime', 'exitTime', 'reference', 'legs', 'entryReason', 'exitReason', 'grossPnl', 'charges', 'netPnl', 'rMultiple', 'holdMinutes', 'estimated'];
  const esc = (v) => `"${String(Array.isArray(v) ? v.join(' | ') : v ?? '').replace(/"/g, '""')}"`;
  const csv = [cols.join(','), ...rows.map((r) => cols.map((c) => esc(r[c])).join(','))].join('\n');
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([csv], { type: 'text/csv' }));
  a.download = name;
  a.click();
}

function Metric({ label, value, className = '', hint }) {
  return (
    <div className="stat-box-aurora p-3" title={hint}>
      <div className="text-[11px] font-semibold uppercase tracking-wide text-slate-500">{label}</div>
      <div className={`text-lg font-bold mt-0.5 ${className}`}>{value}</div>
    </div>
  );
}

function MetricsGrid({ m }) {
  if (!m) return null;
  return (
    <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-3">
      <Metric label="Net P&L" value={inr(m.netPnl)} className={pnlClass(m.netPnl)} hint="After every charge" />
      <Metric label="Return" value={`${num(m.returnPct)}%`} className={pnlClass(m.returnPct)} />
      <Metric label="Trades" value={m.trades} hint={`${num(m.tradesPerMonth, 1)} per month`} />
      <Metric label="Win rate" value={`${num(m.winRatePct, 1)}%`} />
      <Metric label="Profit factor" value={m.losses === 0 && m.wins > 0 ? 'no losses' : num(m.profitFactor)} />
      <Metric label="Avg per trade" value={inr(m.expectancy)} className={pnlClass(m.expectancy)} />
      <Metric label="Avg win" value={inr(m.avgWin)} className="text-emerald-600" />
      <Metric label="Avg loss" value={inr(m.avgLoss)} className="text-rose-600" />
      <Metric label="Max drawdown" value={`${inr(m.maxDrawdown)} (${num(m.maxDrawdownPct)}%)`} className="text-rose-600" />
      <Metric label="Worst day / week" value={`${inr(m.worstDay)} / ${inr(m.worstWeek)}`} />
      <Metric label="Losing streak" value={m.maxLosingStreak} />
      <Metric label="Charges paid" value={inr(m.charges)} hint={`Gross before charges ${inr(m.grossPnl)}`} />
      <Metric label="Sharpe (daily)" value={num(m.sharpe)} />
      <Metric label="Avg hold" value={`${num(m.avgHoldMinutes, 0)} min`} />
      <Metric label="Avg R" value={num(m.avgR)} hint="P&L in units of planned risk" />
      <Metric label="Trades ≤ 2 min" value={`${m.quickTrades} (${inr(m.quickTradesPnl)})`} hint="Very short trades are where fake fills hide" />
    </div>
  );
}

function Gate({ gate }) {
  if (!gate) return null;
  return (
    <div className={`border rounded-xl p-4 ${gate.pass ? 'border-emerald-200 bg-emerald-50' : 'border-amber-200 bg-amber-50'}`}>
      <div className={`font-bold mb-2 ${gate.pass ? 'text-emerald-700' : 'text-amber-800'}`}>
        {gate.pass ? 'Passes the bar for paper trading' : 'Does not pass the bar for paper trading yet'}
      </div>
      <table className="w-full text-sm">
        <tbody>
          {gate.checks.map((c) => (
            <tr key={c.name} className="border-t border-black/5">
              <td className="py-1 pr-2">{c.pass ? '✅' : '❌'}</td>
              <td className="py-1 pr-2 font-semibold">{c.name}</td>
              <td className="py-1 pr-2">{c.value}</td>
              <td className="py-1 text-slate-500">{c.threshold}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function EquityChart({ equity }) {
  if (!equity?.length) return null;
  const data = equity.map((p) => ({ date: p.date, equity: p.equity, drawdown: p.drawdown }));
  return (
    <div className="card-crystal p-4">
      <h3 className="font-bold text-slate-800 mb-2">Equity and drawdown</h3>
      <div style={{ width: '100%', height: 260 }}>
        <ResponsiveContainer>
          <AreaChart data={data} margin={{ top: 5, right: 10, left: 10, bottom: 0 }}>
            <CartesianGrid strokeDasharray="3 3" stroke="#e2e8f0" />
            <XAxis dataKey="date" tick={{ fontSize: 11 }} minTickGap={30} />
            <YAxis yAxisId="e" tick={{ fontSize: 11 }} tickFormatter={(v) => `${Math.round(v / 1000)}k`} domain={['auto', 'auto']} />
            <YAxis yAxisId="d" orientation="right" tick={{ fontSize: 11 }} tickFormatter={(v) => `${Math.round(v / 1000)}k`} />
            <Tooltip formatter={(v, n) => [inr(v), n]} />
            <Area yAxisId="e" type="monotone" dataKey="equity" stroke="#6366f1" fill="#6366f133" />
            <Area yAxisId="d" type="monotone" dataKey="drawdown" stroke="#e11d48" fill="#e11d4822" />
          </AreaChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}

function KeyValueTable({ title, data }) {
  const rows = Object.entries(data || {});
  if (!rows.length) return null;
  return (
    <div className="card-crystal p-4">
      <h3 className="font-bold text-slate-800 mb-2">{title}</h3>
      <table className="table-crystal w-full text-sm">
        <tbody>{rows.map(([k, v]) => <tr key={k}><td>{k}</td><td className={`text-right font-semibold ${typeof v === 'number' ? pnlClass(v) : ''}`}>{typeof v === 'number' ? inr(v) : String(v)}</td></tr>)}</tbody>
      </table>
    </div>
  );
}

function Trades({ trades, runId }) {
  const [view, setView] = useState('cards');
  const [page, setPage] = useState(0);
  const [picked, setPicked] = useState(null);
  const cards = useMemo(() => (trades || []).map(fromBacktestTrade), [trades]);
  if (!trades?.length) return null;
  const size = view === 'cards' ? 24 : 50;
  const shown = trades.slice(page * size, page * size + size);
  const tab = (v, label) => <button onClick={() => { setView(v); setPage(0); }} className={`btn ${view === v ? 'btn-primary' : ''}`}>{label}</button>;
  return (
    <>
      <Panel title="Calendar" right={<span className="text-xs t-muted">green profit · red loss · click a day</span>}>
        <CalendarHeatmap trades={cards} onPick={setPicked} />
      </Panel>
      <Panel title={`Trades (${trades.length})`} right={<div className="flex gap-2">{tab('cards', 'Cards')}{tab('table', 'Table')}
        <button className="btn" onClick={() => downloadCsv(`backtest-${runId}-trades.csv`, trades)}>CSV</button></div>}>
        {view === 'cards' ? (
          <div className="grid sm:grid-cols-2 xl:grid-cols-3 gap-3">
            {cards.slice(page * size, page * size + size).map((t) => <TradeCard key={t.id} t={t} onClick={() => setPicked(t)} />)}
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal w-full text-xs">
              <thead><tr><th>Entry</th><th>Exit</th><th>Instrument</th><th>Legs</th><th>Exit reason</th><th className="text-right">Charges</th><th className="text-right">Net</th><th className="text-right">R</th></tr></thead>
              <tbody>
                {shown.map((t, i) => (
                  <tr key={`${page}-${i}`} className="cursor-pointer" onClick={() => setPicked(cards[page * size + i])}>
                    <td className="whitespace-nowrap">{when(t.entryTime)}</td>
                    <td className="whitespace-nowrap">{when(t.exitTime)}</td>
                    <td>{t.reference}</td>
                    <td>{(t.legs || []).map((l) => <div key={l}>{l}</div>)}</td>
                    <td>{t.exitReason}</td>
                    <td className="text-right">{inr(t.charges)}</td>
                    <td className={`text-right font-bold ${pnlClass(t.netPnl)}`}>{inr(t.netPnl)}</td>
                    <td className="text-right">{t.rMultiple == null ? '—' : num(t.rMultiple)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {trades.length > size && (
          <div className="flex gap-2 justify-end items-center mt-3 text-sm">
            <button disabled={page === 0} onClick={() => setPage(page - 1)} className="btn disabled:opacity-40">Prev</button>
            <span className="t-muted">{page + 1} / {Math.ceil(trades.length / size)}</span>
            <button disabled={(page + 1) * size >= trades.length} onClick={() => setPage(page + 1)} className="btn disabled:opacity-40">Next</button>
          </div>
        )}
      </Panel>
      {picked && <TradeDrawer trade={picked} onClose={() => setPicked(null)} />}
    </>
  );
}

function RunResult({ id }) {
  const { data: run, isLoading } = useQuery({
    queryKey: ['backtest-run', id],
    queryFn: () => client.get(`/backtest/runs/${id}`).then((r) => r.data),
    refetchInterval: (q) => (['QUEUED', 'RUNNING'].includes(q.state.data?.status) ? 3000 : false),
  });
  if (isLoading || !run) return <div className="card-crystal p-6 text-slate-500">Loading run…</div>;
  if (run.status === 'QUEUED' || run.status === 'RUNNING') return <div className="card-crystal p-6 text-slate-600">Run #{run.id} is {run.status.toLowerCase()}… results appear here when it finishes.</div>;
  if (run.status === 'FAILED') return <div className="card-crystal p-6 text-rose-700">Run #{run.id} failed: {run.error}</div>;
  const s = run.summary || {};
  const r = run.result || {};
  const req = run.request || {};
  const mc = s.monteCarlo;
  if (s.dataQuality === 'NO_DATA') {
    return (
      <div className="card-crystal p-6 text-sm space-y-2">
        <div className="font-bold text-slate-800">#{run.id} · {run.strategy_id}: no market data for {req.from} → {req.to}</div>
        <p className="text-slate-600">Nothing was tested, so there is no result. Market history has to be loaded first (see the note at the top of this page); then run the backtest again.</p>
      </div>
    );
  }
  return (
    <div className="space-y-4">
      <div className="card-crystal p-4">
        <div className="flex flex-wrap justify-between gap-2">
          <div>
            <div className="font-bold text-slate-800">#{run.id} · {run.strategy_id} · {run.mode.replace('_', ' ').toLowerCase()}</div>
            <div className="text-sm text-slate-500">{req.from} → {req.to} · capital {inr(s.capital)} · {s.tradingDays} trading days</div>
          </div>
          <span className={`badge-crystal ${s.dataQuality === 'EXACT' ? 'text-emerald-700' : 'text-amber-700'}`}>Prices: {s.dataQuality}</span>
        </div>
        <p className="text-sm text-slate-600 mt-2">{QUALITY_NOTE[s.dataQuality]}</p>
        {s.bestParams && <p className="text-sm mt-2"><span className="font-semibold">Best settings in sweep:</span> {JSON.stringify(s.bestParams)} · {num(s.profitableSharePct, 0)}% of settings profitable</p>}
      </div>

      {run.mode === 'WALK_FORWARD' && s.outOfSample && (
        <div className="card-crystal p-4">
          <h3 className="font-bold text-slate-800 mb-2">Unseen periods only (walk-forward result)</h3>
          <MetricsGrid m={s.outOfSample} />
          <div className="overflow-x-auto mt-3">
            <table className="table-crystal w-full text-xs">
              <thead><tr><th>Trained on</th><th>Tested on</th><th>Chosen settings</th><th className="text-right">Train net</th><th className="text-right">Test net</th><th className="text-right">Test trades</th></tr></thead>
              <tbody>
                {(r.folds || []).map((f, i) => (
                  <tr key={i}>
                    <td>{f.trainFrom} → {f.trainTo}</td>
                    <td>{f.testFrom} → {f.testTo}</td>
                    <td>{JSON.stringify(f.bestParams)}</td>
                    <td className={`text-right ${pnlClass(f.train?.netPnl)}`}>{inr(f.train?.netPnl)}</td>
                    <td className={`text-right font-bold ${pnlClass(f.test?.netPnl)}`}>{inr(f.test?.netPnl)}</td>
                    <td className="text-right">{f.test?.trades}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      <Gate gate={s.gate} />
      <div className="card-crystal p-4">
        <h3 className="font-bold text-slate-800 mb-2">{run.mode === 'WALK_FORWARD' ? 'Whole period with your settings' : 'Results'}</h3>
        <MetricsGrid m={s.metrics} />
      </div>
      <EquityChart equity={r.equity} />

      {mc && mc.runs > 0 && (
        <div className="card-crystal p-4 text-sm">
          <h3 className="font-bold text-slate-800 mb-1">Monte Carlo ({mc.runs} reshuffles of these trades)</h3>
          <p>Final P&amp;L: median {inr(mc.medianFinalPnl)}, bad case (5th pct) {inr(mc.p5FinalPnl)}, good case (95th pct) {inr(mc.p95FinalPnl)}.</p>
          <p>Max drawdown: median {inr(mc.medianMaxDrawdown)}, bad case (95th pct) {inr(mc.p95MaxDrawdown)}. Chance of ending in loss: {num(mc.probabilityOfLoss, 1)}%.</p>
        </div>
      )}

      <div className="grid md:grid-cols-2 gap-4">
        <KeyValueTable title="Net P&L by month" data={s.metrics?.monthly} />
        <KeyValueTable title="Net P&L by exit reason" data={s.metrics?.byExitReason} />
      </div>

      {run.mode === 'SWEEP' && r.rows && (
        <div className="card-crystal p-4">
          <h3 className="font-bold text-slate-800 mb-2">All settings tried</h3>
          <div className="overflow-x-auto">
            <table className="table-crystal w-full text-xs">
              <thead><tr><th>Settings</th><th className="text-right">Net</th><th className="text-right">Trades</th><th className="text-right">Win %</th><th className="text-right">PF</th><th className="text-right">Max DD</th></tr></thead>
              <tbody>
                {r.rows.map((row, i) => (
                  <tr key={i}>
                    <td>{JSON.stringify(Object.fromEntries(Object.entries(row.params).filter(([k]) => Object.keys(req.grid || {}).includes(k))))}</td>
                    <td className={`text-right font-bold ${pnlClass(row.metrics.netPnl)}`}>{inr(row.metrics.netPnl)}</td>
                    <td className="text-right">{row.metrics.trades}</td>
                    <td className="text-right">{num(row.metrics.winRatePct, 1)}</td>
                    <td className="text-right">{num(row.metrics.profitFactor)}</td>
                    <td className="text-right">{inr(row.metrics.maxDrawdown)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      <Trades trades={r.trades} runId={run.id} />

      {(Object.keys(s.rejections || {}).length > 0 || (s.notes || []).length > 0) && (
        <div className="grid md:grid-cols-2 gap-4">
          <KeyValueTable title="Entries refused (count)" data={Object.fromEntries(Object.entries(s.rejections || {}).map(([k, v]) => [k, `${v}×`]))} />
          {(s.notes || []).length > 0 && (
            <div className="card-crystal p-4">
              <h3 className="font-bold text-slate-800 mb-2">Skipped setups (first 50)</h3>
              <ul className="text-xs text-slate-600 list-disc ml-4 max-h-64 overflow-y-auto">{s.notes.map((n, i) => <li key={i}>{n}</li>)}</ul>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

export default function Backtest() {
  const qc = useQueryClient();
  const { data: strategies = [] } = useQuery({ queryKey: ['bt-strategies'], queryFn: () => client.get('/backtest/strategies').then((r) => r.data) });
  const runs = useQuery({
    queryKey: ['bt-runs'],
    queryFn: () => client.get('/backtest/runs').then((r) => r.data),
    refetchInterval: (q) => ((q.state.data || []).some((r) => ['QUEUED', 'RUNNING'].includes(r.status)) ? 3000 : false),
  });

  const [strategyId, setStrategyId] = useState('');
  const [from, setFrom] = useState(daysAgo(365));
  const [to, setTo] = useState(todayIst());
  const [capital, setCapital] = useState(500000);
  const [mode, setMode] = useState('SINGLE');
  const [params, setParams] = useState({});
  const [grid, setGrid] = useState('{"widthSteps": [2, 3, 4]}');
  const [folds, setFolds] = useState(3);
  const [slippage, setSlippage] = useState(1);
  const [riskPct, setRiskPct] = useState(1.5);
  const [dailyPct, setDailyPct] = useState(1.5);
  const [selected, setSelected] = useState(null);
  const [error, setError] = useState(null);

  const strategy = useMemo(() => strategies.find((s) => s.id === strategyId), [strategies, strategyId]);
  useEffect(() => { if (!strategyId && strategies.length) setStrategyId(strategies[0].id); }, [strategies, strategyId]);
  useEffect(() => { if (strategy) setParams(paramsToText(strategy.defaults)); }, [strategy]);

  const submit = useMutation({
    mutationFn: () => {
      let g = null;
      if (mode !== 'SINGLE') {
        try { g = JSON.parse(grid || '{}'); } catch { throw new Error('Settings to try must be JSON, e.g. {"widthSteps": [2, 3]}'); }
      }
      return client.post('/backtest/runs', {
        strategyId, from, to, capital: Number(capital), mode, params: textToParams(params), grid: g,
        folds: mode === 'WALK_FORWARD' ? Number(folds) : null, slippageTicks: Number(slippage),
        riskPerTradePct: Number(riskPct), maxDailyLossPct: Number(dailyPct), useRecordedQuotes: true,
      }).then((r) => r.data);
    },
    onSuccess: (d) => { setError(null); setSelected(d.id); qc.invalidateQueries({ queryKey: ['bt-runs'] }); },
    onError: (e) => setError(errorText(e)),
  });

  const del = useMutation({
    mutationFn: (id) => client.delete(`/backtest/runs/${id}`),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['bt-runs'] }),
  });

  const input = 'input-crystal w-full px-3 py-2 rounded-lg border border-slate-200 text-sm';
  return (
    <div>
      <PageHeader title="Backtest" subtitle="Replays history through the exact strategy code used live, with real NSE charges and no look-ahead." />
      <DataReadiness />

      <div className="grid lg:grid-cols-[380px_1fr] gap-6">
        <div className="space-y-4">
          <div className="card-crystal p-4 space-y-3">
            <label className="block text-sm font-semibold">Strategy
              <select className={input} value={strategyId} onChange={(e) => setStrategyId(e.target.value)}>
                {strategies.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
              </select>
            </label>
            {strategy && <p className="text-xs text-slate-500">{strategy.description}</p>}
            <div className="grid grid-cols-2 gap-2">
              <label className="text-sm font-semibold">From<input type="date" className={input} value={from} onChange={(e) => setFrom(e.target.value)} /></label>
              <label className="text-sm font-semibold">To<input type="date" className={input} value={to} onChange={(e) => setTo(e.target.value)} /></label>
            </div>
            <div className="flex flex-wrap gap-2">
              {[['6 months', 182], ['1 year', 365], ['2 years', 730], ['3 years', 1095]].map(([label, days]) => (
                <button key={label} type="button" className={`btn ${from === daysAgo(days) && to === todayIst() ? 'btn-primary' : ''}`}
                  onClick={() => { setFrom(daysAgo(days)); setTo(todayIst()); }}>{label}</button>
              ))}
            </div>
            <div className="grid grid-cols-2 gap-2">
              <label className="text-sm font-semibold">Capital ₹<input type="number" className={input} value={capital} onChange={(e) => setCapital(e.target.value)} /></label>
              <label className="text-sm font-semibold">Slippage ticks<input type="number" min="0" className={input} value={slippage} onChange={(e) => setSlippage(e.target.value)} /></label>
              <label className="text-sm font-semibold">Risk / trade %<input type="number" step="0.05" className={input} value={riskPct} onChange={(e) => setRiskPct(e.target.value)} /></label>
              <label className="text-sm font-semibold">Daily stop %<input type="number" step="0.1" className={input} value={dailyPct} onChange={(e) => setDailyPct(e.target.value)} /></label>
            </div>
            <label className="block text-sm font-semibold">Mode
              <select className={input} value={mode} onChange={(e) => setMode(e.target.value)}>
                <option value="SINGLE">Single run</option>
                <option value="SWEEP">Parameter sweep (robustness)</option>
                <option value="WALK_FORWARD">Walk-forward (unseen periods)</option>
              </select>
            </label>
            {mode !== 'SINGLE' && (
              <label className="block text-sm font-semibold">Settings to try (JSON, max 120 combinations)
                <textarea rows={3} className={`${input} font-mono text-xs`} value={grid} onChange={(e) => setGrid(e.target.value)} />
              </label>
            )}
            {mode === 'WALK_FORWARD' && (
              <label className="block text-sm font-semibold">Folds<input type="number" min="1" max="6" className={input} value={folds} onChange={(e) => setFolds(e.target.value)} /></label>
            )}
            <details className="text-sm">
              <summary className="font-semibold cursor-pointer">Strategy parameters</summary>
              <div className="grid grid-cols-2 gap-2 mt-2">
                {Object.entries(params).map(([k, v]) => (
                  <label key={k} className="text-xs font-semibold text-slate-600">{k}
                    <input className={`${input} text-xs`} value={v} onChange={(e) => setParams({ ...params, [k]: e.target.value })} />
                  </label>
                ))}
              </div>
            </details>
            {error && <div className="text-sm text-rose-600">{error}</div>}
            <button disabled={!strategyId || submit.isPending} onClick={() => submit.mutate()}
              className="btn-shimmer w-full py-2.5 rounded-lg bg-gradient-to-r from-indigo-600 to-violet-600 text-white font-bold disabled:opacity-50">
              {submit.isPending ? 'Submitting…' : 'Run backtest'}
            </button>
          </div>

          <div className="card-crystal p-4">
            <h3 className="font-bold text-slate-800 mb-2">Runs</h3>
            <div className="space-y-1 max-h-[480px] overflow-y-auto">
              {(runs.data || []).map((r) => (
                <div key={r.id} onClick={() => setSelected(r.id)}
                  className={`p-2 rounded-lg cursor-pointer text-sm border ${selected === r.id ? 'border-indigo-300 bg-indigo-50' : 'border-transparent hover:bg-slate-50'}`}>
                  <div className="flex justify-between">
                    <span className="font-semibold">#{r.id} {r.strategy_id}</span>
                    <span className={r.status === 'FAILED' ? 'text-rose-600' : r.status === 'DONE' ? 'text-slate-500' : 'text-amber-600'}>{r.status}</span>
                  </div>
                  <div className="flex justify-between text-xs text-slate-500">
                    <span>{r.mode.toLowerCase()} · {r.request?.from} → {r.request?.to}</span>
                    {r.status === 'DONE' && <span className={pnlClass(r.summary?.netPnl)}>{inr(r.summary?.netPnl)} · {r.summary?.trades} tr {r.summary?.gatePass ? '✅' : ''}</span>}
                  </div>
                  {['DONE', 'FAILED'].includes(r.status) && (
                    <button className="text-[11px] text-slate-400 hover:text-rose-600" onClick={(e) => { e.stopPropagation(); if (confirm(`Delete run #${r.id}?`)) del.mutate(r.id); }}>delete</button>
                  )}
                </div>
              ))}
              {(runs.data || []).length === 0 && <p className="text-sm text-slate-500">No runs yet.</p>}
            </div>
          </div>
        </div>

        <div className="min-w-0">
          {selected ? <RunResult id={selected} /> : (
            <div className="card-crystal p-6 text-slate-600 text-sm space-y-2">
              <p className="font-semibold text-slate-800">How to read a backtest</p>
              <p>Every result is after brokerage, STT, exchange, SEBI, stamp duty and GST, and fills at the bid/ask plus slippage.</p>
              <p>A strategy should only go to paper trading when it passes the checklist: enough trades, profit factor ≥ 1.3, drawdown ≤ 8% of capital, profitable in walk-forward periods it never saw, and robust across nearby settings.</p>
              <p>Option backtests without recorded quotes use a pricing model and are marked ESTIMATED. The live system records the option chain every minute, so future backtests get exact prices.</p>
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
