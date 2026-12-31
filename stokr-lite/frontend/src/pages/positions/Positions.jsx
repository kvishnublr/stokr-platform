// Positions: every position the platform holds, paper and live, in one place.
// Paper › Expiry book is the balanced settlement-window strategy traded on paper as real positions: what it bought,
// at what price and time, what it is worth now at the bid, what it pays at the (projected or official) settlement,
// the book's payoff across settlement levels, every decision (taken or skipped and why) and the record by expiry.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';
import ReversalPositions from '../mispricing/Positions';
import ExpiryBookView from './ExpiryBookView';
import { ExpiryTimeline, WeekByWeek } from './WeekPlanVisuals';
import BuybackPositions from './BuybackPositions';
import OrderFlowPositions from './OrderFlowPositions';
import MoversPositions from './MoversPositions';
import EtfPortfolios from './EtfPortfolios';
import BasisArbPositions from './BasisArbPositions';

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
    <div className="mp-tabs">
      {items.map((it) => (
        <button key={it.v} type="button" onClick={() => onChange(it.v)}
          className={`mp-tab ${value === it.v ? 'on' : ''}`}
          style={value === it.v ? { background: 'linear-gradient(135deg, var(--accent), var(--accent-2))', color: '#fff', boxShadow: '0 4px 14px color-mix(in srgb, var(--accent) 32%, transparent)' } : undefined}>
          {it.icon && <span>{it.icon}</span>}
          <span>{it.label}</span>
          {it.count != null && it.count > 0 && <span className="mp-badge">{it.count}</span>}
          {it.live && <span className="w-2 h-2 rounded-full dot-live" style={{ background: value === it.v ? '#fff' : 'var(--green)' }} />}
        </button>
      ))}
    </div>
  );
}

