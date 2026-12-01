import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import PageHeader from './PageHeader';
import { inr, pnlClass, when, daysAgo, todayIst } from '../../lib/format';

function summarize(rows, key) {
  const m = {};
  rows.forEach((r) => {
    const k = key(r);
    m[k] = m[k] || { n: 0, wins: 0, pnl: 0 };
    m[k].n++;
    m[k].pnl += Number(r.pnl || 0);
    if (Number(r.pnl) > 0) m[k].wins++;
  });
  return Object.entries(m).sort((a, b) => b[1].pnl - a[1].pnl);
}

export default function History() {
  const [from, setFrom] = useState(daysAgo(30));
  const [to, setTo] = useState(todayIst());
  const [coreOnly, setCoreOnly] = useState(true);
  const { data = [], isLoading } = useQuery({
    queryKey: ['core-trades', from, to, coreOnly],
    queryFn: () => client.get('/core/trades', { params: { from, to, coreOnly } }).then((r) => r.data),
  });
  const byStrategy = useMemo(() => summarize(data, (r) => r.strategy), [data]);
  const total = data.reduce((a, r) => a + Number(r.pnl || 0), 0);
  const input = 'input-crystal px-3 py-2 rounded-lg border border-slate-200 text-sm';

  return (
    <div>
      <PageHeader title="Trade History" subtitle="Closed trades with net P&L after charges. Paper and live are both listed with their broker.">
        <input type="date" className={input} value={from} onChange={(e) => setFrom(e.target.value)} />
        <input type="date" className={input} value={to} onChange={(e) => setTo(e.target.value)} />
        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={coreOnly} onChange={(e) => setCoreOnly(e.target.checked)} /> v10 strategies only</label>
      </PageHeader>

      <div className="card-crystal p-4 mb-5">
        <div className="flex flex-wrap gap-6 text-sm">
          <div>Trades <span className="font-bold">{data.length}</span></div>
          <div>Net <span className={`font-bold ${pnlClass(total)}`}>{inr(total)}</span></div>
          <div>Win rate <span className="font-bold">{data.length ? Math.round(100 * data.filter((r) => Number(r.pnl) > 0).length / data.length) : 0}%</span></div>
        </div>
        {byStrategy.length > 0 && (
          <table className="table-crystal w-full text-sm mt-3">
            <thead><tr><th>Strategy</th><th className="text-right">Trades</th><th className="text-right">Win %</th><th className="text-right">Net</th><th className="text-right">Avg</th></tr></thead>
            <tbody>
              {byStrategy.map(([k, v]) => (
                <tr key={k}><td className="font-semibold">{k}</td><td className="text-right">{v.n}</td><td className="text-right">{Math.round(100 * v.wins / v.n)}%</td>
                  <td className={`text-right font-bold ${pnlClass(v.pnl)}`}>{inr(v.pnl)}</td><td className={`text-right ${pnlClass(v.pnl)}`}>{inr(v.pnl / v.n)}</td></tr>
              ))}
            </tbody>
          </table>
        )}
      </div>

      <div className="card-crystal p-4">
        {isLoading ? <p className="text-sm text-slate-500">Loading…</p> : data.length === 0 ? <p className="text-sm text-slate-500">No closed trades in this range.</p> : (
          <div className="overflow-x-auto">
            <table className="table-crystal w-full text-xs">
              <thead><tr><th>Exit</th><th>Entry</th><th>Strategy</th><th>Instrument</th><th>Broker</th><th>Exit reason</th><th className="text-right">Net P&amp;L</th></tr></thead>
              <tbody>
                {data.map((r) => (
                  <tr key={`${r.product}-${r.id}`}>
                    <td className="whitespace-nowrap">{when(r.exited_at)}</td>
                    <td className="whitespace-nowrap">{when(r.entered_at)}</td>
                    <td className="font-semibold">{r.strategy}{!r.engine && <span className="ml-1 text-slate-400">(old)</span>}</td>
                    <td>{r.instrument}</td>
                    <td>{r.broker}</td>
                    <td>{r.exit_reason || <span className="text-amber-600">not recorded</span>}</td>
                    <td className={`text-right font-bold ${pnlClass(r.pnl)}`}>{inr(r.pnl)}</td>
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
