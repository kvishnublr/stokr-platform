// Positions › Basis & Arb: PURE TRUE NO-ARBITRAGE COMMAND CENTER (NFO + BFO).
// Zero dividend-trapped stock calendars, zero BOX losers, zero ETF clutter.
// Live Credit Butterfly, Vertical Width Violation, Locked Conv/Rev, Early-Unwind 75% Recycle Tracker & Zerodha 2026 Taxes.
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

const TYPE_META = {
  CREDIT_BUTTERFLY: { label: 'BUTTERFLY', color: '#10b981', hint: 'Zero futures leg · guaranteed ≥ ₹0 floor' },
  LOCKED_CONV_REV: { label: 'CONV / REV', color: '#0ea5e9', hint: 'Put-Call-Futures parity lock' },
  VERTICAL_WIDTH: { label: 'WIDTH ARB', color: '#8b5cf6', hint: 'Zero futures leg · credit > spread width' },
  INDEX_FUT_CALENDAR: { label: 'INDEX CARRY', color: '#f59e0b', hint: 'Cash-settled carry (not risk-free)' },
};

function copyOppPlan(opp, lots, taxPct) {
  const qty = Number(opp.lotSize || 1) * lots;
  const chg = Math.round(Number(opp.chargesRs || 0) * lots);
  const netC = Math.round(Number(opp.netAfterCharges || 0) * lots);
  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
  const lines = [
    `${opp.symbol} (${opp.exchange || 'NFO'}) | ${opp.strategy} | ${opp.expiries} | ${lots}L (${qty} qty base)`,
    ...(opp.legs || []).map((l) => {
      const m = l.qtyMult ? ` ×${l.qtyMult}` : '';
      return `${l.action || (l.buy ? 'BUY' : 'SELL')}${m} ${l.symbol} @ ₹${num(l.price ?? l.entry, 2)}`;
    }),
    `Gross: ${signed(Math.round(Number(opp.grossRs || 0) * lots))} | Fees: -${inr(chg)} | After Fees: ${signed(netC)} | After ${taxPct}% Tax: ${signed(netT)}`,
    `Note: ${opp.riskNote}`,
  ];
  navigator.clipboard?.writeText(lines.join('\n'));
}

function TaxBreakdownCard({ tb, lots = 1, taxPct = 20, setTaxPct, estMargin = 0, days = 0, title = 'Exact Charges & Tax' }) {
  if (!tb) return null;
  const rows = [
    ['Gross Edge / Credit', Number(tb.grossRs || 0) * lots, true],
    ['Brokerage (₹20 cap/order)', -Number(tb.brokerage || 0) * lots, false],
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
              <button key={t} type="button" onClick={() => setTaxPct(t)} className={`px-1.5 py-0.5 rounded font-bold cursor-pointer ${taxPct === t ? 'btn-primary' : 't-muted'}`}>{t}%</button>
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
        <span className="font-bold t-muted">Total Charges</span>
        <span className="font-bold t-red">−{inr(Math.round(totalCh))}</span>
      </div>
      <div className="flex justify-between gap-2 num">
        <span className="font-bold t-text">After All Fees</span>
        <span className={`font-extrabold ${pnlClass(netBeforeTax)}`}>{signed(Math.round(netBeforeTax))}</span>
      </div>
      <div className="flex justify-between gap-2 num">
        <span className="t-muted">Est. Tax ({taxPct}%)</span>
        <span className="t-red">{estTax > 0 ? `−${inr(Math.round(estTax))}` : '₹0'}</span>
      </div>
      <div className="flex justify-between gap-2 pt-1.5 border-t num text-sm" style={{ borderColor: 'var(--panel-border)' }}>
        <span className="font-black t-text">Net Pocketed</span>
        <span className={`font-black ${pnlClass(netAfterTax)}`}>{signed(Math.round(netAfterTax))}</span>
      </div>
      {romPct != null && (
        <div className="flex justify-between gap-2 text-[10px] t-muted pt-1 num">
          <span>Margin ROI: <b className={pnlClass(romPct)}>{num(romPct, 2)}%</b></span>
          {annPct != null && <span>Ann. Post-Tax: <b className={pnlClass(annPct)}>{num(annPct, 1)}%/yr</b></span>}
        </div>
      )}
    </div>
  );
}

