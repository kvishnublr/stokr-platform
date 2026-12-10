// Positions: every position the platform holds, paper and live, in one place.
// Paper › Expiry book is the balanced settlement-window strategy traded on paper as real positions: what it bought,
// at what price and time, what it is worth now at the bid, what it pays at the (projected or official) settlement,
// the book's payoff across settlement levels, every decision (taken or skipped and why) and the record by expiry.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import ReversalPositions from '../mispricing/Positions';
import ExpiryBookView from './ExpiryBookView';

const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short', year: 'numeric' });
const dayName = (d) => (d ? WD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);

function role() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role;
  } catch {
    return null;
  }
}

function Seg({ value, onChange, items }) {
  return (
    <div className="inline-flex rounded-xl p-1 gap-1" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      {items.map((it) => (
        <button key={it.v} type="button" onClick={() => onChange(it.v)}
          className="px-3 py-1.5 rounded-lg text-xs font-bold transition"
          style={value === it.v ? { background: 'var(--accent)', color: '#fff' } : { color: 'var(--muted)' }}>
          {it.label}{it.count != null && <span className="ml-1.5 opacity-80">{it.count}</span>}
        </button>
      ))}
    </div>
  );
}

function Kpi({ label, value, sub, tone, children }) {
  const color = tone === 'green' ? 't-green' : tone === 'red' ? 't-red' : tone === 'amber' ? 't-amber' : 't-text';
  return (
    <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="label">{label}</div>
      <div className={`text-xl font-extrabold mt-1 num ${color}`}>{value}</div>
      {sub && <div className="text-[11px] t-muted mt-0.5">{sub}</div>}
      {children}
    </div>
  );
}

