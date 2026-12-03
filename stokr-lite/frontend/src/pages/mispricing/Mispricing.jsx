import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ResponsiveContainer, ScatterChart, Scatter, XAxis, YAxis, ZAxis, Tooltip, CartesianGrid, ReferenceLine, Cell } from 'recharts';
import client from '../../api/client';
import { Empty, Money, Panel, Pill, Progress, Stat } from '../../components/ui';
import { errorText, inr, num, pnlClass } from '../../lib/format';

const NAMES = {
  BOX: 'Box spread',
  CONVERSION: 'Conversion / reversal',
  SETTLEMENT: 'Expiry settlement gap',
  IV_OUTLIER: 'Off the vol smile',
  MAKER_BOX: 'Box via resting limit',
};
const HOW = {
  BOX: 'Four options that lock K2−K1 at expiry. Risk-free when all legs fill.',
  CONVERSION: 'Option-built future vs the real future. Locked at expiry; futures STT makes it need a bigger gap.',
  SETTLEMENT: 'Expiry day after 15:00: settlement is the 15:00–15:30 average, not the live index.',
  IV_OUTLIER: 'One strike off the fitted smile. Relative value, not risk-free — shown, never paper-traded.',
  MAKER_BOX: 'A virtual limit on the widest leg; filled when the market reaches it.',
};
const COLORS = { BOX: 'var(--accent)', CONVERSION: 'var(--green)', SETTLEMENT: 'var(--amber)', IV_OUTLIER: 'var(--muted)', MAKER_BOX: 'var(--accent-2)' };
const STATUS_TONE = { FILLED: 'green', PARTIAL: 'amber', MISSED: 'red', NO_PRICE: 'muted' };
const hhmmss = (s) => (s ? String(s).slice(11, 19) : '—');
const ageText = (ms) => (ms < 1000 ? `${ms} ms` : ms < 60000 ? `${(ms / 1000).toFixed(1)} s` : `${Math.floor(ms / 60000)}m ${Math.round((ms % 60000) / 1000)}s`);

function FeedChip({ live }) {
  const f = live.feed || {};
  const stream = live.source === 'STREAM';
  const age = f.lastMessageAgeMs ?? -1;
  const tone = stream && age >= 0 && age < 1500 ? 'green' : live.source === 'REST' ? 'amber' : 'muted';
  return (
    <Pill tone={tone} live={tone === 'green'}>
      {stream ? 'WebSocket' : live.source === 'REST' ? 'REST fallback' : 'Feed idle'}
      {stream && ` · ${num(f.ticksPerSecond, 0)} ticks/s · ${age < 0 ? '—' : `${age} ms`}`}
    </Pill>
  );
}

function Leg({ l }) {
  const buy = l.side === 'BUY';
  return (
    <div className="flex items-center justify-between text-xs py-0.5">
      <span className="flex items-center gap-2 min-w-0">
        <span className={`font-bold w-9 ${buy ? 't-green' : 't-red'}`}>{l.side}</span>
        <span className="t-text-2 truncate">{l.symbol}</span>
      </span>
      <span className="font-mono t-text">{num(l.price)}</span>
    </div>
  );
}