function PayoffChart({ payoff, lots = 1, xLabel = 'Expiry Spot', locked = false }) {
  const data = useMemo(() => (payoff || []).map((pt) => ({ x: pt.spot, net: Math.round(Number(pt.net || 0) * lots) })), [payoff, lots]);
  if (!data.length) return <div className="text-xs t-muted p-4">Payoff curve unavailable.</div>;
  const maxAbs = Math.max(1000, ...data.map((d) => Math.abs(d.net)));
  const niceMax = Math.ceil(maxAbs / 1000) * 1000;
  const allPos = data.every((d) => d.net >= 0);
  const color = allPos ? '#10b981' : locked ? '#0ea5e9' : '#8b5cf6';

  return (
    <div className="rounded-2xl p-3.5 flex flex-col" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between mb-2">
        <span className="text-xs font-extrabold t-text">{allPos ? 'Free-Roll Expiry Payoff' : locked ? 'Locked Expiry Payoff' : 'Scenario Payoff'}</span>
        <Pill tone={allPos ? 'green' : 'accent'}>{allPos ? 'FLOOR ≥ ₹0' : xLabel}</Pill>
      </div>
      <div style={{ width: '100%', height: 210 }}>
        <ResponsiveContainer>
          <AreaChart data={data} margin={{ top: 10, right: 12, left: 2, bottom: 0 }}>
            <defs>
              <linearGradient id={`ta-grad-${allPos ? 'g' : 'b'}`} x1="0" y1="0" x2="0" y2="1">
                <stop offset="5%" stopColor={color} stopOpacity={0.38} />
                <stop offset="95%" stopColor={color} stopOpacity={0.03} />
              </linearGradient>
            </defs>
            <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.16)" />
            <XAxis dataKey="x" tick={{ fontSize: 10, fill: 'var(--muted)' }} />
            <YAxis
              width={50}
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
              formatter={(v) => [signed(v), 'Net After Fees']}
              labelFormatter={(l) => `${xLabel}: ${l}`}
            />
            <ReferenceLine y={0} stroke="rgba(244,63,94,0.65)" strokeDasharray="4 4" />
            <Area type="monotone" dataKey="net" stroke={color} strokeWidth={2.75} fill={`url(#ta-grad-${allPos ? 'g' : 'b'})`} />
          </AreaChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}

