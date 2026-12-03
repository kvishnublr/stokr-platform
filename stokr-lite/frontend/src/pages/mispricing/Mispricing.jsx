import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Money, Panel, Pill, Stat } from '../../components/ui';
import { errorText, inr, num } from '../../lib/format';

const NAMES = {
  BOX: 'Box spread (taker)',
  CONVERSION: 'Conversion / reversal vs future',
  SETTLEMENT: 'Expiry settlement gap',
  IV_OUTLIER: 'Strike off the vol smile',
  MAKER_BOX: 'Box with a resting limit (maker)',
};
const HOW = {
  BOX: 'Buy or sell a 4-leg box at prices you could hit right now. Locks K2−K1 at expiry; valued against the liquid-fund rate.',
  CONVERSION: 'Option-built future (call − put) vs the real future, same expiry. Locked at expiry.',
  SETTLEMENT: 'Expiry day after 15:00: options priced off the live index while settlement is the 15:00–15:30 average.',
  IV_OUTLIER: 'A strike priced richer or cheaper than the fitted volatility smile. Relative value, not risk-free.',
  MAKER_BOX: 'A virtual limit on the widest leg; when the market reaches it, the other legs are taken at that moment’s prices.',
};
const time = (s) => (s ? String(s).slice(11, 19) : '—');
const secs = (v) => (v == null ? '—' : `${Math.round(Number(v))}s`);

function LiveTable({ rows }) {
  if (!rows?.length) return <Empty>Nothing above charges right now.</Empty>;
  return (
    <table className="table-crystal text-sm">
      <thead><tr><th>What</th><th className="text-right">Edge (pts)</th><th className="text-right">Net / lot</th><th className="text-right">Lots shown</th></tr></thead>
      <tbody>{rows.map((d) => (
        <tr key={d.key} title={JSON.stringify(d.details)}><td>{d.description}</td><td className="text-right">{num(d.edgePts)}</td><td className="text-right"><Money v={d.netPerLot} /></td><td className="text-right">{d.lots}</td></tr>
      ))}</tbody>
    </table>
  );
}

