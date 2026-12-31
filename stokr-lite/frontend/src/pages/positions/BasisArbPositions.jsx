// Positions › Basis & Arb: executive-grade live arbitrage command center.
// Obsidian-emerald hero, spotlight opportunity cards with fee waterfall bars, one-click Copy & Paper Trade,
// interactive Recharts payoff curve, tax-slab switcher (0%/20%/30%), live NIFTY/BANKNIFTY gauges, & full paper books.
import { Fragment, useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ResponsiveContainer, AreaChart, Area, XAxis, YAxis, Tooltip, ReferenceLine, CartesianGrid } from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';

const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);

function role() {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role;
  } catch {
    return null;
  }
}

function isDivWarning(opp) {
  return opp && opp.type === 'FUT_CALENDAR'
    && !['NIFTY', 'BANKNIFTY', 'FINNIFTY'].includes(opp.symbol)
    && String(opp.strategy || '').includes('SHORT M1')
    && Number(opp.actualPts || 0) < Number(opp.fairPts || 0);
}

function copyOppPlan(opp, lots, taxPct) {
  const qty = Number(opp.lotSize || 1) * lots;
  const chg = Math.round(Number(opp.chargesRs || 0) * lots);
  const netC = Math.round(Number(opp.netAfterCharges || 0) * lots);
  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
  const lines = [
    `${opp.symbol} | ${opp.strategy} | ${opp.expiries} | ${lots} lot${lots > 1 ? 's' : ''} (${qty} qty)`,
    ...(opp.legs || []).map((l) => `${l.action || (l.buy ? 'BUY' : 'SELL')} ${l.symbol} @ ₹${num(l.price ?? l.entry, 2)}`),
    `Gross: ${signed(Math.round(Number(opp.grossRs || 0) * lots))} | Charges: -${inr(chg)} | After Chg: ${signed(netC)} | After ${taxPct}% Tax: ${signed(netT)}`,
    `Est. Margin: ${inr(Math.round(Number(opp.estMargin || 0) * lots))} | Risk: ${opp.riskNote}`,
  ];
  navigator.clipboard?.writeText(lines.join('\n'));
}

function FeeWaterfallBar({ gross, charges, netAfterCharges, taxAmt }) {
  const g = Math.max(1, Math.abs(gross));
  const net = Math.max(0, netAfterCharges - taxAmt);
  const chPct = Math.min(100, (Math.max(0, charges) / g) * 100);
  const txPct = Math.min(100 - chPct, (Math.max(0, taxAmt) / g) * 100);
  const ntPct = Math.max(0, 100 - chPct - txPct);
  if (gross <= 0) {
    return (
      <div className="h-2 w-full rounded-full overflow-hidden" style={{ background: 'rgba(244,63,94,0.25)' }}>
        <div className="h-full bg-rose-500" style={{ width: '100%' }} />
      </div>
    );
  }
  return (
    <div className="space-y-1">
      <div className="h-2 w-full rounded-full overflow-hidden flex" style={{ background: 'var(--panel-2)' }}>
        <div style={{ width: `${ntPct}%`, background: 'linear-gradient(90deg, #10b981, #34d399)' }} title={`Net kept: ${inr(net)}`} />
        <div style={{ width: `${txPct}%`, background: '#f59e0b' }} title={`Tax: ${inr(taxAmt)}`} />
        <div style={{ width: `${chPct}%`, background: '#f43f5e' }} title={`Charges: ${inr(charges)}`} />
      </div>
      <div className="flex justify-between text-[9px] t-muted num">
        <span style={{ color: '#10b981' }}>● Kept {Math.round(ntPct)}%</span>
        <span style={{ color: '#f59e0b' }}>● Tax {Math.round(txPct)}%</span>
        <span style={{ color: '#f43f5e' }}>● Fees {Math.round(chPct)}%</span>
      </div>
    </div>
  );
}

function TaxBreakdownCard({ tb, lots = 1, taxPct = 20, setTaxPct, estMargin = 0, days = 0, title = 'Itemized Charges & Tax' }) {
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
  const estTax = netBeforeTax > 0 ? netBeforeTax * (taxPct / 100) : 0;
  const netAfterTax = netBeforeTax - estTax;
  const romPct = estMargin > 0 ? (netAfterTax / estMargin) * 100 : null;
  const annPct = romPct != null && days > 0 ? romPct * (365 / days) : null;

  return (
    <div className="rounded-2xl p-3.5 text-xs space-y-1.5" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between gap-2 mb-1">
        <span className="font-extrabold t-text">{title}</span>
        {setTaxPct && (
          <div className="inline-flex rounded-md p-0.5 gap-0.5 text-[10px]" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[0, 20, 30].map((t) => (
              <button
                key={t}
                type="button"
                onClick={() => setTaxPct(t)}
                className={`px-1.5 py-0.5 rounded font-bold cursor-pointer ${taxPct === t ? 'btn-primary' : 't-muted'}`}
              >
                {t}%
              </button>
            ))}
          </div>
        )}
      </div>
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
        <span className="font-bold t-text">Net After Charges</span>
        <span className={`font-extrabold ${pnlClass(netBeforeTax)}`}>{signed(Math.round(netBeforeTax))}</span>
      </div>
      <div className="flex justify-between gap-2 num">
        <span className="t-muted">Est. Tax ({taxPct}% slab)</span>
        <span className="t-red">{estTax > 0 ? `−${inr(Math.round(estTax))}` : '₹0'}</span>
      </div>
      <div className="flex justify-between gap-2 pt-1.5 border-t num text-sm" style={{ borderColor: 'var(--panel-border)' }}>
        <span className="font-black t-text">Net Pocketed</span>
        <span className={`font-black ${pnlClass(netAfterTax)}`}>{signed(Math.round(netAfterTax))}</span>
      </div>
      {romPct != null && (
        <div className="flex justify-between gap-2 text-[10px] t-muted pt-1 num">
          <span>Return on Margin: <b className={pnlClass(romPct)}>{num(romPct, 2)}%</b></span>
          {annPct != null && <span>Ann. Post-Tax: <b className={pnlClass(annPct)}>{num(annPct, 1)}%/yr</b></span>}
        </div>
      )}
    </div>
  );
}