function LegsBox({ legs, qty, lots = 1, onCopy, copied, isPosition = false }) {
  if (!legs?.length) return null;
  return (
    <div className="rounded-2xl p-3.5 space-y-2 text-xs" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between gap-2">
        <span className="font-extrabold t-text">{isPosition ? `Position Legs (${qty * lots} qty · Entry vs Live)` : `Maker-First Legs (base ${qty * lots} qty)`}</span>
        {onCopy && (
          <button type="button" onClick={onCopy} className="text-[10px] font-bold px-2 py-0.5 rounded-md cursor-pointer" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>
            {copied ? '✓ Copied!' : 'Copy Plan'}
          </button>
        )}
      </div>
      {legs.map((l, idx) => {
        const isBuy = l.buy === true || String(l.action).toUpperCase() === 'BUY';
        const px = l.price ?? l.entry;
        const mult = l.qtyMult && l.qtyMult > 1 ? `×${l.qtyMult} ` : '';
        const hasLive = l.liveLtp != null;
        return (
          <div key={idx} className="flex items-center justify-between gap-2 px-3 py-2 rounded-xl num" style={{ background: 'var(--panel-2)', borderLeft: `3px solid ${isBuy ? '#10b981' : '#f43f5e'}` }}>
            <div className="flex items-center gap-2 min-w-0">
              <Pill tone={isBuy ? 'green' : 'red'}>{isBuy ? 'BUY' : 'SELL'}</Pill>
              <span className="font-bold t-text truncate">{mult}{l.symbol}</span>
            </div>
            <div className="text-right whitespace-nowrap">
              <div className="font-extrabold t-text">
                ₹{Number(px || 0).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}
                <span className="ml-1 text-[9px] font-bold t-muted uppercase">{isPosition ? 'entry' : (isBuy ? 'ask' : 'bid')}</span>
              </div>
              {hasLive && (
                <div className="text-[10px] t-muted">
                  Live <b className="t-text">₹{Number(l.liveLtp).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</b>
                  {l.legPnl != null && (
                    <span className={`ml-1.5 font-bold ${pnlClass(l.legPnl)}`}>{signed(l.legPnl)}</span>
                  )}
                </div>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
}

export default function BasisArbPositions() {
  const qc = useQueryClient();
  const admin = role() === 'ADMIN';
  const [expandedPosId, setExpandedPosId] = useState(null);
  const [expandedOppId, setExpandedOppId] = useState(null);
  const [scanFilter, setScanFilter] = useState('OVER1K');
  const [viewMode, setViewMode] = useState('cards');
  const [lots, setLots] = useState(1);
  const [taxPct, setTaxPct] = useState(20);
  const [refreshing, setRefreshing] = useState(false);
  const [copiedId, setCopiedId] = useState(null);
  const [msg, setMsg] = useState(null);

  const q = useQuery({
    queryKey: ['basis-arb-overview'],
    queryFn: () => client.get('/arbitrage/basis-overview').then((r) => r.data),
    refetchInterval: 25000,
  });

  const openPaperMut = useMutation({
    mutationFn: ({ id, l }) => client.post(`/arbitrage/calendar-paper?id=${encodeURIComponent(id)}&lots=${l}`).then((r) => r.data),
    onSuccess: (res) => {
      setMsg(res?.ok ? { ok: true, text: `Opened True Arb paper trade: ${res.opened?.symbol} ${res.opened?.strategy} (${res.opened?.lots}L)` } : { ok: false, text: res?.error || 'Could not open' });
      qc.invalidateQueries({ queryKey: ['basis-arb-overview'] });
    },
    onError: (e) => setMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
  });

  const closePaperMut = useMutation({
    mutationFn: (posId) => client.post(`/arbitrage/calendar-paper/${encodeURIComponent(posId)}/close`).then((r) => r.data),
    onSuccess: (res) => {
      setMsg(res?.ok ? { ok: true, text: `Closed: ${res.closed?.symbol} · Net ${signed(res.closed?.netRs)}` } : { ok: false, text: res?.error || 'Could not close' });
      qc.invalidateQueries({ queryKey: ['basis-arb-overview'] });
    },
    onError: (e) => setMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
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

  if (q.isLoading) return <Empty>Polling live NFO + BFO depth for True No-Arbitrage violations…</Empty>;
  const d = q.data || {};
  const mPos = d.mispricingPositions || [];
  const dets = d.detectorStats || [];
  const idx = d.indexBasis || [];
  const scan = d.calendarScan || {};
  const rawOpps = scan.opportunities || [];
  const nearMisses = scan.nearMisses || [];
  const calPb = d.calendarPaper || {};
  const calOpen = calPb.open || [];
  const convStat = dets.find((x) => x.detector === 'CONVERSION');
  const openMPos = mPos.filter((x) => x.status === 'OPEN');
  const openLocked = openMPos.reduce((a, x) => a + Number(x.entry_net || 0), 0);
  const settledNet = mPos.filter((x) => x.status !== 'OPEN').reduce((a, x) => a + Number(x.exit_net || 0), 0);
  const bestRecycle = openMPos.reduce((best, p) => Math.max(best, Number(p.recyclePct || 0)), 0);
  const anyRecycleReady = openMPos.some((p) => p.recycleReady);

  const calcNetTax = (o) => {
    const nc = Number(o.netAfterCharges || 0) * lots;
    return nc > 0 ? nc * (1 - taxPct / 100) : nc;
  };
  const lockedAll = rawOpps.filter((o) => o.locked);
  const lockedOver1k = lockedAll.filter((o) => calcNetTax(o) >= 1000);
  const butterflyOver1k = rawOpps.filter((o) => o.type === 'CREDIT_BUTTERFLY' && calcNetTax(o) >= 1000);
  const convOver1k = rawOpps.filter((o) => o.type === 'LOCKED_CONV_REV' && calcNetTax(o) >= 1000);
  const widthOver1k = rawOpps.filter((o) => o.type === 'VERTICAL_WIDTH' && calcNetTax(o) >= 1000);
  const idxCarryOver1k = rawOpps.filter((o) => o.type === 'INDEX_FUT_CALENDAR' && calcNetTax(o) >= 1000);

  const filteredOpps = scanFilter === 'OVER1K' ? lockedOver1k
    : scanFilter === 'BUTTERFLY' ? butterflyOver1k
      : scanFilter === 'CONV' ? convOver1k
        : scanFilter === 'WIDTH' ? widthOver1k
          : scanFilter === 'CARRY' ? idxCarryOver1k
            : lockedAll;

  const handleCopy = (opp) => {
    copyOppPlan(opp, lots, taxPct);
    setCopiedId(opp.id);
    setTimeout(() => setCopiedId(null), 1600);
  };

  return (
    <div className="space-y-4">
      {/* Midnight-Emerald Hero Command Center */}
      <section
        className="rounded-3xl p-5 md:p-7 relative overflow-hidden"
        style={{
          color: '#fff',
          background: 'radial-gradient(720px 260px at 0% 0%, rgba(16,185,129,0.42), transparent 62%), radial-gradient(600px 260px at 100% 0%, rgba(56,189,248,0.28), transparent 58%), radial-gradient(500px 220px at 50% 100%, rgba(139,92,246,0.22), transparent 65%), linear-gradient(135deg, #050d1a 0%, #0b192c 52%, #07131f 100%)',
          boxShadow: '0 26px 56px -26px rgba(2,6,23,0.82)',
        }}
      >
        <div className="flex flex-wrap items-start justify-between gap-4 relative z-10">
          <div className="space-y-2">
            <div className="flex flex-wrap items-center gap-2">
              <span className="inline-flex items-center gap-1.5 text-[10px] font-black uppercase tracking-widest px-2.5 py-1 rounded-full" style={{ background: 'rgba(16,185,129,0.22)', color: '#6ee7b7', border: '1px solid rgba(16,185,129,0.45)' }}>
                <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse" />
                True No-Arbitrage Engine · NFO + BFO
              </span>
              <span className="text-[11px]" style={{ color: 'rgba(255,255,255,0.65)' }}>
                {(scan.indicesScanned || []).join(' · ')} · {scan.scannedPairs || 0} live checks · {scan.scannedAt ? String(scan.scannedAt).replace('T', ' ') : 'now'} IST
              </span>
            </div>
            <h2 className="text-2xl md:text-3xl font-black tracking-tight">True Arbitrage &amp; Mispricing Radar</h2>
            <div className="text-xs max-w-2xl" style={{ color: 'rgba(255,255,255,0.70)' }}>
              Zero dividend-trapped stock calendars · Zero BOX losers · Zero mid-price illusions. Scans strictly <b>executable live bid/ask</b> for <b>Credit Butterflies</b>, <b>Locked Conversions</b> &amp; <b>Width Violations</b> after Zerodha 2026 taxes.
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex rounded-xl p-1 gap-0.5 text-xs" style={{ background: 'rgba(255,255,255,0.09)' }}>
              <span className="px-2 py-1 text-[10px] uppercase font-bold self-center" style={{ color: 'rgba(255,255,255,0.65)' }}>Lots</span>
              {[1, 2, 5].map((n) => (
                <button key={n} type="button" onClick={() => setLots(n)} className="px-2.5 py-1 rounded-lg font-extrabold cursor-pointer transition" style={lots === n ? { background: '#10b981', color: '#052e16' } : { color: 'rgba(255,255,255,0.82)' }}>{n}</button>
              ))}
            </div>
            <div className="inline-flex rounded-xl p-1 gap-0.5 text-xs" style={{ background: 'rgba(255,255,255,0.09)' }}>
              <span className="px-2 py-1 text-[10px] uppercase font-bold self-center" style={{ color: 'rgba(255,255,255,0.65)' }}>Tax</span>
              {[0, 20, 30].map((t) => (
                <button key={t} type="button" onClick={() => setTaxPct(t)} className="px-2 py-1 rounded-lg font-extrabold cursor-pointer transition" style={taxPct === t ? { background: '#38bdf8', color: '#082f49' } : { color: 'rgba(255,255,255,0.82)' }}>{t}%</button>
              ))}
            </div>
            <button
              type="button"
              onClick={refreshScan}
              disabled={refreshing}
              className="px-4 py-2 rounded-xl text-xs font-black cursor-pointer transition disabled:opacity-60"
              style={{ background: 'linear-gradient(135deg, #10b981, #06b6d4)', color: '#022c22', boxShadow: '0 8px 22px -8px rgba(16,185,129,0.75)' }}
            >
              {refreshing ? 'Scanning…' : '⟳ Scan Live'}
            </button>
          </div>
        </div>

        <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 mt-5 relative z-10">
          {[
            ['True Locked ≥ ₹1k', lockedOver1k.length, `${lockedAll.length} locked quotes monitored (${lots}L)`, false, lockedOver1k.length > 0 ? '#34d399' : '#e2e8f0'],
            ['Conversion Paper Locked', openLocked + settledNet, `${openMPos.length} open · ${mPos.length - openMPos.length} settled`, true, '#6ee7b7'],
            ['Early-Unwind Progress', `${num(bestRecycle, 0)}%`, anyRecycleReady ? 'RECYCLE READY (≥75%)' : 'Target ≥75% frees ₹3.4L margin', false, anyRecycleReady ? '#34d399' : '#7dd3fc'],
            ['Conv Seq-Fill Track', Number(convStat?.seq_net || 0), `${convStat?.seq_filled || 0} seq fills · BOX excluded`, true, '#34d399'],
          ].map(([k, v, sub, isMoney, col]) => (
            <div key={k} className="rounded-2xl px-4 py-3.5" style={{ background: 'rgba(255,255,255,0.06)', border: '1px solid rgba(255,255,255,0.12)', backdropFilter: 'blur(10px)' }}>
              <div className="text-[10px] uppercase tracking-wider font-bold" style={{ color: 'rgba(255,255,255,0.6)' }}>{k}</div>
              <div className="text-2xl font-black num mt-0.5" style={{ color: col }}>
                {isMoney ? <AnimatedNumber value={Number(v || 0)} format={(x) => signed(Math.round(x))} /> : v}
              </div>
              <div className="text-[11px] truncate" style={{ color: 'rgba(255,255,255,0.66)' }}>{sub}</div>
            </div>
          ))}
        </div>
      </section>

      {msg && (
        <div className="rounded-2xl px-4 py-2.5 text-xs font-bold flex items-center justify-between" style={{ background: msg.ok ? 'rgba(16,185,129,0.12)' : 'rgba(244,63,94,0.12)', border: `1px solid ${msg.ok ? 'rgba(16,185,129,0.35)' : 'rgba(244,63,94,0.35)'}`, color: msg.ok ? 'var(--green)' : 'var(--red)' }}>
          <span>{msg.text}</span>
          <button type="button" onClick={() => setMsg(null)} className="cursor-pointer opacity-70">✕</button>
        </div>
      )}

      {/* Running TRUE ARBITRAGE Positions with Early-Unwind 75% Recycle Tracker */}
      <Panel
        title="Running True Arbitrage Positions (Early-Unwind Recycle ≥ 75%)"
        right={<Link to="/mispricing" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Full Mispricing Monitor →</Link>}
      >
        <div className="space-y-3">
          {mPos.map((p) => {
            const isExp = expandedPosId === p.id;
            const netT = Math.round(Number(p.entry_net || 0) > 0 ? Number(p.entry_net) * (1 - taxPct / 100) : Number(p.entry_net || 0));
            const rPct = Math.min(100, Number(p.recyclePct || 0));
            const isOpen = p.status === 'OPEN';
            return (
              <div
                key={p.id}
                className="rounded-2xl overflow-hidden transition"
                style={{
                  background: 'var(--panel-2)',
                  border: `1px solid ${p.recycleReady ? 'rgba(16,185,129,0.55)' : 'var(--panel-border)'}`,
                  borderLeft: `4px solid ${isOpen ? (p.recycleReady ? '#10b981' : '#0ea5e9') : '#64748b'}`,
                }}
              >
                <div className="p-4 cursor-pointer flex flex-wrap items-center justify-between gap-3" onClick={() => setExpandedPosId(isExp ? null : p.id)}>
                  <div className="space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-black text-base t-text">{p.detector}</span>
                      <span className="text-xs font-bold t-muted num">{p.strike} · {p.expiry}</span>
                      <Pill tone={isOpen ? 'green' : 'muted'}>{p.status}</Pill>
                      {p.recycleReady && <Pill tone="green">♻ RECYCLE NOW (≥75%)</Pill>}
                    </div>
                    <div className="text-[11px] t-muted num">
                      Entered {p.entry_at} · {p.lots} lots ({Number(p.lots) * Number(p.lot)} qty) · Margin {inr(p.margin)}
                      {p.exit_reason ? ` · ${p.exit_reason}` : ''}
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-5 num">
                    {isOpen && (
                      <div className="w-44">
                        <div className="flex justify-between text-[10px] mb-1">
                          <span className="t-muted font-bold">Best Unwind</span>
                          <span className="font-extrabold" style={{ color: p.recycleReady ? '#10b981' : '#0ea5e9' }}>
                            {signed(p.best_unwind)} ({num(p.recyclePct, 0)}%)
                          </span>
                        </div>
                        <div className="relative h-2 rounded-full overflow-hidden" style={{ background: 'var(--panel)' }}>
                          <div className="h-full rounded-full" style={{ width: `${rPct}%`, background: p.recycleReady ? 'linear-gradient(90deg, #10b981, #34d399)' : 'linear-gradient(90deg, #0ea5e9, #6366f1)' }} />
                          <div className="absolute top-0 bottom-0 w-0.5 bg-white/80" style={{ left: '75%' }} title="75% Early-Unwind Recycle Target" />
                        </div>
                      </div>
                    )}
                    <div className="text-right">
                      <div className="text-[9px] uppercase font-bold t-muted">Locked / After {taxPct}%</div>
                      <div className="text-lg font-black leading-tight">
                        <span className={pnlClass(p.entry_net)}>{signed(p.entry_net)}</span>
                        <span className="text-xs t-muted ml-1.5">({signed(netT)})</span>
                      </div>
                      {p.exit_net != null && <div className={`text-[10px] font-bold ${pnlClass(p.exit_net)}`}>Settled {signed(p.exit_net)}</div>}
                    </div>
                    <span className="text-xs font-bold" style={{ color: 'var(--accent)' }}>{isExp ? '▲' : '▼'}</span>
                  </div>
                </div>
                {isExp && (
                  <div className="px-4 pb-4 pt-2 border-t grid lg:grid-cols-3 gap-3.5" style={{ borderColor: 'var(--panel-border)' }}>
                    <LegsBox legs={p.parsedLegs} qty={Number(p.lots) * Number(p.lot)} lots={1} isPosition />
                    <PayoffChart payoff={p.payoff} lots={1} xLabel="Expiry Settlement Spot" locked />
                    <TaxBreakdownCard tb={p.taxBreakdown} lots={1} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(p.margin || 0)} title="Entry & Expiry Zerodha Fees" />
                  </div>
                )}
              </div>
            );
          })}
          {calOpen.map((p) => (
            <div key={p.id} className="rounded-2xl p-4 flex flex-wrap items-center justify-between gap-3 text-xs num" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderLeft: '4px solid #8b5cf6' }}>
              <div>
                <div className="flex items-center gap-2">
                  <span className="font-black text-sm t-text">{p.symbol} · {p.strategy}</span>
                  <Pill tone="accent">PAPER · {p.lots}L</Pill>
                </div>
                <div className="text-[11px] t-muted mt-0.5">{p.expiries} · Entered {p.enteredAt} · Exp. {signed(p.expectedAfterTax)} post-tax</div>
              </div>
              <div className="flex items-center gap-3">
                <span className={`text-lg font-black ${pnlClass(p.unrealizedNet)}`}>{signed(p.unrealizedNet ?? 0)}</span>
                {admin && (
                  <button type="button" onClick={() => closePaperMut.mutate(p.id)} className="px-2.5 py-1 rounded-lg font-bold cursor-pointer" style={{ background: 'rgba(244,63,94,0.14)', color: 'var(--red)', border: '1px solid rgba(244,63,94,0.3)' }}>Close @ Live</button>
                )}
              </div>
            </div>
          ))}
        </div>
      </Panel>

      {/* True No-Arbitrage Opportunity Scanner (Butterfly + Conv/Rev + Width + Separate Index Carry) */}
      <Panel
        title="Live True Arbitrage Scanner (NFO + BFO)"
        right={(
          <div className="inline-flex rounded-lg p-0.5 gap-0.5 text-xs" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            {[['cards', 'Cards'], ['table', 'Table']].map(([m, l]) => (
              <button key={m} type="button" onClick={() => setViewMode(m)} className={`px-2.5 py-0.5 rounded text-[11px] font-bold cursor-pointer ${viewMode === m ? 'btn-primary' : 't-muted'}`}>{l}</button>
            ))}
          </div>
        )}
      >
        <div className="flex flex-wrap items-center gap-1.5 mb-3.5 text-xs">
          {[
            ['OVER1K', `≥ ₹1k After ${taxPct}% Tax (${lockedOver1k.length})`],
            ['BUTTERFLY', `Credit Butterfly (${butterflyOver1k.length})`],
            ['CONV', `Conv / Rev (${convOver1k.length})`],
            ['WIDTH', `Width Arb (${widthOver1k.length})`],
            ['CARRY', `Index Carry ≥ ₹1k (${idxCarryOver1k.length})`],
            ['NEAR_MISS', `Near Misses (${lockedAll.length})`],
          ].map(([k, lbl]) => (
            <button key={k} type="button" onClick={() => setScanFilter(k)} className={`px-2.5 py-1 rounded-lg text-[11px] font-bold cursor-pointer transition ${scanFilter === k ? 'btn-primary' : 'btn-ghost'}`}>{lbl}</button>
          ))}
          <span className="text-[10px] t-muted ml-auto">Default strictly shows ONLY ≥ ₹1,000 net after fees &amp; tax</span>
        </div>

        {/* Honest calm card when 0 true locked violations >= ₹1k right now */}
        {scanFilter !== 'NEAR_MISS' && filteredOpps.length === 0 && (
          <div className="rounded-2xl p-5 text-center space-y-3" style={{ background: 'var(--panel-2)', border: '1px dashed var(--panel-border)' }}>
            <div className="text-base font-black t-text">✓ No Violations ≥ ₹1,000 After Fees &amp; {taxPct}% Tax Right Now</div>
            <div className="text-xs t-muted max-w-xl mx-auto">
              Every live strike on {(scan.indicesScanned || []).join(', ')} is currently priced inside Zerodha 2026 fees (minimum filter: <b>+₹1,000</b> net pocketed). Click <b>“Near Misses”</b> to inspect the closest live spreads.
            </div>
            {nearMisses.length > 0 && (
              <div className="grid md:grid-cols-3 gap-2.5 pt-2 text-left">
                {nearMisses.map((nm) => {
                  const tm = TYPE_META[nm.type] || TYPE_META.LOCKED_CONV_REV;
                  return (
                    <div key={nm.id} className="rounded-xl p-3 text-xs num" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderTop: `2px solid ${tm.color}` }}>
                      <div className="flex justify-between items-center"><span className="font-black t-text">{nm.symbol}</span><Pill tone="muted">{tm.label}</Pill></div>
                      <div className="text-[10px] t-muted mt-0.5 truncate">{nm.strategy} · {nm.expiries}</div>
                      <div className="text-[10px] t-muted mt-0.5">Est. Margin: <b className="t-text">{inr(Number(nm.estMargin || 0) * lots)}</b></div>
                      <div className={`text-sm font-extrabold mt-1 ${pnlClass(nm.netAfterCharges)}`}>{signed(Math.round(Number(nm.netAfterCharges || 0) * lots))} <span className="text-[10px] font-normal t-muted">after fees</span></div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        )}

        {filteredOpps.length > 0 && (viewMode === 'cards' ? (
          <div className="space-y-3">
            <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-3.5">
              {filteredOpps.map((o) => {
                const isExp = expandedOppId === o.id;
                const tm = TYPE_META[o.type] || TYPE_META.LOCKED_CONV_REV;
                const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
                const profitable = netT >= 1000;
                return (
                  <div
                    key={o.id}
                    onClick={() => setExpandedOppId(isExp ? null : o.id)}
                    className="rounded-2xl p-4 space-y-2.5 cursor-pointer stokr-card-lift"
                    style={{
                      background: 'var(--panel-2)',
                      border: `1px solid ${isExp ? tm.color : profitable ? 'rgba(16,185,129,0.55)' : 'var(--panel-border)'}`,
                      borderTop: `3px solid ${tm.color}`,
                      boxShadow: profitable ? '0 14px 32px -20px rgba(16,185,129,0.6)' : undefined,
                    }}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div>
                        <div className="flex items-center gap-1.5 flex-wrap">
                          <span className="text-lg font-black t-text">{o.symbol}</span>
                          <span className="text-[9px] font-black px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${tm.color} 18%, transparent)`, color: tm.color }}>{tm.label}</span>
                          <span className="text-[9px] font-bold t-muted">{o.exchange}</span>
                        </div>
                        <div className="text-[11px] font-bold t-muted mt-0.5">{o.strategy}</div>
                        <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                      </div>
                      <div className="text-right">
                        <div className="text-[9px] uppercase font-bold t-muted">After {taxPct}% Tax</div>
                        <div className={`text-xl font-black num ${pnlClass(netT)}`}>{signed(netT)}</div>
                        <div className="text-[10px] t-muted num">Fees −{inr(Math.round(Number(o.chargesRs || 0) * lots))}</div>
                      </div>
                    </div>
                    <div className="grid grid-cols-2 gap-2 text-[10px] num rounded-xl px-2.5 py-1.5" style={{ background: 'var(--panel)' }}>
                      <div><span className="t-muted block">Est. Margin ({lots}L)</span><b className="t-text">{inr(Math.round(Number(o.estMargin || 0) * lots))}</b></div>
                      <div className="text-right"><span className="t-muted block">ROI on Margin</span><b className={pnlClass(netT)}>{Number(o.estMargin) > 0 ? `${num((netT / (Number(o.estMargin) * lots)) * 100, 2)}%` : '—'}</b></div>
                    </div>
                    <div className="flex items-center justify-between gap-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }} onClick={(e) => e.stopPropagation()}>
                      <button type="button" onClick={() => setExpandedOppId(isExp ? null : o.id)} className="font-bold cursor-pointer" style={{ color: 'var(--accent)' }}>
                        {isExp ? 'Hide Blueprint ▲' : 'Payoff & Taxes ▼'}
                      </button>
                      <div className="flex gap-1.5">
                        <button type="button" onClick={() => handleCopy(o)} className="px-2.5 py-1 rounded-lg text-[10px] font-bold cursor-pointer" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>{copiedId === o.id ? '✓ Copied' : 'Copy'}</button>
                        {admin && profitable && (
                          <button type="button" onClick={() => openPaperMut.mutate({ id: o.id, l: lots })} className="px-2.5 py-1 rounded-lg text-[10px] font-extrabold cursor-pointer" style={{ background: 'linear-gradient(135deg, #10b981, #0ea5e9)', color: '#042f2e' }}>+ Paper</button>
                        )}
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
                      <span className="text-base font-black t-text">{o.symbol} · {o.strategy}</span>
                      <Pill tone={o.locked ? 'green' : 'amber'}>{o.riskNote}</Pill>
                    </div>
                    <button type="button" onClick={() => setExpandedOppId(null)} className="text-xs t-muted font-bold cursor-pointer">Close ✕</button>
                  </div>
                  <div className="grid lg:grid-cols-3 gap-3.5">
                    <LegsBox legs={o.legs} qty={o.lotSize} lots={lots} onCopy={() => handleCopy(o)} copied={copiedId === o.id} />
                    <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} />
                    <TaxBreakdownCard tb={o.taxBreakdown} lots={lots} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(o.estMargin || 0) * lots} days={o.days} title={`Taxes & Return (${lots}L)`} />
                  </div>
                </div>
              );
            })()}
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Index</th><th>Type</th><th>Strategy / Expiry</th><th className="text-right">Est. Margin</th><th className="text-right">Gross</th><th className="text-right">Fees</th><th className="text-right">After Fees</th><th className="text-right">After {taxPct}%</th></tr></thead>
              <tbody>
                {filteredOpps.map((o) => {
                  const isExp = expandedOppId === o.id;
                  const tm = TYPE_META[o.type] || TYPE_META.LOCKED_CONV_REV;
                  const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
                  return (
                    <Fragment key={o.id}>
                      <tr onClick={() => setExpandedOppId(isExp ? null : o.id)} className="cursor-pointer">
                        <td className="font-black t-text">{isExp ? '▾ ' : '▸ '}{o.symbol} <span className="text-[9px] t-muted">{o.exchange}</span></td>
                        <td><span className="text-[10px] font-bold px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${tm.color} 16%, transparent)`, color: tm.color }}>{tm.label}</span></td>
                        <td><div className="font-bold">{o.strategy}</div><div className="text-[10px] t-muted num">{o.expiries}</div></td>
                        <td className="num text-right t-text font-semibold">{inr(Math.round(Number(o.estMargin || 0) * lots))}</td>
                        <td className="num text-right">{signed(Math.round(Number(o.grossRs || 0) * lots))}</td>
                        <td className="num text-right t-red">−{inr(Math.round(Number(o.chargesRs || 0) * lots))}</td>
                        <td className={`num text-right font-bold ${pnlClass(netC)}`}>{signed(netC)}</td>
                        <td className={`num text-right font-black ${pnlClass(netT)}`}>{signed(netT)}</td>
                      </tr>
                      {isExp && (
                        <tr><td colSpan={8} style={{ background: 'var(--panel-2)', padding: 12 }}>
                          <div className="grid lg:grid-cols-3 gap-3">
                            <LegsBox legs={o.legs} qty={o.lotSize} lots={lots} onCopy={() => handleCopy(o)} copied={copiedId === o.id} />
                            <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} />
                            <TaxBreakdownCard tb={o.taxBreakdown} lots={lots} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(o.estMargin || 0) * lots} days={o.days} />
                          </div>
                        </td></tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        ))}
      </Panel>

      {/* Compact Live Index Basis Reference Strip */}
      {idx.length > 0 && (
        <div className="grid md:grid-cols-2 gap-3.5">
          {idx.map((r) => {
            const rich = Number(r.vsFairPts) > 0;
            return (
              <div key={r.index} className="rounded-2xl p-4 text-xs num flex items-center justify-between gap-3" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                <div>
                  <div className="font-black text-sm t-text">{r.future} <span className="text-[11px] font-normal t-muted">({r.dte} DTE)</span></div>
                  <div className="text-[11px] t-muted mt-0.5">Spot ₹{num(r.spot, 2)} · Fut ₹{num(r.futPrice, 2)} · Fair ₹{num(r.fairPrice, 2)}</div>
                </div>
                <div className="text-right">
                  <div className={`font-black ${rich ? 't-green' : 't-amber'}`}>{rich ? `+${num(r.vsFairPts, 1)} pts rich` : `${num(r.vsFairPts, 1)} pts cheap`}</div>
                  <div className="text-[10px] t-muted">{num(r.estAnnNetPct, 2)}%/yr net vs 7% FD</div>
                </div>
              </div>
            );
          })}
        </div>
      )}

      <div className="text-[10px] t-muted text-center">
        Proven edge kept: <b>CONVERSION</b> ({signed(convStat?.seq_net || 0)} seq-fill sim) · Excluded automatically: dividend-risk stock calendars, BOX (−₹29.6k), and low-carry stock basis (&lt;5.2%/yr).
      </div>
    </div>
  );
}