export default function Mispricing() {
  const [detector, setDetector] = useState('');
  const [catchable, setCatchable] = useState(true);
  const st = useQuery({ queryKey: ['mispricing'], queryFn: () => client.get('/mispricing/status').then((r) => r.data), refetchInterval: 5000 });
  const ev = useQuery({
    queryKey: ['mispricing-events', detector, catchable],
    queryFn: () => client.get('/mispricing/events', { params: { days: 7, detector: detector || undefined, catchableOnly: catchable } }).then((r) => r.data),
    refetchInterval: 30000,
  });
  if (st.isLoading) return <div className="t-muted">Loading…</div>;
  if (st.isError) return <Panel><div className="t-red">{errorText(st.error)}</div></Panel>;
  const s = st.data;
  const l = s.live || {};
  const sum = s.summary || {};
  const det = Object.fromEntries((sum.detectors || []).map((d) => [d.detector, d]));
  const running = l.state === 'RUNNING';
  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <div className="label">NIFTY options · real bid/ask every ~2 seconds · records only, never trades</div>
          <h1 className="text-3xl font-extrabold t-text mt-1">Mispricing Monitor</h1>
        </div>
        <div className="flex flex-wrap gap-2 items-center">
          <Pill tone="accent">PAPER</Pill>
          <Pill tone={running ? 'green' : l.state === 'WAITING' ? 'amber' : 'muted'} live={running}>{running ? `Live ${time(l.at)}` : l.state === 'NOT_STARTED' ? 'Starts 09:15' : l.state}</Pill>
          {l.spot && <Pill tone="muted">NIFTY {num(l.spot)}</Pill>}
        </div>
      </div>
      {l.problem && <div className="panel panel-pad t-amber text-sm">⚠️ {l.problem}</div>}

      <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
        <Stat label="Snapshots today" value={l.snapshotsToday ?? 0} sub={`${l.instruments ?? 0} contracts each · ${l.errorsToday ?? 0} errors`} />
        <Stat label="Expiries watched" value={(l.expiries || []).map((e) => e.date.slice(5)).join(' · ') || '—'} sub={`lot ${l.lot ?? '—'}`} />
        <Stat label="Gaps open now" value={l.openEvents ?? 0} sub="being timed" />
        <Stat label="Maker test" value={l.maker ? `${l.maker.filled} filled` : '—'} sub={l.maker ? `${l.maker.placed} placed · ${l.maker.resting} resting · ${l.maker.expired} expired` : ''} />
      </div>

      {l.settlement && (
        <Panel title="Expiry settlement (live)">
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 text-sm">
            <Stat label="Live index" value={num(l.settlement.spot)} />
            <Stat label="Average since 15:00" value={num(l.settlement.runningAverage)} sub={`${Math.round(l.settlement.fractionDone * 100)}% of the window done`} />
            <Stat label="Expected settlement" value={num(l.settlement.expected)} sub={`± ${num(l.settlement.sd)} (1 sd)`} />
            <Stat label="Live − expected" value={num(l.settlement.spot - l.settlement.expected)} sub="options priced off the live index are off by about delta × this" />
          </div>
        </Panel>
      )}

      <Panel title="Last 7 days" right={<span className="text-xs t-muted">catchable = still there {sum.catchableSnapshots ?? 3}+ snapshots in a row (~4s+)</span>}>
        <table className="table-crystal text-sm">
          <thead><tr><th>Detector</th><th className="text-right">Gaps seen</th><th className="text-right">Catchable</th><th className="text-right">₹ if all catchable taken (1 lot)</th><th className="text-right">Median life</th><th className="text-right">Best ₹/lot</th></tr></thead>
          <tbody>{Object.keys(NAMES).map((k) => {
            const d = det[k] || {};
            return (
              <tr key={k}><td><div className="font-semibold">{NAMES[k]}</div><div className="text-xs t-muted">{HOW[k]}</div></td>
                <td className="text-right">{d.events ?? 0}</td>
                <td className="text-right">{k === 'MAKER_BOX' ? `${d.positive ?? 0} won` : d.catchable ?? 0}</td>
                <td className="text-right">{k === 'MAKER_BOX' ? <Money v={d.positive_net != null ? Number((d.avg_net || 0) * (d.events || 0)) : 0} /> : <Money v={d.catchable_net ?? 0} />}</td>
                <td className="text-right">{k === 'MAKER_BOX' ? '—' : secs(d.median_seconds)}</td>
                <td className="text-right">{d.best_net != null ? inr(d.best_net) : '—'}</td></tr>
            );
          })}</tbody>
        </table>
        <div className="text-xs t-muted mt-2">Maker row: total ₹ is the sum of every simulated fill, wins and losses, after the other legs were taken at the prices at fill time.</div>
      </Panel>

      <div className="grid lg:grid-cols-2 gap-5">
        {['BOX', 'CONVERSION', 'SETTLEMENT', 'IV_OUTLIER'].map((k) => (
          <Panel key={k} title={`Now: ${NAMES[k]}`}><LiveTable rows={l.now?.[k]} /></Panel>
        ))}
      </div>

      <Panel title="Recorded gaps (7 days, best first)" right={
        <div className="flex gap-2 items-center text-sm">
          <select className="input" value={detector} onChange={(e) => setDetector(e.target.value)}>
            <option value="">All detectors</option>
            {Object.entries(NAMES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
          <label className="flex items-center gap-1"><input type="checkbox" checked={catchable} onChange={(e) => setCatchable(e.target.checked)} /> catchable only</label>
        </div>
      }>
        {!ev.data?.length ? <Empty>No gaps recorded yet.</Empty> : (
          <table className="table-crystal text-sm">
            <thead><tr><th>Day</th><th>Seen</th><th>What</th><th className="text-right">Lasted</th><th className="text-right">Edge</th><th className="text-right">Best ₹/lot</th><th className="text-right">Lots</th></tr></thead>
            <tbody>{ev.data.map((e) => (
              <tr key={e.id} title={e.details}><td>{e.day}</td><td>{time(e.first_at)}–{time(e.last_at)}</td><td>{e.description}</td><td className="text-right">{secs(e.seconds)} ({e.snapshots})</td><td className="text-right">{num(e.best_edge_pts)}</td><td className="text-right"><Money v={e.best_net} /></td><td className="text-right">{e.lots}</td></tr>
            ))}</tbody>
          </table>
        )}
      </Panel>

      <Panel title="Charges used (per leg)">
        <div className="text-sm t-2">Brokerage ₹{s.charges?.brokeragePerOrder}/order · STT on option sell {(s.charges?.sttOptionSell * 100).toFixed(3)}% · on exercise {(s.charges?.sttExercise * 100).toFixed(3)}% · on futures sell {(s.charges?.sttFutureSell * 100).toFixed(3)}% · exchange, SEBI, stamp and 18% GST included. Money tied up is valued at the liquid-fund rate, so an edge means “better than leaving it in the liquid ETF”.</div>
      </Panel>
    </div>
  );
}
