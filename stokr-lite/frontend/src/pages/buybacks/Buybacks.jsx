// Buyback tracker: tender offers for the small-shareholder arbitrage (hold up to 2 lakh on the record date, tender all, sell
// what is not accepted). Each offer at the live price: shares to buy, premium, expected and worst outcome after charges and
// short-term capital gains tax, a scenario grid, whether futures can hedge it, and paper positions. Paper only.
import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num } from '../../lib/format';

const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short', year: 'numeric' });
const SD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });
const short = (d) => (d ? SD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const dayName = (d) => (d ? WD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);
const tone = (v) => (v == null || Number(v) === 0 ? 'var(--muted)' : Number(v) > 0 ? 'var(--green)' : 'var(--red)');
const isAdmin = () => {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role === 'ADMIN';
  } catch {
    return false;
  }
};
const daysTo = (d) => (d ? Math.ceil((new Date(`${String(d).slice(0, 10)}T15:30:00+05:30`) - Date.now()) / 86400000) : null);

function Field({ label, children }) {
  return <label className="flex flex-col gap-1 text-[11px] t-muted font-bold">{label}{children}</label>;
}

function OfferForm({ onDone }) {
  const qc = useQueryClient();
  const [f, setF] = useState({ symbol: '', company: '', exchange: 'NSE', buybackPrice: '', recordDate: '', openDate: '', closeDate: '', payoutDate: '', offerSizeCr: '', offerShares: '', entitlementSmall: '', estAcceptanceSmall: '', sourceUrl: '', notes: '', status: 'ANNOUNCED', verified: false });
  const set = (k) => (e) => setF({ ...f, [k]: e.target.type === 'checkbox' ? e.target.checked : e.target.value });
  const m = useMutation({ mutationFn: (b) => client.post('/admin/buybacks', b), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); onDone(); } });
  const input = 'btn text-xs text-left font-normal';
  return (
    <Panel title="Add a tender-offer buyback" right={<Pill tone="accent">ADMIN</Pill>}>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        <Field label="NSE symbol"><input className={input} value={f.symbol} onChange={set('symbol')} placeholder="e.g. INFY" /></Field>
        <Field label="Company"><input className={input} value={f.company} onChange={set('company')} /></Field>
        <Field label="Buyback price ₹"><input className={input} type="number" value={f.buybackPrice} onChange={set('buybackPrice')} /></Field>
        <Field label="Size ₹ crore"><input className={input} type="number" value={f.offerSizeCr} onChange={set('offerSizeCr')} /></Field>
        <Field label="Record date"><input className={input} type="date" value={f.recordDate} onChange={set('recordDate')} /></Field>
        <Field label="Tender opens"><input className={input} type="date" value={f.openDate} onChange={set('openDate')} /></Field>
        <Field label="Tender closes"><input className={input} type="date" value={f.closeDate} onChange={set('closeDate')} /></Field>
        <Field label="Payout (if known)"><input className={input} type="date" value={f.payoutDate} onChange={set('payoutDate')} /></Field>
        <Field label="Small-holder entitlement (0–1)"><input className={input} type="number" step="0.01" value={f.entitlementSmall} onChange={set('entitlementSmall')} placeholder="from letter of offer" /></Field>
        <Field label="Your acceptance estimate (0–1)"><input className={input} type="number" step="0.01" value={f.estAcceptanceSmall} onChange={set('estAcceptanceSmall')} /></Field>
        <Field label="Source link"><input className={input} value={f.sourceUrl} onChange={set('sourceUrl')} /></Field>
        <Field label="Verified on NSE/BSE"><input type="checkbox" checked={f.verified} onChange={set('verified')} /></Field>
      </div>
      <div className="flex gap-2 mt-3">
        <button type="button" className="btn btn-primary text-xs" disabled={m.isPending || !f.symbol || !f.company || !f.buybackPrice} onClick={() => m.mutate(f)}>{m.isPending ? 'Saving…' : 'Save offer'}</button>
        <button type="button" className="btn text-xs" onClick={onDone}>Cancel</button>
        {m.isError && <span className="text-xs t-red">{String(m.error?.response?.data?.message || m.error?.message)}</span>}
      </div>
    </Panel>
  );
}

