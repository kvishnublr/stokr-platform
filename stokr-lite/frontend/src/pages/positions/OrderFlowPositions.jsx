// Positions › Order flow: supply / demand on NIFTY and BANKNIFTY futures with order-flow confirmation. PAPER ONLY.
// Live bias (price + open interest), major-level supply/demand ladder with proximity highlights, live 4-rule setup radar,
// buying vs selling pressure bar, open paper trade risk/reward bar, today's decisions, paper trades, rules & backtest.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';

const BIAS = {
  LONG_BUILDUP: ['New buyers entering', 'var(--green, #16a34a)', 'LONG BUILD-UP'],
  SHORT_COVERING: ['Sellers exiting', 'var(--green, #16a34a)', 'SHORT COVERING'],
  SHORT_BUILDUP: ['New sellers entering', 'var(--red, #dc2626)', 'SHORT BUILD-UP'],
  LONG_UNWINDING: ['Buyers exiting', 'var(--red, #dc2626)', 'LONG UNWINDING'],
  NEUTRAL: ['No clear side', 'var(--muted, #64748b)', 'NEUTRAL'],
};

const LEVEL_META = {
  PDH: { label: 'Prev Day High', tier: 'MAJOR', tag: 'PREV DAY', color: '#e11d48', major: true },
  PDL: { label: 'Prev Day Low', tier: 'MAJOR', tag: 'PREV DAY', color: '#059669', major: true },
  P_POC: { label: 'Prev Day POC', tier: 'MAJOR', tag: 'VOL CORE', color: '#0ea5e9', major: true },
  CALL_OI: { label: 'Max Call OI Wall', tier: 'MAJOR', tag: 'OI WALL', color: '#f43f5e', major: true },
  PUT_OI: { label: 'Max Put OI Wall', tier: 'MAJOR', tag: 'OI WALL', color: '#10b981', major: true },
  VWAP: { label: 'Session VWAP', tier: 'MAJOR', tag: 'PIVOT', color: '#8b5cf6', major: true },
  OR_HIGH: { label: 'Opening Range High', tier: 'KEY', tag: 'OR BREAKOUT', color: '#f59e0b', major: false },
  OR_LOW: { label: 'Opening Range Low', tier: 'KEY', tag: 'OR BREAKDOWN', color: '#f59e0b', major: false },
  P_VAH: { label: 'Value Area High', tier: 'SECONDARY', tag: '70% VA', color: '#64748b', major: false },
  P_VAL: { label: 'Value Area Low', tier: 'SECONDARY', tag: '70% VA', color: '#64748b', major: false },
};

function signed(v) {
  const n = Number(v || 0);
  return (n > 0 ? '+' : n < 0 ? '−' : '') + inr(Math.abs(n)).replace('-', '');
}

