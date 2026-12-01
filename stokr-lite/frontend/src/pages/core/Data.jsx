import { useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import PageHeader from './PageHeader';
import DataReadiness from './DataReadiness';
import { isAdmin, errorText, daysAgo, todayIst, num } from '../../lib/format';

export default function DataPage() {
  const admin = isAdmin();
  const qc = useQueryClient();
  const [from, setFrom] = useState(daysAgo(365));
  const [to, setTo] = useState(todayIst());
  const [msg, setMsg] = useState(null);
  const [calRange, setCalRange] = useState({ from: daysAgo(180), to: todayIst(), underlying: 'NIFTY' });
  const coverage = useQuery({ queryKey: ['data-coverage'], queryFn: () => client.get('/core/data/coverage').then((r) => r.data) });
  const status = useQuery({
    queryKey: ['data-status'],
    queryFn: () => client.get('/core/data/status').then((r) => r.data),
    refetchInterval: (q) => (q.state.data?.history?.state === 'RUNNING' || q.state.data?.bhavcopy?.state === 'RUNNING' ? 3000 : false),
  });
  const calibration = useQuery({
    queryKey: ['data-calibration', calRange],
    queryFn: () => client.get('/core/data/calibration', { params: calRange }).then((r) => r.data),
    enabled: false,
  });

  const after = (d) => { setMsg(d?.data?.started ? 'Started.' : 'Another load is already running.'); qc.invalidateQueries({ queryKey: ['data-status'] }); };
  const load = useMutation({ mutationFn: () => client.post('/admin/core/data/load', { from, to }), onSuccess: after, onError: (e) => setMsg(errorText(e)) });
  const bhav = useMutation({ mutationFn: () => client.post('/admin/core/data/bhavcopy', { from, to }), onSuccess: after, onError: (e) => setMsg(errorText(e)) });
  const input = 'input-crystal px-3 py-2 rounded-lg border border-slate-200 text-sm';
  const h = status.data?.history || {};
  const b = status.data?.bhavcopy || {};

  return (
    <div>
      <PageHeader title="Market Data" subtitle="History used by backtests. The last year loads automatically while Zerodha is connected, and a top-up runs after every close." />
      <DataReadiness />

      <div className="card-crystal p-5 mb-5">
        <h3 className="font-bold text-slate-800 mb-2">Stored history</h3>
        {(coverage.data || []).length === 0 ? <p className="text-sm text-slate-500">Nothing stored yet. Load history below (needs Zerodha connected).</p> : (
          <table className="table-crystal w-full text-sm">
            <thead><tr><th>Symbol</th><th>Type</th><th>From</th><th>To</th><th className="text-right">Rows / days</th></tr></thead>
            <tbody>{coverage.data.map((c) => <tr key={c.symbol + c.timeframe}><td className="font-semibold">{c.symbol}</td><td>{c.timeframe}</td><td>{String(c.from).slice(0, 10)}</td><td>{String(c.to).slice(0, 10)}</td><td className="text-right">{num(c.bars, 0)}</td></tr>)}</tbody>
          </table>
        )}
      </div>

      {admin && (
        <div className="card-crystal p-5 mb-5">
          <h3 className="font-bold text-slate-800 mb-2">Load history</h3>
          <p className="text-sm text-slate-500 mb-3">From Zerodha: NIFTY, BANKNIFTY and India VIX 1-minute and daily bars, plus NIFTY 50 stocks daily. From NSE: the F&amp;O bhavcopy (real option closing prices, used to check the pricing model).</p>
          <div className="flex flex-wrap items-end gap-2">
            <label className="text-sm font-semibold">From<br /><input type="date" className={input} value={from} onChange={(e) => setFrom(e.target.value)} /></label>
            <label className="text-sm font-semibold">To<br /><input type="date" className={input} value={to} onChange={(e) => setTo(e.target.value)} /></label>
            <button onClick={() => load.mutate()} className="px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold">Load from Zerodha</button>
            <button onClick={() => bhav.mutate()} className="px-4 py-2 rounded-lg bg-slate-700 text-white text-sm font-bold">Load NSE bhavcopy</button>
          </div>
          {msg && <p className="text-sm text-slate-600 mt-2">{msg}</p>}
          <div className="grid md:grid-cols-2 gap-3 mt-3 text-sm">
            <div className="bg-slate-50 rounded-lg p-3"><b>Zerodha load:</b> {h.state}{h.jobs ? ` · ${h.done}/${h.jobs} jobs · ${num(h.bars, 0)} bars` : ''}
              {(h.errors || []).length > 0 && <ul className="text-xs text-rose-600 mt-1 list-disc ml-4">{h.errors.slice(0, 8).map((e) => <li key={e}>{e}</li>)}</ul>}</div>
            <div className="bg-slate-50 rounded-lg p-3"><b>Bhavcopy load:</b> {b.state}{b.days != null ? ` · ${b.days} days · ${num(b.rows, 0)} rows` : ''}
              {(b.errors || []).length > 0 && <ul className="text-xs text-rose-600 mt-1 list-disc ml-4">{b.errors.slice(0, 8).map((e) => <li key={e}>{e}</li>)}</ul>}</div>
          </div>
        </div>
      )}

      <div className="card-crystal p-5">
        <h3 className="font-bold text-slate-800 mb-1">How accurate is the pricing model?</h3>
        <p className="text-sm text-slate-500 mb-3">Compares the model used by ESTIMATED backtests with real NSE closing prices and with the live quotes recorded intraday, by days to expiry and strike distance.</p>
        <div className="flex flex-wrap items-end gap-2">
          <select className={input} value={calRange.underlying} onChange={(e) => setCalRange({ ...calRange, underlying: e.target.value })}><option>NIFTY</option><option>BANKNIFTY</option></select>
          <input type="date" className={input} value={calRange.from} onChange={(e) => setCalRange({ ...calRange, from: e.target.value })} />
          <input type="date" className={input} value={calRange.to} onChange={(e) => setCalRange({ ...calRange, to: e.target.value })} />
          <button onClick={() => calibration.refetch()} className="px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold">Check</button>
        </div>
        {calibration.data && (
          <div className="mt-3 text-sm space-y-4">
            <p className="text-slate-600">{calibration.data.note}</p>
            {[['closes', 'NSE closing prices'], ['intraday', 'Recorded live quotes (intraday)']].map(([key, title]) => {
              const src = calibration.data[key] || {};
              return (
                <div key={key} className="min-w-0 overflow-x-auto">
                  <p className="font-semibold text-slate-700">{title}: {src.days ?? 0} days</p>
                  <table className="table-crystal w-full mt-1">
                    <thead><tr><th>Days to expiry | strikes</th><th className="text-right">Quotes</th><th className="text-right">Avg error</th><th className="text-right">Bias</th></tr></thead>
                    <tbody>{Object.entries(src.cells || {}).map(([k, v]) => (
                      <tr key={k}><td>{k}</td><td className="text-right">{v.n}</td><td className="text-right">{v.meanAbsErrorPct}%</td><td className="text-right">{v.biasPct}%</td></tr>
                    ))}</tbody>
                  </table>
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
}