function WeeklyPlan() {
  const q = useQuery({ queryKey: ['capital-plan'], queryFn: () => client.get('/mispricing/capital-plan', { params: { weeks: 12 } }).then((r) => r.data), refetchInterval: 30000 });
  if (q.isLoading) return <Panel><Empty>Loading the plan…</Empty></Panel>;
  if (q.isError) return <Panel><Empty>Could not load the plan.</Empty></Panel>;
  const d = q.data || {};
  const p = d.plan || {};
  const n = d.now || {};
  const t = d.totals || {};
  const weeks = d.weeks || [];
  const thisWeek = weeks[0] || {};
  return (
    <div className="space-y-4">
      <Panel title="How the capital works" right={<Pill tone="accent">PAPER</Pill>}>
        <div className="text-xs t-muted mb-3">All {inr(p.capital)} sits in a liquid ETF earning about {num(p.liquidRatePct, 1)}% a year every day. Slices of it work on top:</div>
        <div className="grid sm:grid-cols-3 gap-3">
          <Kpi label="Liquid ETF (all capital)" value={inr(p.capital)} sub={`≈ ${inr((p.capital || 0) * (p.liquidRatePct || 0) / 100 / 52)} a week`} />
          {(p.slices || []).map((sl) => (
            <Kpi key={sl.name} label={sl.name} value={inr(sl.amount)} sub={sl.how} />
          ))}
        </div>
        <div className="grid sm:grid-cols-3 gap-3 mt-3">
          <Kpi label="Reversal margin in use" value={inr(n.reversalMarginUsed)} tone={n.reversalOverBy > 0 ? 'amber' : undefined}
            sub={n.reversalOverBy > 0 ? `${inr(n.reversalOverBy)} over its ${inr(n.reversalSlice)} slice` : `within its ${inr(n.reversalSlice)} slice`} />
          <Kpi label="Reversals locked, paid at expiry" value={signed(n.reversalLockedOpen)} tone="green" sub="open positions" />
          <Kpi label="Since the plan started" value={signed(t.total)} tone={t.total >= 0 ? 'green' : 'red'} sub={`${num(t.returnPct, 2)}% of capital · from ${p.start}`} />
        </div>
      </Panel>

      <Panel title="Coming expiries" right={<span className="text-xs t-muted">the expiry books trade 15:10–15:20 on these days</span>}>
        <div className="flex flex-wrap gap-2">
          {(d.upcoming || []).map((u) => (
            <span key={u.index} className="rounded-lg px-3 py-1.5 text-xs" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              <b className="t-text">{u.index}</b> <span className="t-muted">{u.next}</span>
            </span>
          ))}
        </div>
      </Panel>

      <Panel title="Week by week" right={<span className="text-xs t-muted">this week {signed(thisWeek.total)}{thisWeek.partial ? ' so far' : ''}</span>}>
        {!weeks.length ? <Empty>No weeks yet.</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Week of</th><th className="text-right">Liquid ETF</th><th className="text-right">Expiry books</th><th>By index</th><th className="text-right">Reversals locked</th><th className="text-right">Total</th><th className="text-right">% of capital</th></tr></thead>
              <tbody>
                {weeks.map((w) => (
                  <tr key={w.week}>
                    <td className="t-text font-bold">{dayName(w.week)}{w.partial ? <span className="t-muted font-normal"> · so far</span> : ''}</td>
                    <td className="text-right font-mono">{signed(w.liquidInterest)}</td>
                    <td className={`text-right font-mono ${pnlClass(w.expiryBooks)}`}>{signed(w.expiryBooks)}{w.expiryOpen ? <span className="t-muted"> ({w.expiryOpen} open)</span> : ''}</td>
                    <td className="text-[11px] t-muted">{Object.entries(w.expiryByIndex || {}).map(([k, v]) => `${k} ${signed(v)}`).join(' · ') || '—'}</td>
                    <td className="text-right font-mono">{signed(w.reversalsLocked)}</td>
                    <td className={`text-right font-mono font-bold ${pnlClass(w.total)}`}>{signed(w.total)}</td>
                    <td className="text-right font-mono">{num(w.returnPct, 2)}%</td>
                  </tr>
                ))}
              </tbody>
              <tfoot><tr>
                <td className="font-bold">Total</td>
                <td className="text-right font-mono">{signed(t.liquidInterest)}</td>
                <td className={`text-right font-mono ${pnlClass(t.expiryBooks)}`}>{signed(t.expiryBooks)}</td><td />
                <td className="text-right font-mono">{signed(t.reversalsLocked)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(t.total)}`}>{signed(t.total)}</td>
                <td className="text-right font-mono">{num(t.returnPct, 2)}%</td>
              </tr></tfoot>
            </table>
          </div>
        )}
        <ul className="text-[11px] t-muted mt-2 list-disc pl-4 space-y-0.5">{(d.notes || []).map((x) => <li key={x}>{x}</li>)}</ul>
      </Panel>
    </div>
  );
}

function CoreStrategies() {
  const to = new Date(Date.now() + 5.5 * 3600 * 1000).toISOString().slice(0, 10);
  const from = new Date(Date.now() + 5.5 * 3600 * 1000 - 60 * 86400000).toISOString().slice(0, 10);
  const pos = useQuery({ queryKey: ['core-positions'], queryFn: () => client.get('/core/positions').then((r) => r.data), refetchInterval: 5000 });
  const tr = useQuery({ queryKey: ['core-trades', from, to], queryFn: () => client.get('/core/trades', { params: { from, to, coreOnly: true } }).then((r) => r.data), refetchInterval: 30000 });
  const open = pos.data || [];
  const closed = tr.data || [];
  const total = closed.reduce((a, t) => a + Number(t.pnl || 0), 0);
  return (
    <div className="space-y-4">
      <Panel title="Open" right={<Pill tone="accent">PAPER</Pill>}>
        {!open.length ? <Empty>No open position in the strategy engine.</Empty> : (
          <table className="table-crystal text-xs">
            <thead><tr><th>Entry</th><th>Strategy</th><th>Legs</th><th className="text-right">P&amp;L now</th><th className="text-right">Best</th><th>Why</th></tr></thead>
            <tbody>{open.map((p) => (
              <tr key={p.id}>
                <td className="font-mono">{String(p.entryTime).replace('T', ' ').slice(0, 16)}</td>
                <td className="t-text font-bold">{p.strategy}</td>
                <td className="text-[11px]">{(p.legs || []).join(' · ')}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(p.pnl)}`}>{signed(p.pnl)}{p.estimatedMark ? '*' : ''}</td>
                <td className="text-right font-mono">{signed(p.peakPnl)}</td>
                <td className="text-[11px] t-muted">{p.reason}</td>
              </tr>
            ))}</tbody>
          </table>
        )}
      </Panel>
      <Panel title="Closed · last 60 days" right={<span className="text-xs t-muted">{closed.length} trades · <b className={pnlClass(total)}>{signed(total)}</b></span>}>
        {!closed.length ? <Empty>No closed trades.</Empty> : (
          <table className="table-crystal text-xs">
            <thead><tr><th>Entry</th><th>Exit</th><th>Strategy</th><th>Exit reason</th><th className="text-right">Net</th></tr></thead>
            <tbody>{closed.map((t) => (
              <tr key={t.id}>
                <td className="font-mono">{String(t.entered_at).replace('T', ' ').slice(0, 16)}</td>
                <td className="font-mono">{String(t.exited_at).replace('T', ' ').slice(0, 16)}</td>
                <td className="t-text">{t.strategy}</td>
                <td>{t.exit_reason}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(t.pnl)}`}>{signed(t.pnl)}</td>
              </tr>
            ))}</tbody>
          </table>
        )}
      </Panel>
    </div>
  );
}

function LivePositions() {
  const admin = role() === 'ADMIN';
  const q = useQuery({
    queryKey: ['broker-positions'],
    queryFn: () => client.get('/admin/broker/positions').then((r) => r.data),
    refetchInterval: 15000,
    enabled: admin,
  });
  const rows = q.data?.positions || [];
  const total = rows.reduce((a, p) => a + Number(p.pnl || 0), 0);
  return (
    <div className="space-y-4">
      <div className="panel panel-pad text-sm" style={{ borderColor: 'var(--amber)' }}>
        <b className="t-amber">Live trading is OFF.</b> <span className="t-muted">This app places no real orders. Every strategy here runs on paper. Below is your Zerodha account as Zerodha reports it, read-only.</span>
      </div>
      <Panel title="Zerodha account positions" right={<Pill tone="muted">READ-ONLY</Pill>}>
        {!admin ? <Empty>Only the account owner (admin) can see the broker account.</Empty>
          : q.isLoading ? <Empty>Loading…</Empty>
            : q.data && !q.data.connected ? <Empty>Zerodha is not connected: {q.data.error}</Empty>
              : !rows.length ? <Empty>No positions in the account today.</Empty> : (
                <table className="table-crystal text-xs">
                  <thead><tr><th>Symbol</th><th>Product</th><th className="text-right">Qty</th><th className="text-right">Avg</th><th className="text-right">LTP</th><th className="text-right">P&amp;L</th><th className="text-right">Today (M2M)</th></tr></thead>
                  <tbody>{rows.map((p) => (
                    <tr key={`${p.symbol}-${p.product}`}>
                      <td className="t-text font-bold">{p.symbol}</td><td>{p.product}</td>
                      <td className={`text-right ${p.quantity < 0 ? 't-red' : ''}`}>{p.quantity}</td>
                      <td className="text-right font-mono">{num(p.averagePrice, 2)}</td>
                      <td className="text-right font-mono">{num(p.lastPrice, 2)}</td>
                      <td className={`text-right font-mono font-bold ${pnlClass(p.pnl)}`}>{signed(p.pnl)}</td>
                      <td className={`text-right font-mono ${pnlClass(p.m2m)}`}>{signed(p.m2m)}</td>
                    </tr>
                  ))}</tbody>
                  <tfoot><tr><td colSpan={5} className="font-bold">Total</td><td className={`text-right font-mono font-bold ${pnlClass(total)}`}>{signed(total)}</td><td /></tr></tfoot>
                </table>
              )}
      </Panel>
    </div>
  );
}

export default function Positions() {
  const [mode, setMode] = useState('PAPER');
  const [tab, setTab] = useState('expiry');
  const lv = useQuery({ queryKey: ['mispricing-live'], queryFn: () => client.get('/mispricing/live').then((r) => r.data), refetchInterval: 2000, enabled: mode === 'PAPER' && tab === 'reversals' });
  const live = useMemo(() => lv.data?.live || {}, [lv.data]);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-extrabold t-text">Positions</h1>
          <div className="text-sm t-muted">Everything held, what it is worth now, what it pays at expiry, and how it ended.</div>
        </div>
        <Seg value={mode} onChange={setMode} items={[{ v: 'PAPER', label: 'Paper' }, { v: 'LIVE', label: 'Live' }]} />
      </div>
      {mode === 'LIVE' ? <LivePositions /> : (
        <>
          <Seg value={tab} onChange={setTab} items={[
            { v: 'plan', label: 'Weekly plan' },
            { v: 'expiry', label: 'Expiry books' },
            { v: 'reversals', label: 'Reversals' },
            { v: 'core', label: 'Strategy engine' },
          ]} />
          {tab === 'plan' && <WeeklyPlan />}
          {tab === 'expiry' && <ExpiryBookView />}
          {tab === 'reversals' && <ReversalPositions live={live} />}
          {tab === 'core' && <CoreStrategies />}
        </>
      )}
    </div>
  );
}
