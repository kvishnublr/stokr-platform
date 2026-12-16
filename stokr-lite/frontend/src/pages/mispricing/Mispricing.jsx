import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ResponsiveContainer, ScatterChart, Scatter, XAxis, YAxis, ZAxis, Tooltip, CartesianGrid, ReferenceLine, Cell } from 'recharts';
import client from '../../api/client';
import { Empty, Money, Panel, Pill, Progress, Stat } from '../../components/ui';
import { errorText, inr, num, pnlClass } from '../../lib/format';
import TradeBook, { istTime } from './TradeBook';
import Positions from './Positions';
import ExpiryPanel from './ExpiryPanel';
import { AnimatedNumber, Funnel, FeedMeter, GapDayChart, GapGauge, GapHistoryChart, Icon, Kpi, StatusOrb } from './MonitorVisuals';

const NAMES = {
  BOX: 'Box spread',
  CONVERSION: 'Conversion / reversal',
  SETTLEMENT: 'Expiry settlement gap',
  IV_OUTLIER: 'Off the vol smile',
  MAKER_BOX: 'Box via resting limit',
  BAND: 'Band lock (expiry day)',
};
const HOW = {
  BOX: 'Four options that lock K2−K1 at expiry. Risk-free when all legs fill.',
  CONVERSION: 'Option-built future vs the real future. Locked at expiry; futures STT makes it need a bigger gap.',
  SETTLEMENT: 'Expiry day after 15:00: settlement is the 15:00–15:30 average, not the live index.',
  IV_OUTLIER: 'One strike off the fitted smile. Relative value, not risk-free — shown, never paper-traded.',
  MAKER_BOX: 'A virtual limit on the widest leg; filled when the market reaches it.',
  BAND: 'Expiry day: an in-the-money call and an in-the-money put bought together pay exactly the strike gap at settlement; bought for less, the difference is locked. No selling, no exit order.',
};
const COLORS = { BOX: 'var(--accent)', CONVERSION: 'var(--green)', SETTLEMENT: 'var(--amber)', IV_OUTLIER: 'var(--muted)', MAKER_BOX: 'var(--accent-2)', BAND: 'var(--green)' };
const hhmmss = istTime;
const ageText = (ms) => (ms < 1000 ? `${ms} ms` : ms < 60000 ? `${(ms / 1000).toFixed(1)} s` : `${Math.floor(ms / 60000)}m ${Math.round((ms % 60000) / 1000)}s`);

function Leg({ l }) {
  const buy = l.side === 'BUY';
  return (
    <div className="flex items-center justify-between text-xs py-0.5">
      <span className="flex items-center gap-2 min-w-0">
        <span className={`font-bold w-9 ${buy ? 't-green' : 't-red'}`}>{l.side}</span>
        <span className="t-2 truncate">{l.symbol}</span>
      </span>
      <span className="font-mono t-text">{num(l.price)}</span>
    </div>
  );
}

/**
 * How to place it: options first, future last, each as a limit order. The room between the net shown and the minimum
 * is split across the legs as price tolerance, so every limit price still clears the minimum if all legs fill there.
 */
