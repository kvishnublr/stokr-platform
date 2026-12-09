// Expiry-day settlement window (15:00-15:30): options bought or sold because settlement is the average of the last
// 30 minutes, not the 15:30 print. Each expiry scored at the official NSE settlement, distinct trades only, with what the
// capital could actually have taken. Paper only.
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

const DAY = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short' });
const dayOf = (d) => DAY.format(new Date(`${d}T12:00:00+05:30`));

function Stat({ k, v, sub, tone }) {
  return (
    <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}>
      <div className="text-[10px] uppercase font-bold tracking-wider t-muted">{k}</div>
      <div className={`text-lg font-extrabold num ${tone || 't-text'}`}>{v}</div>
      {sub && <div className="text-[11px] t-muted">{sub}</div>}
    </div>
  );
}

function Day({ d, capital, margin }) {
  const plans = d.plans || [];
  const [plan, setPlan] = useState('mid1510buy');
  const rb = d[plan] || plans[0] || {};
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <div className="font-bold t-text">{dayOf(d.day)} expiry</div>
        <Pill tone={d.source?.startsWith('NSE') ? 'green' : 'amber'}>settlement {num(d.settlement, 2)} · {d.source?.startsWith('NSE') ? 'official NSE' : 'estimate'}</Pill>
        {d.betHigherShare != null && <Pill tone="muted">{Math.round(d.betHigherShare)}% bet settlement higher</Pill>}
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-2">
        <Stat k={`With ${inr(capital)} · ${rb.label || ''}`} v={<span className={pnlClass(rb.net)}>{inr(rb.net)}</span>} sub={`${rb.taken ?? 0} trades · ${rb.lots ?? 0} lots · worst ${inr(rb.worst)}`} />
        <Stat k="All distinct trades, full size" v={<span className={pnlClass(d.netAllLots)}>{inr(d.netAllLots)}</span>} sub={`${d.wins} of ${d.distinct} profitable · needs far more capital`} />
        <Stat k="If settlement 2 pts lower" v={inr(d.ifSettlement2ptsLower)} tone={pnlClass(d.ifSettlement2ptsLower)} sub="all distinct trades" />
        <Stat k="If settlement 2 pts higher" v={inr(d.ifSettlement2ptsHigher)} tone={pnlClass(d.ifSettlement2ptsHigher)} sub="all distinct trades" />
      </div>
      <div className="grid gap-3 lg:grid-cols-2">
        <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}>
          <div className="label mb-2">By entry time · later = more of the average already fixed</div>
          <table className="table-crystal text-xs">
            <thead><tr><th>Entry</th><th className="text-right">Trades</th><th className="text-right">Profitable</th><th className="text-right">Net</th><th className="text-right">Worst</th></tr></thead>
            <tbody>{(d.byEntryTime || []).map((b) => (
              <tr key={b.window}><td className="font-mono">{b.window}</td><td className="text-right">{b.trades}</td><td className="text-right">{b.wins}</td>
                <td className={`text-right font-mono ${pnlClass(b.net)}`}>{inr(b.net)}</td><td className={`text-right font-mono ${pnlClass(b.worst)}`}>{inr(b.worst)}</td></tr>
            ))}</tbody>
          </table>
        </div>
        <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)' }}>
          <div className="flex items-center justify-between mb-2">
            <div className="label">What {inr(capital)} could take</div>
          </div>
          <table className="table-crystal text-xs mb-3">
            <thead><tr><th>Plan</th><th className="text-right">Trades</th><th className="text-right">Profitable</th><th className="text-right">Capital used</th><th className="text-right">Net</th><th className="text-right">Worst</th><th className="text-right" title="Book gain or loss per point of settlement, judged at entry">₹/pt</th><th className="text-right">Settle −10</th><th className="text-right">Settle +10</th></tr></thead>
            <tbody>{plans.map((p) => (
              <tr key={p.key} onClick={() => setPlan(p.key)} className="cursor-pointer" style={plan === p.key ? { background: 'var(--accent-soft)' } : undefined}>
                <td className="t-text">{p.label}</td><td className="text-right">{p.taken}</td><td className="text-right">{p.wins}</td>
                <td className="text-right font-mono t-muted">{inr(p.capitalUsed)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(p.net)}`}>{inr(p.net)}</td><td className={`text-right font-mono ${pnlClass(p.worst)}`}>{inr(p.worst)}</td>
                <td className="text-right font-mono t-muted">{p.exposurePerPointAtEntry == null ? '—' : inr(p.exposurePerPointAtEntry)}</td>
                <td className={`text-right font-mono ${pnlClass(p.ifSettlementMoved?.['-10'])}`}>{inr(p.ifSettlementMoved?.['-10'])}</td>
                <td className={`text-right font-mono ${pnlClass(p.ifSettlementMoved?.['+10'])}`}>{inr(p.ifSettlementMoved?.['+10'])}</td>
              </tr>
            ))}</tbody>
          </table>
          <div className="text-[11px] t-muted mb-3">Settle ±10: the same trades if the settlement had come out 10 points lower or higher. Balanced plans cap how far the book leans one way, using only what was known at each entry.</div>
          <div className="label mb-1">Trades in “{rb.label}” (click a plan above)</div>
          {!rb.trades?.length ? <div className="text-xs t-muted">Nothing taken.</div> : (
            <div className="overflow-x-auto">
              <table className="table-crystal text-xs whitespace-nowrap">
                <thead><tr><th>Time</th><th>Trade</th><th className="text-right">Price</th><th className="text-right">Lots</th><th className="text-right">Capital / lot</th><th className="text-right">At settlement</th></tr></thead>
                <tbody>{rb.trades.map((t, i) => (
                  <tr key={i}><td className="font-mono">{String(t.at).slice(0, 8)}</td><td className="t-text">{t.trade}{t.note === 'cut to capital' && <span className="t-amber"> · cut</span>}</td>
                    <td className="text-right font-mono">{num(t.price, 2)}</td><td className="text-right">{t.lots}</td>
                    <td className="text-right font-mono t-muted">{inr(t.capitalPerLot)}</td><td className={`text-right font-mono font-bold ${pnlClass(t.net)}`}>{inr(t.net)}</td></tr>
                ))}</tbody>
              </table>
            </div>
          )}
          <div className="text-[10px] t-muted mt-2">A bought option ties up its premium; a sold one about {num(margin * 100, 0)}% of index value as margin (estimate incl. the 2% expiry-day extra). Everything settles at 15:30, so the capital is free again next expiry.</div>
        </div>
      </div>
    </div>
  );
}

/** Band locks taken on paper: bought call + bought put of the expiring series, scored at the official settlement. */
function BandLocks({ rows }) {
  return (
    <div className="mb-6 rounded-xl p-3" style={{ background: 'var(--panel-2)' }}>
      <div className="label mb-1">Band locks · near risk-free</div>
      <div className="text-[11px] t-muted mb-2">Buy a call well below the index and a put well above it on the expiry day: together they pay exactly the strike gap at settlement wherever NIFTY settles inside the band. Bought for less than the gap after charges and exercise STT, the difference is locked. Started 9 Dec — first results on the next expiry.</div>
      {!rows.length ? <div className="text-xs t-muted">None yet.</div> : (
        <div className="overflow-x-auto">
          <table className="table-crystal text-xs whitespace-nowrap">
            <thead><tr><th>Expiry</th><th>Time</th><th>Band</th><th className="text-right">Call @</th><th className="text-right">Put @</th><th className="text-right">Lots</th><th className="text-right">Premium</th><th className="text-right">Locked at fill</th><th className="text-right">Leg by leg</th><th className="text-right">At settlement</th></tr></thead>
            <tbody>{rows.map((r, i) => (
              <tr key={i}><td>{dayOf(r.day)}</td><td className="font-mono">{String(r.at).slice(0, 8)}</td><td className="t-text">{r.band}</td>
                <td className="text-right font-mono">{num(r.callPrice, 2)}</td><td className="text-right font-mono">{num(r.putPrice, 2)}</td><td className="text-right">{r.lots}</td>
                <td className="text-right font-mono t-muted">{inr(r.premiumPaid)}</td><td className={`text-right font-mono ${pnlClass(r.lockedAtFill)}`}>{inr(r.lockedAtFill)}</td>
                <td className={`text-right font-mono ${pnlClass(r.legByLeg)}`}>{r.legByLeg == null ? '—' : inr(r.legByLeg)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(r.actual)}`}>{r.actual == null ? '—' : inr(r.actual)}</td></tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </div>
  );
}

