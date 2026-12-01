import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';

/** Says whether backtests have data to run on, and what to do if not. */
export default function DataReadiness() {
  const status = useQuery({
    queryKey: ['data-status'],
    queryFn: () => client.get('/core/data/status').then((r) => r.data),
    refetchInterval: (q) => (q.state.data?.history?.state === 'RUNNING' ? 5000 : 60000),
  });
  const coverage = useQuery({
    queryKey: ['data-coverage'],
    queryFn: () => client.get('/core/data/coverage').then((r) => r.data),
    refetchInterval: (q) => (status.data?.history?.state === 'RUNNING' ? 15000 : false),
  });
  if (!status.data || !coverage.data) return null;
  const s = status.data;
  const h = s.history || {};
  const nifty = coverage.data.find((c) => c.symbol === 'NIFTY_50' && c.timeframe === 'minute');

  let tone = 'border-emerald-200 bg-emerald-50 text-emerald-800';
  let body;
  if (h.state === 'RUNNING') {
    tone = 'border-indigo-200 bg-indigo-50 text-indigo-800';
    body = <>Loading market history from Zerodha in the background ({h.done}/{h.jobs} parts done). Backtests can run once it finishes.</>;
  } else if (!nifty && !s.zerodhaConnected) {
    tone = 'border-amber-200 bg-amber-50 text-amber-900';
    body = <>No market history yet, and Zerodha is not connected. <Link to="/brokers" className="font-bold underline">Connect Zerodha</Link>: the last {s.targetDays} days then load automatically within about 10 minutes.</>;
  } else if (!nifty) {
    tone = 'border-amber-200 bg-amber-50 text-amber-900';
    body = <>No market history yet. It loads automatically within about 10 minutes while Zerodha is connected, or start it now on <Link to="/data" className="font-bold underline">Market Data</Link>.</>;
  } else {
    body = <>History available: NIFTY 1-minute bars {String(nifty.from).slice(0, 10)} → {String(nifty.to).slice(0, 10)}. Zerodha {s.zerodhaConnected ? 'connected' : 'not connected (new days will not be added)'}.</>;
  }
  return (
    <div className={`border rounded-xl px-4 py-3 mb-5 text-sm ${tone}`}>
      {body}
      {(h.errors || []).length > 0 && h.state !== 'RUNNING' && (
        <div className="mt-1 text-rose-700">Last load had errors: {h.errors.slice(0, 3).join(' · ')}</div>
      )}
    </div>
  );
}
