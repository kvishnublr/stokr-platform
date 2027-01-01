// Positions › Basis & Arb: Minimum-Risk / Fixed-or-Extended-Gains Radar (NFO + BFO).
// 4 Sub-Tabs: Live Radar | Prime Window Log | Open & Recycle | Fixed / Extended.
// Strictly read-only / paper-only. Live executable bid/ask only. Exact Zerodha 2026 taxes.
import { Fragment, useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ResponsiveContainer,
  AreaChart,
  Area,
  BarChart,
  Bar,
  Cell,
  XAxis,
  YAxis,
  Tooltip,
  ReferenceLine,
  CartesianGrid,
} from 'recharts';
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
  BAND_LOCK: { label: 'BAND LOCK', color: '#14b8a6', hint: '0-margin debit · guaranteed ≥ ₹0 floor + unlimited upside' },
  CREDIT_BUTTERFLY: { label: 'BUTTERFLY', color: '#10b981', hint: 'Zero futures leg · guaranteed ≥ ₹0 floor' },
  LOCKED_CONV_REV: { label: 'CONV / REV', color: '#0ea5e9', hint: 'Put-Call-Futures parity lock' },
  VERTICAL_WIDTH: { label: 'WIDTH ARB', color: '#8b5cf6', hint: 'Zero futures leg · credit > spread width' },
  DEBIT_FLY_RR: { label: 'FLY R:R', color: '#a855f7', hint: 'Tiny fixed debit risk · R:R ≥ 3:1 tent upside' },
  BROKEN_WING_FLY: { label: 'PUT BWB', color: '#06b6d4', hint: 'Zero upside risk · extended tent peak' },
  INDEX_FUT_CALENDAR: { label: 'INDEX CARRY', color: '#f59e0b', hint: 'Cash-settled carry (not risk-free)' },
};

const BADGE_STYLE = {
  'BEST ROI': { bg: 'rgba(250,204,21,0.18)', fg: '#facc15', bd: 'rgba(250,204,21,0.45)' },
  '0-MARGIN': { bg: 'rgba(20,184,166,0.18)', fg: '#5eead4', bd: 'rgba(20,184,166,0.45)' },
  'UNLIMITED UPSIDE': { bg: 'rgba(16,185,129,0.18)', fg: '#6ee7b7', bd: 'rgba(16,185,129,0.45)' },
  'FIXED TINY RISK': { bg: 'rgba(168,85,247,0.18)', fg: '#d8b4fe', bd: 'rgba(168,85,247,0.45)' },
  'ZERO FUTURES': { bg: 'rgba(16,185,129,0.16)', fg: '#34d399', bd: 'rgba(16,185,129,0.4)' },
  'FLOOR ≥ ₹0': { bg: 'rgba(16,185,129,0.2)', fg: '#6ee7b7', bd: 'rgba(16,185,129,0.5)' },
  'CASH PARK ≥8%': { bg: 'rgba(56,189,248,0.18)', fg: '#7dd3fc', bd: 'rgba(56,189,248,0.42)' },
  'NO UPSIDE RISK': { bg: 'rgba(6,182,212,0.18)', fg: '#67e8f9', bd: 'rgba(6,182,212,0.42)' },
  'EXTENDED PEAK': { bg: 'rgba(139,92,246,0.18)', fg: '#c4b5fd', bd: 'rgba(139,92,246,0.42)' },
  'CASH-SETTLED': { bg: 'rgba(148,163,184,0.14)', fg: '#cbd5e1', bd: 'rgba(148,163,184,0.3)' },
};

function ShapeSparkline({ shape = 'FLAT', color = '#10b981' }) {
  return (
    <svg width="54" height="22" viewBox="0 0 54 22" className="shrink-0" aria-label={`Payoff shape ${shape}`}>
      <line x1="2" y1="15" x2="52" y2="15" stroke="rgba(148,163,184,0.35)" strokeDasharray="2 2" strokeWidth="1" />
      {shape === 'FLAT' && (
        <>
          <rect x="2" y="6" width="50" height="9" fill={color} fillOpacity="0.14" rx="1" />
          <path d="M2 6 L52 6" stroke={color} strokeWidth="2.2" strokeLinecap="round" fill="none" />
        </>
      )}
      {shape === 'TENT' && (
        <>
          <path d="M2 13 L18 13 L27 3 L36 13 L52 13 L52 15 L2 15 Z" fill={color} fillOpacity="0.18" />
          <path d="M2 13 L18 13 L27 3 L36 13 L52 13" stroke={color} strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" fill="none" />
        </>
      )}
      {shape === 'EXTENDED' && (
        <>
          <path d="M2 20 L14 14 L25 3 L34 10 L52 10" stroke={color} strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" fill="none" />
          <path d="M25 3 L34 10 L52 10 L52 15 L14 15 Z" fill={color} fillOpacity="0.16" />
        </>
      )}
      {shape === 'BAND' && (
        <>
          <path d="M2 3 L16 11 L38 11 L52 3 L52 15 L2 15 Z" fill={color} fillOpacity="0.18" />
          <path d="M2 3 L16 11 L38 11 L52 3" stroke={color} strokeWidth="2.1" strokeLinecap="round" strokeLinejoin="round" fill="none" />
        </>
      )}
      {shape === 'SLOPE' && (
        <path d="M2 19 L52 4" stroke={color} strokeWidth="2" strokeLinecap="round" fill="none" />
      )}
    </svg>
  );
}