export default function ExpiryPanel() {
  const q = useQuery({ queryKey: ['mispricing-expiry-study'], queryFn: () => client.get('/mispricing/expiry-study', { params: { days: 60 } }).then((r) => r.data), refetchInterval: 60000 });
  const sw = q.data?.settlementWindow;
  const days = [...(sw?.days || [])].reverse();
  return (
    <Panel title="Expiry-day settlement window — intraday, single option, no exit order" right={<Pill tone="accent">PAPER</Pill>}>
      <div className="text-xs t-muted mb-4">
        On expiry day NIFTY settles at the <b className="t-text">average of 15:00–15:30</b>, not the 15:30 price. As the window fills, the settlement becomes
        largely known while options still trade on the live index; the monitor buys the cheap ones and sells the rich ones, one option per trade, and they settle in
        cash at 15:30. Scored at the official NSE settlement after all charges and exercise STT. <b className="t-text">Not risk-free</b>: the remaining part of the
        average can still move — later entries carry less of that risk. Repeat sightings of the same option are counted once.
      </div>
      <BandLocks rows={q.data?.bandLocks || []} />
      {!days.length ? <Empty>No expiry-day settlement trades yet.</Empty> : (
        <div className="space-y-6">{days.map((d) => <Day key={d.day} d={d} capital={sw.capital} margin={sw.shortMarginPct} />)}</div>
      )}
    </Panel>
  );
}
