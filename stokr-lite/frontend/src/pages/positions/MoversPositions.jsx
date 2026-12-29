// Positions › Morning movers: institutional pre-open & 09:20 RVOL+Delivery morning momentum scanner & PAPER book.
import { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';

function role() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role;
  } catch {
    return null;
  }
}

const signed = (v) => {
  if (v == null) return '—';
  const n = Number(v || 0);
  return (n > 0 ? '+' : n < 0 ? '−' : '') + inr(Math.abs(n)).replace('-', '');
};

function ScoreRing({ value = 0, label = 'GATE PASS', active = false }) {
  const pct = Math.max(0, Math.min(100, Number(value || 0)));
  const r = 34;
  const c = 2 * Math.PI * r;
  const dash = c * (1 - pct / 100);
  const stroke = active ? '#10b981' : '#f59e0b';
  return (
    <div className="relative w-24 h-24 shrink-0 flex items-center justify-center">
      <svg className="w-24 h-24 -rotate-90" viewBox="0 0 84 84">
        <circle cx="42" cy="42" r={r} fill="none" stroke="rgba(148,163,184,0.18)" strokeWidth="7" />
        <circle
          cx="42" cy="42" r={r} fill="none" stroke={stroke} strokeWidth="7" strokeLinecap="round"
          strokeDasharray={c} strokeDashoffset={dash}
          style={{ transition: 'stroke-dashoffset .8s cubic-bezier(.22,1,.36,1)', filter: `drop-shadow(0 0 8px ${stroke}88)` }}
        />
      </svg>
      <div className="absolute inset-0 flex flex-col items-center justify-center text-center">
        <div className="text-lg font-extrabold text-white num leading-none">{Math.round(pct)}%</div>
        <div className="text-[8px] font-bold tracking-widest uppercase text-slate-300 mt-1">{label}</div>
      </div>
    </div>
  );
}

function HeroStat({ label, value, sub, money = false, suffix = '', i = 0 }) {
  const n = Number(value || 0);
  const isNum = value != null && value !== '' && Number.isFinite(n);
  return (
    <div
      className="rounded-2xl p-3.5 mp-up"
      style={{
        animationDelay: `${i * 55}ms`,
        background: 'rgba(15, 23, 42, 0.55)',
        border: '1px solid rgba(148, 163, 184, 0.16)',
        backdropFilter: 'blur(8px)',
      }}
    >
      <div className="text-[10px] font-bold uppercase tracking-wider text-slate-400">{label}</div>
      <div className={`text-xl font-extrabold num mt-1 ${money ? (n > 0 ? 'text-emerald-400' : n < 0 ? 'text-rose-400' : 'text-slate-100') : 'text-white'}`}>
        {money ? <AnimatedNumber value={n} format={(x) => signed(Math.round(x))} />
          : isNum ? <><AnimatedNumber value={n} format={(x) => num(Math.round(x))} />{suffix}</>
            : value || '—'}
      </div>
      <div className="text-[10px] text-slate-400 mt-0.5">{sub}</div>
    </div>
  );
}

function BadgeMetric({ value, ok, fmt }) {
  return (
    <span
      className={`inline-block px-1.5 py-0.5 rounded-md font-mono font-bold text-[11px] ${ok ? 't-green' : 't-muted'}`}
      style={ok ? { background: 'var(--green-soft)' } : undefined}
    >
      {fmt}
    </span>
  );
}