function copyOppPlan(opp, lots, taxPct) {
  const qty = Number(opp.lotSize || 1) * lots;
  const chg = Math.round(Number(opp.chargesRs || 0) * lots);
  const netC = Math.round(Number(opp.netAfterCharges || 0) * lots);
  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
  const lines = [
    `${opp.symbol} (${opp.exchange || 'NFO'}) | ${opp.strategy} | ${opp.expiries} | ${lots}L (${qty} qty base)`,
    ...(opp.legs || []).map((l) => {
      const m = l.qtyMult && l.qtyMult > 1 ? ` ×${l.qtyMult}` : '';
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

function PayoffChart({ payoff, lots = 1, xLabel = 'Expiry Spot', locked = false, shape = 'FLAT' }) {
  const data = useMemo(() => (payoff || []).map((pt) => ({ x: pt.spot, net: Math.round(Number(pt.net || 0) * lots) })), [payoff, lots]);
  if (!data.length) return <div className="text-xs t-muted p-4">Payoff curve unavailable.</div>;
  const maxAbs = Math.max(1000, ...data.map((d) => Math.abs(d.net)));
  const niceMax = Math.ceil(maxAbs / 1000) * 1000;
  const allPos = data.every((d) => d.net >= 0);
  const color = allPos ? '#10b981' : shape === 'EXTENDED' ? '#06b6d4' : locked ? '#0ea5e9' : '#8b5cf6';
  const gradId = `ta-grad-${allPos ? 'g' : shape === 'EXTENDED' ? 'c' : 'b'}`;

  return (
    <div className="rounded-2xl p-3.5 flex flex-col" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-center justify-between mb-2">
        <span className="text-xs font-extrabold t-text">{allPos ? 'Free-Roll Expiry Payoff' : shape === 'EXTENDED' ? 'Extended Peak Payoff' : locked ? 'Locked Expiry Payoff' : 'Scenario Payoff'}</span>
        <Pill tone={allPos ? 'green' : 'accent'}>{allPos ? 'FLOOR ≥ ₹0' : xLabel}</Pill>
      </div>
      <div style={{ width: '100%', height: 210 }}>
        <ResponsiveContainer>
          <AreaChart data={data} margin={{ top: 10, right: 12, left: 2, bottom: 0 }}>
            <defs>
              <linearGradient id={gradId} x1="0" y1="0" x2="0" y2="1">
                <stop offset="5%" stopColor={color} stopOpacity={0.38} />
                <stop offset="95%" stopColor={color} stopOpacity={0.03} />
              </linearGradient>
            </defs>
            <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.16)" />
            <XAxis dataKey="x" tick={{ fontSize: 10, fill: 'var(--muted)' }} />
            <YAxis
              width={52}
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
            <Area type="monotone" dataKey="net" stroke={color} strokeWidth={2.75} fill={`url(#${gradId})`} />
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
              {l.depthQty != null && Number(l.depthQty) > 0 && (
                <div className="text-[10px] t-muted">Top depth <b className="t-text">{Number(l.depthQty).toLocaleString('en-IN')} qty</b></div>
              )}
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

function OppBadges({ badges = [] }) {
  if (!badges?.length) return null;
  return (
    <div className="flex flex-wrap gap-1">
      {badges.map((b) => {
        const st = BADGE_STYLE[b] || BADGE_STYLE['CASH-SETTLED'];
        return (
          <span key={b} className="text-[9px] font-black px-1.5 py-0.5 rounded-md tracking-wide" style={{ background: st.bg, color: st.fg, border: `1px solid ${st.bd}` }}>
            {b}
          </span>
        );
      })}
    </div>
  );
}

function BlueprintDrawer({ o, lots, taxPct, setTaxPct, onCopy, copied, onClose, modal = false }) {
  const inner = (
    <div
      className={`rounded-3xl p-4 md:p-5 space-y-3 ${modal ? 'w-full max-w-5xl max-h-[88vh] overflow-y-auto shadow-2xl' : ''}`}
      style={{ background: 'var(--panel-2)', border: '1px solid color-mix(in srgb, var(--accent) 45%, transparent)' }}
      onClick={(e) => e.stopPropagation()}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-base font-black t-text">{o.symbol} · {o.strategy}</span>
          {o.exchange && <span className="text-[10px] font-bold t-muted">{o.exchange}</span>}
          <Pill tone={o.locked ? 'green' : 'accent'}>{o.riskNote || o.expiries}</Pill>
        </div>
        <button type="button" onClick={onClose} className="text-xs px-2.5 py-1 rounded-lg font-bold cursor-pointer" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>Close ✕</button>
      </div>
      <div className={`grid gap-3.5 ${o.payoff?.length ? 'lg:grid-cols-3' : 'lg:grid-cols-2'}`}>
        <LegsBox legs={o.legs} qty={o.lotSize || 1} lots={o.payoff?.length ? lots : 1} onCopy={onCopy ? () => onCopy(o) : null} copied={copied} />
        {o.payoff?.length > 0 && <PayoffChart payoff={o.payoff} lots={lots} xLabel={o.xLabel} locked={o.locked} shape={o.shape} />}
        {o.taxBreakdown ? (
          <TaxBreakdownCard tb={o.taxBreakdown} lots={lots} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(o.estMargin || 0) * lots} days={o.days} title={`Taxes & Return (${lots}L)`} />
        ) : (
          <div className="rounded-2xl p-4 text-xs space-y-2 num" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
            <div className="font-extrabold t-text">Captured Prime Window Summary</div>
            <div className="flex justify-between"><span className="t-muted">First Seen</span><b className="t-text">{o.firstSeen}</b></div>
            <div className="flex justify-between"><span className="t-muted">Last Seen</span><b className="t-text">{o.lastSeen}</b></div>
            <div className="flex justify-between"><span className="t-muted">Times Caught</span><b className="t-text">{o.seenCount}×</b></div>
            <div className="flex justify-between"><span className="t-muted">Est. Margin (1L)</span><b className="t-text">{inr(o.estMargin)}</b></div>
            <div className="flex justify-between"><span className="t-muted">Margin ROI</span><b className="t-green">{num(o.roiPct, 2)}%</b></div>
            <div className="flex justify-between pt-2 border-t text-sm" style={{ borderColor: 'var(--panel-border)' }}>
              <span className="font-black t-text">Peak Net (After 20% Tax)</span>
              <b className="t-green">{signed(o.bestNetAfterTax)}</b>
            </div>
          </div>
        )}
      </div>
    </div>
  );
  if (!modal) return inner;
  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center p-4"
      style={{ background: 'rgba(2,6,23,0.72)', backdropFilter: 'blur(6px)' }}
      onClick={onClose}
    >
      {inner}
    </div>
  );
}

export default function BasisArbPositions() {
  const qc = useQueryClient();
  const admin = role() === 'ADMIN';
  const [subTab, setSubTab] = useState('live');
  const [expandedPosId, setExpandedPosId] = useState(null);
  const [modalOpp, setModalOpp] = useState(null);
  const [scanFilter, setScanFilter] = useState('OVER1K');
  const [viewMode, setViewMode] = useState('cards');
  const [lots, setLots] = useState(1);
  const [taxPct, setTaxPct] = useState(20);
  const [refreshing, setRefreshing] = useState(false);
  const [copiedId, setCopiedId] = useState(null);
  const [msg, setMsg] = useState(null);
  const [alertsOn, setAlertsOn] = useState(() => {
    try { return localStorage.getItem('arbAlertsEnabled') === '1'; } catch { return false; }
  });
  const alertedIdsRef = useRef(new Set());

  const q = useQuery({
    queryKey: ['basis-arb-overview'],
    queryFn: () => client.get('/arbitrage/basis-overview').then((r) => r.data),
    refetchInterval: 25000,
  });

  function toggleAlerts() {
    if (!alertsOn && typeof Notification !== 'undefined' && Notification.permission === 'default') {
      Notification.requestPermission?.();
    }
    const next = !alertsOn;
    setAlertsOn(next);
    try { localStorage.setItem('arbAlertsEnabled', next ? '1' : '0'); } catch { /* ignore */ }
  }

  useEffect(() => {
    if (!alertsOn || !q.data || typeof Notification === 'undefined' || Notification.permission !== 'granted') return;
    const scan = q.data.calendarScan || {};
    const notifyOnce = (key, title, body) => {
      if (alertedIdsRef.current.has(key)) return;
      alertedIdsRef.current.add(key);
      try { new Notification(title, { body }); } catch { /* ignore */ }
    };
    (scan.opportunities || [])
      .filter((o) => o.locked && Number(o.netAfterCharges || 0) * lots * (1 - taxPct / 100) >= 1000)
      .forEach((o) => notifyOnce(`opp:${o.id}`, `Stokr Arb: ${o.symbol} ${o.strategy}`, `Net +₹${Math.round(Number(o.netAfterCharges) * lots * (1 - taxPct / 100))} (${lots}L)`));
    (scan.bandLocks || [])
      .filter((o) => Number(o.netAfterCharges || 0) >= 0)
      .forEach((o) => notifyOnce(`band:${o.id}`, `Stokr 0-Margin BAND LOCK: ${o.symbol}`, `${o.strategy} · Floor +₹${Math.round(Number(o.netAfterCharges))}`));
    (q.data.swapSuggestions || [])
      .filter((s) => s.status === 'SWAP_NOW')
      .forEach((s) => notifyOnce(`swap:${s.positionId}:${s.bestCandidate?.strategy}`, 'Stokr Velocity Swap Ready', s.actionText));
    (q.data.mispricingPositions || [])
      .filter((p) => p.recycleReady)
      .forEach((p) => notifyOnce(`rec:${p.id}`, 'Stokr Early-Unwind Recycle Ready', `${p.detector} ${p.strike} hit ≥75% target`));
  }, [alertsOn, q.data, lots, taxPct]);

  const openPaperMut = useMutation({
    mutationFn: ({ id, l }) => client.post(`/arbitrage/calendar-paper?id=${encodeURIComponent(id)}&lots=${l}`).then((r) => r.data),
    onSuccess: (res) => {
      setMsg(res?.ok ? { ok: true, text: `Opened paper trade: ${res.opened?.symbol} ${res.opened?.strategy} (${res.opened?.lots}L)` } : { ok: false, text: res?.error || 'Could not open' });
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

  useEffect(() => {
    const onKey = (e) => { if (e.key === 'Escape') setModalOpp(null); };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  if (q.isLoading) return <Empty>Polling live NFO + BFO depth for True No-Arbitrage violations…</Empty>;

  const d = q.data || {};
  const ms = d.marketState || { code: 'CLOSED', label: 'MARKET STATUS', open: false, prime: false, nextWindow: '—', expiringToday: [], nowIst: '' };
  const mPos = d.mispricingPositions || [];
  const dets = d.detectorStats || [];
  const idx = d.indexBasis || [];
  const scan = d.calendarScan || {};
  const rawOpps = scan.opportunities || [];
  const smallLocks = scan.smallLocks || [];
  const nearMisses = scan.nearMisses || [];
  const extendedSetups = scan.extendedSetups || [];
  const fixedRiskSetups = scan.fixedRiskSetups || [];
  const bandLocks = scan.bandLocks || [];
  const cashParks = scan.cashParks || [];
  const hourly = d.hourlyHeatmap || [];
  const primeLog = d.primeLog || [];
  const swaps = d.swapSuggestions || [];
  const freeRolls = d.freeRollSuggestions || [];
  const settle = d.settlementRadar || {};
  const capPlan = d.capitalPlan || {};
  const calPb = d.calendarPaper || {};
  const calOpen = calPb.open || [];
  const calClosed = calPb.closed || [];
  const convStat = dets.find((x) => x.detector === 'CONVERSION');
  const openMPos = mPos.filter((x) => x.status === 'OPEN');
  const openLocked = openMPos.reduce((a, x) => a + Number(x.entry_net || 0), 0);
  const settledNet = mPos.filter((x) => x.status !== 'OPEN').reduce((a, x) => a + Number(x.exit_net || 0), 0);
  const anyRecycleReady = openMPos.some((p) => p.recycleReady);

  const calcNetTax = (o, mult = lots) => {
    const nc = Number(o.netAfterCharges || 0) * mult;
    return nc > 0 ? nc * (1 - taxPct / 100) : nc;
  };
  const lockedAll = rawOpps.filter((o) => o.locked);
  const positiveLocked = lockedAll.filter((o) => Number(o.netAfterCharges || 0) >= 0);
  const lockedOver1k = positiveLocked.filter((o) => calcNetTax(o) >= 1000);
  const smallLocksLive = positiveLocked.filter((o) => calcNetTax(o) < 1000);
  const bandOver1k = positiveLocked.filter((o) => o.type === 'BAND_LOCK' && calcNetTax(o) >= 1000);
  const butterflyOver1k = positiveLocked.filter((o) => o.type === 'CREDIT_BUTTERFLY' && calcNetTax(o) >= 1000);
  const convOver1k = positiveLocked.filter((o) => o.type === 'LOCKED_CONV_REV' && calcNetTax(o) >= 1000);
  const widthOver1k = positiveLocked.filter((o) => o.type === 'VERTICAL_WIDTH' && calcNetTax(o) >= 1000);
  const idxCarryOver1k = rawOpps.filter((o) => o.type === 'INDEX_FUT_CALENDAR' && calcNetTax(o) >= 1000);

  // Suggest scaling lots when a live positive lock crosses ₹1k at 2L or 5L
  const scaleLotSuggestion = useMemo(() => {
    if (lockedOver1k.length > 0 || positiveLocked.length === 0) return null;
    for (const targetL of [2, 5]) {
      if (targetL <= lots) continue;
      const count = positiveLocked.filter((o) => calcNetTax(o, targetL) >= 1000).length;
      if (count > 0) return { targetL, count };
    }
    return null;
  }, [lockedOver1k.length, positiveLocked, lots, taxPct]);

  const bestLockedPool = lockedOver1k.length ? lockedOver1k : positiveLocked;
  const bestLocked = bestLockedPool.length
    ? [...bestLockedPool].sort((a, b) => Number(b.roiPct || 0) - Number(a.roiPct || 0))[0]
    : null;
  const bestRoiText = bestLocked ? `${num(bestLocked.roiPct, 2)}%` : '—';
  const bestRoiSub = bestLocked
    ? `${signed(Math.round(calcNetTax(bestLocked)))} (${lots}L) · ${bestLocked.symbol}`
    : 'No positive lock right now';

  const nearMissOnly = rawOpps.filter((o) => o.locked && Number(o.netAfterCharges || 0) < 0 && Number(o.netAfterCharges || 0) >= -500);
  const filteredOpps = scanFilter === 'OVER1K' ? lockedOver1k
    : scanFilter === 'SMALL' ? smallLocksLive
      : scanFilter === 'BAND' ? bandOver1k
        : scanFilter === 'BUTTERFLY' ? butterflyOver1k
          : scanFilter === 'CONV' ? convOver1k
            : scanFilter === 'WIDTH' ? widthOver1k
              : scanFilter === 'CARRY' ? idxCarryOver1k
                : nearMissOnly;

  // Hourly heatmap stats
  const totalFills = hourly.reduce((a, r) => a + Number(r.fills || 0), 0);
  const primeFills = hourly.filter((r) => Number(r.hour) === 9 || Number(r.hour) === 14).reduce((a, r) => a + Number(r.fills || 0), 0);
  const primePct = totalFills > 0 ? Math.round((primeFills / totalFills) * 100) : 0;
  const hourlyChart = hourly.map((r) => ({
    label: `${String(r.hour).padStart(2, '0')}:00`,
    hour: Number(r.hour),
    fills: Number(r.fills || 0),
    seq_net: Math.round(Number(r.seq_net || 0)),
    avg_net: Math.round(Number(r.avg_net || 0)),
    isPrime: Number(r.hour) === 9 || Number(r.hour) === 14,
  }));

  // Honest market-state hero theme
  const heroTheme = ms.prime
    ? {
        bg: 'radial-gradient(760px 280px at 0% 0%, rgba(16,185,129,0.48), transparent 62%), radial-gradient(620px 260px at 100% 0%, rgba(56,189,248,0.32), transparent 58%), radial-gradient(520px 220px at 50% 100%, rgba(139,92,246,0.2), transparent 65%), linear-gradient(135deg, #041512 0%, #09202e 52%, #06131f 100%)',
        pillBg: 'rgba(16,185,129,0.22)', pillFg: '#6ee7b7', pillBd: 'rgba(16,185,129,0.5)', dot: '#34d399', pulse: true,
      }
    : ms.open
      ? {
          bg: 'radial-gradient(720px 260px at 0% 0%, rgba(14,165,233,0.34), transparent 62%), radial-gradient(600px 260px at 100% 0%, rgba(99,102,241,0.28), transparent 58%), linear-gradient(135deg, #06111f 0%, #0b1b32 52%, #091526 100%)',
          pillBg: 'rgba(56,189,248,0.18)', pillFg: '#7dd3fc', pillBd: 'rgba(56,189,248,0.42)', dot: '#38bdf8', pulse: false,
        }
      : {
          bg: 'radial-gradient(680px 260px at 0% 0%, rgba(71,85,105,0.32), transparent 62%), radial-gradient(580px 240px at 100% 0%, rgba(30,41,59,0.45), transparent 60%), linear-gradient(135deg, #070b14 0%, #0f172a 55%, #090e1a 100%)',
          pillBg: 'rgba(148,163,184,0.14)', pillFg: '#cbd5e1', pillBd: 'rgba(148,163,184,0.32)', dot: '#94a3b8', pulse: false,
        };

  const handleCopy = (opp) => {
    copyOppPlan(opp, lots, taxPct);
    setCopiedId(opp.id);
    setTimeout(() => setCopiedId(null), 1600);
  };

  return (
    <div className="space-y-4">
      {/* Market-State-Aware Glass Hero */}
      <section
        className="rounded-3xl p-5 md:p-7 relative overflow-hidden"
        style={{ color: '#fff', background: heroTheme.bg, boxShadow: '0 26px 56px -26px rgba(2,6,23,0.86)' }}
      >
        <div className="flex flex-wrap items-start justify-between gap-4 relative z-10">
          <div className="space-y-2">
            <div className="flex flex-wrap items-center gap-2">
              <span
                className="inline-flex items-center gap-1.5 text-[10px] font-black uppercase tracking-widest px-2.5 py-1 rounded-full"
                style={{ background: heroTheme.pillBg, color: heroTheme.pillFg, border: `1px solid ${heroTheme.pillBd}` }}
              >
                <span className={`w-2 h-2 rounded-full ${heroTheme.pulse ? 'animate-pulse' : ''}`} style={{ background: heroTheme.dot }} />
                {ms.label}
              </span>
              <span className="text-[11px]" style={{ color: 'rgba(255,255,255,0.68)' }}>
                {ms.open ? `Next: ${ms.nextWindow}` : `Opens: ${ms.nextWindow}`}
              </span>
              {(ms.expiringToday || []).map((ex) => (
                <span key={ex} className="inline-flex items-center gap-1 text-[10px] font-black px-2.5 py-0.5 rounded-full" style={{ background: 'rgba(250,204,21,0.2)', color: '#fde047', border: '1px solid rgba(250,204,21,0.45)' }}>
                  ⚡ {ex} Expiry Today
                </span>
              ))}
              <span className="text-[11px]" style={{ color: 'rgba(255,255,255,0.58)' }}>
                · {scan.scannedPairs || 0} checks · {ms.nowIst || (scan.scannedAt ? String(scan.scannedAt).replace('T', ' ') : '')} IST
              </span>
            </div>
            <h2 className="text-2xl md:text-3xl font-black tracking-tight">True Arbitrage &amp; Minimum-Risk Radar</h2>
            <div className="text-xs max-w-2xl" style={{ color: 'rgba(255,255,255,0.72)' }}>
              Fixed-yield locks &amp; asymmetric capped-risk setups on <b>{(scan.indicesScanned || []).join(' · ') || 'NFO + BFO'}</b>. Strictly executable live <b>ask/bid</b> after Zerodha 2026 fees — zero stock dividend traps, zero BOX losers, zero mid-price illusions.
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
              onClick={toggleAlerts}
              className="px-3 py-2 rounded-xl text-xs font-extrabold cursor-pointer transition"
              title="Browser desktop alert when a ≥ ₹1k lock, Band Lock, Swap, or Recycle triggers"
              style={alertsOn
                ? { background: 'rgba(250,204,21,0.22)', color: '#fde047', border: '1px solid rgba(250,204,21,0.5)' }
                : { background: 'rgba(255,255,255,0.09)', color: 'rgba(255,255,255,0.8)', border: '1px solid rgba(255,255,255,0.16)' }}
            >
              {alertsOn ? '🔔 Alerts ON' : '🔕 Alerts'}
            </button>
            <button
              type="button"
              onClick={refreshScan}
              disabled={refreshing}
              className="px-4 py-2 rounded-xl text-xs font-black cursor-pointer transition disabled:opacity-60"
              style={{ background: ms.prime ? 'linear-gradient(135deg, #10b981, #06b6d4)' : 'rgba(255,255,255,0.14)', color: ms.prime ? '#022c22' : '#fff', border: ms.prime ? 'none' : '1px solid rgba(255,255,255,0.22)' }}
            >
              {refreshing ? 'Scanning…' : '⟳ Scan Live'}
            </button>
          </div>
        </div>

        <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 mt-5 relative z-10">
          {[
            ['≥ ₹1k Locked Now', lockedOver1k.length, positiveLocked.length > lockedOver1k.length ? `+ ${smallLocksLive.length} positive < ₹1k (${lots}L)` : `${positiveLocked.length} positive · ${nearMissOnly.length} near (${lots}L)`, false, lockedOver1k.length > 0 ? '#34d399' : positiveLocked.length > 0 ? '#38bdf8' : '#e2e8f0'],
            ['Conversion Paper Locked', openLocked + settledNet, `${openMPos.length} open · ${mPos.length - openMPos.length} settled`, true, '#6ee7b7'],
            ['Best Margin ROI', bestRoiText, bestRoiSub, false, lockedOver1k.length > 0 ? '#facc15' : bestLocked ? '#7dd3fc' : '#94a3b8'],
            ['Prime Log Caught', primeLog.length, anyRecycleReady ? '♻ Open trade recycle ready' : 'Auto 20s · 09:15 & 14:00 IST', false, primeLog.length > 0 ? '#7dd3fc' : '#cbd5e1'],
          ].map(([k, v, sub, isMoney, col]) => (
            <div key={k} className="rounded-2xl px-4 py-3.5" style={{ background: 'rgba(255,255,255,0.06)', border: '1px solid rgba(255,255,255,0.12)', backdropFilter: 'blur(10px)' }}>
              <div className="text-[10px] uppercase tracking-wider font-bold" style={{ color: 'rgba(255,255,255,0.62)' }}>{k}</div>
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

      {/* 4-Sub-Tab Pill Bar */}
      <div className="flex flex-wrap items-center gap-2 p-1.5 rounded-2xl" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
        {[
          ['live', '⚡ Live Radar', lockedOver1k.length > 0 ? lockedOver1k.length : smallLocksLive.length, lockedOver1k.length > 0 ? '#10b981' : smallLocksLive.length > 0 ? '#0ea5e9' : null],
          ['prime', '🔥 Prime Window Log', primeLog.length, primeLog.length > 0 ? '#0ea5e9' : null],
          ['open', '💼 Open & Recycle', openMPos.length + calOpen.length, anyRecycleReady ? '#10b981' : null],
          ['extended', '🎯 Fixed / Extended', bandLocks.length + extendedSetups.length + fixedRiskSetups.length + cashParks.length, (bandLocks.length + extendedSetups.length + fixedRiskSetups.length) > 0 ? '#06b6d4' : null],
        ].map(([key, label, count, dotColor]) => {
          const active = subTab === key;
          return (
            <button
              key={key}
              type="button"
              onClick={() => setSubTab(key)}
              className="inline-flex items-center gap-2 px-4 py-2 rounded-xl text-xs font-extrabold cursor-pointer transition flex-1 sm:flex-none justify-center"
              style={active
                ? { background: 'linear-gradient(135deg, rgba(16,185,129,0.22), rgba(14,165,233,0.18))', color: 'var(--text)', border: '1px solid rgba(16,185,129,0.5)', boxShadow: '0 8px 20px -12px rgba(16,185,129,0.55)' }
                : { color: 'var(--muted)', border: '1px solid transparent' }}
            >
              <span>{label}</span>
              <span
                className="text-[10px] font-black px-1.5 py-0.5 rounded-full num"
                style={{ background: dotColor ? `color-mix(in srgb, ${dotColor} 20%, transparent)` : 'var(--panel-2)', color: dotColor || 'var(--muted)' }}
              >
                {count}
              </span>
            </button>
          );
        })}
      </div>

      {/* ================= TAB 1: LIVE RADAR ================= */}
      {subTab === 'live' && (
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
              ['SMALL', `Positive < ₹1k (${smallLocksLive.length})`],
              ['BAND', `Band Lock 0-Margin (${bandOver1k.length})`],
              ['BUTTERFLY', `Credit Butterfly (${butterflyOver1k.length})`],
              ['CONV', `Conv / Rev (${convOver1k.length})`],
              ['WIDTH', `Width Arb (${widthOver1k.length})`],
              ['CARRY', `Index Carry ≥ ₹1k (${idxCarryOver1k.length})`],
              ['NEAR_MISS', `Near Misses ≥ −₹500 (${nearMissOnly.length})`],
            ].map(([k, lbl]) => (
              <button key={k} type="button" onClick={() => setScanFilter(k)} className={`px-2.5 py-1 rounded-lg text-[11px] font-bold cursor-pointer transition ${scanFilter === k ? 'btn-primary' : 'btn-ghost'}`}>{lbl}</button>
            ))}
            <span className="text-[10px] t-muted ml-auto">Ranked by Capital Velocity (Post-Tax ROI / Margin)</span>
          </div>

          {filteredOpps.length === 0 && (
            <div className="rounded-2xl p-6 text-center space-y-3" style={{ background: 'var(--panel-2)', border: '1px dashed var(--panel-border)' }}>
              {scan.error ? (
                <>
                  <div className="text-base font-black t-red">Live Quote Feed Error</div>
                  <div className="text-xs t-muted max-w-xl mx-auto">{String(scan.error)}</div>
                </>
              ) : (scan.scannedPairs || 0) === 0 ? (
                <>
                  <div className="text-base font-black t-text">
                    {ms.open ? 'Waiting for Live Bid/Ask Depth…' : `Market Closed · Order Book Resets Before ${ms.nextWindow || '09:15 IST'}`}
                  </div>
                  <div className="text-xs t-muted max-w-xl mx-auto">
                    Kite intentionally clears live <b>bid/ask</b> quotes before market open (no fake or stale mid-prices are ever shown).
                    {ms.open ? ' Click Scan Live to re-poll active option chains.' : ' Live checks start automatically at 09:15 IST — meanwhile inspect your open trade and hourly edge heatmap below.'}
                  </div>
                  <div className="flex flex-wrap items-center justify-center gap-2 pt-1">
                    <button
                      type="button"
                      onClick={() => setSubTab('open')}
                      className="px-3.5 py-1.5 rounded-xl text-xs font-extrabold cursor-pointer"
                      style={{ background: 'rgba(16,185,129,0.16)', color: 'var(--green)', border: '1px solid rgba(16,185,129,0.4)' }}
                    >
                      💼 View Open Trades ({openMPos.length + calOpen.length})
                    </button>
                    <button
                      type="button"
                      onClick={() => setSubTab('prime')}
                      className="px-3.5 py-1.5 rounded-xl text-xs font-extrabold cursor-pointer"
                      style={{ background: 'rgba(14,165,233,0.16)', color: '#38bdf8', border: '1px solid rgba(14,165,233,0.4)' }}
                    >
                      🔥 View Hourly Edge Heatmap ({totalFills} fills)
                    </button>
                  </div>
                </>
              ) : scanFilter === 'NEAR_MISS' ? (
                <>
                  <div className="text-base font-black t-text">No Near-Miss Quotes Captured Yet</div>
                  <div className="text-xs t-muted max-w-xl mx-auto">
                    {scan.scannedPairs} live checks ran on {(scan.indicesScanned || []).join(', ') || 'NFO/BFO'}, but no spread met the liquidity filter (bid &gt; 0, ask &gt; bid, spread ≤ 12%).
                  </div>
                </>
              ) : scanFilter === 'OVER1K' && smallLocksLive.length > 0 ? (
                <>
                  <div className="text-base font-black t-green">
                    ✓ {smallLocksLive.length} Positive Locked {smallLocksLive.length === 1 ? 'Setup' : 'Setups'} Live Right Now ({lots}L)
                  </div>
                  <div className="text-xs t-muted max-w-2xl mx-auto">
                    None exceed <b>₹1,000</b> post-tax at <b>{lots}L</b>, but <b>{smallLocksLive.length}</b> real lock{smallLocksLive.length === 1 ? ' is' : 's are'} already positive after Zerodha 2026 fees.
                    {scaleLotSuggestion && <> Scaling to <b>{scaleLotSuggestion.targetL}L</b> promotes <b>{scaleLotSuggestion.count}</b> setup{scaleLotSuggestion.count === 1 ? '' : 's'} above <b>₹1,000</b>!</>}
                  </div>
                  <div className="flex flex-wrap items-center justify-center gap-2 pt-1">
                    {scaleLotSuggestion && (
                      <button
                        type="button"
                        onClick={() => setLots(scaleLotSuggestion.targetL)}
                        className="px-3.5 py-1.5 rounded-xl text-xs font-black cursor-pointer"
                        style={{ background: 'linear-gradient(135deg, #10b981, #06b6d4)', color: '#022c22' }}
                      >
                        ⚡ Scale to {scaleLotSuggestion.targetL}L ({scaleLotSuggestion.count} ≥ ₹1k)
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={() => setScanFilter('SMALL')}
                      className="px-3.5 py-1.5 rounded-xl text-xs font-extrabold cursor-pointer"
                      style={{ background: 'rgba(14,165,233,0.16)', color: '#38bdf8', border: '1px solid rgba(14,165,233,0.4)' }}
                    >
                      View All {smallLocksLive.length} Positive Locks →
                    </button>
                  </div>
                </>
              ) : (
                <>
                  <div className="text-base font-black t-text">✓ Markets Efficient Right Now — Zero Violations ≥ ₹1,000</div>
                  <div className="text-xs t-muted max-w-xl mx-auto">
                    Every live strike on {(scan.indicesScanned || []).join(', ') || 'NFO/BFO'} is currently priced inside Zerodha 2026 fees after <b>{taxPct}% tax</b>.
                    Check <b>Prime Window Log ({primeLog.length})</b> to inspect transient spikes captured during <b>09:15–09:59</b> &amp; <b>14:00–15:29 IST</b>.
                  </div>
                </>
              )}
              {(scanFilter === 'OVER1K' && smallLocksLive.length > 0 ? smallLocksLive.slice(0, 3) : nearMisses.slice(0, 3)).length > 0 && (
                <div className="grid md:grid-cols-3 gap-2.5 pt-2 text-left">
                  {(scanFilter === 'OVER1K' && smallLocksLive.length > 0 ? smallLocksLive.slice(0, 3) : nearMisses.slice(0, 3)).map((nm) => {
                    const tm = TYPE_META[nm.type] || TYPE_META.LOCKED_CONV_REV;
                    const nmNetT = Math.round(calcNetTax(nm));
                    const nmMargin = Math.round(Number(nm.estMargin || 0) * lots);
                    return (
                      <div key={nm.id} onClick={() => setModalOpp(nm)} className="rounded-xl p-3.5 text-xs num space-y-1.5 cursor-pointer stokr-card-lift" style={{ background: 'var(--panel)', border: `1px solid ${nmNetT >= 0 ? 'rgba(16,185,129,0.45)' : 'var(--panel-border)'}`, borderTop: `2px solid ${tm.color}` }}>
                        <div className="flex justify-between items-center gap-2">
                          <span className="font-black t-text">{nm.symbol}</span>
                          <ShapeSparkline shape={nm.shape} color={tm.color} />
                        </div>
                        <div className="flex items-center justify-between gap-2">
                          <span className="text-[10px] t-muted truncate">{nm.strategy} · {nm.expiries}</span>
                          <Pill tone={nmNetT >= 0 ? 'green' : 'muted'}>{tm.label}</Pill>
                        </div>
                        <div className="text-[10px] t-muted flex justify-between">
                          <span>Margin: <b className="t-text">{inr(nmMargin)}</b></span>
                          <span>ROI: <b className={pnlClass(nmNetT)}>{nmMargin > 0 ? `${num((nmNetT / nmMargin) * 100, 2)}%` : '—'}</b></span>
                        </div>
                        <div className={`text-sm font-extrabold flex items-center justify-between ${pnlClass(nmNetT)}`}>
                          <span>{signed(nmNetT)} <span className="text-[10px] font-normal t-muted">after {taxPct}% tax</span></span>
                          <span className="text-[10px]" style={{ color: 'var(--accent)' }}>Blueprint →</span>
                        </div>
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
                  const isExp = modalOpp?.id === o.id;
                  const tm = TYPE_META[o.type] || TYPE_META.LOCKED_CONV_REV;
                  const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                  const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
                  const profitable = netT >= 1000;
                  const marginL = Math.round(Number(o.estMargin || 0) * lots);
                  const roiL = marginL > 0 ? (netT / marginL) * 100 : 0;
                  return (
                    <div
                      key={o.id}
                      onClick={() => setModalOpp(o)}
                      className="rounded-2xl p-4 space-y-2.5 cursor-pointer stokr-card-lift"
                      style={{
                        background: 'var(--panel-2)',
                        border: `1px solid ${isExp ? tm.color : profitable ? 'rgba(16,185,129,0.55)' : 'var(--panel-border)'}`,
                        borderTop: `3px solid ${tm.color}`,
                        boxShadow: profitable ? '0 14px 32px -20px rgba(16,185,129,0.6)' : undefined,
                      }}
                    >
                      <div className="flex items-start justify-between gap-2">
                        <div className="min-w-0">
                          <div className="flex items-center gap-1.5 flex-wrap">
                            <span className="text-lg font-black t-text">{o.symbol}</span>
                            <span className="text-[9px] font-black px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${tm.color} 18%, transparent)`, color: tm.color }}>{tm.label}</span>
                            <span className="text-[9px] font-bold t-muted">{o.exchange}</span>
                          </div>
                          <div className="text-[11px] font-bold t-muted mt-0.5 truncate">{o.strategy}</div>
                          <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                        </div>
                        <div className="text-right shrink-0">
                          <div className="text-[9px] uppercase font-bold t-muted">After {taxPct}% Tax</div>
                          <div className={`text-xl font-black num ${pnlClass(netT)}`}>{signed(netT)}</div>
                          <div className="text-[10px] t-muted num">Fees −{inr(Math.round(Number(o.chargesRs || 0) * lots))}</div>
                        </div>
                      </div>

                      <div className="flex items-center justify-between gap-2">
                        <div className="flex flex-wrap gap-1 items-center">
                          <OppBadges badges={o.badges} />
                          {o.maxLotsFillable != null && (
                            <span
                              className="text-[9px] font-black px-1.5 py-0.5 rounded-md"
                              style={o.maxLotsFillable >= lots
                                ? { background: 'rgba(16,185,129,0.16)', color: '#34d399', border: '1px solid rgba(16,185,129,0.4)' }
                                : { background: 'rgba(245,158,11,0.18)', color: '#fbbf24', border: '1px solid rgba(245,158,11,0.45)' }}
                            >
                              {o.maxLotsFillable >= lots ? `DEPTH OK (${o.maxLotsFillable}L)` : `THIN DEPTH (${o.maxLotsFillable}L)`}
                            </span>
                          )}
                        </div>
                        <ShapeSparkline shape={o.shape} color={tm.color} />
                      </div>

                      <div className="grid grid-cols-3 gap-2 text-[10px] num rounded-xl px-2.5 py-1.5" style={{ background: 'var(--panel)' }}>
                        <div><span className="t-muted block">Margin ({lots}L)</span><b className="t-text">{inr(marginL)}</b></div>
                        <div className="text-center"><span className="t-muted block">ROI%</span><b className={pnlClass(netT)}>{marginL > 0 ? `${num(roiL, 2)}%` : '—'}</b></div>
                        <div className="text-right"><span className="t-muted block">Ann. Gross</span><b className={pnlClass(o.annNetPct)}>{num(o.annNetPct, 1)}%</b></div>
                      </div>

                      <div className="flex items-center justify-between gap-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }} onClick={(e) => e.stopPropagation()}>
                        <button type="button" onClick={() => setModalOpp(o)} className="font-bold cursor-pointer" style={{ color: 'var(--accent)' }}>
                          View Payoff &amp; Taxes →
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
            </div>
          ) : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs">
                <thead><tr><th>Index</th><th>Type</th><th>Strategy / Expiry</th><th className="text-right">Margin</th><th className="text-right">ROI%</th><th className="text-right">Fees</th><th className="text-right">After Fees</th><th className="text-right">After {taxPct}%</th></tr></thead>
                <tbody>
                  {filteredOpps.map((o) => {
                    const tm = TYPE_META[o.type] || TYPE_META.LOCKED_CONV_REV;
                    const netC = Math.round(Number(o.netAfterCharges || 0) * lots);
                    const netT = Math.round(netC > 0 ? netC * (1 - taxPct / 100) : netC);
                    const marginL = Math.round(Number(o.estMargin || 0) * lots);
                    return (
                      <Fragment key={o.id}>
                        <tr onClick={() => setModalOpp(o)} className="cursor-pointer">
                          <td className="font-black t-text">▸ {o.symbol} <span className="text-[9px] t-muted">{o.exchange}</span></td>
                          <td><span className="text-[10px] font-bold px-2 py-0.5 rounded-full" style={{ background: `color-mix(in srgb, ${tm.color} 16%, transparent)`, color: tm.color }}>{tm.label}</span></td>
                          <td><div className="font-bold">{o.strategy}</div><div className="text-[10px] t-muted num">{o.expiries}</div></td>
                          <td className="num text-right t-text font-semibold">{inr(marginL)}</td>
                          <td className={`num text-right font-bold ${pnlClass(netT)}`}>{marginL > 0 ? `${num((netT / marginL) * 100, 2)}%` : '—'}</td>
                          <td className="num text-right t-red">−{inr(Math.round(Number(o.chargesRs || 0) * lots))}</td>
                          <td className={`num text-right font-bold ${pnlClass(netC)}`}>{signed(netC)}</td>
                          <td className={`num text-right font-black ${pnlClass(netT)}`}>{signed(netT)}</td>
                        </tr>
                      </Fragment>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ))}
        </Panel>
      )}

      {/* ================= TAB 2: PRIME WINDOW LOG ================= */}
      {subTab === 'prime' && (
        <div className="space-y-4">
          <Panel
            title="Real Hourly Edge Heatmap (CONVERSION Sequential Fills)"
            right={<Pill tone="green">{primePct}% fills in 09:00 &amp; 14:00 IST</Pill>}
          >
            {hourlyChart.length === 0 ? (
              <Empty>No hourly fill data recorded yet.</Empty>
            ) : (
              <div className="space-y-3">
                <div style={{ width: '100%', height: 240 }}>
                  <ResponsiveContainer>
                    <BarChart data={hourlyChart} margin={{ top: 10, right: 16, left: 6, bottom: 4 }}>
                      <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.14)" vertical={false} />
                      <XAxis dataKey="label" tick={{ fontSize: 11, fill: 'var(--muted)' }} />
                      <YAxis
                        width={58}
                        tick={{ fontSize: 10, fill: 'var(--muted)' }}
                        tickFormatter={(v) => `₹${Math.abs(v) >= 1000 ? `${Math.round(v / 1000)}k` : v}`}
                      />
                      <Tooltip
                        cursor={{ fill: 'rgba(148,163,184,0.08)' }}
                        contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 12, fontSize: 11 }}
                        content={({ active, payload }) => {
                          if (!active || !payload?.length) return null;
                          const row = payload[0].payload;
                          return (
                            <div className="rounded-xl p-2.5 text-xs space-y-1 num" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: '0 10px 28px -12px rgba(0,0,0,0.5)' }}>
                              <div className="font-black t-text flex items-center gap-2">{row.label} IST {row.isPrime && <Pill tone="green">PRIME</Pill>}</div>
                              <div>Sequential Fills: <b className="t-text">{row.fills}</b></div>
                              <div>Total Net: <b className="t-green">{signed(row.seq_net)}</b></div>
                              <div>Avg / Fill: <b className="t-text">{signed(row.avg_net)}</b></div>
                            </div>
                          );
                        }}
                      />
                      <Bar dataKey="seq_net" radius={[8, 8, 0, 0]}>
                        {hourlyChart.map((row) => (
                          <Cell key={row.hour} fill={row.isPrime ? '#10b981' : row.hour === 15 ? '#0ea5e9' : '#475569'} />
                        ))}
                      </Bar>
                    </BarChart>
                  </ResponsiveContainer>
                </div>
                <div className="grid sm:grid-cols-3 gap-2.5 text-xs num">
                  {hourlyChart.filter((r) => r.fills > 0).sort((a, b) => b.seq_net - a.seq_net).slice(0, 3).map((r, i) => (
                    <div key={r.hour} className="rounded-xl p-3 flex items-center justify-between" style={{ background: 'var(--panel-2)', border: `1px solid ${r.isPrime ? 'rgba(16,185,129,0.35)' : 'var(--panel-border)'}` }}>
                      <div>
                        <div className="text-[10px] t-muted font-bold">#{i + 1} Peak Hour</div>
                        <div className="font-black t-text">{r.label} IST</div>
                        <div className="text-[10px] t-muted">{r.fills} fills · avg {signed(r.avg_net)}</div>
                      </div>
                      <div className="text-base font-black t-green">{signed(r.seq_net)}</div>
                    </div>
                  ))}
                </div>
              </div>
            )}
          </Panel>

          <Panel
            title="Auto-Captured Prime Window Log (≥ ₹1,000 Locked)"
            right={<span className="text-[11px] t-muted">Polled every 20s · 09:15–09:59 &amp; 14:00–15:29 IST</span>}
          >
            {primeLog.length === 0 ? (
              <div className="rounded-2xl p-5 text-center text-xs t-muted space-y-1" style={{ background: 'var(--panel-2)', border: '1px dashed var(--panel-border)' }}>
                <div className="font-black t-text text-sm">Auto-Capture Armed &amp; Waiting</div>
                <div>Every Mon–Fri during <b>09:15–09:59</b> and <b>14:00–15:29 IST</b>, any locked setup ≥ <b>₹1,000</b> post-tax is deduped and persisted here with its peak net, ROI% and exact legs.</div>
              </div>
            ) : (
              <div className="space-y-3">
                <div className="grid grid-cols-2 lg:grid-cols-4 gap-2.5 text-xs num">
                  {(() => {
                    const best = Math.max(0, ...primeLog.map((r) => Number(r.bestNetAfterTax || 0)));
                    const avg = primeLog.length ? Math.round(primeLog.reduce((a, r) => a + Number(r.bestNetAfterTax || 0), 0) / primeLog.length) : 0;
                    const totalHits = primeLog.reduce((a, r) => a + Number(r.seenCount || 1), 0);
                    const idxs = [...new Set(primeLog.map((r) => r.symbol))].join(' · ') || '—';
                    return [
                      ['Unique Locks Caught', primeLog.length, `${totalHits} total snapshots`, 't-text'],
                      ['Best Net (After 20%)', signed(best), '1-lot peak locked', 't-green'],
                      ['Avg Net / Lock', signed(avg), 'After fees & 20% tax', 't-green'],
                      ['Indices Captured', idxs, 'Click any row for legs', 't-text'],
                    ].map(([k, v, s, cls]) => (
                      <div key={k} className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                        <div className="text-[10px] uppercase font-bold t-muted">{k}</div>
                        <div className={`text-lg font-black mt-0.5 ${cls}`}>{v}</div>
                        <div className="text-[10px] t-muted truncate">{s}</div>
                      </div>
                    ));
                  })()}
                </div>
                <div className="overflow-x-auto">
                  <table className="table-crystal text-xs">
                    <thead><tr><th>First Seen</th><th>Last Seen</th><th className="text-center">Hits</th><th>Index / Type</th><th>Strategy / Expiry</th><th className="text-right">Margin</th><th className="text-right">ROI%</th><th className="text-right">Peak Net</th></tr></thead>
                    <tbody>
                    {primeLog.map((r, i) => {
                      const tm = TYPE_META[r.type] || TYPE_META.LOCKED_CONV_REV;
                      return (
                        <tr key={`${r.oppId}-${i}`} onClick={() => setModalOpp({ ...r, id: r.oppId, locked: true, riskNote: `Caught ${r.seenCount}× during Prime Window` })} className="cursor-pointer">
                          <td className="num t-muted whitespace-nowrap">{r.firstSeen}</td>
                          <td className="num t-muted whitespace-nowrap">{r.lastSeen}</td>
                          <td className="num text-center font-black t-text">{r.seenCount}×</td>
                          <td><span className="font-black t-text">{r.symbol}</span> <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full ml-1" style={{ background: `color-mix(in srgb, ${tm.color} 18%, transparent)`, color: tm.color }}>{tm.label}</span></td>
                          <td><div className="font-bold t-text">{r.strategy}</div><div className="text-[10px] t-muted num">{r.expiries}</div></td>
                          <td className="num text-right t-text">{inr(r.estMargin)}</td>
                          <td className="num text-right font-bold t-green">{num(r.roiPct, 2)}%</td>
                          <td className="num text-right font-black t-green">{signed(r.bestNetAfterTax)}</td>
                        </tr>
                      );
                    })}
                    </tbody>
                  </table>
                </div>
              </div>
            )}
          </Panel>

          {/* Expiry-Day 15:00–15:29 IST Settlement Radar (LOW-VAR, explicitly NOT 0-risk) */}
          <Panel
            title="Expiry-Day Settlement Radar (15:00–15:29 IST · Tue NIFTY / Thu SENSEX)"
            right={<Pill tone={settle.phase === 'LOW_VAR' ? 'green' : settle.phase === 'HIGH_VAR' ? 'amber' : 'muted'}>{settle.phase === 'LOW_VAR' ? 'LOW-VAR LIVE' : settle.phase === 'HIGH_VAR' ? 'HIGH-VAR WINDOW' : settle.phase === 'DONE' ? 'SETTLED' : 'LOW-VAR · NOT 0-RISK'}</Pill>}
          >
            <div className="space-y-3 text-xs">
              <div className="rounded-2xl p-3.5 space-y-2" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-bold t-text">
                    {settle.expiringIndex ? `${settle.expiringIndex} Expiry Today · ${settle.minutesLeft}m left in averaging window` : 'No index expiring today (active Tue NIFTY / Thu SENSEX 15:00–15:29 IST)'}
                  </span>
                  <span className="num font-black t-muted">{settle.pctDone || 0}% averaged</span>
                </div>
                <div className="relative h-2 rounded-full overflow-hidden" style={{ background: 'var(--panel)' }}>
                  <div className="h-full rounded-full" style={{ width: `${settle.pctDone || 0}%`, background: settle.phase === 'LOW_VAR' ? 'linear-gradient(90deg, #10b981, #34d399)' : 'linear-gradient(90deg, #f59e0b, #0ea5e9)' }} />
                  <div className="absolute top-0 bottom-0 w-0.5 bg-white/80" style={{ left: '63%' }} title="15:19 IST — Low-Variance Late Window" />
                </div>
                <div className="text-[10px] t-muted">{settle.disclaimer}</div>
              </div>
              {(settle.buckets || []).length > 0 && (
                <div className="grid sm:grid-cols-3 gap-2.5 num">
                  {(settle.buckets || []).map((b) => {
                    const wr = Number(b.fills) > 0 ? Math.round((Number(b.wins) / Number(b.fills)) * 1000) / 10 : 0;
                    const late = String(b.window).includes('15:20');
                    return (
                      <div key={b.window} className="rounded-xl p-3 space-y-1" style={{ background: 'var(--panel-2)', border: `1px solid ${late ? 'rgba(16,185,129,0.4)' : 'var(--panel-border)'}` }}>
                        <div className="flex items-center justify-between">
                          <span className="font-black t-text">{b.window}</span>
                          <Pill tone={late ? 'green' : 'amber'}>{late ? 'LOW-VAR' : 'DRIFT RISK'}</Pill>
                        </div>
                        <div className="text-[10px] t-muted">{b.fills} fills · {b.wins}W / {b.losses}L ({wr}%)</div>
                        <div className="flex justify-between items-baseline">
                          <span className="text-[10px] t-muted">Avg {signed(b.avg_net)}</span>
                          <span className="font-black t-green">{signed(b.total_net)}</span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
              {(settle.recentEvents || []).length > 0 && (
                <div className="overflow-x-auto">
                  <table className="table-crystal text-xs">
                    <thead><tr><th>Day</th><th>Last Seen</th><th>Signal</th><th className="text-center">Snapshots</th><th className="text-right">Peak Net</th></tr></thead>
                    <tbody>
                      {(settle.recentEvents || []).map((ev, i) => (
                        <tr key={i}>
                          <td className="num t-muted">{ev.day}</td>
                          <td className="num t-muted">{ev.last_time}</td>
                          <td className="font-bold t-text">{ev.description || ev.event_key}</td>
                          <td className="num text-center t-muted">{ev.snapshots}×</td>
                          <td className="num text-right font-black t-green">{signed(ev.best_net)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </Panel>
        </div>
      )}

      {/* ================= TAB 3: OPEN & RECYCLE ================= */}
      {subTab === 'open' && (
        <div className="space-y-4">
        <Panel
          title="Running & Settled Arbitrage Positions (Early-Unwind Recycle ≥ 75%)"
          right={<Link to="/mispricing" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Full Mispricing Monitor →</Link>}
        >
          <div className="space-y-3">
            {mPos.length === 0 && calOpen.length === 0 && calClosed.length === 0 && (
              <Empty>No open or settled arbitrage positions yet.</Empty>
            )}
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
                        {isOpen && p.daysLeft != null && <Pill tone="accent">{p.daysLeft}d left</Pill>}
                        {p.recycleReady && <Pill tone="green">♻ RECYCLE NOW (≥75%)</Pill>}
                      </div>
                      <div className="text-[11px] t-muted num">
                        Entered {p.entry_at} · {p.lots} lots ({Number(p.lots) * Number(p.lot)} qty) · Margin {inr(p.margin)}
                        {p.exit_reason ? ` · ${p.exit_reason}` : ''}
                      </div>
                    </div>

                    <div className="flex flex-wrap items-center gap-5 num">
                      {isOpen && (
                        <div className="w-56 space-y-1">
                          <div className="flex justify-between text-[10px]">
                            <span className="t-muted font-bold">Live Unwind</span>
                            <span className={`font-extrabold ${p.currentUnwindNet != null ? pnlClass(p.currentUnwindNet) : 't-muted'}`}>
                              {p.currentUnwindNet != null ? signed(p.currentUnwindNet) : '—'}
                            </span>
                          </div>
                          <div className="flex justify-between text-[10px]">
                            <span className="t-muted">Best Seen · Target {inr(p.recycleTargetRs)}</span>
                            <span className="font-bold" style={{ color: p.recycleReady ? '#10b981' : '#0ea5e9' }}>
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
                      <PayoffChart payoff={p.payoff} lots={1} xLabel="Expiry Settlement Spot" locked shape="FLAT" />
                      <TaxBreakdownCard tb={p.taxBreakdown} lots={1} taxPct={taxPct} setTaxPct={setTaxPct} estMargin={Number(p.margin || 0)} days={Number(p.daysLeft || 0)} title="Entry & Expiry Zerodha Fees" />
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
                  <div className="text-[11px] t-muted mt-0.5">{p.expiries} · Entered {p.enteredAt} · Margin {inr(p.estMargin)} · Exp. {signed(p.expectedAfterTax)} post-tax</div>
                </div>
                <div className="flex items-center gap-3">
                  <span className={`text-lg font-black ${pnlClass(p.unrealizedNet)}`}>{signed(p.unrealizedNet ?? 0)}</span>
                  {admin && (
                    <button type="button" onClick={() => closePaperMut.mutate(p.id)} className="px-2.5 py-1 rounded-lg font-bold cursor-pointer" style={{ background: 'rgba(244,63,94,0.14)', color: 'var(--red)', border: '1px solid rgba(244,63,94,0.3)' }}>Close @ Live</button>
                  )}
                </div>
              </div>
            ))}

            {calClosed.length > 0 && (
              <div className="pt-2">
                <div className="text-[11px] font-black uppercase tracking-wider t-muted mb-2">Closed Arbitrage Paper Trades ({calClosed.length})</div>
                <div className="grid md:grid-cols-2 gap-2.5">
                  {calClosed.slice(0, 8).map((p) => (
                    <div key={p.id} className="rounded-xl p-3 text-xs num flex items-center justify-between" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                      <div>
                        <div className="font-bold t-text">{p.symbol} · {p.strategy} ({p.lots}L)</div>
                        <div className="text-[10px] t-muted">{p.enteredAt} → {p.closedAt}</div>
                      </div>
                      <span className={`text-sm font-black ${pnlClass(p.netRs)}`}>{signed(p.netRs)}</span>
                    </div>
                  ))}
                </div>
              </div>
            )}
          </div>
        </Panel>

        {/* Dynamic Capital-Velocity Swap Analyzer (PositionBook.bestSwap) */}
        {swaps.length > 0 && (
          <Panel
            title="Dynamic Capital-Velocity Swap Analyzer (Rotate Only If Gain > Hold)"
            right={<Pill tone="accent">Zero Extra Risk</Pill>}
          >
            <div className="space-y-2.5 text-xs">
              {swaps.map((s) => (
                <div key={s.positionId} className="rounded-2xl p-4 space-y-2 num" style={{ background: 'var(--panel-2)', border: `1px solid ${s.status === 'SWAP_NOW' ? 'rgba(16,185,129,0.55)' : 'var(--panel-border)'}`, borderLeft: `4px solid ${s.status === 'SWAP_NOW' ? '#10b981' : s.status === 'WATCH' ? '#f59e0b' : '#0ea5e9'}` }}>
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-black text-sm t-text">{s.label}</span>
                      <Pill tone={s.status === 'SWAP_NOW' ? 'green' : s.status === 'WATCH' ? 'amber' : 'muted'}>{s.status}</Pill>
                    </div>
                    <span className="t-muted">Margin <b className="t-text">{inr(s.posMargin)}</b> · {s.daysLeft}d left · Hold <b className="t-green">{signed(s.holdNet)} ({num(s.holdAnnPct, 1)}%/yr)</b></span>
                  </div>
                  <div className="flex flex-wrap items-center justify-between gap-2 text-[11px]">
                    <span className="t-muted">{s.actionText}</span>
                    <span className="t-muted">Min new lock needed to beat hold: <b className="t-text">{inr(s.neededMinNewNet)}</b></span>
                  </div>
                </div>
              ))}
            </div>
          </Panel>
        )}

        {/* Zero-Loss / Risk-Reduction Dynamic Adjustments (Fixed-Risk Books like M4) */}
        {freeRolls.length > 0 && (
          <Panel
            title="Zero-Loss & Risk-Reduction Adjustments (Open Fixed-Risk Books)"
            right={<Pill tone="accent">Free-Roll Planner</Pill>}
          >
            <div className="space-y-2.5 text-xs">
              {freeRolls.map((fr) => (
                <div key={fr.id} className="rounded-2xl p-4 space-y-2 num" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderLeft: `4px solid ${fr.floorStatus === 'LOCK_75_NOW' ? '#10b981' : fr.floorStatus === 'FREE_ROLL_READY' ? '#06b6d4' : '#8b5cf6'}` }}>
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-black text-sm t-text">{fr.title}</span>
                      <span className="t-muted">{fr.expiry} · {fr.lots}L</span>
                      <Pill tone={fr.floorStatus === 'LOCK_75_NOW' ? 'green' : fr.floorStatus === 'FREE_ROLL_READY' ? 'accent' : 'muted'}>{fr.floorStatus}</Pill>
                    </div>
                    <div className="flex items-center gap-3">
                      {fr.liveMtmRs != null && <span className={`font-black ${pnlClass(fr.liveMtmRs)}`}>MTM {signed(fr.liveMtmRs)} ({num(fr.pctCaptured, 0)}%)</span>}
                      <span className="t-muted">Max Profit <b className="t-green">+{inr(fr.maxProfitRs)}</b> · Max Loss <b className="t-red">−{inr(fr.maxLossRs)}</b></span>
                    </div>
                  </div>
                  <div className="text-[11px] t-muted">{fr.adjustNote}</div>
                  <div className="flex flex-wrap gap-3 text-[10px] t-muted">
                    <span>Margin: <b className="t-text">{inr(fr.estMarginRs)}</b></span>
                    <span>50% Lock Target: <b className="t-green">+{inr(fr.tp50Rs)}</b></span>
                    <span>75% Lock Target: <b className="t-green">+{inr(fr.tp75Rs)}</b></span>
                  </div>
                </div>
              ))}
            </div>
          </Panel>
        )}
        </div>
      )}

      {/* ================= TAB 4: FIXED / EXTENDED ================= */}
      {subTab === 'extended' && (
        <div className="space-y-4">
          {/* 0-Margin BAND_LOCK (Holy Grail: 0 Downside + Unlimited Upside!) */}
          <Panel
            title="0-Margin Band Locks (BUY Kc CE + BUY Kp PE · ≥ ₹0 Floor + Unlimited Upside)"
            right={<Pill tone="green">Zero Short Margin · Only ≥ ₹0 Shown</Pill>}
          >
            {bandLocks.length === 0 ? (
              <Empty>No positive (≥ ₹0 floor) Band Lock mispricings right now. Normal long guts strangles cost more than their strike width, so negative setups are intentionally hidden — any freak ≥ ₹0 lock appears automatically here and in Prime Window Log.</Empty>
            ) : (
              <div className="space-y-3">
                <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-3.5">
                  {bandLocks.map((o) => {
                    const floorT = Math.round(calcNetTax(o));
                    const debitL = Math.round(Number(o.estMargin || 0) * lots);
                    return (
                      <div key={o.id} onClick={() => setModalOpp(o)} className="rounded-2xl p-4 space-y-2.5 cursor-pointer stokr-card-lift" style={{ background: 'var(--panel-2)', border: '1px solid rgba(20,184,166,0.6)', borderTop: '3px solid #14b8a6' }}>
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0">
                            <div className="flex items-center gap-1.5 flex-wrap">
                              <span className="text-lg font-black t-text">{o.symbol}</span>
                              <span className="text-[9px] font-black px-2 py-0.5 rounded-full" style={{ background: 'rgba(20,184,166,0.18)', color: '#5eead4' }}>BAND LOCK</span>
                              <span className="text-[9px] font-bold t-muted">{o.exchange}</span>
                            </div>
                            <div className="text-[11px] font-bold t-muted mt-0.5 truncate">{o.strategy}</div>
                            <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                          </div>
                          <div className="text-right shrink-0">
                            <div className="text-[9px] uppercase font-bold t-muted">Floor ({taxPct}%)</div>
                            <div className={`text-lg font-black num ${pnlClass(floorT)}`}>{signed(floorT)}</div>
                            <div className="text-[10px] text-teal-400 font-bold">Debit {inr(debitL)}</div>
                          </div>
                        </div>
                        <div className="flex items-center justify-between gap-2">
                          <OppBadges badges={o.badges} />
                          <ShapeSparkline shape="BAND" color="#14b8a6" />
                        </div>
                        <div className="flex items-center justify-between gap-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }} onClick={(e) => e.stopPropagation()}>
                          <button type="button" onClick={() => setModalOpp(o)} className="font-bold cursor-pointer" style={{ color: 'var(--accent)' }}>View Payoff &amp; Taxes →</button>
                          <div className="flex gap-1.5">
                            <button type="button" onClick={() => handleCopy(o)} className="px-2.5 py-1 rounded-lg text-[10px] font-bold cursor-pointer" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>{copiedId === o.id ? '✓ Copied' : 'Copy'}</button>
                            {admin && o.locked && (
                              <button type="button" onClick={() => openPaperMut.mutate({ id: o.id, l: lots })} className="px-2.5 py-1 rounded-lg text-[10px] font-extrabold cursor-pointer" style={{ background: 'linear-gradient(135deg, #14b8a6, #10b981)', color: '#042f2e' }}>+ Paper</button>
                            )}
                          </div>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </Panel>

          {/* Tiny Fixed-Risk High-R:R Debit Butterflies (Max Risk <= ₹4.5k, R:R >= 3:1) */}
          <Panel
            title="Tiny Fixed-Risk High-R:R Butterflies (Risk ≤ ₹4.5k/lot · R:R ≥ 3:1)"
            right={<Pill tone="accent">Defined Tiny Loss · Big Tent</Pill>}
          >
            {fixedRiskSetups.length === 0 ? (
              <Empty>No R:R ≥ 3:1 debit butterflies within ₹4,500 max risk at live executable bid/ask right now.</Empty>
            ) : (
              <div className="space-y-3">
                <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-3.5">
                  {fixedRiskSetups.map((o) => {
                    const riskL = Math.round(Number(o.maxLossRs || 0) * lots);
                    const peakL = Math.round(Number(o.peakProfitRs || 0) * lots);
                    return (
                      <div key={o.id} onClick={() => setModalOpp(o)} className="rounded-2xl p-4 space-y-2.5 cursor-pointer stokr-card-lift" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderTop: '3px solid #a855f7' }}>
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0">
                            <div className="flex items-center gap-1.5 flex-wrap">
                              <span className="text-lg font-black t-text">{o.symbol}</span>
                              <span className="text-[9px] font-black px-2 py-0.5 rounded-full" style={{ background: 'rgba(168,85,247,0.18)', color: '#d8b4fe' }}>R:R {o.rrRatio}:1</span>
                            </div>
                            <div className="text-[11px] font-bold t-muted mt-0.5 truncate">{o.strategy}</div>
                            <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                          </div>
                          <div className="text-right shrink-0 num">
                            <div className="text-[9px] uppercase font-bold t-muted">Peak Tent</div>
                            <div className="text-lg font-black t-green">+{inr(peakL)}</div>
                            <div className="text-[10px] font-bold t-red">Max Loss −{inr(riskL)}</div>
                          </div>
                        </div>
                        <div className="flex items-center justify-between gap-2">
                          <OppBadges badges={o.badges} />
                          <ShapeSparkline shape="TENT" color="#a855f7" />
                        </div>
                        <div className="flex items-center justify-between gap-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }} onClick={(e) => e.stopPropagation()}>
                          <button type="button" onClick={() => setModalOpp(o)} className="font-bold cursor-pointer" style={{ color: 'var(--accent)' }}>View Payoff &amp; Taxes →</button>
                          <div className="flex gap-1.5">
                            <button type="button" onClick={() => handleCopy(o)} className="px-2.5 py-1 rounded-lg text-[10px] font-bold cursor-pointer" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>{copiedId === o.id ? '✓ Copied' : 'Copy'}</button>
                            {admin && (
                              <button type="button" onClick={() => openPaperMut.mutate({ id: o.id, l: lots })} className="px-2.5 py-1 rounded-lg text-[10px] font-extrabold cursor-pointer" style={{ background: 'linear-gradient(135deg, #a855f7, #6366f1)', color: '#fff' }}>+ Paper</button>
                            )}
                          </div>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </Panel>

          {/* Asymmetric Broken-Wing Put Butterflies */}
          <Panel
            title="Asymmetric Broken-Wing Put Butterflies (Fixed Credit + Extended Peak)"
            right={<Pill tone="accent">Zero Upside Risk · Capped Downside</Pill>}
          >
            {extendedSetups.length === 0 ? (
              <Empty>No net-credit Put BWB setups available at live executable bid/ask right now.</Empty>
            ) : (
              <div className="space-y-3">
                <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-3.5">
                  {extendedSetups.map((o) => {
                    const creditT = Math.round(calcNetTax(o));
                    const peakL = Math.round(Number(o.peakProfitRs || 0) * lots);
                    const downL = Math.round(Number(o.maxDownsideRs || 0) * lots);
                    const marginL = Math.round(Number(o.estMargin || 0) * lots);
                    return (
                      <div
                        key={o.id}
                        onClick={() => setModalOpp(o)}
                        className="rounded-2xl p-4 space-y-2.5 cursor-pointer stokr-card-lift"
                        style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)', borderTop: '3px solid #06b6d4' }}
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0">
                            <div className="flex items-center gap-1.5 flex-wrap">
                              <span className="text-lg font-black t-text">{o.symbol}</span>
                              <span className="text-[9px] font-black px-2 py-0.5 rounded-full" style={{ background: 'rgba(6,182,212,0.18)', color: '#67e8f9' }}>PUT BWB</span>
                              <span className="text-[9px] font-bold t-muted">{o.exchange}</span>
                            </div>
                            <div className="text-[11px] font-bold t-muted mt-0.5 truncate">{o.strategy}</div>
                            <div className="text-[10px] t-muted num">{o.expiries} · {o.days}d · qty {o.lotSize * lots}</div>
                          </div>
                          <div className="text-right shrink-0">
                            <div className="text-[9px] uppercase font-bold t-muted">Safe Credit ({taxPct}%)</div>
                            <div className={`text-lg font-black num ${pnlClass(creditT)}`}>{signed(creditT)}</div>
                            <div className="text-[10px] font-bold text-cyan-400 num">Peak +{inr(peakL)}</div>
                          </div>
                        </div>

                        <div className="flex items-center justify-between gap-2">
                          <OppBadges badges={o.badges} />
                          <ShapeSparkline shape="EXTENDED" color="#06b6d4" />
                        </div>

                        <div className="grid grid-cols-3 gap-2 text-[10px] num rounded-xl px-2.5 py-1.5" style={{ background: 'var(--panel)' }}>
                          <div><span className="t-muted block">Margin</span><b className="t-text">{inr(marginL)}</b></div>
                          <div className="text-center"><span className="t-muted block">Peak Tent</span><b className="t-green">+{inr(peakL)}</b></div>
                          <div className="text-right"><span className="t-muted block">Max Risk</span><b className={pnlClass(downL)}>{signed(downL)}</b></div>
                        </div>

                        <div className="flex items-center justify-between gap-2 pt-2 border-t text-[11px]" style={{ borderColor: 'var(--panel-border)' }} onClick={(e) => e.stopPropagation()}>
                          <button type="button" onClick={() => setModalOpp(o)} className="font-bold cursor-pointer" style={{ color: 'var(--accent)' }}>
                            View Payoff &amp; Taxes →
                          </button>
                          <div className="flex gap-1.5">
                            <button type="button" onClick={() => handleCopy(o)} className="px-2.5 py-1 rounded-lg text-[10px] font-bold cursor-pointer" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', color: 'var(--text)' }}>{copiedId === o.id ? '✓ Copied' : 'Copy'}</button>
                            {admin && (
                              <button type="button" onClick={() => openPaperMut.mutate({ id: o.id, l: lots })} className="px-2.5 py-1 rounded-lg text-[10px] font-extrabold cursor-pointer" style={{ background: 'linear-gradient(135deg, #06b6d4, #6366f1)', color: '#fff' }}>+ Paper</button>
                            )}
                          </div>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </Panel>

          <Panel
            title="Cash-Park Locks Yielding ≥ 8.0%/yr vs 7% FD"
            right={<Pill tone="green">{cashParks.length} active</Pill>}
          >
            {cashParks.length === 0 ? (
              <Empty>No locked zero-risk quotes currently yield ≥ 8.0%/yr annualized after Zerodha 2026 fees.</Empty>
            ) : (
              <div className="grid md:grid-cols-2 lg:grid-cols-3 gap-3">
                {cashParks.map((c) => (
                  <div key={c.id} className="rounded-2xl p-3.5 text-xs num space-y-1.5" style={{ background: 'var(--panel-2)', border: '1px solid rgba(16,185,129,0.4)' }}>
                    <div className="flex items-center justify-between">
                      <span className="font-black text-sm t-text">{c.symbol}</span>
                      <Pill tone="green">{num(c.annNetPct, 1)}%/yr</Pill>
                    </div>
                    <div className="text-[10px] t-muted">{c.strategy} · {c.expiries} ({c.days}d)</div>
                    <div className="flex justify-between pt-1 border-t" style={{ borderColor: 'var(--panel-border)' }}>
                      <span className="t-muted">Net ({lots}L)</span>
                      <span className="font-black t-green">{signed(Math.round(Number(c.netAfterCharges || 0) * lots))}</span>
                    </div>
                    <div className="flex justify-between text-[10px] t-muted">
                      <span>Margin: {inr(Math.round(Number(c.estMargin || 0) * lots))}</span>
                      <span>+{num(Number(c.annNetPct || 0) - 7, 1)}% over FD</span>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </Panel>

          {/* ₹10L Capital Allocator & Basis Regime Bias */}
          {(capPlan.buckets || []).length > 0 && (
            <Panel
              title="₹10L Capital Allocation & Live Basis Regime Bias"
              right={<Pill tone={capPlan.regime === 'CHEAP' ? 'amber' : capPlan.regime === 'RICH' ? 'green' : 'muted'}>{capPlan.regime} → {capPlan.favored}</Pill>}
            >
              <div className="grid sm:grid-cols-2 lg:grid-cols-5 gap-2.5 text-xs num">
                {(capPlan.buckets || []).map((b) => (
                  <div key={b.label} className="rounded-xl p-3 space-y-1" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                    <div className="text-[10px] font-bold t-muted">{b.label}</div>
                    <div className="text-base font-black t-text">{inr(b.amount)}</div>
                    <div className="text-[10px] font-bold text-emerald-400">{num(b.pct, 1)}%</div>
                    <div className="text-[10px] t-muted leading-snug">{b.note}</div>
                  </div>
                ))}
              </div>
              <div className="text-[11px] t-muted mt-2.5 num">
                Used margin: <b className="t-text">{inr(capPlan.usedMargin)}</b> · Free capital ready: <b className="t-green">{inr(capPlan.freeCapital)}</b>
              </div>
            </Panel>
          )}

          {idx.length > 0 && (
            <div className="grid md:grid-cols-2 gap-3.5">
              {idx.map((r) => {
                const rich = Number(r.vsFairPts) > 0;
                const pctBar = Math.max(4, Math.min(96, 50 + (Number(r.vsFairPts || 0) / 100) * 40));
                return (
                  <div key={r.index} className="rounded-2xl p-4 text-xs num space-y-2.5" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
                    <div className="flex items-center justify-between gap-3">
                      <div>
                        <div className="font-black text-sm t-text">{r.future} <span className="text-[11px] font-normal t-muted">({r.dte} DTE)</span></div>
                        <div className="text-[11px] t-muted mt-0.5">Spot ₹{num(r.spot, 2)} · Fut ₹{num(r.futPrice, 2)} · Fair ₹{num(r.fairPrice, 2)}</div>
                      </div>
                      <div className="text-right">
                        <div className={`font-black ${rich ? 't-green' : 't-amber'}`}>{rich ? `+${num(r.vsFairPts, 1)} pts rich` : `${num(r.vsFairPts, 1)} pts cheap`}</div>
                        <div className="text-[10px] t-muted">{num(r.estAnnNetPct, 2)}%/yr net vs 7% FD</div>
                      </div>
                    </div>
                    <div className="relative h-2 rounded-full" style={{ background: 'var(--panel-2)' }}>
                      <div className="absolute top-0 bottom-0 left-1/2 w-0.5 bg-white/60" title="Fair Value" />
                      <div className="absolute top-1/2 -translate-y-1/2 w-3 h-3 rounded-full" style={{ left: `calc(${pctBar}% - 6px)`, background: rich ? '#10b981' : '#f59e0b', boxShadow: '0 0 10px rgba(16,185,129,0.5)' }} />
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      <div className="text-[10px] t-muted text-center">
        Proven edge kept: <b>CONVERSION</b> ({signed(convStat?.seq_net || 0)} seq-fill sim) · Excluded automatically: dividend-risk stock calendars, BOX (−₹29.6k), and low-carry stock basis (&lt;5.2%/yr).
      </div>

      {modalOpp && (
        <BlueprintDrawer
          o={modalOpp}
          lots={lots}
          taxPct={taxPct}
          setTaxPct={setTaxPct}
          onCopy={modalOpp.payoff?.length ? handleCopy : null}
          copied={copiedId === modalOpp.id}
          onClose={() => setModalOpp(null)}
          modal
        />
      )}
    </div>
  );
}