function TicketCard({ d, threshold, confirmMs }) {
  const pct = Math.min(100, ((d.ageMs || 0) / (confirmMs || 1500)) * 100);
  return (
    <div className="panel panel-pad" style={{ borderLeft: `4px solid ${COLORS[d.detector]}`, opacity: d.confirmed ? 1 : 0.75 }}>
      <div className="flex items-start justify-between gap-3">
        <div className="min-w-0">
          <div className="label flex items-center gap-2">
            {NAMES[d.detector]}
            {d.confirmed ? <Pill tone="green" live>Confirmed</Pill> : <Pill tone="amber">Confirming {Math.round(pct)}%</Pill>}
          </div>
          <div className="font-bold t-text truncate">{d.description} <span className="t-muted font-normal">{d.details?.expiry}</span></div>
        </div>
        <div className="text-right shrink-0">
          <div className="text-2xl font-extrabold t-green">{inr(d.netTotal)}</div>
          <div className="text-xs t-muted">net after all charges</div>
        </div>
      </div>
      <div className="mt-3 border-t pt-2" style={{ borderColor: 'var(--panel-border)' }}>
        {(d.legs || []).map((l) => <Leg key={l.symbol + l.side} l={l} />)}
      </div>
      <div className="mt-3 flex flex-wrap gap-x-4 gap-y-1 text-xs t-muted">
        <span><b className="t-text">{d.lots}</b> lots (book depth)</span>
        <span><b className="t-text">{num(d.edgePts)}</b> pts edge</span>
        <span><b className="t-text">{inr(d.netPerLot)}</b> / lot</span>
        <span>open <b className="t-text">{ageText(d.ageMs || 0)}</b></span>
        <span>bar {inr(threshold)}</span>
      </div>
    </div>
  );
}

function NearMiss({ name, rows, threshold }) {
  const best = rows?.[0];
  return (
    <div className="panel panel-pad">
      <div className="flex justify-between items-baseline">
        <div className="font-semibold t-text">{NAMES[name]}</div>
        <div className="text-xs t-muted">needs {inr(threshold)}</div>
      </div>
      {!best ? (
        <div className="text-xs t-muted mt-3">No gap above zero before charges.</div>
      ) : (
        <>
          <div className="mt-2 flex justify-between text-sm">
            <span className="t-text-2 truncate pr-2">{best.description} <span className="t-muted">{best.details?.expiry}</span></span>
            <span className={`font-mono ${pnlClass(best.netTotal)}`}>{inr(best.netTotal)}</span>
          </div>
          <div className="mt-2"><Progress value={Math.max(0, best.netTotal)} max={threshold} tone={best.netTotal > threshold * 0.6 ? 'amber' : 'accent'} /></div>
          <div className="text-xs t-muted mt-1">
            {best.netTotal > 0 ? `${Math.round((best.netTotal / threshold) * 100)}% of the bar` : 'charges exceed the gap'} · {best.lots} lots · {num(best.edgePts)} pts
          </div>
          {rows.slice(1).map((r) => (
            <div key={r.key} className="flex justify-between text-xs t-muted mt-1">
              <span className="truncate pr-2">{r.description}</span><span className="font-mono">{inr(r.netTotal)}</span>
            </div>
          ))}
        </>
      )}
    </div>
  );
}

function Timeline({ rows, thresholds }) {
  if (!rows?.length) return <Empty>No opportunity above the bar yet today.</Empty>;
  const series = Object.keys(NAMES).map((k) => ({ k, data: rows.filter((r) => r.detector === k).map((r) => ({ ...r, hour: Number(r.hour), net: Number(r.net), seconds: Number(r.seconds) })) })).filter((s) => s.data.length);
  const fmtH = (h) => `${String(Math.floor(h)).padStart(2, '0')}:${String(Math.round((h % 1) * 60)).padStart(2, '0')}`;
  return (
    <div style={{ height: 260 }}>
      <ResponsiveContainer>
        <ScatterChart margin={{ top: 10, right: 16, bottom: 4, left: 8 }}>
          <CartesianGrid stroke="var(--panel-border)" />
          <XAxis type="number" dataKey="hour" domain={[9.25, 15.5]} tickFormatter={fmtH} stroke="var(--muted)" fontSize={11} />
          <YAxis type="number" dataKey="net" stroke="var(--muted)" fontSize={11} tickFormatter={(v) => `₹${v >= 1000 ? `${(v / 1000).toFixed(1)}k` : v}`} />
          <ZAxis type="number" dataKey="seconds" range={[30, 400]} />
          <ReferenceLine y={thresholds?.CONVERSION} stroke="var(--green)" strokeDasharray="4 4" />
          <ReferenceLine y={thresholds?.BOX} stroke="var(--accent)" strokeDasharray="4 4" />
          <Tooltip
            cursor={{ strokeDasharray: '3 3' }}
            content={({ payload }) => {
              const p = payload?.[0]?.payload;
              if (!p) return null;
              return (
                <div className="panel panel-pad text-xs">
                  <div className="font-bold t-text">{p.description}</div>
                  <div className="t-muted">{NAMES[p.detector]} · {p.at}</div>
                  <div className="t-green font-bold">{inr(p.net)}</div>
                  <div className="t-muted">open {p.seconds}s</div>
                </div>
              );
            }}
          />
          {series.map((s) => (
            <Scatter key={s.k} name={NAMES[s.k]} data={s.data} fill={COLORS[s.k]}>
              {s.data.map((r, i) => <Cell key={i} fillOpacity={r.seconds >= 1.5 ? 0.9 : 0.3} />)}
            </Scatter>
          ))}
        </ScatterChart>
      </ResponsiveContainer>
    </div>
  );
}