function Offer({ o, admin }) {
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const c = o.calc;
  const d = daysTo(o.record_date);
  const take = useMutation({ mutationFn: () => client.post(`/admin/buybacks/${o.id}/paper`), onSuccess: () => qc.invalidateQueries({ queryKey: ['buybacks'] }) });
  const enterable = c?.enterable;
  return (
    <section className="rounded-3xl overflow-hidden" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: '0 10px 30px -18px rgba(15,23,42,0.35)' }}>
      <div className="p-5 text-white relative" style={{ background: enterable ? 'linear-gradient(135deg, #0f766e, #0ea5e9)' : 'linear-gradient(135deg, #334155, #1e293b)' }}>
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xl font-black">{o.company}</span>
          <span className="text-xs px-2 py-0.5 rounded-md" style={{ background: 'rgba(255,255,255,0.18)' }}>{o.exchange}:{o.symbol}</span>
          <span className="text-xs px-2 py-0.5 rounded-md" style={{ background: o.verified ? 'rgba(16,185,129,0.35)' : 'rgba(245,158,11,0.35)' }}>{o.verified ? 'verified' : 'verify on NSE/BSE'}</span>
          <span className="ml-auto text-xs px-2 py-0.5 rounded-md" style={{ background: 'rgba(255,255,255,0.18)' }}>{enterable ? `buy by ${short(c.buyBy)}` : d != null && d < 0 ? 'record date passed' : o.status}</span>
        </div>
        <div className="grid grid-cols-2 md:grid-cols-5 gap-3 mt-4">
          {[['Buyback price', `₹${num(o.buyback_price, 2)}`], ['Market price', c ? `₹${num(c.price, 2)}` : '—'], ['Premium', c ? `${num(c.premiumPct, 1)}%` : '—'],
            ['Record date', `${short(o.record_date)}${d != null && d >= 0 ? ` · in ${d}d` : ''}`], ['Tender', o.open_date ? `${short(o.open_date)} → ${short(o.close_date)}` : '—']].map(([k, v]) => (
            <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'rgba(255,255,255,0.10)' }}>
              <div className="text-[10px] uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.7)' }}>{k}</div>
              <div className="font-extrabold num">{v}</div>
            </div>
          ))}
        </div>
      </div>
      <div className="p-5">
        {!c ? <Empty>No live price for {o.exchange}:{o.symbol} (Zerodha not connected or symbol not found).</Empty> : (
          <>
            <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
              {[['Buy', `${c.shares} shares`, inr(c.investment), null], ['Expected (after tax)', signed(c.expected.net), `${num(c.expected.returnPct, 2)}% · ${num(c.baseAcceptance * 100, 0)}% accepted, rest 5% lower`, c.expected.net],
                ['Worst case', signed(c.worst.net), `${num(c.worst.acceptance * 100, 0)}% accepted, rest 10% lower`, c.worst.net],
                ['Annualised', c.expectedAnnualPct != null ? `${num(c.expectedAnnualPct, 1)}%` : '—', c.daysTiedUp ? `money tied up ~${c.daysTiedUp} days` : 'dates missing', c.expectedAnnualPct]].map(([k, v, sub, n]) => (
                <div key={k} className="rounded-2xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                  <div className="text-[10px] font-extrabold uppercase tracking-wider t-muted">{k}</div>
                  <div className="text-xl font-black num mt-0.5" style={{ color: n == null ? 'var(--text)' : tone(n) }}>{v}</div>
                  <div className="text-[11px] t-muted">{sub}</div>
                </div>
              ))}
            </div>
            <div className="flex flex-wrap items-center gap-2 mt-3 text-xs">
              <Pill tone={o.hedge?.possible ? 'green' : 'muted'}>{o.hedge?.possible ? `hedge: sell ${o.hedge.future}` : 'no futures hedge'}</Pill>
              <span className="t-muted">{o.hedge?.why}</span>
              <button type="button" className="ml-auto text-xs font-bold" style={{ color: 'var(--accent)' }} onClick={() => setOpen((v) => !v)}>{open ? 'Hide scenarios' : 'All scenarios'}</button>
            </div>
            {open && (
              <div className="overflow-x-auto mt-3">
                <table className="table-crystal text-xs">
                  <thead><tr><th>Scenario</th><th className="text-right">Accepted</th><th className="text-right">Gross</th><th className="text-right">Charges</th><th className="text-right">Tax</th><th className="text-right">Net</th><th className="text-right">Return</th></tr></thead>
                  <tbody>{c.scenarios.map((s) => (
                    <tr key={s.label}>
                      <td className="t-text">{s.label}</td><td className="text-right">{s.accepted}</td>
                      <td className="text-right font-mono">{signed(s.gross)}</td><td className="text-right font-mono t-muted">{inr(s.charges)}</td>
                      <td className="text-right font-mono t-muted">{inr(s.tax)}</td>
                      <td className="text-right font-mono font-bold" style={{ color: tone(s.net) }}>{signed(s.net)}</td>
                      <td className="text-right font-mono" style={{ color: tone(s.returnPct) }}>{num(s.returnPct, 2)}%</td>
                    </tr>
                  ))}</tbody>
                </table>
              </div>
            )}
          </>
        )}
        {(o.paper || []).length > 0 && (
          <div className="mt-4">
            <div className="text-[11px] font-extrabold uppercase tracking-wider t-muted mb-1">Paper positions</div>
            {(o.paper || []).map((p) => (
              <div key={p.id} className="flex flex-wrap gap-3 text-xs py-1">
                <span>{dayName(p.buy_date)}</span><span>{p.shares} @ ₹{num(p.buy_price, 2)}</span>
                <span className="t-muted">{p.status}</span>
                {p.net != null && <b style={{ color: tone(p.net) }}>{signed(p.net)}</b>}
              </div>
            ))}
          </div>
        )}
        <div className="flex flex-wrap items-center gap-3 mt-4 text-[11px] t-muted">
          {o.source_url && <a className="font-bold" style={{ color: 'var(--accent)' }} href={o.source_url} target="_blank" rel="noreferrer">source ↗</a>}
          {o.notes && <span>{o.notes}</span>}
          {admin && enterable && <button type="button" className="btn btn-primary text-xs ml-auto" disabled={take.isPending} onClick={() => take.mutate()}>Take on paper</button>}
        </div>
      </div>
    </section>
  );
}