function Tile({ label, value, sub, money, i = 0, suffix = '' }) {
  const n = Number(value || 0);
  const rawNum = Number.isFinite(Number(value));
  return (
    <div className="rounded-2xl p-4 mp-up stokr-card-lift" style={{ animationDelay: `${i * 60}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="label">{label}</div>
      <div className={`text-2xl font-extrabold num mt-1 ${money ? pnlClass(n) : 't-text'}`}>
        {money ? <AnimatedNumber value={n} format={(x) => signed(Math.round(x))} />
          : rawNum && value !== '' && value !== null ? <><AnimatedNumber value={n} format={(x) => num(Math.round(x))} />{suffix}</>
            : value}
      </div>
      <div className="text-[11px] t-muted mt-0.5">{sub}</div>
    </div>
  );
}

function FlowBar({ buy, sell, live }) {
  const b = Number(buy || 0), s = Number(sell || 0), t = b + s;
  const pb = t ? (b / t) * 100 : 50;
  const delta = b - s;
  return (
    <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="flex flex-wrap justify-between items-center text-[11px] mb-1.5 gap-2">
        <span className="font-bold t-green">Buying {t ? Math.round(pb) : '–'}% <span className="font-normal t-muted">({num(b)})</span></span>
        {t > 0 && (
          <span className={`text-[10px] font-extrabold px-2 py-0.5 rounded-full ${delta >= 0 ? 't-green' : 't-red'}`}
            style={{ background: delta >= 0 ? 'var(--green-soft)' : 'var(--red-soft)' }}>
            Net Δ {delta >= 0 ? '+' : '−'}{num(Math.abs(delta))}
          </span>
        )}
        <span className="font-bold t-red">Selling {t ? Math.round(100 - pb) : '–'}% <span className="font-normal t-muted">({num(s)})</span></span>
      </div>
      <div className={`h-3 rounded-full overflow-hidden flex ${live ? 'stokr-flow-shine' : ''}`} style={{ background: 'var(--panel-border)' }}>
        <div style={{ width: `${pb}%`, background: 'linear-gradient(90deg, #059669, #10b981)', transition: 'width .6s ease' }} />
        <div style={{ width: `${100 - pb}%`, background: 'linear-gradient(90deg, #f43f5e, #dc2626)', transition: 'width .6s ease' }} />
      </div>
      <div className="text-[10px] t-muted mt-1.5">Estimated from ~1 s snapshots (quote rule + tick rule, not every exchange trade)</div>
    </div>
  );
}

function DayRange({ low, high, ltp, vwap }) {
  if (!low || !high || !ltp || high <= low) return null;
  const span = high - low;
  const pct = Math.max(2, Math.min(98, ((ltp - low) / span) * 100));
  const vwapPct = vwap && vwap >= low && vwap <= high ? ((vwap - low) / span) * 100 : null;
  return (
    <div className="text-[11px]">
      <div className="flex justify-between t-muted mb-1 num">
        <span>Day Low <b className="t-text">{num(low)}</b></span>
        <span className="text-[10px] uppercase tracking-wider">Range {num(span, 0)} pts</span>
        <span>Day High <b className="t-text">{num(high)}</b></span>
      </div>
      <div className="h-2 rounded-full relative" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
        <div className="absolute inset-y-0 left-0 rounded-full" style={{ width: `${pct}%`, background: 'linear-gradient(90deg, var(--accent-soft), var(--accent))', transition: 'width .5s ease' }} />
        {vwapPct != null && <span title={`VWAP ${num(vwap)}`} className="absolute top-1/2 -translate-y-1/2 w-1 h-3.5 rounded-full" style={{ left: `${vwapPct}%`, background: '#8b5cf6' }} />}
        <span className="absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-3 h-3 rounded-full border-2 border-white" style={{ left: `${pct}%`, background: 'var(--accent)', boxShadow: '0 0 8px var(--accent)', transition: 'left .5s ease' }} />
      </div>
    </div>
  );
}

function SetupRadar({ x }) {
  const vwapOk = x.ltp && x.vwap ? (x.ltp >= x.vwap ? 'BULL' : 'BEAR') : null;
  const bias = x.bias || 'NEUTRAL';
  const biasBull = bias === 'LONG_BUILDUP' || bias === 'SHORT_COVERING';
  const biasBear = bias === 'SHORT_BUILDUP' || bias === 'LONG_UNWINDING';
  const delta = x.lastBarDeltaPct;
  const deltaStrong = delta != null && Math.abs(delta) >= 10;
  const volX = x.lastBarVolX;
  const volStrong = volX != null && volX >= 1.3;
  const chip = (title, val, tone) => (
    <div className="rounded-xl px-2.5 py-2 text-[11px]" style={{
      background: tone === 'green' ? 'var(--green-soft)' : tone === 'red' ? 'var(--red-soft)' : 'var(--panel-2)',
      border: `1px solid ${tone === 'green' ? 'color-mix(in srgb, var(--green) 30%, transparent)' : tone === 'red' ? 'color-mix(in srgb, var(--red) 30%, transparent)' : 'var(--panel-border)'}`,
    }}>
      <div className="text-[9px] font-bold uppercase tracking-wider t-muted">{title}</div>
      <div className={`font-extrabold num truncate ${tone === 'green' ? 't-green' : tone === 'red' ? 't-red' : 't-text'}`}>{val}</div>
    </div>
  );
  return (
    <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
      {chip('1. VWAP trend', vwapOk === 'BULL' ? `Above (+${num(x.ltp - x.vwap, 0)})` : vwapOk === 'BEAR' ? `Below (${num(x.ltp - x.vwap, 0)})` : '—', vwapOk === 'BULL' ? 'green' : vwapOk === 'BEAR' ? 'red' : 'muted')}
      {chip('2. 15m OI bias', bias.replace('_', ' '), biasBull ? 'green' : biasBear ? 'red' : 'muted')}
      {chip('3. Bar Δ (≥±10%)', delta != null ? `${delta >= 0 ? '+' : ''}${delta}%` : '—', deltaStrong ? (delta > 0 ? 'green' : 'red') : 'muted')}
      {chip('4. Volume (≥1.3x)', volX != null ? `${volX}x` : '—', volStrong ? 'green' : 'muted')}
    </div>
  );
}

function OpenPositionCard({ o }) {
  const mark = Number(o.mark || o.entry);
  const lo = Math.min(o.stop, o.target), hi = Math.max(o.stop, o.target);
  const pos = hi > lo ? Math.max(0, Math.min(100, ((mark - lo) / (hi - lo)) * 100)) : 50;
  return (
    <div className="rounded-2xl p-3.5 mp-up" style={{ background: 'color-mix(in srgb, var(--accent) 8%, var(--panel-2))', border: '1px solid var(--accent)' }}>
      <div className="flex items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <Pill tone={o.side === 'LONG' ? 'green' : 'red'} live>{o.side}</Pill>
          <span className="font-extrabold text-sm t-text">at {o.level}</span>
        </div>
        <div className={`text-lg font-black num ${pnlClass(o.unrealized)}`}>
          {o.unrealized != null ? <AnimatedNumber value={o.unrealized} format={(v) => signed(Math.round(v))} /> : '—'}
        </div>
      </div>
      <div className="text-[11px] t-muted num mt-1">
        entry <b>{num(o.entry)}</b> · stop <b>{num(o.stop)}</b> · target <b>{num(o.target)}</b> · mark <b>{o.mark ? num(o.mark) : '—'}</b>
        {o.chargesEst != null && <span> · est. charges {inr(o.chargesEst)}</span>}
      </div>
      <div className="mt-2.5">
        <div className="flex justify-between text-[10px] t-muted num mb-1">
          <span>{o.side === 'LONG' ? `Stop ${num(o.stop)}` : `Target ${num(o.target)}`}</span>
          <span>{o.side === 'LONG' ? `Target ${num(o.target)}` : `Stop ${num(o.stop)}`}</span>
        </div>
        <div className="h-2 rounded-full relative overflow-hidden" style={{ background: 'var(--panel)' }}>
          <div className="h-full rounded-full mp-grow" style={{ width: `${pos}%`, background: 'linear-gradient(90deg, var(--red), var(--accent), var(--green))' }} />
        </div>
      </div>
    </div>
  );
}

function Ladder({ levels, ltp, open }) {
  if (!levels?.length) return <div className="text-xs t-muted py-2">Levels load at the open (previous day profile from Kite).</div>;
  const rows = [...levels];
  const px = Number(ltp || 0);
  let placed = false;
  const out = [];
  rows.forEach((l) => {
    if (!placed && px && px >= l.price) {
      out.push({ me: true });
      placed = true;
    }
    out.push(l);
  });
  if (!placed && px) out.push({ me: true });

  return (
    <div className="space-y-1 text-xs">
      {out.map((l, i) => {
        if (l.me) {
          return (
            <div key={`me${i}`} className="flex items-center justify-between px-3 py-2 rounded-xl font-extrabold text-white stokr-spot-beam my-1">
              <div className="flex items-center gap-2">
                <span className="w-2.5 h-2.5 rounded-full bg-white dot-live" />
                <span>PRICE NOW</span>
                <span className="text-[10px] font-semibold opacity-80 hidden sm:inline">· Supply above / Demand below</span>
              </div>
              <span className="text-sm num">{num(px)}</span>
            </div>
          );
        }
        const meta = LEVEL_META[l.name] || { label: l.name, tag: l.tier || 'LEVEL', color: 'var(--muted)', major: l.tier === 'MAJOR' };
        const diff = px ? l.price - px : null;
        const distPct = px ? Math.abs(diff) / px : null;
        const isTrigger = distPct != null && distPct <= 0.0003;
        const isNear = distPct != null && distPct <= 0.0008;
        const above = diff != null ? diff > 0 : null;
        const isMajor = meta.major || l.tier === 'MAJOR';
        const isEntry = open && open.level === l.name;
        const accentColor = meta.color;
        return (
          <div key={l.name + i}
            className={`flex items-center justify-between gap-2 px-3 py-1.5 rounded-xl transition ${isNear ? 'stokr-level-hot' : ''}`}
            style={{
              background: isMajor
                ? `color-mix(in srgb, ${accentColor} 10%, var(--panel-2))`
                : 'var(--panel-2)',
              border: `1px solid ${isNear ? 'var(--amber)' : isMajor ? `color-mix(in srgb, ${accentColor} 32%, transparent)` : 'var(--panel-border)'}`,
              borderLeft: `4px solid ${isNear ? 'var(--amber)' : accentColor}`,
            }}>
            <div className="flex flex-wrap items-center gap-1.5 min-w-0">
              <span className={`font-extrabold ${isMajor ? 't-text' : 't-2'}`}>{l.name}</span>
              <span className="text-[11px] t-muted hidden sm:inline">· {meta.label}</span>
              <span className="text-[9px] font-extrabold px-1.5 py-0.5 rounded-full uppercase tracking-wide"
                style={{ background: `color-mix(in srgb, ${accentColor} 16%, transparent)`, color: accentColor }}>
                {meta.tag}
              </span>
              {above != null && (
                <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full"
                  style={{ background: above ? 'var(--red-soft)' : 'var(--green-soft)', color: above ? 'var(--red)' : 'var(--green)' }}>
                  {above ? 'SUPPLY' : 'DEMAND'}
                </span>
              )}
              {isNear && (
                <span className="text-[9px] font-extrabold px-1.5 py-0.5 rounded-full inline-flex items-center gap-1"
                  style={{ background: 'var(--amber-soft)', color: 'var(--amber)' }}>
                  <span className="w-1.5 h-1.5 rounded-full dot-live" style={{ background: 'var(--amber)' }} />
                  {isTrigger ? 'AT TRIGGER' : 'IN ZONE'}
                </span>
              )}
              {isEntry && <Pill tone="accent">ENTRY</Pill>}
            </div>
            <div className="text-right shrink-0 num">
              <span className={`font-extrabold ${isMajor ? 't-text' : 't-2'}`}>{num(l.price)}</span>
              {diff != null && (
                <span className={`ml-2 text-[10px] ${above ? 't-red' : 't-green'}`}>
                  {diff >= 0 ? '+' : '−'}{num(Math.abs(diff), 1)} ({num(distPct * 100, 2)}%)
                </span>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
}

function Instrument({ x, feedLive, idx = 0 }) {
  const [label, color, code] = BIAS[x.bias] || BIAS.NEUTRAL;
  const o = x.open;
  const spread = x.bid && x.ask ? x.ask - x.bid : null;
  const vwapDiff = x.ltp && x.vwap ? x.ltp - x.vwap : null;
  return (
    <div className="rounded-3xl p-5 space-y-3.5 mp-up stokr-card-lift"
      style={{ animationDelay: `${idx * 90}ms`, background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: 'var(--shadow)' }}>
      <div className="flex items-start justify-between gap-3">
        <div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-xl font-black tracking-tight t-text">{x.symbol}</span>
            <span className="text-xs px-2 py-0.5 rounded-full t-muted font-semibold" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              {x.contract || '—'} · lot {x.lot || '—'}
            </span>
          </div>
          <div className="flex items-baseline gap-2.5 mt-1">
            <span className="text-3xl font-black num t-text">
              {x.ltp ? <AnimatedNumber value={Number(x.ltp)} format={(v) => num(Math.round(v * 100) / 100)} /> : '—'}
            </span>
            {vwapDiff != null && (
              <span className={`text-[11px] font-bold px-2 py-0.5 rounded-full num ${vwapDiff >= 0 ? 't-green' : 't-red'}`}
                style={{ background: vwapDiff >= 0 ? 'var(--green-soft)' : 'var(--red-soft)' }}>
                {vwapDiff >= 0 ? '↑ Above' : '↓ Below'} VWAP {vwapDiff >= 0 ? '+' : '−'}{num(Math.abs(vwapDiff), 1)}
              </span>
            )}
          </div>
          <div className="text-[11px] t-muted num mt-0.5">
            bid {x.bid ? num(x.bid) : '—'} · ask {x.ask ? num(x.ask) : '—'}
            {spread != null && <span> (spread {num(spread, 2)})</span>} · VWAP {x.vwap ? num(x.vwap) : '—'}
          </div>
        </div>
        <div className="text-right rounded-2xl px-3 py-2 shrink-0" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="text-[9px] t-muted uppercase font-bold tracking-wider">Last 15 min (price + OI)</div>
          <div className="font-extrabold text-sm mt-0.5" style={{ color }}>{label}</div>
          <div className="text-[10px] font-bold t-muted">{code}</div>
        </div>
      </div>

      <DayRange low={x.dayLow} high={x.dayHigh} ltp={x.ltp} vwap={x.vwap} />
      <FlowBar buy={x.dayBuyVol} sell={x.daySellVol} live={feedLive} />
      <SetupRadar x={x} />

      {o ? <OpenPositionCard o={o} /> : (
        <div className="text-xs t-muted flex flex-wrap items-center justify-between gap-2 px-1">
          <span>No open trade · Trades today: <b className="t-text">{x.tradesToday || 0} of 2</b>{x.lossesToday ? ' · stopped after a loss' : ''}</span>
          {x.lastDecision && (
            <span className="text-[11px]">
              Last ({String(x.lastDecision.at).slice(0, 5)}):{' '}
              <b className={x.lastDecision.status === 'SIGNAL' || x.lastDecision.status === 'TAKEN' ? 't-green' : 't-amber'}>{x.lastDecision.status}</b>
            </span>
          )}
        </div>
      )}

      {x.lastDecision && (
        <div className="rounded-xl px-3 py-2 text-[11px]" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <span className="t-muted">Last at a level ({String(x.lastDecision.at).slice(0, 5)}):</span>{' '}
          <b className={x.lastDecision.status === 'SIGNAL' || x.lastDecision.status === 'TAKEN' ? 't-green' : 't-text'}>{x.lastDecision.status}</b>{' '}
          <span className="t-2">— {x.lastDecision.reason}</span>
        </div>
      )}

      <div>
        <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
          <div className="label">Major levels ladder (supply above, demand below)</div>
          <div className="flex gap-1.5 text-[10px]">
            <span className="px-2 py-0.5 rounded-full font-bold" style={{ background: 'var(--amber-soft)', color: 'var(--amber)' }}>MAJOR = PDH/PDL · POC · OI · VWAP</span>
          </div>
        </div>
        <Ladder levels={x.levels} ltp={x.ltp} open={o} />
        <div className="text-[10px] t-muted mt-1.5 flex flex-wrap justify-between gap-1">
          <span>{x.levelsNote || 'Previous day levels from Kite'}</span>
          {x.oiWallsAvailable === false && <span>Note: Option OI walls (CALL_OI / PUT_OI) are recorded for NIFTY only</span>}
        </div>
      </div>
    </div>
  );
}

function DecisionsLog({ rows }) {
  const [filter, setFilter] = useState('ALL');
  const filtered = useMemo(() => (rows || []).filter((x) => {
    if (filter === 'NIFTY' || filter === 'BANKNIFTY') return x.symbol === filter;
    if (filter === 'SIGNALS') return x.status === 'SIGNAL' || x.status === 'TAKEN';
    if (filter === 'SKIPPED') return x.status === 'SKIPPED';
    return true;
  }), [rows, filter]);

  const counts = useMemo(() => {
    let sig = 0, skip = 0;
    (rows || []).forEach((x) => {
      if (x.status === 'SIGNAL' || x.status === 'TAKEN') sig++;
      else if (x.status === 'SKIPPED') skip++;
    });
    return { total: (rows || []).length, sig, skip };
  }, [rows]);

  return (
    <Panel title="Today at the levels" right={
      <div className="flex flex-wrap gap-1">
        {[
          ['ALL', `All (${counts.total})`],
          ['NIFTY', 'NIFTY'],
          ['BANKNIFTY', 'BANKNIFTY'],
          ['SIGNALS', `Signals (${counts.sig})`],
          ['SKIPPED', `Skipped (${counts.skip})`],
        ].map(([k, lbl]) => (
          <button key={k} type="button" onClick={() => setFilter(k)}
            className="px-2.5 py-1 rounded-full text-[11px] font-bold transition"
            style={filter === k ? { background: 'var(--accent)', color: '#fff' } : { background: 'var(--panel-2)', color: 'var(--muted)', border: '1px solid var(--panel-border)' }}>
            {lbl}
          </button>
        ))}
      </div>
    }>
      {!filtered.length ? <Empty>Nothing matching this filter reached a level yet today.</Empty> : (
        <div className="space-y-1.5 text-xs max-h-72 overflow-y-auto pr-1">
          {filtered.map((x, i) => {
            const tone = x.status === 'TAKEN' ? 'green' : x.status === 'SIGNAL' ? 'accent' : 'amber';
            return (
              <div key={i} className="flex flex-wrap items-center gap-2 px-2.5 py-1.5 rounded-xl" style={{ background: 'var(--panel-2)' }}>
                <span className="t-muted font-mono w-12 shrink-0">{String(x.ts).slice(11, 16)}</span>
                <span className="font-bold t-text w-20 shrink-0">{x.symbol}</span>
                <Pill tone={tone}>{x.status}</Pill>
                <span className="flex-1 t-2 min-w-0">{x.reason}</span>
              </div>
            );
          })}
        </div>
      )}
    </Panel>
  );
}

function Backtest() {
  const [run, setRun] = useState(false);
  const q = useQuery({ queryKey: ['flow-backtest'], queryFn: () => client.get('/flow/backtest?days=45', { timeout: 300000 }).then((r) => r.data), enabled: run, staleTime: 30 * 60000 });
  const r = q.data?.rules;
  const w = q.data?.withoutOiRule;
  return (
    <Panel title="Backtest of these rules (Kite history, last 45 days)" right={!run && <button className="btn btn-primary" onClick={() => setRun(true)}>Run backtest</button>}>
      {!run ? <div className="text-xs t-muted">Replays the exact rules on the current near-month futures' minute candles with open interest. Takes up to a minute.</div>
        : q.isLoading ? <Empty>Running… fetching Kite candles</Empty>
          : q.isError ? <Empty>Backtest failed (Zerodha must be connected).</Empty> : (
            <div className="space-y-3">
              <div className="grid grid-cols-2 md:grid-cols-5 gap-2">
                <Tile i={0} label="Net after charges" value={r.net} money sub={`${r.trades} trades · ${r.daysTested} index-days (2 indices)`} />
                <Tile i={1} label="Win rate" value={r.winRatePct != null ? `${r.winRatePct}%` : '—'} sub={`${r.wins} won`} />
                <Tile i={2} label="Profit factor" value={r.profitFactor ?? '—'} sub="gross win ÷ gross loss" />
                <Tile i={3} label="Max drawdown" value={inr(r.maxDrawdown)} sub={`worst day ${inr(r.worstDay)}`} />
                <Tile i={4} label="Without OI rule" value={w?.net} money sub={`${w?.trades} trades, ${w?.winRatePct ?? '—'}% won (comparison only)`} />
              </div>
              <div className="text-[11px] t-muted">{q.data.note}</div>
              {r.trades_list?.length > 0 && (
                <div className="overflow-x-auto">
                  <table className="table-crystal text-xs">
                    <thead><tr><th>Day</th><th>Index</th><th>Side</th><th>Level</th><th>Entry</th><th>Exit</th><th>Why</th><th className="text-right">Net</th></tr></thead>
                    <tbody>
                      {[...r.trades_list].reverse().map((t, i) => (
                        <tr key={i}>
                          <td>{t.day}</td><td>{t.symbol}</td><td>{t.side > 0 ? 'LONG' : 'SHORT'}</td><td>{t.level}</td>
                          <td className="num">{num(t.entry)}</td><td className="num">{num(t.exit)}</td><td>{t.exitReason}</td>
                          <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{signed(t.net)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          )}
    </Panel>
  );
}

export default function OrderFlowPositions() {
  const st = useQuery({ queryKey: ['flow-status'], queryFn: () => client.get('/flow/status').then((r) => r.data), refetchInterval: 3000 });
  const tr = useQuery({ queryKey: ['flow-trades'], queryFn: () => client.get('/flow/trades?days=60').then((r) => r.data), refetchInterval: 15000 });
  const dc = useQuery({ queryKey: ['flow-decisions'], queryFn: () => client.get('/flow/decisions').then((r) => r.data), refetchInterval: 15000 });
  const d = st.data || {};
  const s = d.summary || {};
  const trades = tr.data || [];
  const today = new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Kolkata' });
  const todayNet = trades.filter((t) => String(t.day).startsWith(today) && t.status === 'CLOSED').reduce((a, t) => a + Number(t.net || 0), 0);
  const openNow = (d.instruments || []).reduce((a, x) => a + Number(x.open?.unrealized || 0), 0);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs">
        <Pill tone={d.paperTrades ? 'green' : 'amber'}>{d.paperTrades ? 'PAPER LIVE' : 'RECORD ONLY'}</Pill>
        <div className="relative inline-flex items-center">
          <Pill tone={d.feedLive ? 'green' : 'muted'} live={d.feedLive}>{d.feedLive ? 'Feed live · 1s stream' : 'Feed idle'}</Pill>
        </div>
        <Pill tone={d.marketOpen ? 'accent' : 'muted'}>{d.marketOpen ? 'Market open' : 'Market closed'} · 1 lot each · no real orders</Pill>
        {d.problem && <Pill tone="red">{d.problem}</Pill>}
      </div>

      {d.paperTrades === false && (
        <div className="rounded-2xl p-3.5 text-xs mp-up" style={{ background: 'color-mix(in srgb, var(--amber) 8%, var(--panel-2))', border: '1px solid color-mix(in srgb, var(--amber) 30%, transparent)' }}>
          <b>Record-only research mode.</b> No rule variant passed both Oct–Nov and December after charges, so this book places no paper positions yet. It continues recording real tick-by-tick buying/selling and logs full setups as <b>SIGNAL</b> with entry, stop &amp; target for validation.
        </div>
      )}

      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        <Tile i={0} label="All paper trades" value={s.net} money sub={`${s.trades || 0} closed · ${s.wins || 0} won${s.since ? ` · since ${s.since}` : ''}`} />
        <Tile i={1} label="Today (closed)" value={todayNet} money sub="after charges" />
        <Tile i={2} label="Open now" value={openNow} money sub={`${s.open || 0} open · after est. charges`} />
        <Tile i={3} label="Win rate" value={s.trades ? Math.round((100 * s.wins) / s.trades) : '—'} suffix={s.trades ? '%' : ''} sub="needs 30+ trades to mean anything" />
      </div>

      <div className="grid xl:grid-cols-2 gap-4">
        {(d.instruments || []).length ? d.instruments.map((x, idx) => <Instrument key={x.symbol} x={x} feedLive={d.feedLive} idx={idx} />)
          : <Empty>{st.isLoading ? 'Loading…' : 'Starts at 09:10 on trading days (needs Zerodha connected).'}</Empty>}
      </div>

      <DecisionsLog rows={dc.data || []} />

      <Panel title="Paper trades" right={<span className="text-xs t-muted">{trades.length} trades</span>}>
        {!trades.length ? <Empty>No paper trades yet. Entries 09:45–14:45 only when every rule agrees, so many days will have none.</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Day</th><th>Index</th><th>Side</th><th>Level</th><th>Entry</th><th>Stop</th><th>Target</th><th>Exit</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th></tr></thead>
              <tbody>
                {trades.map((t) => (
                  <tr key={t.id}>
                    <td>{String(t.day).slice(0, 10)} {String(t.entry_at).slice(11, 16)}</td><td>{t.symbol}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="font-bold">{t.level}</td>
                    <td className="num">{num(t.entry)}</td><td className="num">{num(t.initial_stop)}</td><td className="num">{num(t.target)}</td>
                    <td className="num">{t.exit != null ? num(t.exit) : 'open'}</td><td>{t.exit_reason || '—'}</td>
                    <td className="num text-right">{t.charges != null ? inr(t.charges) : '—'}</td>
                    <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{t.net != null ? signed(t.net) : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      <Panel title="The rules (fixed before any result)">
        <div className="grid md:grid-cols-2 gap-x-6 gap-y-2 text-xs">
          {Object.entries(d.rules || {}).map(([k, v]) => (
            <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'var(--panel-2)' }}>
              <span className="font-bold capitalize t-text">{k}:</span> <span className="t-muted">{String(v)}</span>
            </div>
          ))}
        </div>
      </Panel>
      <Backtest />
    </div>
  );
}