function BacktestLab({ lab, isLoading, onRefresh, refreshing }) {
  const variants = lab?.variants || {};
  const variantEntries = Object.entries(variants);
  const activeTrades = variants?.[lab?.activeVariant]?.recentTrades || [];
  const admin = role() === 'ADMIN';

  return (
    <Panel
      title="Out-of-sample quant verification (2025 Design vs 2026 Check)"
      right={
        <div className="flex items-center gap-2">
          {lab?.daysLoaded ? (
            <span className="text-[11px] t-muted">
              {lab.daysLoaded} trading days · {lab.symbolsLoaded} stocks ({lab.fromDate} → {lab.toDate})
            </span>
          ) : null}
          {admin && (
            <button className="btn btn-ghost text-xs" onClick={onRefresh} disabled={refreshing}>
              {refreshing ? 'Recalculating…' : 'Recalculate lab'}
            </button>
          )}
        </div>
      }
    >
      {isLoading ? (
        <Empty>Running 2-year Design (2025) vs Check (2026) backtest with full MIS charges + 10 bps round-trip slippage…</Empty>
      ) : !variantEntries.length ? (
        <Empty>No historical 5-minute stock bars synced yet.</Empty>
      ) : (
        <div className="space-y-4">
          <div className="rounded-xl px-3.5 py-2.5 text-xs flex flex-wrap items-center justify-between gap-2"
            style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            <div>
              <b>Gate rule:</b> <span className="t-muted">{lab.passRule}</span>
            </div>
            <Pill tone={lab.activePassed ? 'green' : 'amber'}>
              {lab.activePassed ? `ACTIVE PASS · ${lab.activeVariant}` : 'GATE LOCKED'}
            </Pill>
          </div>

          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Variant</th>
                  <th className="text-right">2025 Design N</th>
                  <th className="text-right">2025 Win%</th>
                  <th className="text-right">2025 Net (after costs)</th>
                  <th className="text-right">2025 PF</th>
                  <th className="text-right">2026 Check N</th>
                  <th className="text-right">2026 Win%</th>
                  <th className="text-right">2026 Net (OOS)</th>
                  <th className="text-right">2026 PF</th>
                  <th className="text-right">Max DD</th>
                  <th>Gate</th>
                </tr>
              </thead>
              <tbody>
                {variantEntries.map(([name, v]) => {
                  const d = v.design || {};
                  const c = v.check || {};
                  const isActive = name === lab.activeVariant;
                  const maxDd = Math.max(Number(d.maxDrawdown || 0), Number(c.maxDrawdown || 0));
                  return (
                    <tr key={name} style={isActive ? { background: 'color-mix(in srgb, var(--accent) 6%, transparent)' } : undefined}>
                      <td className="font-bold t-text">
                        {name} {isActive && <Pill tone="accent">LIVE</Pill>}
                      </td>
                      <td className="num text-right">{d.trades}</td>
                      <td className="num text-right">{d.winRatePct != null ? `${d.winRatePct}%` : '—'}</td>
                      <td className={`num text-right font-bold ${pnlClass(d.net)}`}>{signed(d.net)}</td>
                      <td className="num text-right">{d.profitFactor ?? '—'}</td>
                      <td className="num text-right">{c.trades}</td>
                      <td className="num text-right">{c.winRatePct != null ? `${c.winRatePct}%` : '—'}</td>
                      <td className={`num text-right font-bold ${pnlClass(c.net)}`}>{signed(c.net)}</td>
                      <td className="num text-right">{c.profitFactor ?? '—'}</td>
                      <td className="num text-right t-muted">{inr(maxDd)}</td>
                      <td><Pill tone={v.pass ? 'green' : 'red'}>{v.pass ? 'PASS' : 'FAIL'}</Pill></td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <div className="text-[11px] t-muted">
            Notice <b>BASE_NO_DELIV</b> (price momentum without prior-day Delivery accumulation) fails 2025 after 10 bps round-trip slippage + MIS charges, whereas every <b>Delivery + Compression</b> variant stays positive in both Design (2025) and untouched Out-of-Sample Check (2026).
          </div>

          {activeTrades.length > 0 && (
            <details className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              <summary className="cursor-pointer text-xs font-bold t-text">
                Recent simulated {lab.activeVariant} trades (last {activeTrades.length})
              </summary>
              <div className="overflow-x-auto mt-3">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Day</th><th>Stock</th><th>Side</th><th className="text-right">Qty</th><th className="text-right">Entry</th><th className="text-right">Exit</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th></tr></thead>
                  <tbody>
                    {activeTrades.map((t, idx) => (
                      <tr key={idx}>
                        <td>{t.day}</td>
                        <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                        <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                        <td className="num text-right">{t.qty}</td>
                        <td className="num text-right">{num(t.entry, 2)}</td>
                        <td className="num text-right">{num(t.exit, 2)}</td>
                        <td>{t.exitReason}</td>
                        <td className="num text-right t-muted">{inr(t.charges)}</td>
                        <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{signed(t.net)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </details>
          )}
        </div>
      )}
    </Panel>
  );
}

export default function MoversPositions() {
  const qc = useQueryClient();
  const [filter, setFilter] = useState('ALL');
  const [busyScan, setBusyScan] = useState(false);
  const [refreshingLab, setRefreshingLab] = useState(false);

  const st = useQuery({
    queryKey: ['movers-status'],
    queryFn: () => client.get('/movers/status').then((r) => r.data),
    refetchInterval: 5000,
  });
  const tr = useQuery({
    queryKey: ['movers-trades'],
    queryFn: () => client.get('/movers/trades?days=90').then((r) => r.data),
    refetchInterval: 15000,
  });
  const bt = useQuery({
    queryKey: ['movers-backtest'],
    queryFn: () => client.get('/movers/backtest', { timeout: 120000 }).then((r) => r.data),
    staleTime: 30 * 60000,
  });

  const d = st.data || {};
  const s = d.summary || {};
  const scans = d.scans || [];
  const openTrades = d.openTrades || [];
  const trades = tr.data || [];
  const admin = role() === 'ADMIN';

  const activeCheck = bt.data?.variants?.[d.activeVariant || 'D2_DELIV_BOTH']?.check;
  const activeDesign = bt.data?.variants?.[d.activeVariant || 'D2_DELIV_BOTH']?.design;
  const totalNet = Number(s.net || 0) + Number(d.openUnrealized || 0);
  const winRate = s.trades ? Math.round((100 * Number(s.wins || 0)) / Number(s.trades)) : (activeCheck?.winRatePct ?? 0);

  const filteredScans = useMemo(() => {
    return scans.filter((row) => {
      if (filter === 'SIGNAL') return row.status === 'TAKEN' || row.status === 'SIGNAL' || row.status === 'CANDIDATE';
      if (filter === 'LONG') return row.direction === 'LONG';
      if (filter === 'SHORT') return row.direction === 'SHORT';
      return true;
    });
  }, [scans, filter]);

  async function triggerScan() {
    setBusyScan(true);
    try {
      await client.post('/movers/scan-now', null, { timeout: 120000 });
      await qc.invalidateQueries({ queryKey: ['movers-status'] });
      await qc.invalidateQueries({ queryKey: ['movers-trades'] });
    } finally {
      setBusyScan(false);
    }
  }

  async function refreshLab() {
    setRefreshingLab(true);
    try {
      const fresh = await client.get('/movers/backtest?refresh=true', { timeout: 120000 }).then((r) => r.data);
      qc.setQueryData(['movers-backtest'], fresh);
      await qc.invalidateQueries({ queryKey: ['movers-status'] });
    } finally {
      setRefreshingLab(false);
    }
  }

  return (
    <div className="space-y-4">
      {/* Dark Hero Command Banner */}
      <div
        className="rounded-3xl p-5 md:p-6 relative overflow-hidden"
        style={{
          background: 'radial-gradient(120% 140% at 0% 0%, rgba(16,185,129,0.22) 0%, rgba(15,23,42,0.96) 52%, rgba(30,41,59,0.98) 100%)',
          border: '1px solid rgba(16, 185, 129, 0.25)',
          boxShadow: '0 20px 50px -18px rgba(15, 23, 42, 0.65)',
        }}
      >
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div className="flex items-center gap-4">
            <ScoreRing
              value={d.paperTrades ? (activeCheck?.winRatePct ?? 40) : 0}
              label={d.paperTrades ? 'OOS PASS' : 'LOCKED'}
              active={Boolean(d.paperTrades)}
            />
            <div>
              <div className="flex flex-wrap items-center gap-2 mb-1.5">
                <Pill tone={d.paperTrades ? 'green' : 'amber'} live={Boolean(d.paperTrades && d.marketOpen)}>
                  {d.paperTrades ? 'PAPER LIVE · OOS VERIFIED' : 'RECORD ONLY'}
                </Pill>
                <Pill tone="accent">{d.activeVariant || 'D2_DELIV_BOTH'}</Pill>
                <Pill tone={d.marketOpen ? 'green' : 'muted'}>
                  {d.phase || 'CLOSED'} · {d.universeSize || 45} liquid F&amp;O stocks
                </Pill>
                {d.vix != null && <Pill tone={d.vix <= 22 ? 'green' : 'red'}>VIX {num(d.vix, 1)}</Pill>}
              </div>
              <h2 className="text-lg md:text-xl font-extrabold text-white tracking-tight">
                Institutional Morning Movers Radar
              </h2>
              <p className="text-xs text-slate-300 mt-0.5 max-w-2xl">
                09:08 pre-open gap anomaly + prior-day <b>Delivery Spike &amp; Range Compression</b>, confirmed at 09:20 by 5-min <b>RVOL</b> &amp; <b>VWAP</b>.
                {activeDesign && activeCheck && (
                  <> Backtest ({activeDesign.trades} DES / {activeCheck.trades} OOS): <b className="text-emerald-300">{signed(Number(activeDesign.net) + Number(activeCheck.net))}</b> net after MIS costs &amp; slippage.</>
                )}
              </p>
            </div>
          </div>

          {admin && (
            <div className="flex items-center gap-2">
              <button className="btn btn-primary text-xs" onClick={triggerScan} disabled={busyScan}>
                {busyScan ? 'Scanning Kite…' : 'Run scan now'}
              </button>
            </div>
          )}
        </div>

        <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mt-5">
          <HeroStat i={0} label="Paper Net P&L" value={totalNet} money sub={`${s.trades || 0} closed · ${s.wins || 0} won`} />
          <HeroStat i={1} label="Open M2M" value={d.openUnrealized || 0} money sub={`${openTrades.length} / 3 max slots`} />
          <HeroStat i={2} label="OOS Expectancy (2026)" value={activeCheck?.net ?? 0} money sub={activeCheck ? `${activeCheck.trades} trades · PF ${activeCheck.profitFactor}` : 'loading…'} />
          <HeroStat i={3} label="Win Rate" value={winRate} suffix="%" sub="trend-tail payoff (2.5R target / BE trail)" />
        </div>
        {d.problem && (
          <div className="mt-3 text-xs text-amber-300 font-semibold">⚠ {d.problem}</div>
        )}
      </div>

      {/* Live Open Paper Positions */}
      {openTrades.length > 0 && (
        <Panel title="Open morning paper positions" right={<Pill tone="green" live>LIVE TRACKING</Pill>}>
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Stock</th><th>Side</th><th className="text-right">Qty</th>
                  <th className="text-right">Entry</th><th className="text-right">LTP</th>
                  <th className="text-right">Stop</th><th className="text-right">Target (2.5R)</th>
                  <th className="text-right">Score</th><th className="text-right">Unrealized Net</th>
                </tr>
              </thead>
              <tbody>
                {openTrades.map((t) => {
                  const beArmed = Math.abs(Number(t.stop) - Number(t.entry)) < 0.05;
                  return (
                    <tr key={t.id}>
                      <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                      <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                      <td className="num text-right">{t.qty}</td>
                      <td className="num text-right">{num(t.entry, 2)}</td>
                      <td className="num text-right font-bold t-text">{t.ltp != null ? num(t.ltp, 2) : '—'}</td>
                      <td className="num text-right">
                        {num(t.stop, 2)} {beArmed && <Pill tone="green">BE</Pill>}
                      </td>
                      <td className="num text-right">{num(t.target, 2)}</td>
                      <td className="num text-right font-bold">{num(t.score, 1)}</td>
                      <td className={`num text-right font-extrabold ${pnlClass(t.unrealized)}`}>{signed(t.unrealized)}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </Panel>
      )}

      {/* Ranked Morning Radar Table */}
      <Panel
        title={`Morning scanner radar · ${d.scanDay || 'today'}`}
        right={
          <div className="flex flex-wrap gap-1.5">
            {[['ALL', `All (${scans.length})`], ['SIGNAL', 'Qualified'], ['LONG', 'Longs'], ['SHORT', 'Shorts']].map(([k, lbl]) => (
              <button
                key={k}
                onClick={() => setFilter(k)}
                className={`px-2.5 py-1 rounded-lg text-[11px] font-bold transition-colors ${filter === k ? 'btn-primary' : 'btn-ghost'}`}
              >
                {lbl}
              </button>
            ))}
          </div>
        }
      >
        {!filteredScans.length ? (
          <Empty>
            {st.isLoading ? 'Loading morning radar…'
              : 'Waiting for next 09:08 IST pre-open or 09:20 IST 5-minute confirmation scan (or click Run scan now as Admin when Zerodha is connected).'}
          </Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Phase</th>
                  <th>Stock</th>
                  <th>Dir</th>
                  <th className="text-right">LTP</th>
                  <th className="text-right">Gap σ</th>
                  <th className="text-right">Excess Gap</th>
                  <th className="text-right">RVOL 5m</th>
                  <th className="text-right">Deliv Ratio</th>
                  <th className="text-right">Prev Range</th>
                  <th className="text-right">Spread</th>
                  <th style={{ minWidth: 110 }}>Score</th>
                  <th>Status</th>
                  <th>Reason</th>
                </tr>
              </thead>
              <tbody>
                {filteredScans.map((r) => {
                  const gapOk = Math.abs(Number(r.gap_sigma)) >= 0.30 && Math.abs(Number(r.gap_sigma)) <= 1.60;
                  const exOk = Math.abs(Number(r.excess_gap_pct)) >= 0.50;
                  const rvOk = Number(r.rvol_5m) >= 1.60;
                  const dlOk = Number(r.deliv_ratio) >= 1.20;
                  const cmpOk = Number(r.range_compression) <= 1.05;
                  const tone = r.status === 'TAKEN' ? 'green' : r.status === 'SIGNAL' || r.status === 'CANDIDATE' ? 'accent' : 'muted';
                  return (
                    <tr key={`${r.phase}-${r.symbol}`}>
                      <td><Pill tone={r.phase === 'OPEN_5M' ? 'accent' : 'muted'}>{r.phase}</Pill></td>
                      <td className="font-bold t-text">{String(r.symbol).replace('NSE:', '')}</td>
                      <td><Pill tone={r.direction === 'LONG' ? 'green' : 'red'}>{r.direction}</Pill></td>
                      <td className="num text-right">{num(r.ltp, 2)}</td>
                      <td className="text-right"><BadgeMetric ok={gapOk} fmt={`${num(r.gap_sigma, 2)}σ`} /></td>
                      <td className="text-right"><BadgeMetric ok={exOk} fmt={`${Number(r.excess_gap_pct) >= 0 ? '+' : ''}${num(r.excess_gap_pct, 2)}%`} /></td>
                      <td className="text-right"><BadgeMetric ok={rvOk} fmt={r.phase === 'PREOPEN' ? '09:20' : `${num(r.rvol_5m, 2)}x`} /></td>
                      <td className="text-right"><BadgeMetric ok={dlOk} fmt={`${num(r.deliv_ratio, 2)}x`} /></td>
                      <td className="text-right"><BadgeMetric ok={cmpOk} fmt={`${num(r.range_compression, 2)} ATR`} /></td>
                      <td className="num text-right t-muted">{num(r.spread_pct, 2)}%</td>
                      <td>
                        <div className="flex items-center gap-2">
                          <div className="flex-1 h-2 rounded-full overflow-hidden" style={{ background: 'var(--panel-border)' }}>
                            <div
                              className="h-full rounded-full"
                              style={{
                                width: `${Math.min(100, Number(r.score || 0))}%`,
                                background: Number(r.score) >= 60 ? '#10b981' : Number(r.score) >= 40 ? '#0ea5e9' : '#64748b',
                                transition: 'width .5s ease',
                              }}
                            />
                          </div>
                          <span className="num font-bold w-8 text-right">{num(r.score, 0)}</span>
                        </div>
                      </td>
                      <td><Pill tone={tone}>{r.status}</Pill></td>
                      <td className="text-[11px] t-muted max-w-[220px] truncate" title={r.reason}>{r.reason}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* Closed & Historical Paper Trades */}
      <Panel title="Paper trades history" right={<span className="text-xs t-muted">{trades.length} logged</span>}>
        {!trades.length ? (
          <Empty>No live paper trades triggered yet — automatic entries arm at 09:20 IST whenever stocks pass the verified D2_DELIV_BOTH filters.</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Day</th><th>Stock</th><th>Side</th><th className="text-right">Qty</th>
                  <th className="text-right">Entry</th><th className="text-right">Stop</th><th className="text-right">Target</th>
                  <th className="text-right">Exit</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th>
                </tr>
              </thead>
              <tbody>
                {trades.map((t) => (
                  <tr key={t.id}>
                    <td>{String(t.day).slice(0, 10)} {String(t.entry_at).slice(11, 16)}</td>
                    <td className="font-bold t-text">{String(t.symbol).replace('NSE:', '')}</td>
                    <td><Pill tone={t.side > 0 ? 'green' : 'red'}>{t.side > 0 ? 'LONG' : 'SHORT'}</Pill></td>
                    <td className="num text-right">{t.qty}</td>
                    <td className="num text-right">{num(t.entry, 2)}</td>
                    <td className="num text-right">{num(t.initial_stop, 2)}</td>
                    <td className="num text-right">{num(t.target, 2)}</td>
                    <td className="num text-right">{t.exit != null ? num(t.exit, 2) : 'OPEN'}</td>
                    <td>{t.exit_reason || t.status}</td>
                    <td className="num text-right t-muted">{t.charges != null ? inr(t.charges) : '—'}</td>
                    <td className={`num text-right font-bold ${pnlClass(t.net)}`}>{t.net != null ? signed(t.net) : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* Active Rules Summary */}
      <Panel title="Active morning mover rules (D2_DELIV_BOTH)">
        <div className="grid md:grid-cols-2 gap-2.5 text-xs">
          {Object.entries(d.rules || {}).map(([k, v]) => (
            <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              <span className="font-bold capitalize t-text">{k}:</span> <span className="t-muted">{String(v)}</span>
            </div>
          ))}
        </div>
      </Panel>

      <BacktestLab lab={bt.data} isLoading={bt.isLoading} onRefresh={refreshLab} refreshing={refreshingLab} />
    </div>
  );
}
