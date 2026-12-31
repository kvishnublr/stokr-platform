// Positions › Basis & Arb: unified view of all running trades, click-to-inspect payoff + itemized Zerodha taxes,
// AND live Cross-Expiry Scanner (Fut-Fut Calendar + Fut+Options Combined + Locked Conv/Rev, filter: >= ₹1,000 after taxes).
import { Fragment, useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ResponsiveContainer, AreaChart, Area, XAxis, YAxis, Tooltip, ReferenceLine, CartesianGrid } from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);

function TaxBreakdownCard({ tb, lots = 1, title = 'Itemized Charges & Tax (Round-Trip)' }) {
  if (!tb) return null;
  const rows = [
    ['Gross Edge / Locked', Number(tb.grossRs || 0) * lots, true],
    ['Brokerage (₹20 cap/leg)', -Number(tb.brokerage || 0) * lots, false],
    ['STT (Fut 0.05% / Opt 0.15%)', -Number(tb.stt || 0) * lots, false],
    ['Exchange Txn Fees', -Number(tb.exchange || 0) * lots, false],
    ['SEBI Turnover Fee', -Number(tb.sebi || 0) * lots, false],
    ['Stamp Duty (Buy side)', -Number(tb.stamp || 0) * lots, false],
    ['GST (18% on brok+exch+SEBI)', -Number(tb.gst || 0) * lots, false],
  ];
  const totalCh = Number(tb.totalCharges || 0) * lots;
  const netBeforeTax = Number(tb.netBeforeTax || 0) * lots;
  const estTax = Number(tb.estTax20 || 0) * lots;
  const netAfterTax = Number(tb.netAfterTax || 0) * lots;

  return (
    <div className="rounded-xl p-3 text-xs space-y-1.5" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="font-extrabold t-text mb-1">{title}</div>
      {rows.map(([k, v, bold]) => (
        <div key={k} className="flex justify-between gap-2 num">
          <span className={bold ? 'font-bold t-text' : 't-muted'}>{k}</span>
          <span className={bold ? `font-bold ${pnlClass(v)}` : 't-red'}>{signed(Math.round(v))}</span>
        </div>
      ))}
      <div className="flex justify-between gap-2 pt-1.5 mt-1 border-t num" style={{ borderColor: 'var(--panel-border)' }}>
        <span className="font-bold t-muted">Total Charges &amp; Fees</span>
        <span className="font-bold t-red">−{inr(Math.round(totalCh))}</span>
      </div>
      <div className="flex justify-between gap-2 num">
        <span className="font-bold t-text">Net After All Charges</span>
        <span className={`font-extrabold ${pnlClass(netBeforeTax)}`}>{signed(Math.round(netBeforeTax))}</span>
      </div>
      <div className="flex justify-between gap-2 num">
        <span className="t-muted">Est. Tax (20% STCG/business)</span>
        <span className="t-red">{estTax > 0 ? `−${inr(Math.round(estTax))}` : '₹0'}</span>
      </div>
      <div className="flex justify-between gap-2 pt-1.5 border-t num text-sm" style={{ borderColor: 'var(--panel-border)' }}>
        <span className="font-black t-text">Net Profit After Taxes</span>
        <span className={`font-black ${pnlClass(netAfterTax)}`}>{signed(Math.round(netAfterTax))}</span>
      </div>
    </div>
  );
}