function PayoffChart({ payoff, lots = 1, xLabel = 'Settlement Spot', locked = false }) {
  const data = useMemo(
    () => (payoff || []).map((pt) => ({ x: pt.spot, net: Math.round(Number(pt.net || 0) * lots) })),
    [payoff, lots],
  );
  if (!data.length) return <div className="text-xs t-muted p-4">Payoff curve unavailable.</div>;
  const maxAbs = Math.max(1000, ...data.map((d) => Math.abs(d.net)));
  const niceMax = Math.ceil(maxAbs / 1000) * 1000;
  const allPos = data.every((d) => d.net >= 0);
  const color = allPos ? '#10b981' : locked ? '#0ea5e9' : '#6366f1';

  return (
    <div className="rounded-2xl p-3.5 flex flex-col" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between mb-2">
        <span className="text-xs font-extrabold t-text">{locked ? 'Expiry Payoff · Locked Flat' : 'Scenario Payoff Curve'}</span>
        <Pill tone={allPos ? 'green' : 'accent'}>{allPos ? 'ALWAYS POSITIVE' : xLabel}</Pill>
      </div>
      <div style={{ width: '100%', height: 205 }}>
        <ResponsiveContainer>
          <AreaChart data={data} margin={{ top: 10, right: 14, left: 4, bottom: 0 }}>
            <defs>
              <linearGradient id={`po-wow-${locked ? 'l' : 'c'}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="5%" stopColor={color} stopOpacity={0.34} />
                <stop offset="95%" stopColor={color} stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.16)" />
            <XAxis dataKey="x" tick={{ fontSize: 10, fill: 'var(--muted)' }} />
            <YAxis
              width={48}
              tick={{ fontSize: 10, fill: 'var(--muted)' }}
              domain={[-niceMax, niceMax]}
              ticks={[-niceMax, Math.round(-niceMax / 2), 0, Math.round(niceMax / 2), niceMax]}
              tickFormatter={(v) => {
                const n = Math.round(Number(v));
                if (n === 0) return '₹0';
                return `${n < 0 ? '-' : ''}₹${Math.abs(n) >= 1000 ? `${(Math.abs(n) / 1000).toFixed(Math.abs(n) % 1000 === 0 ? 0 : 1)}k` : Math.abs(n)}`;
              }}
            />
            <Tooltip
              contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 12, fontSize: 11, boxShadow: '0 10px 30px -12px rgba(0,0,0,0.45)' }}
              formatter={(v) => [signed(v), 'Net After Charges']}
              labelFormatter={(l) => `${xLabel}: ${l}`}
            />
            <ReferenceLine y={0} stroke="rgba(244,63,94,0.6)" strokeDasharray="4 4" />
            <Area type="monotone" dataKey="net" stroke={color} strokeWidth={2.75} fill={`url(#po-wow-${locked ? 'l' : 'c'})`} />
          </AreaChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}

function LegsBox({ legs, qty, lots = 1, onCopy, copied }) {
  if (!legs?.length) return null;
  return (
    <div className="rounded-2xl p-3.5 space-y-2 text-xs" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between gap-2">
        <span className="font-extrabold t-text">Exact Legs ({qty * lots} qty)</span>
        {onCopy && (
          <button
            type="button"
            onClick={onCopy}
            className="text-[10px] font-bold px-2 py-0.5 rounded-md cursor-pointer"
            style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}
          >
            {copied ? '✓ Copied!' : 'Copy Plan'}
          </button>
        )}
      </div>
      {legs.map((l, idx) => {
        const isBuy = l.buy === true || String(l.action).toUpperCase() === 'BUY';
        const px = l.price ?? l.entry;
        return (
          <div key={idx} className="flex items-center justify-between gap-2 px-3 py-2 rounded-xl num" style={{ background: 'var(--panel-2)', borderLeft: `3px solid ${isBuy ? '#10b981' : '#f43f5e'}` }}>
            <div className="flex items-center gap-2 min-w-0">
              <Pill tone={isBuy ? 'green' : 'red'}>{isBuy ? 'BUY' : 'SELL'}</Pill>
              <span className="font-bold t-text truncate">{l.symbol}</span>
            </div>
            <span className="font-extrabold t-text whitespace-nowrap">
              ₹{Number(px || 0).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}
              <span className="ml-1 text-[9px] font-bold t-muted uppercase">{isBuy ? 'ask' : 'bid'}</span>
            </span>
          </div>
        );
      })}
    </div>
  );
}

function BasisBulletGauge({ r }) {
  const rich = Number(r.vsFairPts) > 0;
  const maxSpan = Math.max(80, Math.abs(Number(r.basisPts)) * 1.35, Math.abs(Number(r.fairPrice - r.spot)) * 1.35);
  const fairPct = Math.min(92, Math.max(8, ((Number(r.fairPrice) - Number(r.spot)) / maxSpan) * 100));
  const futPct = Math.min(96, Math.max(4, ((Number(r.futPrice) - Number(r.spot)) / maxSpan) * 100));
  const beatsFd = Number(r.estAnnNetPct) >= 7.0;

  return (
    <div className="rounded-2xl p-4 text-xs num stokr-card-lift" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between gap-2">
        <div>
          <span className="font-black text-base t-text">{r.future}</span>
          <span className="ml-2 text-[11px] t-muted">{r.dte} DTE</span>
        </div>
        <Pill tone={beatsFd ? 'green' : 'muted'}>{r.source} · {num(r.estAnnNetPct, 2)}%/yr net</Pill>
      </div>
      <div className="grid grid-cols-3 gap-2 mt-3 text-[11px]">
        <div><span className="t-muted block">Spot</span><b className="t-text text-sm">₹{num(r.spot, 2)}</b></div>
        <div><span className="t-muted block">Live Future</span><b className="t-text text-sm">₹{num(r.futPrice, 2)}</b></div>
        <div className="text-right"><span className="t-muted block">Fair (6.5%)</span><b className="t-text text-sm">₹{num(r.fairPrice, 2)}</b></div>
      </div>
      <div className="mt-3 relative h-2.5 rounded-full" style={{ background: 'var(--panel)' }}>
        <div className="h-full rounded-full" style={{ width: `${futPct}%`, background: rich ? 'linear-gradient(90deg, #0ea5e9, #10b981)' : 'linear-gradient(90deg, #f59e0b, #f43f5e)' }} />
        <div className="absolute -top-1 w-0.5 h-4 rounded" style={{ left: `${fairPct}%`, background: 'var(--text)', opacity: 0.7 }} title={`Fair carry: ₹${num(r.fairPrice, 2)}`} />
      </div>
      <div className="flex flex-wrap justify-between items-center mt-2 text-[11px]">
        <span className="t-muted">Basis: <b className="t-text">{r.basisPts > 0 ? '+' : ''}{num(r.basisPts, 1)} pts ({num(r.basisPct, 2)}%)</b></span>
        <span className={rich ? 't-green font-extrabold' : 't-amber font-extrabold'}>
          {rich ? `+${num(r.vsFairPts, 1)} pts rich vs fair` : `${num(r.vsFairPts, 1)} pts cheap`}
        </span>
      </div>
    </div>
  );
}

export default function BasisArbPositions() {
  const qc = useQueryClient();
  const admin = role() === 'ADMIN';
  const [expandedPosId, setExpandedPosId] = useState(null);
  const [expandedOppId, setExpandedOppId] = useState(null);
  const [scanFilter, setScanFilter] = useState('OVER1K_TAX');
  const [viewMode, setViewMode] = useState('cards');
  const [search, setSearch] = useState('');
  const [lots, setLots] = useState(1);
  const [taxPct, setTaxPct] = useState(20);
  const [refreshing, setRefreshing] = useState(false);
  const [copiedId, setCopiedId] = useState(null);
  const [paperMsg, setPaperMsg] = useState(null);

  const q = useQuery({
    queryKey: ['basis-arb-overview'],
    queryFn: () => client.get('/arbitrage/basis-overview').then((r) => r.data),
    refetchInterval: 30000,
  });

  const openPaperMut = useMutation({
    mutationFn: ({ id, l }) => client.post(`/arbitrage/calendar-paper?id=${encodeURIComponent(id)}&lots=${l}`).then((r) => r.data),
    onSuccess: (res) => {
      setPaperMsg(res?.ok ? { ok: true, text: `Paper trade opened: ${res.opened?.symbol} ${res.opened?.strategy} (${res.opened?.lots}L)` } : { ok: false, text: res?.error || 'Could not open' });
      qc.invalidateQueries({ queryKey: ['basis-arb-overview'] });
    },
    onError: (e) => setPaperMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
  });

  const closePaperMut = useMutation({
    mutationFn: (posId) => client.post(`/arbitrage/calendar-paper/${encodeURIComponent(posId)}/close`).then((r) => r.data),
    onSuccess: (res) => {
      setPaperMsg(res?.ok ? { ok: true, text: `Paper trade closed: ${res.closed?.symbol} · Net ${signed(res.closed?.netRs)}` } : { ok: false, text: res?.error || 'Could not close' });
      qc.invalidateQueries({ queryKey: ['basis-arb-overview'] });
    },
    onError: (e) => setPaperMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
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

  if (q.isLoading) return <Empty>Scanning live NIFTY / BANKNIFTY / stock futures across expiries &amp; computing Zerodha taxes…</Empty>;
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
  const calPb = d.calendarPaper || {};
  const calOpen = calPb.open || [];
  const calClosed = calPb.closed || [];

  const totalRunningAll = Number(run.conversionOpen || 0) + Number(run.coreOpen || 0) + Number(run.swingOpen || 0)
    + Number(run.fnoM4Open || 0) + Number(run.reversalsOpen || 0) + Number(run.stockArbOpen || 0) + calOpen.length;

  const convStat = dets.find((x) => x.detector === 'CONVERSION');
  const openMPos = mPos.filter((x) => x.status === 'OPEN');
  const openLocked = openMPos.reduce((a, x) => a + Number(x.entry_net || 0), 0);
  const expiredNet = mPos.filter((x) => x.status !== 'OPEN').reduce((a, x) => a + Number(x.exit_net || 0), 0);

  const calcNetTax = (o) => {
    const nc = Number(o.netAfterCharges || 0) * lots;
    return nc > 0 ? nc * (1 - taxPct / 100) : nc;
  };
  const over1kTaxCount = rawOpps.filter((o) => calcNetTax(o) >= 1000).length;
  const over1kChCount = rawOpps.filter((o) => Number(o.netAfterCharges || 0) * lots >= 1000).length;
  const bestOpp = rawOpps.length ? rawOpps[0] : null;
  const bestNetTax = bestOpp ? Math.round(calcNetTax(bestOpp)) : 0;

  const qText = search.trim().toUpperCase();
  const filteredOpps = rawOpps.filter((o) => {
    if (qText && !String(o.symbol).toUpperCase().includes(qText) && !String(o.strategy).toUpperCase().includes(qText)) return false;
    const netT = calcNetTax(o);
    const netC = Number(o.netAfterCharges || 0) * lots;
    if (scanFilter === 'OVER1K_TAX') return netT >= 1000;
    if (scanFilter === 'OVER1K_CHARGES') return netC >= 1000;
    if (scanFilter === 'FUT_CAL') return o.type === 'FUT_CALENDAR';
    if (scanFilter === 'FUT_OPT') return o.type === 'FUT_OPT_CALENDAR';
    if (scanFilter === 'LOCKED') return o.type === 'LOCKED_CONV_REV';
    return true;
  });

  const handleCopy = (opp) => {
    copyOppPlan(opp, lots, taxPct);
    setCopiedId(opp.id);
    setTimeout(() => setCopiedId(null), 1600);
  };

  return (
    <div className="space-y-4">
      {/* WOW Obsidian-Emerald Hero Command Banner */}
      <section
        className="rounded-3xl p-5 md:p-6 relative overflow-hidden"
        style={{
          color: '#fff',
          background: 'radial-gradient(680px 260px at 0% 0%, rgba(16,185,129,0.38), transparent 62%), radial-gradient(560px 240px at 100% 100%, rgba(14,165,233,0.30), transparent 60%), linear-gradient(135deg, #07111f 0%, #0d1d33 55%, #091624 100%)',
          boxShadow: '0 22px 48px -24px rgba(2,6,23,0.75)',
        }}
      >
        <div className="flex flex-wrap items-start justify-between gap-4 relative z-10">
          <div className="space-y-2">
            <div className="flex flex-wrap items-center gap-2">
              <span className="inline-flex items-center gap-1.5 text-[10px] font-black uppercase tracking-widest px-2.5 py-1 rounded-full" style={{ background: 'rgba(16,185,129,0.22)', color: '#6ee7b7', border: '1px solid rgba(16,185,129,0.4)' }}>
                <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse" />
                Live Depth · {scan.scannedPairs || 0} Pairs
              </span>
              <span className="text-[11px]" style={{ color: 'rgba(255,255,255,0.65)' }}>
                Scanned {scan.scannedAt ? String(scan.scannedAt).replace('T', ' ') : 'now'} IST · Zerodha 2026 taxes
              </span>
            </div>
            <h2 className="text-2xl md:text-3xl font-black tracking-tight">Basis, Calendar &amp; Mispricing Command</h2>
            <div className="flex flex-wrap gap-1.5 pt-0.5">
              {[
                ['Conv Arb', run.conversionOpen || 0, '#10b981'],
                ['Cal Paper', calOpen.length, '#0ea5e9'],
                ['10Y Core', run.coreOpen || 0, '#818cf8'],
                ['P10 Swing', run.swingOpen || 0, '#34d399'],
                ['M4 F&O', run.fnoM4Open || 0, '#22d3ee'],
                ['Reversals', run.reversalsOpen || 0, '#fbbf24'],
              ].map(([lbl, cnt, col]) => (
                <span
                  key={lbl}
                  className="text-[10px] font-bold px-2 py-0.5 rounded-full num"
                  style={{ background: 'rgba(255,255,255,0.09)', border: `1px solid ${cnt > 0 ? col : 'rgba(255,255,255,0.12)'}`, color: cnt > 0 ? '#fff' : 'rgba(255,255,255,0.5)' }}
                >
                  {lbl}: {cnt}
                </span>
              ))}
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex rounded-xl p-1 gap-0.5 text-xs" style={{ background: 'rgba(255,255,255,0.09)' }}>
              <span className="px-2 py-1 text-[10px] uppercase font-bold self-center" style={{ color: 'rgba(255,255,255,0.65)' }}>Lots</span>
              {[1, 2, 5].map((n) => (
                <button
                  key={n}
                  type="button"
                  onClick={() => setLots(n)}
                  className="px-2.5 py-1 rounded-lg font-extrabold cursor-pointer transition"
                  style={lots === n ? { background: '#10b981', color: '#052e16' } : { color: 'rgba(255,255,255,0.8)' }}
                >
                  {n}
                </button>
              ))}
            </div>
            <div className="inline-flex rounded-xl p-1 gap-0.5 text-xs" style={{ background: 'rgba(255,255,255,0.09)' }}>
              <span className="px-2 py-1 text-[10px] uppercase font-bold self-center" style={{ color: 'rgba(255,255,255,0.65)' }}>Tax</span>
              {[0, 20, 30].map((t) => (
                <button
                  key={t}
                  type="button"
                  onClick={() => setTaxPct(t)}
                  className="px-2 py-1 rounded-lg font-extrabold cursor-pointer transition"
                  style={taxPct === t ? { background: '#0ea5e9', color: '#082f49' } : { color: 'rgba(255,255,255,0.8)' }}
                >
                  {t}%
                </button>
              ))}
            </div>
            <button
              type="button"
              onClick={refreshScan}
              disabled={refreshing}
              className="px-4 py-2 rounded-xl text-xs font-black cursor-pointer transition disabled:opacity-60"
              style={{ background: 'linear-gradient(135deg, #10b981, #06b6d4)', color: '#022c22', boxShadow: '0 8px 20px -8px rgba(16,185,129,0.7)' }}
            >
              {refreshing ? 'Scanning…' : '⟳ Refresh Live Scan'}
            </button>
          </div>
        </div>

        {/* 4 Hero Stat Glass Tiles */}
        <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 mt-5 relative z-10">
          {[
            ['Setups ≥ ₹1k After Tax', over1kTaxCount, `${over1kChCount} pre-tax · ${lots} lot${lots > 1 ? 's' : ''}`, false, '#34d399'],
            ['Best Live Net Edge', bestNetTax, bestOpp ? `${bestOpp.symbol} · ${bestOpp.strategy}` : 'no spread yet', true, bestNetTax >= 1000 ? '#34d399' : '#e2e8f0'],
            ['Conversion Paper Locked', openLocked + expiredNet, `${openMPos.length} open · ${mPos.length - openMPos.length} settled`, true, '#6ee7b7'],
            ['Active Platform Trades', totalRunningAll, `Seq-fill sim ${signed(convStat?.seq_net || 0)}`, false, '#7dd3fc'],
          ].map(([k, v, sub, isMoney, col]) => (
            <div key={k} className="rounded-2xl px-4 py-3" style={{ background: 'rgba(255,255,255,0.06)', border: '1px solid rgba(255,255,255,0.12)', backdropFilter: 'blur(8px)' }}>
              <div className="text-[10px] uppercase tracking-wider font-bold" style={{ color: 'rgba(255,255,255,0.62)' }}>{k}</div>
              <div className="text-2xl font-black num mt-0.5" style={{ color: col }}>
                {isMoney ? <AnimatedNumber value={Number(v || 0)} format={(x) => signed(Math.round(x))} /> : v}
              </div>
              <div className="text-[11px] truncate" style={{ color: 'rgba(255,255,255,0.65)' }}>{sub}</div>
            </div>
          ))}
        </div>
      </section>

      {paperMsg && (
        <div
          className="rounded-2xl px-4 py-2.5 text-xs font-bold flex items-center justify-between"
          style={{
            background: paperMsg.ok ? 'rgba(16,185,129,0.12)' : 'rgba(244,63,94,0.12)',
            border: `1px solid ${paperMsg.ok ? 'rgba(16,185,129,0.35)' : 'rgba(244,63,94,0.35)'}`,
            color: paperMsg.ok ? 'var(--green)' : 'var(--red)',
          }}
        >
          <span>{paperMsg.text}</span>
          <button type="button" onClick={() => setPaperMsg(null)} className="cursor-pointer opacity-70 hover:opacity-100">✕</button>
        </div>
      )}

      {/* Cross-Expiry Opportunities: Spotlight Cards + Full Interactive Table */}
      <Panel
        title="Cross-Expiry Scanner · Fut–Fut & Fut+Options Combined"
        right={(
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <input
              type="text"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="Search symbol…"
              className="px-2.5 py-1 rounded-lg text-xs border t-text"
              style={{ background: 'var(--panel-2)', borderColor: 'var(--panel-border)', width: 120 }}
            />
            <div className="inline-flex rounded-lg p-0.5 gap-0.5" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              {[['cards', 'Cards'], ['table', 'Table']].map(([m, l]) => (
                <button key={m} type="button" onClick={() => setViewMode(m)} className={`px-2 py-0.5 rounded text-[11px] font-bold cursor-pointer ${viewMode === m ? 'btn-primary' : 't-muted'}`}>{l}</button>
              ))}
            </div>
          </div>
        )}
      >
        <div className="flex flex-wrap items-center gap-1.5 mb-3.5 text-xs">
          {[
            ['OVER1K_TAX', `≥ ₹1k After ${taxPct}% Tax (${over1kTaxCount})`],
            ['OVER1K_CHARGES', `≥ ₹1k After Charges (${over1kChCount})`],
            ['LOCKED', 'Locked Conv/Rev'],
            ['FUT_CAL', 'Fut ↔ Fut'],
            ['FUT_OPT', 'Fut + Options'],
            ['ALL', `All / Near Misses (${rawOpps.length})`],
          ].map(([k, lbl]) => (
            <button
              key={k}
              type="button"
              onClick={() => setScanFilter(k)}
              className={`px-2.5 py-1 rounded-lg text-[11px] font-bold cursor-pointer transition ${scanFilter === k ? 'btn-primary' : 'btn-ghost'}`}
            >
              {lbl}
            </button>
          ))}
        </div>

        {scan.error && <div className="text-xs t-amber mb-2">Scan warning: {scan.error}</div>}

        {!filteredOpps.length ? (
          <Empty>
            0 setups clear ≥ ₹1,000 after charges &amp; {taxPct}% tax at <b>{lots} lot{lots > 1 ? 's' : ''}</b> right now. Switch to <b>“All / Near Misses”</b> to inspect the tightest live spreads.
          </Empty>
        ) : viewMode === 'cards' ? (
          <div className="space-y-3">
            <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-3.5">
              {filteredOpps.map((o) => {
                const isExp = expandedOppId === o.id;
                const gross = Math.round(Number(o.grossRs || 0) * lots);
                const chg = Math.round(Number(o.chargesRs || 0) * lots);
                const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                const taxAmt = Math.round(netC > 0 ? netC * (taxPct / 100) : 0);
                const netT = netC - taxAmt;
                const divWarn = isDivWarning(o);
                const accent = o.locked ? '#10b981' : '#f59e0b';
                return (
                  <div
                    key={o.id}
                    className="rounded-2xl overflow-hidden stokr-card-lift cursor-pointer"
                    style={{
                      background: 'var(--panel-2)',
                      border: `1px solid ${isExp ? accent : netT >= 1000 ? 'color-mix(in srgb, var(--green) 48%, transparent)' : 'var(--panel-border)'}`,
                      borderTop: `3px solid ${accent}`,
                      boxShadow: netT >= 1000 ? '0 14px 30px -20px rgba(16,185,129,0.55)' : undefined,
                    }}
                    onClick={() => setExpandedOppId(isExp ? null : o.id)}
                  >
                    <div className="p-4 space-y-3">
                      <div className="flex items-start justify-between gap-2">
                        <div>
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="text-lg font-black t-text">{o.symbol}</span>
                            <Pill tone={o.locked ? 'green' : 'amber'}>{o.locked ? 'LOCKED' : 'CARRY'}</Pill>
                            {divWarn && <Pill tone="red">Check Div</Pill>}
                          </div>
                          <div className="text-[11px] font-bold t-muted mt-0.5">{o.strategy}</div>
                          <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · {o.lotSize * lots} qty</div>
                        </div>
                        <div className="text-right">
                          <div className="text-[9px] uppercase font-bold t-muted">After {taxPct}% Tax</div>
                          <div className={`text-xl font-black num leading-tight ${pnlClass(netT)}`}>{signed(netT)}</div>
                          <div className="text-[10px] t-muted num">{num(o.annNetPct, 1)}%/yr gross-of-tax</div>
                        </div>
                      </div>

                      <div className="grid grid-cols-3 gap-2 text-[10px] num rounded-xl px-2.5 py-2" style={{ background: 'var(--panel)' }}>
                        <div><span className="t-muted block">Spread / Fair</span><b className="t-text">{num(o.actualPts, 1)} / {num(o.fairPts, 1)}</b></div>
                        <div><span className="t-muted block">Edge</span><b className={pnlClass(o.edgePts)}>{o.edgePts > 0 ? '+' : ''}{num(o.edgePts, 1)} pts</b></div>
                        <div className="text-right"><span className="t-muted block">Est. Margin</span><b className="t-text">{inr(Number(o.estMargin || 0) * lots)}</b></div>
                      </div>

                      <FeeWaterfallBar gross={gross} charges={chg} netAfterCharges={netC} taxAmt={taxAmt} />

                      <div className="flex items-center justify-between gap-2 pt-1" onClick={(e) => e.stopPropagation()}>
                        <button
                          type="button"
                          onClick={() => setExpandedOppId(isExp ? null : o.id)}
                          className="text-[11px] font-bold cursor-pointer"
                          style={{ color: 'var(--accent)' }}
                        >
                          {isExp ? 'Hide Payoff ▲' : 'Payoff & Taxes ▼'}
                        </button>
                        <div className="flex gap-1.5">
                          <button
                            type="button"
                            onClick={() => handleCopy(o)}
                            className="px-2.5 py-1 rounded-lg text-[10px] font-bold cursor-pointer"
                            style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}
                          >
                            {copiedId === o.id ? '✓ Copied' : 'Copy'}
                          </button>
                          {admin && (
                            <button
                              type="button"
                              disabled={openPaperMut.isPending}
                              onClick={() => openPaperMut.mutate({ id: o.id, l: lots })}
                              className="px-2.5 py-1 rounded-lg text-[10px] font-extrabold cursor-pointer disabled:opacity-50"
                              style={{ background: 'linear-gradient(135deg, #10b981, #0ea5e9)', color: '#042f2e' }}
                            >
                              + Paper
                            </button>
                          )}
                        </div>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>

            {expandedOppId && (() => {
              const o = filteredOpps.find((x) => x.id === expandedOppId);
              if (!o) return null;
              return (
                <div className="rounded-3xl p-4 md:p-5 space-y-3" style={{ background: 'var(--panel-2)', border: '1px solid color-mix(in srgb, var(--accent) 45%, transparent)' }}>
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="text-base font-black t-text">{o.symbol} · {o.strategy} ({lots}L = {o.lotSize * lots} qty)</span>
                      <Pill tone={o.locked ? 'green' : 'amber'}>{o.riskNote}</Pill>
                      {isDivWarning(o) && <Pill tone="red">Check Feb/Q3 Ex-Dividend Date!</Pill>}
                    </div>
                    <button type="button" onClick={() => setExpandedOppId(null)} className="text-xs t-muted cursor-pointer font-bold">Close ✕</button>
                  </div>
                  <div className="grid lg:grid-cols-3 gap-3.5">
                    <div className="space-y-2.5">
                      <LegsBox legs={o.legs} qty={o.lotSize} lots={lots} onCopy={() => handleCopy(o)} copied={copiedId === o.id} />
                      <div className="rounded-xl p-3 text-[11px] t-muted" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                        <b>Why two expiries can show the same price:</b> These are real live Kite executable quotes (<b>bid</b> to sell near-month, <b>ask</b> to buy next-month). When M2 ≈ M1 (or cheaper than fair carry), the market is typically pricing in an <b>upcoming interim dividend / corporate action</b> between expiries — verify on NSE before entering!
                      </div>
                    </div>
                    <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} />
                    <TaxBreakdownCard
                      tb={o.taxBreakdown}
                      lots={lots}
                      taxPct={taxPct}
                      setTaxPct={setTaxPct}
                      estMargin={Number(o.estMargin || 0) * lots}
                      days={o.days}
                      title={`Taxes & Return (${lots}L)`}
                    />
                  </div>
                </div>
              );
            })()}
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead>
                <tr>
                  <th>Underlying</th><th>Strategy / Expiries</th><th>Risk</th>
                  <th className="text-right">Spread / Fair</th><th className="text-right">Edge</th>
                  <th className="text-right">Gross</th><th className="text-right">Charges</th>
                  <th className="text-right">After Chg</th><th className="text-right">After {taxPct}% Tax</th><th></th>
                </tr>
              </thead>
              <tbody>
                {filteredOpps.map((o) => {
                  const isExp = expandedOppId === o.id;
                  const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
                  return (
                    <Fragment key={o.id}>
                      <tr onClick={() => setExpandedOppId(isExp ? null : o.id)} className="cursor-pointer">
                        <td className="font-black t-text">{isExp ? '▾ ' : '▸ '}{o.symbol}</td>
                        <td><div className="font-bold">{o.strategy}</div><div className="text-[10px] t-muted num">{o.expiries} · {o.days}d</div></td>
                        <td><Pill tone={o.locked ? 'green' : 'amber'}>{o.locked ? 'LOCKED' : 'CARRY'}</Pill></td>
                        <td className="num text-right t-muted">{num(o.actualPts, 1)} / {num(o.fairPts, 1)}</td>
                        <td className={`num text-right font-bold ${pnlClass(o.edgePts)}`}>{o.edgePts > 0 ? '+' : ''}{num(o.edgePts, 1)}</td>
                        <td className="num text-right">{signed(Math.round(Number(o.grossRs || 0) * lots))}</td>
                        <td className="num text-right t-red">−{inr(Math.round(Number(o.chargesRs || 0) * lots))}</td>
                        <td className={`num text-right font-bold ${pnlClass(netC)}`}>{signed(netC)}</td>
                        <td className={`num text-right font-black ${pnlClass(netT)}`}>{signed(netT)}</td>
                        <td onClick={(e) => e.stopPropagation()}>
                          {admin && <button type="button" onClick={() => openPaperMut.mutate({ id: o.id, l: lots })} className="text-[10px] font-bold px-2 py-0.5 rounded btn-primary cursor-pointer">+ Paper</button>}
                        </td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={10} style={{ background: 'var(--panel-2)', padding: 12 }}>
                            <div className="grid lg:grid-cols-3 gap-3">
                              <LegsBox legs={o.legs} qty={o.lotSize} lots={lots} onCopy={() => handleCopy(o)} copied={copiedId === o.id} />
                              <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} />
                              <TaxBreakdownCard tb={o.taxBreakdown} lots={lots} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(o.estMargin || 0) * lots} days={o.days} />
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

      {/* Calendar Arb Paper Book (user-opened from live scanner!) */}
      {(calOpen.length > 0 || calClosed.length > 0) && (
        <Panel
          title={`Calendar Arb Paper Book (${calOpen.length} Open · ${calClosed.length} Closed)`}
          right={<span className="text-xs num t-muted">Unrealized <b className={pnlClass(calPb.unrealizedNet)}>{signed(calPb.unrealizedNet || 0)}</b> · Realized <b className={pnlClass(calPb.realizedNet)}>{signed(calPb.realizedNet || 0)}</b></span>}
        >
          <div className="grid md:grid-cols-2 gap-3">
            {calOpen.map((p) => (
              <div key={p.id} className="rounded-2xl p-4 text-xs num space-y-2" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderLeft: `4px solid ${p.locked ? '#10b981' : '#f59e0b'}` }}>
                <div className="flex items-start justify-between gap-2">
                  <div>
                    <span className="font-black text-sm t-text">{p.symbol} · {p.strategy}</span>
                    <div className="text-[10px] t-muted">{p.expiries} · Entered {p.enteredAt} · {p.lots}L ({p.totalQty} qty)</div>
                  </div>
                  <div className="text-right">
                    <div className={`text-lg font-black ${pnlClass(p.unrealizedNet)}`}>{signed(p.unrealizedNet ?? 0)}</div>
                    <div className="text-[10px] t-muted">Exp. {signed(p.expectedAfterTax)} post-tax</div>
                  </div>
                </div>
                {admin && (
                  <button
                    type="button"
                    disabled={closePaperMut.isPending}
                    onClick={() => closePaperMut.mutate(p.id)}
                    className="text-[10px] font-bold px-2.5 py-1 rounded-lg cursor-pointer"
                    style={{ background: 'rgba(244,63,94,0.14)', color: 'var(--red)', border: '1px solid rgba(244,63,94,0.3)' }}
                  >
                    Close Paper @ Live Depth
                  </button>
                )}
              </div>
            ))}
          </div>
        </Panel>
      )}

      {/* Running & Settled CONVERSION / REVERSAL Paper Positions */}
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
                  <th className="text-right">Locked Net</th><th className="text-right">After {taxPct}% Tax</th>
                  <th className="text-right">Exit Net</th><th>Note</th>
                </tr>
              </thead>
              <tbody>
                {mPos.map((p) => {
                  const isExp = expandedPosId === p.id;
                  const netT = Math.round(Number(p.entry_net || 0) > 0 ? Number(p.entry_net) * (1 - taxPct / 100) : Number(p.entry_net || 0));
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
                        <td className={`num text-right font-black ${pnlClass(netT)}`}>{signed(netT)}</td>
                        <td className={`num text-right font-bold ${p.exit_net != null ? pnlClass(p.exit_net) : 't-muted'}`}>{p.exit_net != null ? signed(p.exit_net) : '—'}</td>
                        <td className="text-[11px] t-muted">{p.exit_reason || 'held toward expiry'}</td>
                      </tr>
                      {isExp && (
                        <tr>
                          <td colSpan={10} style={{ background: 'var(--panel-2)', padding: 14 }}>
                            <div className="grid lg:grid-cols-3 gap-3.5">
                              <div className="space-y-2.5">
                                <LegsBox legs={p.parsedLegs} qty={Number(p.lots) * Number(p.lot)} lots={1} />
                                <div className="rounded-xl p-3 text-[11px] t-muted space-y-0.5 num" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                                  <div>Entered: <b className="t-text">{p.entry_at}</b></div>
                                  {p.exit_at && <div>Exited: <b className="t-text">{p.exit_at}</b> ({p.exit_reason})</div>}
                                  {p.best_unwind != null && <div>Best unwind seen: <b className={pnlClass(p.best_unwind)}>{signed(p.best_unwind)}</b></div>}
                                </div>
                              </div>
                              <PayoffChart payoff={p.payoff} lots={1} xLabel="Expiry Settlement Spot" locked />
                              <TaxBreakdownCard tb={p.taxBreakdown} lots={1} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(p.margin || 0)} title="Entry+Exit Taxes & Charges" />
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

      {/* NIFTY / BANKNIFTY Basis Bullet Gauges */}
      <Panel
        title="NIFTY / BANKNIFTY Cash–Futures Basis vs Fair Carry (6.5% p.a.)"
        right={<span className="text-[11px] t-muted">Vertical tick = Fair (6.5%) · Green badge beats 7% FD</span>}
      >
        {!idx.length ? <Empty>Live index futures quotes unavailable right now.</Empty> : (
          <div className="grid md:grid-cols-2 gap-3.5">{idx.map((r) => <BasisBulletGauge key={r.index} r={r} />)}</div>
        )}
      </Panel>

      {/* Bottom: Stock Carries + Detector Track Record */}
      <div className="grid lg:grid-cols-2 gap-4">
        <Panel
          title="Top Stock Cash–Futures Carries (arb_scan_log)"
          right={<Link to="/arbitrage" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Arbitrage page →</Link>}
        >
          <div className="text-[11px] t-muted mb-2">
            Only flag <b>≥8%/yr AND affordable</b>. Compare against FD (~7%) / LIQUIDBEES (~6.5%). Spikes ≥12%/yr usually reflect dividends/events.
          </div>
          {!carries.length ? <Empty>No recent arb_scan_log snapshot.</Empty> : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead><tr><th>Stock</th><th>Exp (DTE)</th><th className="text-right">Lot Cap</th><th className="text-right">Basis</th><th className="text-right">Ann Net</th><th>Flag</th></tr></thead>
                <tbody>
                  {carries.map((c, idx2) => {
                    const good = Number(c.annual_pct) >= 8 && c.affordable;
                    const spike = Number(c.annual_pct) >= 12;
                    return (
                      <tr key={`${c.fut_symbol}-${idx2}`}>
                        <td className="font-bold t-text">{c.symbol}</td>
                        <td className="num t-muted whitespace-nowrap">{c.expiry} ({c.days}d)</td>
                        <td className="num text-right">{inr(c.lot_capital)}</td>
                        <td className="num text-right">{num(c.basis_pct, 2)}%</td>
                        <td className={`num text-right font-bold ${good ? 't-green' : spike ? 't-amber' : 't-muted'}`}>{num(c.annual_pct, 2)}%</td>
                        <td>{spike ? <Pill tone="amber">CHECK DIV</Pill> : good ? <Pill tone="green">ACTIONABLE</Pill> : <Pill tone="muted">{c.affordable ? '<8%/yr' : 'Too large'}</Pill>}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </Panel>

        <Panel title="Mispricing Detector Track Record (mispricing_trades)">
          {!dets.length ? <Empty>No detector history yet.</Empty> : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead><tr><th>Detector</th><th className="text-right">Seen</th><th className="text-right">Filled</th><th className="text-right">Ideal Net</th><th className="text-right">Seq-Fill Net</th></tr></thead>
                <tbody>
                  {dets.map((r) => (
                    <tr key={r.detector}>
                      <td className="font-bold t-text">{r.detector}{r.detector === 'BOX' && <span className="ml-1.5 text-[9px] font-bold t-red">AVOID</span>}</td>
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