function Trades({ rows }) {
  if (!rows?.length) return <Empty>No paper executions yet. Each opportunity above the bar is re-priced after the execution delay and logged here.</Empty>;
  return (
    <div className="overflow-x-auto">
      <table className="table-crystal text-sm">
        <thead><tr><th>Time</th><th>Trade</th><th className="text-right">Lots</th><th className="text-right">Seen</th><th className="text-right">Got</th><th>Result</th></tr></thead>
        <tbody>{rows.map((t) => (
          <tr key={t.id} title={t.legs}>
            <td className="font-mono text-xs">{hhmmss(t.detected_at)}<div className="t-muted">+{t.delay_ms} ms</div></td>
            <td><div className="t-text">{t.description}</div><div className="text-xs t-muted">{NAMES[t.detector]}</div></td>
            <td className="text-right">{t.lots_filled}/{t.lots_seen}</td>
            <td className="text-right font-mono">{inr(t.expected_net)}</td>
            <td className={`text-right font-mono font-bold ${pnlClass(t.realized_net)}`}>{inr(t.realized_net)}</td>
            <td><Pill tone={STATUS_TONE[t.status] || 'muted'}>{t.status}</Pill></td>
          </tr>
        ))}</tbody>
      </table>
    </div>
  );
}

export default function Mispricing() {
  const [days, setDays] = useState(1);
  const lv = useQuery({ queryKey: ['mispricing-live'], queryFn: () => client.get('/mispricing/live').then((r) => r.data), refetchInterval: 1000 });
  const st = useQuery({ queryKey: ['mispricing'], queryFn: () => client.get('/mispricing/status').then((r) => r.data), refetchInterval: 15000 });
  const tl = useQuery({ queryKey: ['mispricing-timeline'], queryFn: () => client.get('/mispricing/timeline').then((r) => r.data), refetchInterval: 15000 });
  const tr = useQuery({ queryKey: ['mispricing-trades', days], queryFn: () => client.get('/mispricing/trades', { params: { days } }).then((r) => r.data), refetchInterval: 5000 });

  if (lv.isLoading) return <div className="t-muted">Loading…</div>;
  if (lv.isError) return <Panel><div className="t-red">{errorText(lv.error)}</div></Panel>;
  const l = lv.data.live || {};
  const set = lv.data.settings || {};
  const th = set.thresholds || {};
  const paper = st.data?.paper || {};
  const today = paper.today || {};
  const period = paper.period || {};
  const det = Object.fromEntries((st.data?.summary?.detectors || []).map((d) => [d.detector, d]));
  const running = l.state === 'RUNNING';
  const opps = l.opportunities || [];
  const fillRate = Number(today.trades) ? Math.round((Number(today.filled) / Number(today.trades)) * 100) : null;

  return (
    <div className="space-y-5">
      {/* hero */}
      <div className="panel panel-pad" style={{ background: 'linear-gradient(135deg, var(--accent-soft), transparent 60%)' }}>
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div>
            <div className="label">NIFTY options · streaming depth · checks 4× a second · paper only</div>
            <h1 className="text-3xl font-extrabold t-text mt-1">Mispricing Monitor</h1>
            <div className="text-sm t-muted mt-1">
              Alerts only when net after brokerage, STT, exchange, stamp, SEBI and GST clears{' '}
              <b className="t-text">{inr(th.CONVERSION)}</b> on a conversion / reversal{set.boxesEnabled ? <> or <b className="t-text">{inr(th.BOX)}</b> on a box</> : ''}, at the size the book actually shows — and only after it holds for {((set.confirmMs ?? 1500) / 1000).toFixed(1)} s, so every leg has refreshed (shorter blips are legs quoted at different moments).
            </div>
          </div>
          <div className="flex flex-wrap gap-2 items-center">
            <Pill tone="accent">PAPER</Pill>
            <Pill tone={running ? 'green' : l.state === 'WAITING' ? 'amber' : 'muted'} live={running}>
              {running ? `Live ${hhmmss(l.at)}` : l.state === 'NOT_STARTED' ? 'Starts 09:15' : l.state === 'CLOSED' ? `Closed · last ${hhmmss(l.at)}` : l.state}
            </Pill>
            {running && <FeedChip live={l} />}
            {l.spot && <Pill tone="muted">NIFTY {num(l.spot)}</Pill>}
            {l.future?.basis != null && <Pill tone="muted">basis {num(l.future.basis)}</Pill>}
          </div>
        </div>
        <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 mt-5">
          <Stat label="Paper P&L today" value={<span className={pnlClass(today.realized)}>{inr(today.realized ?? 0)}</span>} sub={`${today.trades ?? 0} trades · ${today.wins ?? 0} won · ${today.losses ?? 0} lost`} />
          <Stat label="Paper P&L 7 days" value={<span className={pnlClass(period.realized)}>{inr(period.realized ?? 0)}</span>} sub={`expected ${inr(period.expected ?? 0)} when seen`} />
          <Stat label="Fill rate today" value={fillRate == null ? '—' : `${fillRate}%`} sub={`still there ${set.execDelayMs ?? 700} ms after seen`} />
          <Stat label="Live now" value={opps.length} sub={`${l.evaluationsToday ?? 0} checks today · ${l.instruments ?? 0} contracts`} />
        </div>
      </div>
      {l.problem && <div className="panel panel-pad t-amber text-sm">⚠️ {l.problem}</div>}
      {running && l.feed?.problem && l.source !== 'STREAM' && <div className="panel panel-pad t-amber text-xs">Stream: {l.feed.problem}</div>}

      {/* live tickets */}
      <Panel title="Opportunities above the bar — live" right={<span className="text-xs t-muted">updates every second</span>}>
        {opps.length ? (
          <div className="grid gap-4 lg:grid-cols-2">{opps.map((d) => <TicketCard key={d.key} d={d} threshold={th[d.detector]} confirmMs={set.confirmMs} />)}</div>
        ) : (
          <Empty>{running ? 'Nothing clears the bar right now — the closest gaps are below.' : 'The monitor runs 09:15–15:30 on trading days.'}</Empty>
        )}
      </Panel>

      {/* near misses */}
      {running && (
        <div>
          <div className="label mb-2">Closest to the bar right now</div>
          <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
            {(set.boxesEnabled ? ['BOX', 'CONVERSION', 'SETTLEMENT', 'IV_OUTLIER'] : ['CONVERSION', 'SETTLEMENT', 'IV_OUTLIER']).map((k) => <NearMiss key={k} name={k} rows={l.nearMisses?.[k]} threshold={th[k]} />)}
          </div>
        </div>
      )}

      {l.settlement && (
        <Panel title="Expiry settlement (live)">
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 text-sm">
            <Stat label="Live index" value={num(l.settlement.spot)} />
            <Stat label="Average since 15:00" value={num(l.settlement.runningAverage)} sub={`${Math.round(l.settlement.fractionDone * 100)}% of the window`} />
            <Stat label="Expected settlement" value={num(l.settlement.expected)} sub={`± ${num(l.settlement.sd)} (1 sd)`} />
            <Stat label="Live − expected" value={num(l.settlement.spot - l.settlement.expected)} sub="ATM options are off by ~half of this" />
          </div>
        </Panel>
      )}

      <div className="grid gap-5 xl:grid-cols-5">
        <Panel title="Today's opportunities" className="xl:col-span-3" right={<span className="text-xs t-muted">dot size = seconds open · faded = gone before confirmation</span>}>
          <Timeline rows={tl.data} thresholds={th} />
        </Panel>
        <Panel title="By kind (7 days)" className="xl:col-span-2">
          <table className="table-crystal text-sm">
            <thead><tr><th>Kind</th><th className="text-right">Seen</th><th className="text-right">Confirmed</th><th className="text-right">Paper P&L</th></tr></thead>
            <tbody>{['BOX', 'CONVERSION', 'SETTLEMENT', 'MAKER_BOX', 'IV_OUTLIER'].map((k) => {
              const d = det[k] || {};
              const p = (paper.byDetector || []).find((x) => x.detector === k) || {};
              return (
                <tr key={k} title={HOW[k]}>
                  <td><span className="inline-block w-2 h-2 rounded-full mr-2" style={{ background: COLORS[k] }} />{NAMES[k]}</td>
                  <td className="text-right">{d.events ?? 0}</td>
                  <td className="text-right">{d.catchable ?? 0}</td>
                  <td className={`text-right font-mono ${pnlClass(p.realized)}`}>{k === 'IV_OUTLIER' ? '—' : inr(p.realized ?? 0)}</td>
                </tr>
              );
            })}</tbody>
          </table>
          {!set.boxesEnabled && <div className="text-xs t-muted mt-3">Box spreads are switched off: every one above ₹500 on 3 Dec was a stale quote, and real ones are taken by co-located firms in microseconds.</div>}
        </Panel>
      </div>

      <Panel title="Paper executions" right={
        <div className="flex gap-1">{[1, 7].map((d) => <button key={d} className={`pill ${days === d ? 'pill-accent' : 'pill-muted'}`} onClick={() => setDays(d)}>{d === 1 ? 'Today' : '7 days'}</button>)}</div>
      }>
        <div className="text-xs t-muted mb-3">
          Each confirmed opportunity is sent at that moment's prices and re-priced {set.execDelayMs ?? 700} ms after it is seen — buys at the ask, sells at the bid, size limited by the book then. "Got" is what that would really have paid after all charges.
        </div>
        <Trades rows={tr.data} />
      </Panel>

      <Panel title="How it decides">
        <div className="grid gap-4 md:grid-cols-2 text-sm">
          <div className="space-y-2">
            {Object.keys(NAMES).map((k) => (
              <div key={k}><b className="t-text">{NAMES[k]}</b> <span className="t-muted">— bar {inr(th[k])}. {HOW[k]}</span></div>
            ))}
          </div>
          <div className="space-y-1 t-muted">
            <div>Up to <b className="t-text">{set.maxLots}</b> lots, never more than every leg's best price shows.</div>
            <div>Money tied up valued at <b className="t-text">{num((set.rate || 0) * 100, 1)}%</b> a year (liquid fund).</div>
            {set.charges && (
              <div>Charges: brokerage {inr(set.charges.brokeragePerOrder)}/order · STT sell {num(set.charges.sttOptionSell * 100, 3)}% · exercise {num(set.charges.sttExercise * 100, 3)}% · futures sell {num(set.charges.sttFutureSell * 100, 3)}% · exchange {num(set.charges.exchangeOption * 100, 5)}% · GST {num(set.charges.gst * 100, 0)}%.</div>
            )}
            <div>Never places orders.</div>
          </div>
        </div>
      </Panel>
    </div>
  );
}