function OrderTicket({ d, threshold, lot }) {
  const legs = d.legs || [];
  const units = (d.lots || 0) * (lot || 65);
  if (!legs.length || !units) return null;
  const roomRs = Math.max(0, (d.netTotal || 0) - (threshold || 0));
  const roomPts = roomRs / units;
  const per = Math.floor((roomPts / legs.length) * 20) / 20;   // whole 0.05 ticks per leg, rounded down
  const ordered = [...legs.filter((l) => !/FUT$/.test(l.symbol)), ...legs.filter((l) => /FUT$/.test(l.symbol))];
  return (
    <div className="mt-3 rounded-lg p-2" style={{ background: 'var(--panel-2)' }}>
      <div className="flex justify-between text-[11px] t-muted mb-1">
        <span className="font-bold uppercase tracking-wider">How to place it · {d.lots} lots = {units} qty each</span>
        <span>room {inr(roomRs)} = {num(roomPts, 2)} pts total</span>
      </div>
      {ordered.map((l, i) => {
        const buy = l.side === 'BUY';
        const limit = buy ? l.price + per : l.price - per;
        return (
          <div key={l.symbol} className="flex justify-between text-xs font-mono py-0.5">
            <span><span className="t-muted">{i + 1}.</span> <b className={buy ? 't-green' : 't-red'}>{l.side}</b> {l.symbol}</span>
            <span>limit {buy ? '≤' : '≥'} <b className="t-text">{num(limit, 2)}</b> <span className="t-muted">(now {num(l.price, 2)})</span></span>
          </div>
        );
      })}
      <div className="text-[10px] t-muted mt-1">
        {per > 0 ? `Up to ${num(per, 2)} pts worse per leg still leaves ≥ ${inr(threshold)} after all charges.` : 'No room for slippage: any worse fill drops it below the minimum.'} Options first (thinner books), future last; if a leg does not fill, cancel the rest and close what filled.
      </div>
    </div>
  );
}