export default function Buybacks() {
  const admin = isAdmin();
  const [adding, setAdding] = useState(false);
  const q = useQuery({ queryKey: ['buybacks'], queryFn: () => client.get('/buybacks').then((r) => r.data), refetchInterval: 30000 });
  const d = q.data || {};
  const offers = d.offers || [];
  const live = offers.filter((o) => o.calc?.enterable);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-extrabold t-text">Buybacks</h1>
          <div className="text-sm t-muted">Tender-offer buybacks for small shareholders (holding up to ₹2 lakh). Paper only.</div>
        </div>
        {admin && <button type="button" className="btn btn-primary text-xs" onClick={() => setAdding((v) => !v)}>{adding ? 'Close' : '+ Add buyback'}</button>}
      </div>

      <section className="rounded-3xl p-5 md:p-6 text-white relative overflow-hidden" style={{ background: 'radial-gradient(700px 240px at 0% 0%, #0ea5e955, transparent 60%), radial-gradient(600px 220px at 100% 100%, #10b98140, transparent 60%), linear-gradient(135deg, #0b1020, #12203a)' }}>
        <div className="grid md:grid-cols-4 gap-4">
          {[['1 · Buy', 'Just under ₹2 lakh worth, at least one trading day before the record date (T+1 settlement).'],
            ['2 · Tender', 'Tender all your shares in the window. Small shareholders get a reserved 15% of the buyback.'],
            ['3 · Result', 'A share of your holding is bought back at the buyback price, usually more than the entitlement because many holders do not tender.'],
            ['4 · Exit', 'Sell the shares not accepted. The risk: the price can fall once the buyback is over.']].map(([k, v]) => (
            <div key={k}><div className="text-sm font-black">{k}</div><div className="text-xs mt-1" style={{ color: 'rgba(255,255,255,0.72)' }}>{v}</div></div>
          ))}
        </div>
        <div className="text-[11px] mt-4" style={{ color: 'rgba(255,255,255,0.6)' }}>{d.rules?.tax} Charges: {d.rules?.charges}.</div>
      </section>

      {adding && <OfferForm onDone={() => setAdding(false)} />}

      <div className="flex flex-wrap gap-2 text-xs">
        <Pill tone={live.length ? 'green' : 'muted'}>{live.length} open to enter</Pill>
        <Pill tone="muted">{offers.length} tracked</Pill>
        {d.quoteError && <Pill tone="amber">live prices unavailable: {String(d.quoteError).slice(0, 60)}</Pill>}
      </div>

      {q.isLoading ? <Panel><Empty>Loading…</Empty></Panel> : !offers.length ? <Panel><Empty>No buybacks tracked yet.{admin ? ' Add one from its letter of offer.' : ''}</Empty></Panel> : (
        <div className="grid xl:grid-cols-2 gap-4">
          {offers.map((o) => <Offer key={o.id} o={o} admin={admin} />)}
        </div>
      )}
    </div>
  );
}