function PayoffChart({ payoff, lots = 1, xLabel = 'Settlement Spot', locked = false }) {
  const data = useMemo(
    () => (payoff || []).map((pt) => ({ x: pt.spot, net: Math.round(Number(pt.net || 0) * lots) })),
    [payoff, lots],
  );
  if (!data.length) return <div className="text-xs t-muted p-4">Payoff curve unavailable.</div>;
  const maxAbs = Math.max(500, ...data.map((d) => Math.abs(d.net)));
  const color = data.every((d) => d.net >= 0) ? '#10b981' : locked ? '#0ea5e9' : '#6366f1';

  return (
    <div className="rounded-xl p-3 flex flex-col" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between mb-1.5">
        <span className="text-xs font-extrabold t-text">{locked ? 'Expiry Payoff (Locked Flat Line)' : 'Scenario Payoff Curve'}</span>
        <span className="text-[10px] t-muted">{xLabel}</span>
      </div>
      <div style={{ width: '100%', height: 185 }}>
        <ResponsiveContainer>
          <AreaChart data={data} margin={{ top: 8, right: 12, left: 4, bottom: 0 }}>
            <defs>
              <linearGradient id={`po-${locked ? 'l' : 'c'}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="5%" stopColor={color} stopOpacity={0.28} />
                <stop offset="95%" stopColor={color} stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.18)" />
            <XAxis dataKey="x" tick={{ fontSize: 10, fill: 'var(--muted)' }} />
            <YAxis tick={{ fontSize: 10, fill: 'var(--muted)' }} domain={[-maxAbs * 1.15, maxAbs * 1.15]} tickFormatter={(v) => `₹${v >= 1000 || v <= -1000 ? `${(v / 1000).toFixed(1)}k` : v}`} />
            <Tooltip
              contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 10, fontSize: 11 }}
              formatter={(v) => [signed(v), 'Net After Charges']}
              labelFormatter={(l) => `${xLabel}: ${l}`}
            />
            <ReferenceLine y={0} stroke="rgba(244,63,94,0.55)" strokeDasharray="4 4" />
            <Area type="monotone" dataKey="net" stroke={color} strokeWidth={2.5} fill={`url(#po-${locked ? 'l' : 'c'})`} />
          </AreaChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}

function LegsBox({ legs, qty, lots = 1 }) {
  if (!legs?.length) return null;
  return (
    <div className="rounded-xl p-3 space-y-1.5 text-xs" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="font-extrabold t-text mb-1">Exact Legs ({qty * lots} qty total)</div>
      {legs.map((l, idx) => {
        const isBuy = l.buy === true || String(l.action).toUpperCase() === 'BUY';
        const px = l.price ?? l.entry;
        return (
          <div key={idx} className="flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-lg num" style={{ background: 'var(--panel-2)' }}>
            <div className="flex items-center gap-2 min-w-0">
              <Pill tone={isBuy ? 'green' : 'red'}>{isBuy ? 'BUY' : 'SELL'}</Pill>
              <span className="font-bold t-text truncate">{l.symbol}</span>
            </div>
            <span className="font-semibold t-text whitespace-nowrap">₹{num(px, 2)}</span>
          </div>
        );
      })}
    </div>
  );
}

export default function BasisArbPositions() {
  const qc = useQueryClient();
  const [expandedPosId, setExpandedPosId] = useState(null);
  const [expandedOppId, setExpandedOppId] = useState(null);
  const [scanFilter, setScanFilter] = useState('OVER1K_TAX');
  const [lots, setLots] = useState(1);
  const [refreshing, setRefreshing] = useState(false);

  const q = useQuery({
    queryKey: ['basis-arb-overview'],
    queryFn: () => client.get('/arbitrage/basis-overview').then((r) => r.data),
    refetchInterval: 30000,
  });

  async function refreshScan() {
    setRefreshing(true);
    try {
      const fresh = await client.get('/arbitrage/basis-overview?refresh=true', { timeout: 60000 }).then((r) => r.data);
      qc.setQueryData(['basis-arb-overview'], fresh);
    } finally {
      setRefreshing(false);
    }
  }

  if (q.isLoading) return <Empty>Scanning live NIFTY / BANKNIFTY / stock futures across expiries + computing taxes…</Empty>;
  const d = q.data || {};
  const mPos = d.mispricingPositions || [];
  const dets = d.detectorStats || [];
  const arb = d.arbSummary || {};
  const carries = d.latestCarries || [];
  const etf = d.etfStats || {};
  const idx = d.indexBasis || [];
  const run = d.runningSummary || {};
  const scan = d.calendarScan || {};
  const rawOpps = scan.opportunities || [];

  const convStat = dets.find((x) => x.detector === 'CONVERSION');
  const openMPos = mPos.filter((x) => x.status === 'OPEN');
  const openLocked = openMPos.reduce((a, x) => a + Number(x.entry_net || 0), 0);
  const expiredNet = mPos.filter((x) => x.status !== 'OPEN').reduce((a, x) => a + Number(x.exit_net || 0), 0);

  const over1kTaxForLots = rawOpps.filter((o) => Number(o.netAfterTax || 0) * lots >= 1000).length;
  const over1kChForLots = rawOpps.filter((o) => Number(o.netAfterCharges || 0) * lots >= 1000).length;

  const filteredOpps = rawOpps.filter((o) => {
    const netT = Number(o.netAfterTax || 0) * lots;
    const netC = Number(o.netAfterCharges || 0) * lots;
    if (scanFilter === 'OVER1K_TAX') return netT >= 1000;
    if (scanFilter === 'OVER1K_CHARGES') return netC >= 1000;
    if (scanFilter === 'FUT_CAL') return o.type === 'FUT_CALENDAR';
    if (scanFilter === 'FUT_OPT') return o.type === 'FUT_OPT_CALENDAR';
    if (scanFilter === 'LOCKED') return o.type === 'LOCKED_CONV_REV';
    return true;
  });

  return (
    <div className="space-y-4">
      {/* Live cross-platform running paper trades bar */}
      <div
        className="rounded-2xl px-4 py-3 flex flex-wrap items-center justify-between gap-2 text-xs"
        style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}
      >
        <div className="flex flex-wrap items-center gap-2">
          <span className="font-black t-text uppercase tracking-wide">Running Paper Trades Right Now:</span>
          <Pill tone={run.conversionOpen ? 'green' : 'muted'}>Conversion Arb: {run.conversionOpen ?? 0}</Pill>
          <Pill tone={run.coreOpen ? 'accent' : 'muted'}>10Y Core: {run.coreOpen ?? 0}</Pill>
          <Pill tone={run.swingOpen ? 'green' : 'muted'}>P10 Swing: {run.swingOpen ?? 0}</Pill>
          <Pill tone={run.fnoM4Open ? 'green' : 'muted'}>M4 Monthly F&amp;O: {run.fnoM4Open ?? 0}</Pill>
          <Pill tone={run.reversalsOpen ? 'amber' : 'muted'}>Reversals: {run.reversalsOpen ?? 0}</Pill>
          <Pill tone={run.stockArbOpen ? 'green' : 'muted'}>Stock Arb: {run.stockArbOpen ?? 0}</Pill>
        </div>
        <span className="text-[11px] t-muted">Click any row below to inspect exact legs, payoff curve &amp; itemized Zerodha taxes.</span>
      </div>

      {/* 4 KPI Tiles */}
      <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3">
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Conversion Paper (Locked)</div>
          <div className={`text-2xl font-extrabold num mt-1 ${pnlClass(openLocked + expiredNet)}`}>{signed(openLocked + expiredNet)}</div>
          <div className="text-[11px] t-muted">{openMPos.length} open ({signed(openLocked)}) · {mPos.length - openMPos.length} settled ({signed(expiredNet)})</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Setups ≥ ₹1,000 After Tax ({lots} lot{lots > 1 ? 's' : ''})</div>
          <div className={`text-2xl font-extrabold num mt-1 ${over1kTaxForLots > 0 ? 't-green' : 't-text'}`}>{over1kTaxForLots}</div>
          <div className="text-[11px] t-muted">{over1kChForLots} ≥ ₹1k pre-tax · {scan.scannedPairs || 0} pairs scanned live</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Conversion Seq-Fill Sim</div>
          <div className={`text-2xl font-extrabold num mt-1 ${pnlClass(convStat?.seq_net)}`}>{signed(convStat?.seq_net || 0)}</div>
          <div className="text-[11px] t-muted">{convStat?.seq_filled || 0} sequential fills · ideal {signed(convStat?.filled_net || 0)}</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Stock Basis P95 / ETF Gaps</div>
          <div className="text-2xl font-extrabold num mt-1 t-text">{num(arb.p95_annual_pct || 0, 2)}%</div>
          <div className="text-[11px] t-muted">{arb.over_8pct_affordable || 0} affordable ≥8% · {etf.gapEvents || 0} ETF gaps ({etf.checks || 0} chk)</div>
        </div>
      </div>

      {/* NEW: Live Cross-Expiry Fut-Fut & Fut+Options Combined Scanner (> ₹1,000 After Taxes!) */}
      <Panel
        title="Cross-Expiry Scanner · Fut–Fut & Fut+Options Combined (Filter: ≥ ₹1,000 After Taxes)"
        right={(
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="t-muted font-bold">Lots:</span>
            <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              {[1, 2, 5].map((n) => (
                <button
                  key={n}
                  onClick={() => setLots(n)}
                  className={`px-2 py-0.5 rounded-md font-bold cursor-pointer ${lots === n ? 'btn-primary' : 't-muted'}`}
                >
                  {n}
                </button>
              ))}
            </div>
            <button className="btn btn-primary text-xs" onClick={refreshScan} disabled={refreshing}>
              {refreshing ? 'Scanning…' : 'Refresh Live Scan'}
            </button>
          </div>
        )}
      >
        <div className="flex flex-wrap items-center gap-1.5 mb-3 text-xs">
          {[
            ['OVER1K_TAX', `≥ ₹1k After Tax (${over1kTaxForLots})`],
            ['OVER1K_CHARGES', `≥ ₹1k After Charges (${over1kChForLots})`],
            ['LOCKED', 'Locked Conv/Rev'],
            ['FUT_CAL', 'Fut ↔ Fut Calendar'],
            ['FUT_OPT', 'Fut + Options Combined'],
            ['ALL', `All / Near Misses (${rawOpps.length})`],
          ].map(([k, lbl]) => (
            <button
              key={k}
              onClick={() => setScanFilter(k)}
              className={`px-2.5 py-1 rounded-lg text-[11px] font-bold cursor-pointer ${scanFilter === k ? 'btn-primary' : 'btn-ghost'}`}
            >
              {lbl}
            </button>
          ))}
          <span className="text-[10px] t-muted ml-auto">
            Live Kite bid/ask · {scan.scannedAt || '—'} · Zerodha 2026 charges + 20% tax
          </span>
        </div>

        {scan.error && <div className="text-xs t-amber mb-2">Scan warning: {scan.error}</div>}

        {!filteredOpps.length ? (
          <Empty>
            0 setups clear ≥ ₹1,000 after charges &amp; 20% tax at <b>{lots} lot{lots > 1 ? 's' : ''}</b> right now (strict live bid/ask — no fake mid-price illusions). Switch to <b>“All / Near Misses”</b> to inspect the closest live spreads.
          </Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Underlying</th><th>Strategy / Expiries</th><th>Risk Type</th>
                  <th className="text-right">Spread / Fair</th><th className="text-right">Edge Pts</th>
                  <th className="text-right">Gross ({lots}L)</th><th className="text-right">Charges</th>
                  <th className="text-right">After Chg</th><th className="text-right">After 20% Tax</th>
                  <th className="text-right">Ann%</th>
                </tr>
              </thead>
              <tbody>
                {filteredOpps.map((o) => {
                  const isExp = expandedOppId === o.id;
                  const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                  const netT = Math.round(Number(o.netAfterTax || 0) * lots);
                  const gross = Math.round(Number(o.grossRs || 0) * lots);
                  const chg = Math.round(Number(o.chargesRs || 0) * lots);
                  return (
                    <Fragment key={o.id}>
                      <tr
                        onClick={() => setExpandedOppId(isExp ? null : o.id)}
                        className="cursor-pointer transition-colors"
                        style={netT >= 1000 ? { background: 'color-mix(in srgb, var(--green) 7%, transparent)' } : undefined}
                      >
                        <td className="font-black t-text">{isExp ? '▾ ' : '▸ '}{o.symbol}</td>
                        <td>
                          <div className="font-bold t-text">{o.strategy}</div>
                          <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                        </td>
                        <td>
                          <Pill tone={o.locked ? 'green' : 'amber'}>{o.locked ? 'LOCKED' : 'CARRY'}</Pill>
                        </td>
                        <td className="num text-right t-muted whitespace-nowrap">
                          {num(o.actualPts, 1)} / {num(o.fairPts, 1)}
                        </td>
                        <td className={`num text-right font-bold ${pnlClass(o.edgePts)}`}>{o.edgePts > 0 ? '+' : ''}{num(o.edgePts, 1)}</td>
                        <td className={`num text-right ${pnlClass(gross)}`}>{signed(gross)}</td>
                        <td className="num text-right t-red">−{inr(chg)}</td>
                        <td className={`num text-right font-bold ${pnlClass(netC)}`}>{signed(netC)}</td>
                        <td className={`num text-right font-black ${pnlClass(netT)}`}>{signed(netT)}</td>
                        <td className="num text-right t-muted">{num(o.annNetPct, 1)}%</td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={10} style={{ background: 'var(--panel-2)', padding: 12 }}>
                            <div className="space-y-2.5">
                              <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                                <span className="font-extrabold t-text">{o.symbol} · {o.strategy} ({lots} lot{lots > 1 ? 's' : ''} = {o.lotSize * lots} qty)</span>
                                <Pill tone={o.locked ? 'green' : 'amber'}>{o.riskNote}</Pill>
                                <span className="t-muted num">Est. Margin: <b className="t-text">{inr(Number(o.estMargin || 0) * lots)}</b></span>
                              </div>
                              <div className="grid lg:grid-cols-3 gap-3">
                                <div className="space-y-2.5">
                                  <LegsBox legs={o.legs} qty={o.lotSize} lots={lots} />
                                  <div className="text-[11px] t-muted px-2">
                                    Uses strict executable depth (<b>ask</b> to buy, <b>bid</b> to sell). Carry spreads are <b>NOT risk-free</b> — check upcoming dividends, corporate actions &amp; leg-by-leg slippage.
                                  </div>
                                </div>
                                <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} />
                                <TaxBreakdownCard tb={o.taxBreakdown} lots={lots} title={`Charges & Tax (${lots} lot${lots > 1 ? 's' : ''})`} />
                              </div>
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* Running & Settled CONVERSION / REVERSAL Paper Positions (CLICK TO INSPECT PAYOFF + TAXES!) */}
      <Panel
        title="Running & Settled Arbitrage Positions (CONVERSION / REVERSAL · Click Row for Payoff & Taxes)"
        right={<Link to="/mispricing" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Full Mispricing Monitor →</Link>}
      >
        {!mPos.length ? (
          <Empty>No CONVERSION/REVERSAL paper positions yet.</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Status</th><th>Detector</th><th>Strike / Expiry</th><th>Entered</th>
                  <th className="text-right">Lots (Qty)</th><th className="text-right">Margin</th>
                  <th className="text-right">Locked Net</th><th className="text-right">After 20% Tax</th>
                  <th className="text-right">Exit Net</th><th>Note</th>
                </tr>
              </thead>
              <tbody>
                {mPos.map((p) => {
                  const isExp = expandedPosId === p.id;
                  return (
                    <Fragment key={p.id}>
                      <tr onClick={() => setExpandedPosId(isExp ? null : p.id)} className="cursor-pointer transition-colors">
                        <td><Pill tone={p.status === 'OPEN' ? 'green' : 'muted'}>{isExp ? '▾ ' : '▸ '}{p.status}</Pill></td>
                        <td className="font-bold t-text">{p.detector} <span className="t-muted font-normal">({p.kind})</span></td>
                        <td className="num">{p.strike} · {p.expiry}</td>
                        <td className="num text-[11px] t-muted whitespace-nowrap">{p.entry_at}</td>
                        <td className="num text-right">{p.lots} ({Number(p.lots) * Number(p.lot)})</td>
                        <td className="num text-right t-muted">{inr(p.margin)}</td>
                        <td className={`num text-right font-bold ${pnlClass(p.entry_net)}`}>{signed(p.entry_net)}</td>
                        <td className={`num text-right font-bold ${pnlClass(p.netAfterTax)}`}>{signed(p.netAfterTax)}</td>
                        <td className={`num text-right font-bold ${p.exit_net != null ? pnlClass(p.exit_net) : 't-muted'}`}>{p.exit_net != null ? signed(p.exit_net) : '—'}</td>
                        <td className="text-[11px] t-muted">{p.exit_reason || 'held toward expiry'}</td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={10} style={{ background: 'var(--panel-2)', padding: 12 }}>
                            <div className="grid lg:grid-cols-3 gap-3">
                              <div className="space-y-2.5">
                                <LegsBox legs={p.parsedLegs} qty={Number(p.lots) * Number(p.lot)} lots={1} />
                                <div className="rounded-xl p-2.5 text-[11px] t-muted space-y-0.5 num" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                                  <div>Entered: <b className="t-text">{p.entry_at}</b></div>
                                  {p.exit_at && <div>Exited: <b className="t-text">{p.exit_at}</b> ({p.exit_reason})</div>}
                                  {p.best_unwind != null && <div>Best unwind seen: <b className={pnlClass(p.best_unwind)}>{signed(p.best_unwind)}</b></div>}
                                </div>
                              </div>
                              <PayoffChart payoff={p.payoff} lots={1} xLabel="Expiry Settlement Spot" locked />
                              <TaxBreakdownCard tb={p.taxBreakdown} lots={1} title="Exact Entry+Exit Taxes & Charges" />
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      {/* NIFTY / BANKNIFTY Spot-Futures Basis */}
      <Panel
        title="NIFTY / BANKNIFTY Cash–Futures Basis vs Fair Carry (6.5% p.a.)"
        right={<span className="text-[11px] t-muted">Fair = Spot × (1 + r × DTE/365)</span>}
      >
        {!idx.length ? (
          <Empty>Live index futures quotes unavailable right now.</Empty>
        ) : (
          <div className="grid md:grid-cols-2 gap-3">
            {idx.map((r) => {
              const rich = Number(r.vsFairPts) > 0;
              return (
                <div key={r.index} className="rounded-xl p-3.5 text-xs num" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-black text-sm t-text">{r.future} <span className="t-muted font-semibold">({r.dte} DTE)</span></span>
                    <Pill tone={r.estAnnNetPct >= 8 ? 'green' : 'muted'}>{r.source} · {num(r.estAnnNetPct, 2)}%/yr net</Pill>
                  </div>
                  <div className="grid grid-cols-3 gap-2 mt-2.5 text-[11px]">
                    <div><span className="t-muted block">Spot</span><b className="t-text">₹{num(r.spot, 2)}</b></div>
                    <div><span className="t-muted block">Future</span><b className="t-text">₹{num(r.futPrice, 2)}</b></div>
                    <div className="text-right"><span className="t-muted block">Fair (6.5%)</span><b className="t-text">₹{num(r.fairPrice, 2)}</b></div>
                  </div>
                  <div className="flex flex-wrap justify-between items-center mt-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }}>
                    <span>Basis: <b className="t-text">{r.basisPts > 0 ? '+' : ''}{num(r.basisPts, 1)} pts ({num(r.basisPct, 2)}%)</b></span>
                    <span className={rich ? 't-green font-bold' : 't-amber font-bold'}>
                      {rich ? `+${num(r.vsFairPts, 1)} pts rich` : `${num(r.vsFairPts, 1)} pts cheap (short cash blocked)`}
                    </span>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </Panel>

      {/* Bottom row: Stock Carries + Detector Track Record */}
      <div className="grid lg:grid-cols-2 gap-4">
        <Panel
          title="Top Stock Cash–Futures Carries (arb_scan_log)"
          right={<Link to="/arbitrage" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Arbitrage page →</Link>}
        >
          <div className="text-[11px] t-muted mb-2">
            Only flag <b>≥8%/yr AND affordable</b>. Compare against FD (~7%) / LIQUIDBEES (~6.5%). Spikes ≥12%/yr usually reflect dividends/events.
          </div>
          {!carries.length ? (
            <Empty>No recent arb_scan_log snapshot.</Empty>
          ) : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead>
                  <tr><th>Stock</th><th>Exp (DTE)</th><th className="text-right">Lot Cap</th><th className="text-right">Basis</th><th className="text-right">Ann Net</th><th>Flag</th></tr>
                </thead>
                <tbody>
                  {carries.map((c, idx2) => {
                    const good = Number(c.annual_pct) >= 8 && c.affordable;
                    const spike = Number(c.annual_pct) >= 12;
                    return (
                      <tr key={`${c.fut_symbol}-${idx2}`}>
                        <td className="font-bold t-text">{c.symbol}</td>
                        <td className="num text-muted whitespace-nowrap">{c.expiry} ({c.days}d)</td>
                        <td className="num text-right">{inr(c.lot_capital)}</td>
                        <td className="num text-right">{num(c.basis_pct, 2)}%</td>
                        <td className={`num text-right font-bold ${good ? 't-green' : spike ? 't-amber' : 't-muted'}`}>{num(c.annual_pct, 2)}%</td>
                        <td>
                          {spike ? <Pill tone="amber">CHECK DIV/EVENT</Pill>
                            : good ? <Pill tone="green">ACTIONABLE</Pill>
                              : <Pill tone="muted">{c.affordable ? '<8%/yr' : 'Too large'}</Pill>}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </Panel>

        <Panel title="Mispricing Detector Track Record (mispricing_trades)">
          {!dets.length ? (
            <Empty>No detector history yet.</Empty>
          ) : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead>
                  <tr><th>Detector</th><th className="text-right">Seen</th><th className="text-right">Filled</th><th className="text-right">Ideal Net</th><th className="text-right">Seq-Fill Net</th></tr>
                </thead>
                <tbody>
                  {dets.map((r) => (
                    <tr key={r.detector}>
                      <td className="font-bold t-text">
                        {r.detector}
                        {r.detector === 'BOX' && <span className="ml-1.5 text-[9px] font-bold t-red">AVOID</span>}
                      </td>
                      <td className="num text-right">{r.trades}</td>
                      <td className="num text-right">{r.filled}</td>
                      <td className={`num text-right font-bold ${pnlClass(r.filled_net)}`}>{signed(r.filled_net)}</td>
                      <td className={`num text-right font-bold ${pnlClass(r.seq_net)}`}>{signed(r.seq_net)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <div className="text-[10px] t-muted mt-2">
            <b>Seq-Fill Net</b> penalizes realistic leg-by-leg execution delay (why <b>CONVERSION</b> beats theoretical-only spreads).
          </div>
        </Panel>
      </div>
    </div>
  );
}
