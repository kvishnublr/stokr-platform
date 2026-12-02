import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import PageHeader from './PageHeader';
import { inr, num, pnlClass, when } from '../../lib/format';

// Cash-futures arbitrage scanner (paper): buy the stock, sell its future, unwind on expiry day.
export default function Arbitrage() {
  const { data, isLoading } = useQuery({
    queryKey: ['arbitrage'],
    queryFn: () => client.get('/arbitrage/status').then((r) => r.data),
    refetchInterval: 60000,
  });
  if (isLoading || !data) return <p className="text-sm text-slate-500">Loading…</p>;
  const scan = data.scan || {};
  const cfg = data.config || {};
  const t = data.totals || {};
  const top = scan.top || [];
  return (
    <div>
      <PageHeader title="Arbitrage" subtitle="Cash-futures arbitrage, PAPER: buy the stock, sell its near-month future, unwind both on expiry day. Opens only when the locked-in yield after all charges beats the threshold." />

      <div className="grid grid-cols-2 md:grid-cols-4 gap-4 mb-5">
        <div className="card-crystal p-4"><div className="text-xs font-semibold uppercase text-slate-500">Realized (closed)</div><div className={`text-xl font-bold ${pnlClass(t.realized)}`}>{inr(t.realized)}</div><div className="text-xs text-slate-500">{t.closed || 0} trades</div></div>
        <div className="card-crystal p-4"><div className="text-xs font-semibold uppercase text-slate-500">Open: expected</div><div className="text-xl font-bold text-emerald-700">{inr(t.open_expected)}</div><div className="text-xs text-slate-500">{(data.open || []).length} positions</div></div>
        <div className="card-crystal p-4"><div className="text-xs font-semibold uppercase text-slate-500">Capital in use</div><div className="text-xl font-bold">{inr(t.capital_in_use)}</div><div className="text-xs text-slate-500">max {cfg.maxCapitalPct}% of capital</div></div>
        <div className="card-crystal p-4"><div className="text-xs font-semibold uppercase text-slate-500">Entry threshold</div><div className="text-xl font-bold">{cfg.minNetAnnualPct}%/yr</div><div className="text-xs text-slate-500">net of charges, ≥ {cfg.minDaysToExpiry} days to expiry</div></div>
      </div>

      <div className="card-crystal p-5 mb-5 min-w-0">
        <h3 className="font-bold text-slate-800">Latest scan</h3>
        <p className="text-sm text-slate-500 mt-1">
          {scan.state}{scan.at ? ` · ${when(scan.at)}` : ''}{scan.problem ? ` · ${scan.problem}` : ''}
          {scan.priced != null && ` · ${scan.priced} stocks priced, ${scan.aboveThreshold} above ${cfg.minNetAnnualPct}%/yr (${scan.affordableAboveThreshold} fit the capital)`}
          . Runs every 5 minutes in market hours.
        </p>
        {top.length > 0 && (
          <div className="overflow-x-auto mt-3">
            <table className="table-crystal w-full text-xs">
              <thead><tr><th>Stock</th><th>Future</th><th className="text-right">Days</th><th className="text-right">Spot ask</th><th className="text-right">Fut bid</th><th className="text-right">Basis %</th><th className="text-right">Charges %</th><th className="text-right">Net %</th><th className="text-right">Net %/yr</th><th className="text-right">Lots</th><th className="text-right">Capital</th><th className="text-right">Expected</th></tr></thead>
              <tbody>{top.map((o) => (
                <tr key={o.futSymbol} className={o.annualPct >= cfg.minNetAnnualPct ? 'font-semibold' : 'text-slate-500'}>
                  <td>{o.symbol}{!o.affordable && <span className="ml-1 text-amber-600">(over capital)</span>}</td><td>{o.futSymbol}</td>
                  <td className="text-right">{o.daysToExpiry}</td><td className="text-right">{num(o.spotAsk)}</td><td className="text-right">{num(o.futBid)}</td>
                  <td className="text-right">{o.basisPct}</td><td className="text-right">{o.chargesPct}</td><td className="text-right">{o.netPct}</td>
                  <td className={`text-right ${pnlClass(o.annualPct - cfg.minNetAnnualPct)}`}>{o.annualPct}</td>
                  <td className="text-right">{o.lots}</td><td className="text-right">{inr(o.capital)}</td><td className="text-right">{inr(o.expectedNet)}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
      </div>

      <Positions title="Open positions" rows={data.open || []} open />
      <Positions title="Closed positions" rows={data.closed || []} />
    </div>
  );
}

function Positions({ title, rows, open }) {
  return (
    <div className="card-crystal p-5 mb-5 min-w-0">
      <h3 className="font-bold text-slate-800 mb-2">{title}</h3>
      {rows.length === 0 ? <p className="text-sm text-slate-500">None.</p> : (
        <div className="overflow-x-auto">
          <table className="table-crystal w-full text-xs">
            <thead><tr><th>Stock</th><th>Future</th><th>Entered</th><th className="text-right">Qty</th><th className="text-right">Spot in</th><th className="text-right">Fut in</th><th className="text-right">Capital</th><th className="text-right">%/yr at entry</th><th className="text-right">Expected</th>
              {!open && <><th>Exited</th><th className="text-right">Spot out</th><th className="text-right">Fut out</th><th className="text-right">Charges</th><th className="text-right">Net</th><th>Reason</th></>}</tr></thead>
            <tbody>{rows.map((p) => (
              <tr key={p.id}>
                <td className="font-semibold">{p.symbol}</td><td>{p.fut_symbol}</td><td className="whitespace-nowrap">{when(p.entered_at)}</td>
                <td className="text-right">{p.qty}</td><td className="text-right">{num(p.spot_entry)}</td><td className="text-right">{num(p.fut_entry)}</td>
                <td className="text-right">{inr(p.capital)}</td><td className="text-right">{p.annual_pct}</td><td className="text-right">{inr(p.expected_net)}</td>
                {!open && <><td className="whitespace-nowrap">{when(p.exited_at)}</td><td className="text-right">{num(p.spot_exit)}</td><td className="text-right">{num(p.fut_exit)}</td>
                  <td className="text-right">{inr(p.charges)}</td><td className={`text-right font-bold ${pnlClass(p.net_pnl)}`}>{inr(p.net_pnl)}</td><td>{p.exit_reason}</td></>}
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </div>
  );
}