function Kpi({ label, value, sub, tone, i = 0, children }) {
  const color = tone === 'green' ? 't-green' : tone === 'red' ? 't-red' : tone === 'amber' ? 't-amber' : 't-text';
  return (
    <div className="rounded-xl p-3 mp-up stokr-card-lift" style={{ animationDelay: `${i * 55}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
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
          <Kpi i={0} label="Liquid ETF (all capital)" value={<AnimatedNumber value={Number(p.capital || 0)} format={(x) => inr(Math.round(x))} />} sub={`≈ ${inr((p.capital || 0) * (p.liquidRatePct || 0) / 100 / 52)} a week`} />
          {(p.slices || []).map((sl, idx) => (
            <Kpi i={idx + 1} key={sl.name} label={sl.name} value={<AnimatedNumber value={Number(sl.amount || 0)} format={(x) => inr(Math.round(x))} />} sub={sl.how} />
          ))}
        </div>
        <div className="grid sm:grid-cols-3 gap-3 mt-3">
          <Kpi i={3} label="Reversal capital in use" value={<AnimatedNumber value={Number(n.reversalCapitalUsed ?? n.reversalMarginUsed ?? 0)} format={(x) => inr(Math.round(x))} />} tone={n.reversalOverBy > 0 ? 'amber' : undefined}
            sub={`margin ${inr(n.reversalMarginUsed)} + MTM cash · ${n.reversalOverBy > 0 ? `${inr(n.reversalOverBy)} over its ${inr(n.reversalSlice)} slice` : `within its ${inr(n.reversalSlice)} slice`}`} />
          <Kpi i={4} label="Reversals locked, paid at expiry" value={<AnimatedNumber value={Number(n.reversalLockedOpen || 0)} format={(x) => signed(Math.round(x))} />} tone="green" sub="open positions" />
          <Kpi i={5} label="Since the plan started" value={<AnimatedNumber value={Number(t.total || 0)} format={(x) => signed(Math.round(x))} />} tone={t.total >= 0 ? 'green' : 'red'} sub={`${num(t.returnPct, 2)}% of capital · from ${p.start}`} />
        </div>
      </Panel>

      <Panel title="Coming expiries" right={<span className="text-xs t-muted">expiry books trade 15:10–15:20</span>}>
        <ExpiryTimeline upcoming={d.upcoming} />
      </Panel>

      <Panel title="Week by week" right={<span className={`text-xs font-bold ${pnlClass(thisWeek.total)}`}>this week {signed(thisWeek.total)}{thisWeek.partial ? ' so far' : ''}</span>}>
        {!weeks.length ? <Empty>No weeks yet.</Empty> : <WeekByWeek weeks={weeks} totals={t} capital={p.capital} notes={d.notes} />}
      </Panel>
    </div>
  );
}

function EngineRing({ pct, color, label, sub }) {
  const r = 42, c = 2 * Math.PI * r, f = Math.max(0, Math.min(1, pct));
  return (
    <div className="relative w-28 h-28 shrink-0">
      <svg viewBox="0 0 108 108" className="w-full h-full -rotate-90">
        <circle cx="54" cy="54" r={r} fill="none" stroke="rgba(255,255,255,0.10)" strokeWidth="9" />
        <circle cx="54" cy="54" r={r} fill="none" stroke={color} strokeWidth="9" strokeLinecap="round"
          strokeDasharray={`${c * f} ${c}`} style={{ filter: `drop-shadow(0 0 6px ${color})`, transition: 'stroke-dasharray .8s ease' }} />
      </svg>
      <div className="absolute inset-0 flex flex-col items-center justify-center text-center">
        <div className="text-lg font-black text-white num">{label}</div>
        <div className="text-[9px] uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.62)' }}>{sub}</div>
      </div>
    </div>
  );
}

function parseLegs(detail) {
  try {
    const arr = typeof detail === 'string' ? JSON.parse(detail) : detail;
    return Array.isArray(arr) ? arr : [];
  } catch {
    return [];
  }
}

function CoreStrategies() {
  const to = new Date(Date.now() + 5.5 * 3600 * 1000).toISOString().slice(0, 10);
  const from = new Date(Date.now() + 5.5 * 3600 * 1000 - 60 * 86400000).toISOString().slice(0, 10);
  const st = useQuery({ queryKey: ['core-status'], queryFn: () => client.get('/core/status').then((r) => r.data), refetchInterval: 5000 });
  const pos = useQuery({ queryKey: ['core-positions'], queryFn: () => client.get('/core/positions').then((r) => r.data), refetchInterval: 5000 });
  const tr = useQuery({ queryKey: ['core-trades', from, to], queryFn: () => client.get('/core/trades', { params: { from, to, coreOnly: true } }).then((r) => r.data), refetchInterval: 30000 });
  const s = st.data || {};
  const r = s.risk || {};
  const monthMeta = s.month || {};
  const todayIso = new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Kolkata' });
  const enabledAll = s.enabledStrategies || [];
  const activeStrats = enabledAll.filter((es) => !(es.params?.pausedUntil && String(es.params.pausedUntil) >= todayIso));
  const pausedStrats = enabledAll.filter((es) => es.params?.pausedUntil && String(es.params.pausedUntil) >= todayIso);
  const events = (s.recentEvents || []).slice(0, 15);
  const open = pos.data || [];
  const closed = tr.data || [];
  const total = closed.reduce((a, t) => a + Number(t.pnl || 0), 0);
  const wins = closed.filter((t) => Number(t.pnl || 0) > 0).length;
  const winRate = closed.length ? Math.round((100 * wins) / closed.length) : null;
  const stateLabel = s.state === 'NOT_STARTED' ? (s.marketOpen ? 'STARTING' : 'STANDBY · 09:16 IST') : (s.state || '—');
  const engineTone = s.state === 'RUNNING' ? 'green' : s.state === 'ERROR' ? 'red' : s.state === 'ENTRIES_BLOCKED' ? 'amber' : 'muted';
  const roomPct = r.maxMonthlyLoss ? Math.max(0, Math.min(1, Number(r.monthlyRoom || 0) / Number(r.maxMonthlyLoss))) : 1;
  const roomColor = roomPct <= 0 ? '#f43f5e' : roomPct < 0.35 ? '#f59e0b' : '#10b981';

  return (
    <div className="space-y-4">
      <div className="rounded-3xl p-5 md:p-6 text-white mp-up"
        style={{ background: 'linear-gradient(135deg, #0f172a 0%, #1e1b4b 55%, #0f172a 100%)', border: '1px solid rgba(255,255,255,0.12)', boxShadow: '0 18px 40px -22px rgba(15,23,42,0.7)' }}>
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div className="flex items-center gap-4">
            <EngineRing pct={roomPct} color={roomColor} label={`${Math.round(roomPct * 100)}%`} sub="Month room" />
            <div>
              <div className="text-[10px] font-extrabold uppercase tracking-widest" style={{ color: 'rgba(255,255,255,0.58)' }}>Intraday Options Engine</div>
              <h2 className="text-2xl font-black tracking-tight mt-0.5">Strategy Engine</h2>
              <div className="flex flex-wrap gap-1.5 mt-2">
                <Pill tone="accent">{s.mode || 'PAPER'}</Pill>
                <Pill tone={engineTone} live={s.state === 'RUNNING'}>{stateLabel}{s.lastStepAt ? ` · ${String(s.lastStepAt).slice(11, 16)}` : ''}</Pill>
                {s.zerodhaConnected != null && <Pill tone={s.zerodhaConnected ? 'green' : 'red'}>{s.zerodhaConnected ? 'Zerodha connected' : 'Zerodha offline'}</Pill>}
                {s.tradingDay != null && <Pill tone={s.marketOpen ? 'green' : 'muted'} live={s.marketOpen}>{s.marketOpen ? 'Market open' : s.tradingDay ? 'Pre-open / closed' : 'Weekend / holiday'}</Pill>}
                {s.killSwitch && <Pill tone="red">KILL SWITCH ON</Pill>}
              </div>
            </div>
          </div>
          {r.capital != null && (
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 flex-1 min-w-[260px]">
              {[
                ['Monthly room left', inr(r.monthlyRoom), `budget ${inr(r.tradeBudget)} / trade`, roomColor],
                ['Month net (w/ ETF)', signed(monthMeta.total ?? r.monthPnl), `trading ${signed(r.monthPnl)} · ETF +${inr(monthMeta.collateralYield || 0)}`, (monthMeta.total ?? r.monthPnl) >= 0 ? '#34d399' : '#fb7185'],
                ['Week / Today', signed(r.weekPnl), `today ${signed(r.dayPnl)} · open risk ${inr(r.openReserved)}`, r.weekPnl >= 0 ? '#34d399' : '#fb7185'],
                ['60d Closed', closed.length ? `${winRate}% win` : '0 trades', `${wins}/${closed.length} won · net ${signed(total)}`, total >= 0 ? '#34d399' : '#fb7185'],
              ].map(([lbl, val, sub, clr]) => (
                <div key={lbl} className="rounded-2xl p-3 backdrop-blur" style={{ background: 'rgba(255,255,255,0.06)', border: '1px solid rgba(255,255,255,0.12)' }}>
                  <div className="text-[10px] font-bold uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.58)' }}>{lbl}</div>
                  <div className="text-lg font-extrabold num mt-0.5" style={{ color: clr }}>{val}</div>
                  <div className="text-[10px] leading-snug mt-0.5" style={{ color: 'rgba(255,255,255,0.62)' }}>{sub}</div>
                </div>
              ))}
            </div>
          )}
        </div>

        <div className="mt-4 pt-3 flex flex-wrap items-center gap-2 text-xs" style={{ borderTop: '1px solid rgba(255,255,255,0.10)' }}>
          <span className="font-bold uppercase text-[10px] tracking-wider" style={{ color: 'rgba(255,255,255,0.58)' }}>Active:</span>
          {!activeStrats.length ? <span style={{ color: 'rgba(255,255,255,0.65)' }}>None active</span> : activeStrats.map((es) => {
            const p = es.params || {};
            const summary = es.id === 'DELTA_STRANGLE'
              ? `NIFTY 09:30–15:10 · ${Math.round(Number(p.targetDelta ?? 0.15) * 100)}Δ · ${p.wingSteps ?? 8}-step wings · ${p.stopCreditMultiple ?? 1.5}x stop`
              : Object.entries(p).map(([k, v]) => `${k}: ${v}`).join(', ');
            return (
              <span key={es.id} className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-bold"
                style={{ background: 'rgba(16,185,129,0.18)', border: '1px solid rgba(52,211,153,0.4)', color: '#6ee7b7' }}>
                <span className="w-2 h-2 rounded-full bg-emerald-400 dot-live" />
                {es.id} <span className="font-normal opacity-85">· {summary}</span>
              </span>
            );
          })}
          {pausedStrats.map((ps) => (
            <span key={ps.id} className="inline-flex items-center gap-1 px-2.5 py-1 rounded-full text-[11px]"
              style={{ background: 'rgba(255,255,255,0.07)', border: '1px solid rgba(255,255,255,0.14)', color: 'rgba(255,255,255,0.55)' }}>
              ⏸ {ps.id} (paused until {ps.params?.pausedUntil})
            </span>
          ))}
        </div>
      </div>

      {s.problem && <div className="rounded-xl p-3 text-xs font-bold t-amber" style={{ background: 'color-mix(in srgb, var(--amber) 12%, transparent)', border: '1px solid var(--amber)' }}>⚠ {s.problem}</div>}
      {r.halted && <div className="rounded-xl p-3 text-xs font-bold t-red" style={{ background: 'color-mix(in srgb, var(--red) 12%, transparent)', border: '1px solid var(--red)' }}>⛔ {r.haltReason || 'Loss limit hit: new entries paused.'}</div>}
      {!r.halted && r.monthlyRoom != null && r.riskPerTrade != null && r.monthlyRoom < r.riskPerTrade && (
        <div className="rounded-xl p-3 text-xs font-bold t-amber" style={{ background: 'color-mix(in srgb, var(--amber) 12%, transparent)', border: '1px solid var(--amber)' }}>
          ⚠ Monthly risk room ({inr(r.monthlyRoom)}) is below per-trade budget ({inr(r.riskPerTrade)}). New entries may be skipped until next month or a higher monthly limit.
        </div>
      )}

      <Panel title="Open" right={<Pill tone="accent" live={open.length > 0}>PAPER · {open.length} open</Pill>}>
        {!open.length ? <Empty>No open position in the strategy engine.{s.tradingDay && !s.marketOpen ? ' Active strategies evaluate starting 09:30 IST.' : ''}</Empty> : (
          <div className="grid gap-3 xl:grid-cols-2">
            {open.map((p, idx) => {
              const stopMax = Number(p.rules?.maxLoss || 0);
              const lossUsedPct = stopMax > 0 && p.pnl < 0 ? Math.min(100, (Math.abs(p.pnl) / stopMax) * 100) : 0;
              return (
                <div key={p.id} className="rounded-2xl p-4 mp-up stokr-card-lift"
                  style={{ animationDelay: `${idx * 70}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderLeft: `4px solid ${p.pnl >= 0 ? 'var(--green)' : 'var(--amber)'}` }}>
                  <div className="flex flex-wrap items-start justify-between gap-2">
                    <div>
                      <div className="flex items-center gap-2">
                        <span className="font-extrabold text-sm t-text">{p.strategy}</span>
                        <Pill tone="green" live>{p.instrument || 'NIFTY'}</Pill>
                      </div>
                      <div className="text-[11px] t-muted font-mono mt-0.5">Entered {String(p.entryTime).replace('T', ' ').slice(0, 16)} IST</div>
                    </div>
                    <div className="text-right">
                      <div className={`text-2xl font-black num ${pnlClass(p.pnl)}`}>
                        <AnimatedNumber value={Number(p.pnl || 0)} format={(x) => signed(Math.round(x))} />{p.estimatedMark ? '*' : ''}
                      </div>
                      <div className="text-[11px] t-muted num">Best {signed(p.peakPnl)}</div>
                    </div>
                  </div>
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-1.5 mt-3">
                    {(p.legs || []).map((leg, li) => {
                      const isSell = String(leg).startsWith('SELL');
                      const ep = p.entryPrices?.[li];
                      return (
                        <div key={li} className="flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-xl text-[11px]"
                          style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                          <span className="flex items-center gap-1.5 min-w-0">
                            <span className={`font-extrabold px-1.5 py-0.5 rounded text-[9px] ${isSell ? 't-red' : 't-green'}`}
                              style={{ background: isSell ? 'var(--red-soft)' : 'var(--green-soft)' }}>
                              {isSell ? 'SELL' : 'BUY'}
                            </span>
                            <span className="font-semibold t-text truncate">{String(leg).replace(/^(SELL|BUY)\s+/, '')}</span>
                          </span>
                          {ep != null && <span className="font-mono t-muted shrink-0">@ {num(ep, 2)}</span>}
                        </div>
                      );
                    })}
                  </div>
                  {stopMax > 0 && (
                    <div className="mt-3">
                      <div className="flex justify-between text-[10px] t-muted num mb-1">
                        <span>Stop headroom (-{inr(stopMax)})</span>
                        <span>{Math.round(lossUsedPct)}% of stop used</span>
                      </div>
                      <div className="h-1.5 rounded-full overflow-hidden" style={{ background: 'var(--panel-border)' }}>
                        <div className="h-full rounded-full mp-grow" style={{ width: `${Math.max(4, lossUsedPct)}%`, background: lossUsedPct > 70 ? 'var(--red)' : lossUsedPct > 30 ? 'var(--amber)' : 'var(--green)' }} />
                      </div>
                    </div>
                  )}
                  {p.reason && <div className="text-[11px] t-muted mt-2">{p.reason}</div>}
                </div>
              );
            })}
          </div>
        )}
      </Panel>
      <Panel title="Engine activity & skip reasons" right={<span className="text-xs t-muted">{events.length} recent</span>}>
        {!events.length ? <Empty>No engine events recorded yet.</Empty> : (
          <ul className="space-y-2 text-xs">
            {events.map((e, i) => {
              const tone = e.type === 'OPEN' ? 'green' : e.type === 'CLOSE' ? 'accent' : e.type === 'REJECTED' || e.type === 'ERROR' ? 'red' : 'muted';
              return (
                <li key={i} className="flex flex-wrap items-center gap-2 px-2.5 py-1.5 rounded-xl" style={{ background: 'var(--panel-2)' }}>
                  <span className="t-muted font-mono w-24 shrink-0">{String(e.at || '').replace('T', ' ').slice(5, 16)}</span>
                  <Pill tone={tone}>{e.type}</Pill>
                  {e.strategy && <span className="font-bold t-text">{e.strategy}</span>}
                  <span className="t-muted min-w-0">{e.message}</span>
                </li>
              );
            })}
          </ul>
        )}
      </Panel>
      <Panel title="Closed · last 60 days" right={<span className="text-xs t-muted">{closed.length} trades · {wins} won · <b className={pnlClass(total)}>{signed(total)}</b></span>}>
        {!closed.length ? <Empty>No closed trades.</Empty> : (
          <div className="space-y-3">
            <div className="flex items-end gap-1.5 h-10 px-1">
              {[...closed].reverse().map((t) => {
                const max = Math.max(...closed.map((y) => Math.abs(Number(y.pnl || 0))), 1);
                const val = Number(t.pnl || 0);
                return (
                  <div key={t.id} title={`${String(t.entered_at).slice(0, 10)} ${t.strategy}: ${signed(val)}`}
                    className="flex-1 max-w-8 rounded-t mp-up"
                    style={{ height: `${Math.max(12, (Math.abs(val) / max) * 100)}%`, background: val >= 0 ? '#10b981' : '#f43f5e' }} />
                );
              })}
            </div>
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead><tr><th>Entry</th><th>Exit</th><th>Strategy &amp; Legs</th><th>Exit reason</th><th className="text-right">Best</th><th className="text-right">Net</th></tr></thead>
                <tbody>{closed.map((t) => {
                  const legs = parseLegs(t.detail);
                  return (
                    <tr key={t.id}>
                      <td className="font-mono whitespace-nowrap">{String(t.entered_at).replace('T', ' ').slice(0, 16)}</td>
                      <td className="font-mono whitespace-nowrap">{String(t.exited_at).replace('T', ' ').slice(0, 16)}</td>
                      <td>
                        <div className="t-text font-bold">{t.strategy}</div>
                        {legs.length > 0 && (
                          <div className="flex flex-wrap gap-1 mt-1">
                            {legs.map((l, li) => (
                              <span key={li} className="text-[10px] px-1.5 py-0.5 rounded font-mono"
                                style={{ background: l.side === 'SELL' ? 'var(--red-soft)' : 'var(--green-soft)', color: l.side === 'SELL' ? 'var(--red)' : 'var(--green)' }}>
                                {l.side === 'SELL' ? 'S' : 'B'} {l.strike}{l.optionType} {num(l.entryPrice, 1)}→{num(l.exitPrice, 1)}
                              </span>
                            ))}
                          </div>
                        )}
                      </td>
                      <td><Pill tone={t.exit_reason === 'TIME_EXIT' ? 'accent' : t.exit_reason === 'MAX_LOSS' || t.exit_reason === 'STOP_PRICE' ? 'red' : 'muted'}>{t.exit_reason}</Pill></td>
                      <td className="text-right font-mono t-muted">{t.peak_pnl != null ? signed(t.peak_pnl) : '—'}</td>
                      <td className={`text-right font-mono font-bold ${pnlClass(t.pnl)}`}>{signed(t.pnl)}</td>
                    </tr>
                  );
                })}</tbody>
              </table>
            </div>
          </div>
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
  const [expiryIdx, setExpiryIdx] = useState(null);
  const lv = useQuery({ queryKey: ['mispricing-live'], queryFn: () => client.get('/mispricing/live').then((r) => r.data), refetchInterval: 2000, enabled: mode === 'PAPER' && tab === 'reversals' });
  const cp = useQuery({ queryKey: ['capital-plan-pulse'], queryFn: () => client.get('/mispricing/capital-plan', { params: { weeks: 4 } }).then((r) => r.data), refetchInterval: 30000, enabled: mode === 'PAPER' });
  const revPos = useQuery({ queryKey: ['mispricing-positions-pulse'], queryFn: () => client.get('/mispricing/positions', { params: { days: 7 } }).then((r) => r.data), refetchInterval: 30000, enabled: mode === 'PAPER' });
  const coreSt = useQuery({ queryKey: ['core-status'], queryFn: () => client.get('/core/status').then((r) => r.data), refetchInterval: 15000, enabled: mode === 'PAPER' });
  const flowSt = useQuery({ queryKey: ['flow-status'], queryFn: () => client.get('/flow/status').then((r) => r.data), refetchInterval: 15000, enabled: mode === 'PAPER' });
  const moversSt = useQuery({ queryKey: ['movers-status'], queryFn: () => client.get('/movers/status').then((r) => r.data), refetchInterval: 15000, enabled: mode === 'PAPER' });
  const live = useMemo(() => lv.data?.live || {}, [lv.data]);
  const coreOpen = Number(coreSt.data?.openTrades || 0);
  const flowLive = Boolean(flowSt.data?.feedLive);
  const moversOpen = (moversSt.data?.openTrades || []).length;
  const moversLive = Boolean(moversSt.data?.paperTrades && moversSt.data?.marketOpen);
  const revOpen = (revPos.data?.positions || []).filter((p) => p.status === 'OPEN').length;
  const expiringToday = (cp.data?.upcoming || []).filter((u) => u.expiresToday);
  const planTotal = cp.data?.totals?.total;
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-extrabold t-text">Positions</h1>
          <div className="text-sm t-muted">Everything held, what it is worth now, what it pays at expiry, and how it ended.</div>
        </div>
        <Seg value={mode} onChange={setMode} items={[{ v: 'PAPER', label: 'Paper' }, { v: 'LIVE', label: 'Live' }]} />
      </div>
      {mode === 'LIVE' ? <div key="live" className="stokr-tab-pane"><LivePositions /></div> : (
        <>
          {(expiringToday.length > 0 || planTotal != null) && (
            <div className="rounded-2xl px-4 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs"
              style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
              <div className="flex flex-wrap items-center gap-2">
                {expiringToday.length > 0 ? (
                  <>
                    <span className="font-extrabold t-green flex items-center gap-1.5">
                      <span className="w-2 h-2 rounded-full bg-emerald-500 animate-pulse" />
                      Expiring today (14:30 Pairs · 15:10–15:30 Settlement):
                    </span>
                    {expiringToday.map((u) => (
                      <button
                        key={u.index}
                        type="button"
                        onClick={() => { setTab('expiry'); setExpiryIdx(u.index); }}
                        className="px-2 py-0.5 rounded-full text-[11px] font-bold cursor-pointer transition"
                        style={{ background: 'var(--accent-soft)', color: 'var(--accent)' }}
                      >
                        {u.index}
                      </button>
                    ))}
                  </>
                ) : (
                  <span className="t-muted font-semibold">No index expiring today — Positional Swing, Reversals, Monthly F&amp;O &amp; ETF Portfolios active</span>
                )}
              </div>
              <div className="flex flex-wrap items-center gap-3 num">
                {revOpen > 0 && <span className="t-muted">Reversals: <b className="t-green">{revOpen} open</b></span>}
                {planTotal != null && (
                  <button type="button" onClick={() => setTab('plan')} className="t-muted hover:underline cursor-pointer">
                    Account total: <b className={pnlClass(planTotal)}>{signed(planTotal)}</b>
                  </button>
                )}
              </div>
            </div>
          )}
          <Seg value={tab} onChange={setTab} items={[
            { v: 'plan', label: 'Weekly plan', icon: '📅' },
            { v: 'expiry', label: 'Expiry books', icon: '⏱', live: expiringToday.length > 0 },
            { v: 'reversals', label: 'Reversals', icon: '⚡', count: revOpen || null },
            { v: 'buybacks', label: 'Buybacks', icon: '🎟' },
            { v: 'flow', label: 'Order flow', icon: '📊', live: flowLive },
            { v: 'movers', label: 'Morning movers', icon: '🚀', count: moversOpen || null, live: moversLive },
            { v: 'etf', label: 'ETF portfolios', icon: '🧺' },
            { v: 'basis', label: 'Basis & Arb', icon: '⚖' },
          ]} />
          <div key={tab} className="stokr-tab-pane">
            {tab === 'plan' && <WeeklyPlan />}
            {tab === 'expiry' && <ExpiryBookView focusIndex={expiryIdx} />}
            {tab === 'reversals' && <ReversalPositions live={live} />}
            {tab === 'buybacks' && <BuybackPositions />}
            {tab === 'core' && <CoreStrategies />}
            {tab === 'flow' && <OrderFlowPositions />}
            {tab === 'movers' && <MoversPositions />}
            {tab === 'etf' && <EtfPortfolios />}
            {tab === 'basis' && <BasisArbPositions />}
          </div>
        </>
      )}
    </div>
  );
}