function TicketCard({ d, threshold, confirmMs, lot }) {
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
      <OrderTicket d={d} threshold={threshold} lot={lot} />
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
            <span className="t-2 truncate pr-2">{best.description} <span className="t-muted">{best.details?.expiry}</span></span>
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

function Timeline({ rows, thresholds, boxes }) {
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
          {boxes && <ReferenceLine y={thresholds?.BOX} stroke="var(--accent)" strokeDasharray="4 4" />}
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

const TABS = [
  ['live', 'Live', Icon.bolt],
  ['results', 'Results', Icon.wallet],
  ['gap', 'Gap history', Icon.gauge],
  ['expiry', 'Expiry day', Icon.clock],
  ['how', 'How it works', Icon.layers],
];
const ON = { BOX: 'boxesEnabled' };

function useTab() {
  const [tab, setTab] = useState(() => {
    try { return localStorage.getItem('mp-tab') || 'live'; } catch { return 'live'; }
  });
  useEffect(() => {
    try { localStorage.setItem('mp-tab', tab); } catch { /* private window */ }
  }, [tab]);
  return [tab, setTab];
}

/** Points the gap must reach for a reversal to clear its minimum at ~5 lots, after ~Rs 150 of charges a lot. */
const needPts = (min) => Math.round((((Number(min) || 1500) / 5 + 150) / 65) * 2) / 2;

export default function Mispricing() {
  const [tab, setTab] = useTab();
  const lv = useQuery({ queryKey: ['mispricing-live'], queryFn: () => client.get('/mispricing/live').then((r) => r.data), refetchInterval: 1000 });
  const st = useQuery({ queryKey: ['mispricing'], queryFn: () => client.get('/mispricing/status').then((r) => r.data), refetchInterval: 15000 });
  const tl = useQuery({ queryKey: ['mispricing-timeline'], queryFn: () => client.get('/mispricing/timeline').then((r) => r.data), refetchInterval: 15000, enabled: tab === 'live' });
  const bk = useQuery({ queryKey: ['mispricing-book', 7], queryFn: () => client.get('/mispricing/book', { params: { days: 7 } }).then((r) => r.data), refetchInterval: 15000 });
  const pq = useQuery({ queryKey: ['mispricing-positions'], queryFn: () => client.get('/mispricing/positions', { params: { days: 30 } }).then((r) => r.data), refetchInterval: 10000 });
  const gd = useQuery({ queryKey: ['mispricing-gap-day'], queryFn: () => client.get('/mispricing/gap').then((r) => r.data), refetchInterval: 60000 });
  const gh = useQuery({ queryKey: ['mispricing-gap-history'], queryFn: () => client.get('/mispricing/gap-history', { params: { days: 120 } }).then((r) => r.data), refetchInterval: 300000, enabled: tab === 'gap' });

  if (lv.isLoading) return <div className="t-muted">Loading…</div>;
  if (lv.isError) return <Panel><div className="t-red">{errorText(lv.error)}</div></Panel>;
  const l = lv.data.live || {};
  const set = lv.data.settings || {};
  const th = set.thresholds || {};
  const today = st.data?.paper?.today || {};
  const det = Object.fromEntries((st.data?.summary?.detectors || []).map((d) => [d.detector, d]));
  const running = l.state === 'RUNNING';
  const opps = l.opportunities || [];
  const need = needPts(th.CONVERSION);
  const book = bk.data?.summary || {};
  const capital = bk.data?.settings?.capital;
  const validated = Number(book.feasibleCashAtExpiry ?? book.feasibleNet ?? 0);
  const openPos = (pq.data?.positions || []).filter((p) => p.status === 'OPEN');
  const lockedOpen = openPos.reduce((a, p) => a + Number(p.hold_cash || 0), 0);
  // live minutes while running; the last recorded day otherwise
  const liveRows = (l.gap?.today || []).map(([t, mid, exec]) => ({ t: String(t).slice(0, 5), mid, exec }));
  const dayRows = running && liveRows.length ? liveRows : (gd.data?.minutes || []).map((r) => ({
    t: r.t,
    mid: r.mid == null ? null : Number(r.mid),
    exec: r.exec == null ? null : Number(r.exec),
  }));
  const gapNow = l.gap || (dayRows.length ? { mid: dayRows[dayRows.length - 1].mid, bestExec: dayRows[dayRows.length - 1].exec } : null);

  return (
    <div className="space-y-5">
      {/* hero */}
      <div className="panel panel-pad mp-hero mp-up">
        <div className="flex flex-wrap items-center justify-between gap-5">
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h1 className="text-3xl font-extrabold t-text">Mispricing Monitor</h1>
              <Pill tone="accent">PAPER</Pill>
            </div>
            <div className="text-sm t-muted mt-1">Finds NIFTY futures priced below their options and locks the difference until expiry. Never places real orders.</div>
            <div className="flex flex-wrap gap-2 mt-3 text-xs">
              {l.spot && <Pill tone="muted">NIFTY <b className="t-text num ml-1">{num(l.spot)}</b></Pill>}
              {l.future?.basis != null && <Pill tone="muted">future basis <b className="t-text num ml-1">{num(l.future.basis)}</b></Pill>}
              <Pill tone="green">min profit {inr(th.CONVERSION)} per trade</Pill>
            </div>
          </div>
          <div className="flex flex-wrap items-center gap-6">
            <StatusOrb state={l.state} problem={l.problem} session={lv.data?.session} receivedAt={lv.dataUpdatedAt} />
            <FeedMeter live={running ? l : null} />
          </div>
        </div>
      </div>

      {l.problem && <div className="panel panel-pad t-amber text-sm flex items-center gap-2"><span className="w-5 h-5">{Icon.bolt}</span>{l.problem}</div>}
      {running && l.spotFrozen && <div className="panel panel-pad t-amber text-sm">NIFTY hasn't moved for {l.spotUnchangedSeconds}s — the index feed looks frozen, so expiry-day trades are paused.</div>}

      {/* KPIs */}
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
        <Kpi icon={Icon.wallet} label="Validated P&L · 7 days" value={validated} format={(v) => inr(v)} tone={validated >= 0 ? 'var(--green)' : 'var(--red)'}
          caption={capital ? `with ${inr(capital)} capital · after all charges` : 'after all charges'} />
        <Kpi icon={Icon.gauge} label="Gap now" value={gapNow?.mid == null ? '—' : gapNow.mid} format={(v) => `${v >= 0 ? '+' : ''}${num(v, 1)} pts`}
          tone={gapNow?.bestExec >= need ? 'var(--green)' : 'var(--accent)'} caption={`a trade needs about ${need} pts`} />
        <Kpi icon={Icon.layers} label="Open positions" value={openPos.length} tone="var(--accent-2)"
          caption={openPos.length ? `${inr(lockedOpen)} locked until expiry` : 'nothing held right now'} />
        <Kpi icon={Icon.radar} label="Signals today" value={Number(today.trades || 0)} tone="var(--amber)"
          caption={`${l.evaluationsToday ?? 0} checks · ${opps.length} live now`} />
      </div>

      {/* tabs */}
      <div className="mp-tabs">
        {TABS.map(([k, label, icon]) => (
          <button key={k} type="button" className={`mp-tab ${tab === k ? 'on' : ''}`} onClick={() => setTab(k)}>
            <span className="w-4 h-4">{icon}</span>{label}
            {k === 'live' && opps.length > 0 && <span className="mp-badge">{opps.length}</span>}
          </button>
        ))}
      </div>

      <div key={tab} className="space-y-5 mp-up">
        {tab === 'live' && (
          <>
            <div className="grid gap-5 lg:grid-cols-5">
              <Panel title="Reversal gap" className="lg:col-span-2" right={<span className="text-xs t-muted">{l.gap ? `${l.gap.strikes} strikes · expiry ${String(l.gap.expiry).slice(5)}` : 'last recorded'}</span>}>
                <GapGauge gap={gapNow} need={need} />
              </Panel>
              <Panel title={running ? 'Gap through today' : `Gap on ${gd.data?.day || 'the last session'}`} className="lg:col-span-3"
                right={<span className="text-xs t-muted"><span className="t-accent">■</span> market level · <span className="t-green">—</span> best tradeable</span>}>
                <GapDayChart rows={dayRows} need={need} />
              </Panel>
            </div>

            <Panel title="Trades ready now" right={opps.length ? <span className="text-xs t-green font-bold">{opps.length} above the bar</span> : null}>
              {opps.length ? (
                <div className="grid gap-4 lg:grid-cols-2">{opps.map((d) => <div key={d.key} className="mp-up"><TicketCard d={d} threshold={th[d.detector]} confirmMs={set.confirmMs} lot={l.lot} /></div>)}</div>
              ) : (
                <div className="flex flex-col items-center py-8 gap-2">
                  <span className="w-10 h-10 t-muted">{Icon.radar}</span>
                  <div className="font-bold t-text">{running ? 'Scanning — nothing clears the bar yet' : 'Market closed'}</div>
                  <div className="text-sm t-muted">{running ? 'The closest candidates are below.' : 'Trades appear here between 09:15 and 15:30.'}</div>
                </div>
              )}
            </Panel>

            {running && (
              <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
                {(set.boxesEnabled ? ['BOX', 'CONVERSION', 'SETTLEMENT', 'IV_OUTLIER'] : ['CONVERSION', 'SETTLEMENT', 'IV_OUTLIER']).map((k) => <NearMiss key={k} name={k} rows={l.nearMisses?.[k]} threshold={th[k]} />)}
              </div>
            )}

            <Panel title="Today's signals" right={<span className="text-xs t-muted">dot size = seconds it lasted</span>}>
              <Timeline rows={tl.data} thresholds={th} boxes={Boolean(set.boxesEnabled)} />
            </Panel>
          </>
        )}

        {tab === 'results' && (
          <>
            <div className="grid gap-5 lg:grid-cols-5">
              <Panel title="From signal to trade · 7 days" className="lg:col-span-2">
                <Funnel counts={book.counts} />
                <div className="text-xs t-muted mt-3">Only trades that pass every check and fit the capital count in the P&L.</div>
              </Panel>
              <div className="lg:col-span-3"><Positions live={l} /></div>
            </div>
            <TradeBook costs={set.charges} />
          </>
        )}

        {tab === 'gap' && (
          <Panel title="Is the gap there every day?" right={<span className="text-xs t-muted">needs {need} pts to trade</span>}>
            {gh.data?.days?.length ? (
              <>
                <GapHistoryChart days={gh.data.days} need={need} />
                <div className="grid grid-cols-3 gap-3 mt-4 text-center">
                  <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}><div className="label">Days recorded</div><div className="text-2xl font-extrabold num t-text"><AnimatedNumber value={gh.data.days.length} /></div></div>
                  <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}><div className="label">Days tradeable</div><div className="text-2xl font-extrabold num t-green"><AnimatedNumber value={gh.data.days.filter((d) => Number(d.minutes_tradeable) > 0).length} /></div></div>
                  <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}><div className="label">Typical gap</div><div className="text-2xl font-extrabold num t-accent">{num(gh.data.days.map((d) => Number(d.median)).sort((a, b) => a - b)[Math.floor(gh.data.days.length / 2)], 1)} pts</div></div>
                </div>
              </>
            ) : (
              <div className="flex flex-col items-center py-10 gap-2 text-center">
                <span className="w-12 h-12 t-accent">{Icon.gauge}</span>
                <div className="font-bold t-text">Recording starts with the next session</div>
                <div className="text-sm t-muted max-w-md">Every minute the market is open, the gap between the NIFTY future and its options is saved. After a few weeks this shows whether the trade is there every day and every month — the question that decides whether it is worth real capital.</div>
              </div>
            )}
          </Panel>
        )}

        {tab === 'expiry' && (
          <>
            {l.settlement && (
              <Panel title="Settlement window (live)">
                <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 text-sm">
                  <Stat label="Live index" value={num(l.settlement.spot)} />
                  <Stat label="Average since 15:00" value={num(l.settlement.runningAverage)} sub={`${Math.round(l.settlement.fractionDone * 100)}% of the window`} />
                  <Stat label="Expected settlement" value={num(l.settlement.expected)} sub={`± ${num(l.settlement.sd)}`} />
                  <Stat label="Live − expected" value={num(l.settlement.spot - l.settlement.expected)} />
                </div>
              </Panel>
            )}
            <ExpiryPanel />
          </>
        )}

        {tab === 'how' && (
          <>
            <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
              {Object.keys(NAMES).map((k, i) => {
                const enabled = ON[k] ? Boolean(set[ON[k]]) && k !== 'MAKER_BOX' : k !== 'MAKER_BOX';
                const d = det[k] || {};
                return (
                  <div key={k} className="panel panel-pad mp-up" style={{ borderTop: `4px solid ${COLORS[k]}`, animationDelay: `${i * 60}ms`, opacity: enabled ? 1 : 0.6 }}>
                    <div className="flex justify-between items-center">
                      <div className="font-bold t-text">{NAMES[k]}</div>
                      <Pill tone={enabled ? 'green' : 'muted'}>{enabled ? 'on' : 'off'}</Pill>
                    </div>
                    <div className="text-sm t-muted mt-2">{HOW[k]}</div>
                    <div className="flex justify-between text-xs mt-3">
                      <span className="t-muted">min profit <b className="t-text">{th[k] != null ? inr(th[k]) : '—'}</b></span>
                      <span className="t-muted">7 days: <b className="t-text">{d.events ?? 0}</b> seen · <b className="t-text">{d.catchable ?? 0}</b> held ≥ 1.5 s</span>
                    </div>
                  </div>
                );
              })}
            </div>
            <Panel title="Rules">
              <div className="grid gap-3 md:grid-cols-2 text-sm">
                {[
                  ['Size', `Up to ${set.maxLots} lots, never more than every leg's best price shows.`],
                  ['Confirmation', `Must hold ${((set.confirmMs ?? 1500) / 1000).toFixed(1)} s and every leg must refresh — blips from stale quotes are ignored.`],
                  ['Execution test', `Each trade is re-priced ${set.execDelayMs ?? 700} ms later, like a real order would be.`],
                  ['Money', `Margin can sit in a liquid ETF earning ~${num((set.rate || 0) * 100, 1)}% a year.`],
                ].map(([t, x]) => (
                  <div key={t} className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}><div className="label">{t}</div><div className="t-2 mt-1">{x}</div></div>
                ))}
              </div>
              {set.charges && (
                <div className="text-xs t-muted mt-3">Charges counted: brokerage {inr(set.charges.brokeragePerOrder)}/order · STT sell {num(set.charges.sttOptionSell * 100, 3)}% · exercise {num(set.charges.sttExercise * 100, 3)}% · futures sell {num(set.charges.sttFutureSell * 100, 3)}% · exchange {num(set.charges.exchangeOption * 100, 5)}% · GST {num(set.charges.gst * 100, 0)}%.</div>
              )}
            </Panel>
          </>
        )}
      </div>
    </div>
  );
}
