// Positions › Basis & Arb: unified view of existing live arbitrage & mispricing engines (zero duplicate scanners).
// Combines NIFTY/BANKNIFTY futures basis, Mispricing CONVERSION/REVERSAL paper trades, arb_scan_log carries, & ETF gaps.
import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);

export default function BasisArbPositions() {
  const q = useQuery({
    queryKey: ['basis-arb-overview'],
    queryFn: () => client.get('/arbitrage/basis-overview').then((r) => r.data),
    refetchInterval: 30000,
  });

  if (q.isLoading) return <Empty>Loading live basis, arbitrage, and mispricing data…</Empty>;
  const d = q.data || {};
  const mPos = d.mispricingPositions || [];
  const dets = d.detectorStats || [];
  const arb = d.arbSummary || {};
  const carries = d.latestCarries || [];
  const etf = d.etfStats || {};
  const idx = d.indexBasis || [];

  const convStat = dets.find((x) => x.detector === 'CONVERSION');
  const openMPos = mPos.filter((x) => x.status === 'OPEN');
  const openLocked = openMPos.reduce((a, x) => a + Number(x.entry_net || 0), 0);
  const expiredNet = mPos.filter((x) => x.status !== 'OPEN').reduce((a, x) => a + Number(x.exit_net || 0), 0);

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3">
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Conversion Paper (Locked)</div>
          <div className={`text-2xl font-extrabold num mt-1 ${pnlClass(openLocked + expiredNet)}`}>{signed(openLocked + expiredNet)}</div>
          <div className="text-[11px] t-muted">{openMPos.length} open ({signed(openLocked)}) · {mPos.length - openMPos.length} settled ({signed(expiredNet)})</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Conversion Seq-Fill Sim</div>
          <div className={`text-2xl font-extrabold num mt-1 ${pnlClass(convStat?.seq_net)}`}>{signed(convStat?.seq_net || 0)}</div>
          <div className="text-[11px] t-muted">{convStat?.seq_filled || 0} sequential fills · ideal {signed(convStat?.filled_net || 0)}</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">Stock Basis P95 (Annual)</div>
          <div className="text-2xl font-extrabold num mt-1 t-text">{num(arb.p95_annual_pct || 0, 2)}%</div>
          <div className="text-[11px] t-muted">{arb.total_scans || 0} scans · {arb.over_8pct_affordable || 0} ≥8% &amp; affordable</div>
        </div>
        <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <div className="label">ETF Gap Events</div>
          <div className="text-2xl font-extrabold num mt-1 t-text">{etf.gapEvents || 0}</div>
          <div className="text-[11px] t-muted">{etf.checks || 0} checks (latest {etf.latestDay || '—'})</div>
        </div>
      </div>

      <Panel
        title="NIFTY / BANKNIFTY Cash–Futures Basis vs Fair Carry (6.5% p.a.)"
        right={<span className="text-[11px] t-muted">Fair = Spot × (1 + r × DTE/365) · Retail reference</span>}
      >
        {!idx.length ? (
          <Empty>Live index futures quotes unavailable right now (reconnect Zerodha or wait for market hours).</Empty>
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

      <Panel
        title="Synthetic Basis Paper Positions (CONVERSION / REVERSAL)"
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
                  <th className="text-right">Locked Net</th><th className="text-right">Exit Net</th><th>Note</th>
                </tr>
              </thead>
              <tbody>
                {mPos.map((p) => (
                  <tr key={p.id}>
                    <td><Pill tone={p.status === 'OPEN' ? 'green' : 'muted'}>{p.status}</Pill></td>
                    <td className="font-bold t-text">{p.detector} <span className="t-muted font-normal">({p.kind})</span></td>
                    <td className="num">{p.strike} · {p.expiry}</td>
                    <td className="num text-[11px] t-muted whitespace-nowrap">{p.entry_at}</td>
                    <td className="num text-right">{p.lots} ({Number(p.lots) * Number(p.lot)})</td>
                    <td className="num text-right t-muted">{inr(p.margin)}</td>
                    <td className={`num text-right font-bold ${pnlClass(p.entry_net)}`}>{signed(p.entry_net)}</td>
                    <td className={`num text-right font-bold ${p.exit_net != null ? pnlClass(p.exit_net) : 't-muted'}`}>{p.exit_net != null ? signed(p.exit_net) : '—'}</td>
                    <td className="text-[11px] t-muted">{p.exit_reason || 'held toward expiry'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      <div className="grid lg:grid-cols-2 gap-4">
        <Panel
          title="Top Stock Cash–Futures Carries (arb_scan_log)"
          right={<Link to="/arbitrage" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Arbitrage page →</Link>}
        >
          <div className="text-[11px] t-muted mb-2">
            Only flag <b>≥8%/yr AND affordable</b>. Compare against FD (~7%) / LIQUIDBEES (~6.5%). Spikes ≥12%/yr usually reflect dividends, corporate actions, or wide spreads.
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
