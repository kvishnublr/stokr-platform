// Positions › ETF portfolios: the two PAPER ETF books that came out of the momentum lab (top-3 momentum and equal weight),
// each started with a virtual Rs 5 lakh on real closes, compared with simply holding NIFTYBEES. Nothing places orders.
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Legend, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';

const TITLES = {
  DUAL_TOP3: ['Top-3 momentum', 'Passed the lab test (narrowly): 10.1% a year after tax 2019-2026, worst fall 24%'],
  EQUAL_WEIGHT: ['Equal weight, all 5', 'Best in the lab: 15.9% a year after tax 2019-2026, worst fall 29%'],
};

function pct(v) {
  if (v == null) return '—';
  const n = Number(v);
  return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`;
}

function Tile({ label, value, sub, tone, i = 0 }) {
  return (
    <div className="rounded-xl p-3 mp-up stokr-card-lift" style={{ animationDelay: `${i * 60}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="label">{label}</div>
      <div className={`text-xl font-extrabold num mt-0.5 ${tone || ''}`}>{value}</div>
      {sub && <div className="text-[11px] t-muted">{sub}</div>}
    </div>
  );
}

function Book({ b, capital }) {
  const [title, note] = TITLES[b.name] || [b.name, ''];
  if (!b.started) {
    return (
      <Panel title={title} right={<Pill tone="amber">Awaiting close</Pill>}>
        <div className="text-xs t-muted mb-2">{note}</div>
        <Empty>Starts on the first trading day's close after deployment (processed between 15:45 and 19:45 IST).</Empty>
      </Panel>
    );
  }
  const series = (b.equity || []).map((p) => ({
    day: String(p.day).slice(5),
    book: Number(p.value),
    nifty: b.equity[0]?.nifty ? capital * (Number(p.nifty) / Number(b.equity[0].nifty)) : null,
  }));
  const alpha = b.returnPct != null && b.niftyHoldReturnPct != null ? Number(b.returnPct) - Number(b.niftyHoldReturnPct) : null;
  return (
    <Panel title={title} right={
      <div className="flex flex-wrap items-center gap-2">
        {alpha != null && <Pill tone={alpha >= 0 ? 'green' : 'red'}>{alpha >= 0 ? 'Beat NIFTY' : 'Behind NIFTY'} {pct(alpha)}</Pill>}
        <span className="text-[11px] t-muted">since {b.startedOn} · last close {b.lastDay}</span>
      </div>
    }>
      <div className="text-xs t-muted mb-3">{note}</div>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-2">
        <Tile i={0} label="Value" value={<AnimatedNumber value={Number(b.value || 0)} format={(x) => inr(Math.round(x))} />} sub={`after tax if sold: ${inr(b.valueAfterTaxIfSold)}`} />
        <Tile i={1} label="Return" value={pct(b.returnPct)} tone={pnlClass(b.returnPct)} sub="charges and paid tax included" />
        <Tile i={2} label="NIFTY hold, same days" value={pct(b.niftyHoldReturnPct)} tone={pnlClass(b.niftyHoldReturnPct)} sub="NIFTYBEES bought on day one" />
        <Tile i={3} label="Cash" value={<AnimatedNumber value={Number(b.cash || 0)} format={(x) => inr(Math.round(x))} />} sub={`charges ${inr(b.charges)} · tax paid ${inr(b.taxPaid)}`} />
      </div>
      {series.length > 1 && (
        <div className="h-44 mt-3">
          <ResponsiveContainer width="100%" height="100%">
            <LineChart data={series} margin={{ top: 4, right: 8, bottom: 0, left: 0 }}>
              <XAxis dataKey="day" tick={{ fontSize: 10 }} minTickGap={24} />
              <YAxis tick={{ fontSize: 10 }} width={64} domain={['auto', 'auto']} tickFormatter={(v) => `${Math.round(v / 1000)}k`} />
              <Tooltip formatter={(v) => inr(v)} />
              <Line type="monotone" dataKey="book" name={title} stroke="var(--accent)" dot={false} strokeWidth={2} />
              <Line type="monotone" dataKey="nifty" name="NIFTY hold" stroke="#94a3b8" dot={false} strokeDasharray="4 3" />
            </LineChart>
          </ResponsiveContainer>
        </div>
      )}
      <div className="mt-3 text-xs"><span className="font-bold">Target this month:</span> <span className="t-muted">{(b.target || []).join(' · ') || '—'}</span></div>
      <div className="overflow-x-auto mt-2">
        <table className="table-crystal text-xs">
          <thead><tr><th>ETF</th><th className="text-right">Units</th><th className="text-right">Avg cost</th><th className="text-right">Price</th><th className="text-right">Value</th><th className="text-right">Weight</th><th className="text-right">Unrealised</th></tr></thead>
          <tbody>
            {(b.holdings || []).map((h) => (
              <tr key={h.symbol}>
                <td className="font-bold">{h.symbol}</td><td className="num text-right">{num(h.qty)}</td><td className="num text-right">{num(h.avgCost)}</td>
                <td className="num text-right">{num(h.price)}</td><td className="num text-right">{inr(h.value)}</td>
                <td className="num text-right">
                  <div>{num(h.weightPct)}%</div>
                  <div className="h-1 rounded-full overflow-hidden mt-0.5 ml-auto w-16" style={{ background: 'var(--panel-border)' }}>
                    <div className="h-full rounded-full mp-grow" style={{ width: `${Math.min(100, Number(h.weightPct || 0))}%`, background: 'var(--accent)' }} />
                  </div>
                </td>
                <td className={`num text-right ${pnlClass(h.unrealized)}`}>{inr(h.unrealized)}</td>
              </tr>
            ))}
            {!(b.holdings || []).length && <tr><td colSpan={7} className="t-muted">All in cash (earning 6.5%)</td></tr>}
          </tbody>
        </table>
      </div>
      {(b.trades || []).length > 0 && (
        <details className="mt-3">
          <summary className="text-xs cursor-pointer t-muted">Trades ({b.trades.length})</summary>
          <div className="overflow-x-auto mt-2">
            <table className="table-crystal text-xs">
              <thead><tr><th>Day</th><th>ETF</th><th>Side</th><th className="text-right">Units</th><th className="text-right">Price</th><th className="text-right">Value</th><th className="text-right">Charges</th><th className="text-right">Gain</th></tr></thead>
              <tbody>
                {[...b.trades].reverse().map((t, i) => (
                  <tr key={i}>
                    <td>{t.day}</td><td>{t.symbol}</td><td>{t.side}</td><td className="num text-right">{num(t.qty)}</td>
                    <td className="num text-right">{num(t.price)}</td><td className="num text-right">{inr(t.value)}</td>
                    <td className="num text-right">{inr(t.charges)}</td><td className={`num text-right ${pnlClass(t.gain)}`}>{t.side === 'SELL' ? inr(t.gain) : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </details>
      )}
    </Panel>
  );
}

const BT = [['DUAL_TOP3', 'Top-3 momentum', 'var(--accent)'], ['EQUAL_WEIGHT', 'Equal weight', '#16a34a'], ['NIFTY_HOLD', 'NIFTY hold', '#94a3b8']];

function Backtest() {
  const [on, setOn] = useState(false);
  const q = useQuery({ queryKey: ['etf-lab'], queryFn: () => client.get('/etfmom/lab', { timeout: 600000 }).then((r) => r.data), enabled: on, staleTime: 3600000 });
  const runs = q.data?.runs || {};
  const byDate = {};
  BT.forEach(([k]) => (runs[k]?.curve || []).forEach((p) => { (byDate[p.d] = byDate[p.d] || { d: p.d })[k] = p.v; }));
  const series = Object.values(byDate).sort((a, b) => a.d.localeCompare(b.d));
  const years = Object.keys(runs.NIFTY_HOLD?.all?.yearReturnsPct || {});
  const row = (k, per) => runs[k]?.[per] || {};
  return (
    <Panel title="Backtest of these exact rules (2016 – today)" right={!on && <button className="btn btn-primary" onClick={() => setOn(true)}>Show backtest</button>}>
      {!on ? <div className="text-xs t-muted">Replays both books and NIFTY buy-and-hold on Kite daily closes from Jan 2016 with ₹5 lakh each: charges, 0.1% slippage and estimated capital-gains tax included. Takes up to a minute the first time.</div>
        : q.isLoading ? <Empty>Running… loading 20 years of ETF closes from Kite</Empty>
          : q.isError ? <Empty>Backtest failed (Zerodha must be connected).</Empty> : (
            <div className="space-y-4">
              <div className="h-64">
                <ResponsiveContainer width="100%" height="100%">
                  <LineChart data={series} margin={{ top: 4, right: 8, bottom: 0, left: 0 }}>
                    <XAxis dataKey="d" tick={{ fontSize: 10 }} minTickGap={40} tickFormatter={(v) => String(v).slice(0, 7)} />
                    <YAxis tick={{ fontSize: 10 }} width={56} tickFormatter={(v) => `${(v / 100000).toFixed(1)}L`} />
                    <Tooltip formatter={(v) => inr(v)} />
                    <Legend wrapperStyle={{ fontSize: 11 }} />
                    {BT.map(([k, name, color]) => <Line key={k} type="monotone" dataKey={k} name={name} stroke={color} dot={false} strokeWidth={k === 'NIFTY_HOLD' ? 1.5 : 2} strokeDasharray={k === 'NIFTY_HOLD' ? '4 3' : undefined} />)}
                  </LineChart>
                </ResponsiveContainer>
              </div>
              <div className="overflow-x-auto">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Book</th><th>Period</th><th className="text-right">Yearly return after tax</th><th className="text-right">Before tax</th><th className="text-right">Worst fall</th><th className="text-right">Worst month</th><th className="text-right">Up months</th><th className="text-right">₹5L became (after tax if sold)</th></tr></thead>
                  <tbody>
                    {BT.flatMap(([k, name]) => [['all', 'Whole period'], ['design', 'Design 2016-18'], ['check', 'Check 2019-today']].map(([per, label]) => {
                      const r = row(k, per);
                      return (
                        <tr key={k + per}>
                          <td className={per === 'all' ? 'font-bold' : 't-muted'}>{per === 'all' ? name : ''}</td><td>{label}</td>
                          <td className={`num text-right font-bold ${pnlClass(r.cagrAfterTaxPct)}`}>{pct(r.cagrAfterTaxPct)}</td>
                          <td className="num text-right">{pct(r.cagrBeforeTaxPct)}</td>
                          <td className="num text-right text-red-500">{r.maxDrawdownPct != null ? `-${r.maxDrawdownPct}%` : '—'}</td>
                          <td className="num text-right">{pct(r.worstMonthPct)}</td>
                          <td className="num text-right">{r.positiveMonthsPct != null ? `${Math.round(r.positiveMonthsPct)}%` : '—'}</td>
                          <td className="num text-right">{per === 'all' && r.endValueAfterSellingAll ? inr(r.endValueAfterSellingAll) : ''}</td>
                        </tr>
                      );
                    }))}
                  </tbody>
                </table>
              </div>
              <div className="overflow-x-auto">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Year</th>{BT.map(([k, name]) => <th key={k} className="text-right">{name}</th>)}</tr></thead>
                  <tbody>
                    {years.map((y) => (
                      <tr key={y}><td>{y}</td>{BT.map(([k]) => { const v = runs[k]?.all?.yearReturnsPct?.[y]; return <td key={k} className={`num text-right ${pnlClass(v)}`}>{pct(v)}</td>; })}</tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <div className="text-[11px] t-muted space-y-0.5">
                <div>Pass rule (fixed before the test): {q.data.passRule}. Passed: {(q.data.passed || []).join(', ') || 'none'}.</div>
                {(q.data.caveats || []).map((c) => <div key={c}>• {c}</div>)}
                <div>• Year returns are before the tax of selling everything; past results do not promise future ones.</div>
              </div>
            </div>
          )}
    </Panel>
  );
}

export default function EtfPortfolios() {
  const q = useQuery({ queryKey: ['etf-paper'], queryFn: () => client.get('/etfmom/paper').then((r) => r.data), refetchInterval: 60000 });
  const d = q.data || {};
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs">
        <Pill tone="accent">PAPER</Pill>
        <span className="t-muted">Virtual {inr(d.capitalEach || 500000)} each · monthly rebalance on real closes · nothing places orders</span>
        {d.lastError && <span className="text-red-500">{d.lastError}</span>}
      </div>
      <div className="rounded-xl p-3 text-xs" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
        <b>What to expect.</b> These are long-term portfolios, not trading: in the 2019-2026 test both fell 24-29% at their worst, and
        some years were negative. Judge them over years against NIFTY, not over weeks. ETFs: NIFTYBEES, JUNIORBEES, BANKBEES, GOLDBEES, MON100.
      </div>
      {q.isLoading ? <Empty>Loading…</Empty> : (d.books || []).map((b) => <Book key={b.name} b={b} capital={d.capitalEach || 500000} />)}
      <Backtest />
      {d.rules && (
        <Panel title="Rules">
          <div className="space-y-1 text-xs">
            {Object.entries(d.rules).map(([k, v]) => <div key={k}><span className="font-bold">{k}:</span> <span className="t-muted">{v}</span></div>)}
          </div>
        </Panel>
      )}
    </div>
  );
}
