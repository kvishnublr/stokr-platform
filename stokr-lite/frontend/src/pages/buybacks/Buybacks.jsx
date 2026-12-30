// Buyback tracker: tender offers for the small-shareholder arbitrage (hold up to 2 lakh on the record date, tender all, sell
// what is not accepted). Each offer shows where it stands (buy day ahead, missed, holding, settled); the plan at the live
// price only while it can still be entered; paper positions (bought automatically on the buy day); and, for offers already
// past, a replay on real daily prices. Paper only.
import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ResponsiveContainer, LineChart, Line, XAxis, YAxis, Tooltip, ReferenceLine, CartesianGrid } from 'recharts';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num } from '../../lib/format';
import { PHASE, PositionCard, Timeline, daysTo, pctOf, short, signed, tone } from './shared';
import History from './History';

const isAdmin = () => {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role === 'ADMIN';
  } catch {
    return false;
  }
};
const errText = (e) => String(e?.response?.data?.message || e?.response?.data?.error || e?.message || e);

function Field({ label, children, wide }) {
  return <label className={`flex flex-col gap-1 text-[11px] t-muted font-bold ${wide ? 'col-span-2' : ''}`}>{label}{children}</label>;
}

const EMPTY = { symbol: '', company: '', exchange: 'NSE', buybackPrice: '', recordDate: '', openDate: '', closeDate: '', payoutDate: '', offerSizeCr: '', offerShares: '', entitlementSmall: '', estAcceptanceSmall: '', actualAcceptance: '', sourceUrl: '', notes: '', status: 'ANNOUNCED', verified: false };
const d10 = (v) => (v ? String(v).slice(0, 10) : '');
const fromOffer = (o) => ({
  id: o.id, symbol: o.symbol, company: o.company, exchange: o.exchange, buybackPrice: o.buyback_price ?? '', recordDate: d10(o.record_date), openDate: d10(o.open_date),
  closeDate: d10(o.close_date), payoutDate: d10(o.payout_date), offerSizeCr: o.offer_size_cr ?? '', offerShares: o.offer_shares ?? '',
  entitlementSmall: o.entitlement_small ?? '', estAcceptanceSmall: o.est_acceptance_small ?? '', actualAcceptance: o.actual_acceptance ?? '',
  sourceUrl: o.source_url ?? '', notes: o.notes ?? '', status: o.status || 'ANNOUNCED', verified: Boolean(o.verified),
});

function OfferForm({ initial, onDone }) {
  const qc = useQueryClient();
  const [f, setF] = useState(initial || EMPTY);
  const set = (k) => (e) => setF({ ...f, [k]: e.target.type === 'checkbox' ? e.target.checked : e.target.value });
  const m = useMutation({ mutationFn: (b) => client.post('/admin/buybacks', b), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); qc.invalidateQueries({ queryKey: ['buyback-paper'] }); onDone(); } });
  const input = 'btn text-xs text-left font-normal';
  return (
    <Panel title={f.id ? `Edit ${f.company}` : 'Add a tender-offer buyback'} right={<Pill tone="accent">ADMIN</Pill>}>
      <div className="text-xs t-muted mb-3">Take the numbers from the letter of offer (NSE/BSE announcement). Ratios can be typed as 0.42 or 42.</div>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        <Field label="NSE symbol *"><input className={input} value={f.symbol} onChange={set('symbol')} placeholder="e.g. INFY" /></Field>
        <Field label="Company *"><input className={input} value={f.company} onChange={set('company')} /></Field>
        <Field label="Buyback price ₹ *"><input className={input} type="number" value={f.buybackPrice} onChange={set('buybackPrice')} /></Field>
        <Field label="Size ₹ crore"><input className={input} type="number" value={f.offerSizeCr} onChange={set('offerSizeCr')} /></Field>
        <Field label="Record date *"><input className={input} type="date" value={f.recordDate} onChange={set('recordDate')} /></Field>
        <Field label="Tender opens"><input className={input} type="date" value={f.openDate} onChange={set('openDate')} /></Field>
        <Field label="Tender closes"><input className={input} type="date" value={f.closeDate} onChange={set('closeDate')} /></Field>
        <Field label="Payout / shares back"><input className={input} type="date" value={f.payoutDate} onChange={set('payoutDate')} /></Field>
        <Field label="Small-holder entitlement"><input className={input} type="number" step="0.01" value={f.entitlementSmall} onChange={set('entitlementSmall')} placeholder="letter of offer" /></Field>
        <Field label="Your acceptance estimate"><input className={input} type="number" step="0.01" value={f.estAcceptanceSmall} onChange={set('estAcceptanceSmall')} placeholder="≥ entitlement" /></Field>
        <Field label="Actual acceptance (result)"><input className={input} type="number" step="0.01" value={f.actualAcceptance} onChange={set('actualAcceptance')} placeholder="once published" /></Field>
        <Field label="Verified on NSE/BSE"><span className="flex items-center gap-2 h-8"><input type="checkbox" checked={f.verified} onChange={set('verified')} /> <span className="font-normal">checked against the exchange filing</span></span></Field>
        <Field label="Source link" wide><input className={input} value={f.sourceUrl} onChange={set('sourceUrl')} /></Field>
        <Field label="Notes" wide><input className={input} value={f.notes} onChange={set('notes')} /></Field>
      </div>
      <div className="flex gap-2 mt-3 items-center">
        <button type="button" className="btn btn-primary text-xs" disabled={m.isPending || !f.symbol || !f.company || !f.buybackPrice || !f.recordDate} onClick={() => m.mutate(f)}>{m.isPending ? 'Saving…' : 'Save offer'}</button>
        <button type="button" className="btn text-xs" onClick={onDone}>Cancel</button>
        {m.isError && <span className="text-xs t-red">{errText(m.error)}</span>}
      </div>
    </Panel>
  );
}

function ResultForm({ o, onDone }) {
  const qc = useQueryClient();
  const [v, setV] = useState(o.actual_acceptance ?? '');
  const m = useMutation({ mutationFn: () => client.post(`/admin/buybacks/${o.id}/result`, { acceptance: v }), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); qc.invalidateQueries({ queryKey: ['buyback-paper'] }); onDone(); } });
  return (
    <div className="flex flex-wrap items-center gap-2 mt-3 rounded-xl p-3" style={{ background: 'var(--amber-soft)' }}>
      <span className="text-xs font-bold t-text">Small-shareholder acceptance ratio from the result announcement:</span>
      <input className="btn text-xs w-28 font-normal" type="number" step="0.01" value={v} onChange={(e) => setV(e.target.value)} placeholder="e.g. 0.42 or 42" />
      <button type="button" className="btn btn-primary text-xs" disabled={!v || m.isPending} onClick={() => m.mutate()}>{m.isPending ? 'Saving…' : 'Save result'}</button>
      <button type="button" className="btn text-xs" onClick={onDone}>Cancel</button>
      {m.isError && <span className="text-xs t-red">{errText(m.error)}</span>}
    </div>
  );
}

function Plan({ c }) {
  const [open, setOpen] = useState(false);
  const tiles = [
    ['Buy', `${c.shares} shares`, `${inr(c.investment)} at ₹${num(c.price, 2)} (ask)`, null],
    ['Expected', signed(c.expected.net), `${pctOf(c.baseAcceptance)} accepted${c.acceptanceAssumed ? ' (assumed)' : ''}, rest 10% lower`, c.expected.net],
    ['Worst case', signed(c.worst.net), `${pctOf(c.floorAcceptance)} accepted${c.floorAssumed ? ' (assumed)' : ''}, rest 20% lower`, c.worst.net],
    ['Cushion', c.breakEvenDropPct != null ? `${num(c.breakEvenDropPct, 1)}%` : '—', 'fall in the rest the expected case can absorb', null],
  ];
  return (
    <>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        {tiles.map(([k, v, sub, n]) => (
          <div key={k} className="rounded-2xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            <div className="text-[10px] font-extrabold uppercase tracking-wider t-muted">{k}</div>
            <div className="text-xl font-black num mt-0.5" style={{ color: n == null ? 'var(--text)' : tone(n) }}>{v}</div>
            <div className="text-[11px] t-muted">{sub}</div>
          </div>
        ))}
      </div>
      <div className="flex flex-wrap items-center gap-2 mt-2 text-[11px] t-muted">
        <span>{c.daysTiedUp ? `~${c.daysTiedUp} days of money tied up (buy ${short(c.buyBy)} → sell ${short(c.sellDay)})` : 'tender dates missing'}</span>
        <button type="button" className="ml-auto font-bold" style={{ color: 'var(--accent)' }} onClick={() => setOpen((v) => !v)}>{open ? 'Hide scenarios' : 'All scenarios'}</button>
      </div>
      {open && (
        <div className="overflow-x-auto mt-2">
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
  );
}

/** What buying at the close before the record date really made, on Kite's daily prices. */
function Replay({ o }) {
  const q = useQuery({ queryKey: ['buyback-check', o.id], queryFn: () => client.get(`/buybacks/${o.id}/check`).then((r) => r.data), staleTime: 600000 });
  const c = q.data;
  if (q.isLoading) return <div className="h-24 rounded-xl mp-shimmer mt-3" />;
  if (!c || c.error) return <div className="text-xs t-muted mt-3">Replay on real prices unavailable: {c?.error || errText(q.error)}</div>;
  const r = c.result || {};
  const rows = (c.path || []).map((p) => ({ d: short(p.d), raw: p.d, close: p.close }));
  return (
    <div className="mt-4 rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="flex flex-wrap items-center gap-2">
        <span className="text-[10px] font-extrabold uppercase tracking-wider t-muted">Replay on real prices</span>
        <span className="text-[10px] font-bold px-2 py-0.5 rounded-full" style={{ background: c.final ? 'var(--green-soft)' : 'var(--amber-soft)', color: c.final ? 'var(--green)' : 'var(--amber)' }}>{c.final ? 'final' : 'provisional'}</span>
        <span className="ml-auto text-2xl font-black num" style={{ color: tone(r.net) }}>{signed(r.net)}</span>
      </div>
      <div className="text-xs t-muted mt-1">
        Bought {c.shares} at the {short(c.buyDay)} close <b className="t-text">₹{num(c.entry, 2)}</b> (premium then {num(c.premiumAtEntryPct, 1)}%),{' '}
        {pctOf(c.acceptance)} accepted <span className="t-text">({c.acceptanceSource})</span>, rest sold at the {short(c.exitDay)} close <b className="t-text">₹{num(c.exit, 2)}</b>
        {' '}({num((r.dropPct || 0) * 100, 1)}% below entry). Gross {signed(r.gross)}, charges {inr(r.charges)}, tax {inr(r.tax)}.
      </div>
      {rows.length > 1 && (
        <div style={{ height: 160 }} className="mt-2">
          <ResponsiveContainer>
            <LineChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -10 }}>
              <CartesianGrid stroke="var(--panel-border)" vertical={false} />
              <XAxis dataKey="d" stroke="var(--muted)" fontSize={10} minTickGap={24} />
              <YAxis stroke="var(--muted)" fontSize={10} domain={['auto', 'auto']} />
              <Tooltip contentStyle={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', borderRadius: 10, fontSize: 12 }} formatter={(v) => [`₹${num(v, 2)}`, 'close']} />
              <ReferenceLine y={Number(o.buyback_price)} stroke="var(--green)" strokeDasharray="5 4" label={{ value: `buyback ₹${num(o.buyback_price, 0)}`, fill: 'var(--green)', fontSize: 10, position: 'insideTopRight' }} />
              <ReferenceLine x={short(c.buyDay)} stroke="#0ea5e9" label={{ value: 'buy', fill: '#0ea5e9', fontSize: 10, position: 'top' }} />
              {c.exitDay && <ReferenceLine x={short(c.exitDay)} stroke="#f59e0b" label={{ value: 'sell', fill: '#f59e0b', fontSize: 10, position: 'top' }} />}
              <Line type="monotone" dataKey="close" stroke="var(--accent)" strokeWidth={2} dot={false} />
            </LineChart>
          </ResponsiveContainer>
        </div>
      )}
      {!c.final && <div className="text-[11px] t-muted mt-1">{c.acceptanceSource !== 'actual' ? 'Enter the actual acceptance ratio when the result is out to make this final. ' : ''}{c.sellDay && c.exitDay < c.sellDay ? `The rest can be sold from ${short(c.sellDay)}; latest close used until then.` : ''}</div>}
    </div>
  );
}

function Offer({ o, admin, onEdit }) {
  const qc = useQueryClient();
  const [result, setResult] = useState(false);
  const ph = PHASE[o.phase] || PHASE.DATES_MISSING;
  const c = o.calc;
  const ltp = o.ltp;
  const bb = Number(o.buyback_price || 0);
  const premium = bb > 0 && ltp ? ((bb - ltp) / ltp) * 100 : null;
  const d = daysTo(o.buyBy);
  const take = useMutation({ mutationFn: () => client.post(`/admin/buybacks/${o.id}/paper`), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); qc.invalidateQueries({ queryKey: ['buyback-paper'] }); } });
  const past = ['MISSED', 'SKIPPED', 'HOLDING', 'SELL_DUE', 'SETTLED'].includes(o.phase);
  const paper = (o.paper || []).filter((p) => p.status !== 'SKIPPED' || o.phase === 'SKIPPED');
  return (
    <section className="rounded-3xl overflow-hidden mp-up" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: '0 10px 30px -18px rgba(15,23,42,0.35)' }}>
      <div className="p-5 relative" style={{ color: "#fff", background: `linear-gradient(135deg, color-mix(in srgb, ${ph.color} 70%, #0b1020), #0b1020)` }}>
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xl font-black">{o.company}</span>
          <span className="text-xs px-2 py-0.5 rounded-md" style={{ background: 'rgba(255,255,255,0.18)' }}>{o.exchange}:{o.symbol}</span>
          <span className="text-xs px-2 py-0.5 rounded-md" style={{ background: o.verified ? 'rgba(16,185,129,0.35)' : 'rgba(245,158,11,0.35)' }}>{o.verified ? 'verified' : 'verify on NSE/BSE'}</span>
          <span className="ml-auto text-xs font-extrabold px-2.5 py-1 rounded-full" style={{ background: ph.color, color: '#fff' }}>
            {bb <= 0 ? 'NEEDS PRICE' : `${ph.label}${o.phase === 'BEFORE' && d != null ? ` · in ${d}d` : ''}`}
          </span>
        </div>
        <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mt-4">
          {[['Buyback price', bb > 0 ? `₹${num(bb, 2)}` : 'Verify PDF'], ['Market now', ltp ? `₹${num(ltp, 2)}` : '—'], ['Gap now', premium != null ? `${num(premium, 1)}%` : '—'],
            ['Entitlement', o.entitlement_small != null ? pctOf(o.entitlement_small) : 'not entered']].map(([k, v]) => (
            <div key={k} className="rounded-xl px-3 py-2" style={{ background: 'rgba(255,255,255,0.10)' }}>
              <div className="text-[10px] uppercase tracking-wider" style={{ color: 'rgba(255,255,255,0.7)' }}>{k}</div>
              <div className="font-extrabold num">{v}</div>
            </div>
          ))}
        </div>
        <Timeline o={o} dark />
      </div>
      <div className="p-5">
        <div className="flex items-start gap-2 text-xs mb-3" style={{ color: ph.color }}>
          <span className="w-2 h-2 rounded-full mt-1 shrink-0" style={{ background: ph.color }} /><span className="font-bold">{ph.hint}</span>
        </div>
        {c && <Plan c={c} />}
        {!c && bb <= 0 && <Empty>Buyback price not entered yet — click “source ↗” (NSE PDF) to verify, then click Edit to enter the exact price.</Empty>}
        {!c && bb > 0 && (o.phase === 'BEFORE' || o.phase === 'BUY_DAY') && <Empty>No live price for {o.exchange}:{o.symbol} (Zerodha not connected or symbol not found).</Empty>}
        {paper.length > 0 && <div className="space-y-2 mt-3">{paper.map((p) => <PositionCard key={p.id} p={{ ...p, buyback_price: o.buyback_price }} compact />)}</div>}
        {past && <Replay o={o} />}
        {result && <ResultForm o={o} onDone={() => setResult(false)} />}
        <div className="flex flex-wrap items-center gap-3 mt-4 text-[11px] t-muted">
          {o.source_url && <a className="font-bold" style={{ color: 'var(--accent)' }} href={o.source_url} target="_blank" rel="noreferrer">source ↗</a>}
          {o.notes && <span>{o.notes}</span>}
          {o.hedge?.possible && <Pill tone="green">hedge: sell {o.hedge.future}</Pill>}
          {admin && (
            <span className="ml-auto flex gap-2">
              <button type="button" className="btn text-xs" onClick={() => onEdit(o)}>Edit</button>
              {['HOLDING', 'SELL_DUE', 'MISSED', 'SETTLED'].includes(o.phase) && <button type="button" className="btn text-xs" onClick={() => setResult((v) => !v)}>{o.actual_acceptance != null ? `Result ${pctOf(o.actual_acceptance)}` : 'Enter result'}</button>}
              {c?.enterable && !(o.paper || []).some((p) => p.status !== 'SKIPPED') && <button type="button" className="btn btn-primary text-xs" disabled={take.isPending} onClick={() => take.mutate()}>Buy on paper now</button>}
            </span>
          )}
          {take.data?.data?.error && <span className="t-red">{take.data.data.error}</span>}
        </div>
      </div>
    </section>
  );
}

export default function Buybacks() {
  const admin = isAdmin();
  const qc = useQueryClient();
  const [form, setForm] = useState(null);
  const [tab, setTabState] = useState(() => {
    try {
      return localStorage.getItem('stokr-buyback-tab') || 'live';
    } catch {
      return 'live';
    }
  });
  const setTab = (t) => {
    setTabState(t);
    try {
      localStorage.setItem('stokr-buyback-tab', t);
    } catch {
      /* ignore */
    }
  };
  const q = useQuery({ queryKey: ['buybacks'], queryFn: () => client.get('/buybacks').then((r) => r.data), refetchInterval: 30000 });
  const run = useMutation({ mutationFn: () => client.post('/admin/buybacks/run').then((r) => r.data), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); qc.invalidateQueries({ queryKey: ['buyback-paper'] }); } });
  const sync = useMutation({ mutationFn: () => client.post('/admin/buybacks/sync').then((r) => r.data), onSuccess: () => { qc.invalidateQueries({ queryKey: ['buybacks'] }); qc.invalidateQueries({ queryKey: ['buyback-paper'] }); qc.invalidateQueries({ queryKey: ['buyback-history'] }); } });
  const d = q.data || {};
  const offers = d.offers || [];
  const s = d.summary || {};
  const count = (ps) => offers.filter((o) => ps.includes(o.phase)).length;
  // Live: offers that can still be entered, and positions still held. Everything else is history.
  const LIVE = ['BUY_DAY', 'BEFORE', 'DATES_MISSING', 'SELL_DUE', 'HOLDING'];
  const live = offers.filter((o) => LIVE.includes(o.phase)).sort((a, b) => LIVE.indexOf(a.phase) - LIVE.indexOf(b.phase));
  const pastCount = offers.length - live.length;
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-extrabold t-text">Buybacks</h1>
          <div className="text-sm t-muted">Tender-offer buybacks for small shareholders (holding up to ₹2 lakh). Paper trades open and close automatically.</div>
        </div>
        {admin && (
          <div className="flex gap-2">
            <button type="button" className="btn text-xs" disabled={sync.isPending} onClick={() => sync.mutate()}>{sync.isPending ? 'Syncing NSE…' : 'Sync NSE now'}</button>
            <button type="button" className="btn text-xs" disabled={run.isPending} onClick={() => run.mutate()}>{run.isPending ? 'Checking…' : 'Run check now'}</button>
            <button type="button" className="btn btn-primary text-xs" onClick={() => setForm(form ? null : EMPTY)}>{form ? 'Close' : '+ Add buyback'}</button>
          </div>
        )}
      </div>

      {tab === 'live' && <section className="rounded-3xl p-5 md:p-6 relative overflow-hidden" style={{ color: "#fff", background: 'radial-gradient(700px 240px at 0% 0%, #0ea5e955, transparent 60%), radial-gradient(600px 220px at 100% 100%, #10b98140, transparent 60%), linear-gradient(135deg, #0b1020, #12203a)' }}>
        <div className="grid md:grid-cols-4 gap-4">
          {[['1 · Buy', 'Just under ₹2 lakh, on the last trading day before the record date (T+1 settlement). Paper: automatic, 15:15–15:25, only if it pays.'],
            ['2 · Tender', 'Tender all shares in the window. Small shareholders share a reserved 15% of the buyback.'],
            ['3 · Result', 'At least the entitlement ratio is accepted at the buyback price — usually more, since many holders do not tender.'],
            ['4 · Exit', 'Sell the rest when it comes back. The risk: the price often falls back after the buyback.']].map(([k, v]) => (
            <div key={k}><div className="text-sm font-black">{k}</div><div className="text-xs mt-1" style={{ color: 'rgba(255,255,255,0.72)' }}>{v}</div></div>
          ))}
        </div>
        <div className="text-[11px] mt-4" style={{ color: 'rgba(255,255,255,0.6)' }}>{d.rules?.acceptance} {d.rules?.tax} Charges: {d.rules?.charges}.</div>
      </section>}

      {form && <OfferForm key={form.id || 'new'} initial={form} onDone={() => setForm(null)} />}

      <div className="flex flex-wrap items-center gap-3">
        <div className="mp-tabs">
          <button type="button" className={`mp-tab ${tab === 'live' ? 'on' : ''}`} onClick={() => setTab('live')}>
            <span className="relative flex w-2 h-2">{live.length > 0 && <span className="absolute inline-flex h-full w-full rounded-full opacity-75 animate-ping" style={{ background: 'var(--green)' }} />}<span className="relative inline-flex rounded-full w-2 h-2" style={{ background: live.length ? 'var(--green)' : 'var(--muted)' }} /></span>
            Live <span className="mp-badge" style={{ background: live.length ? 'var(--green)' : 'var(--muted)' }}>{live.length}</span>
          </button>
          <button type="button" className={`mp-tab ${tab === 'history' ? 'on' : ''}`} onClick={() => setTab('history')}>
            History & performance <span className="mp-badge" style={{ background: 'var(--accent)' }}>{pastCount}</span>
          </button>
        </div>
        {tab === 'live' && (
          <div className="flex flex-wrap gap-2 text-xs items-center">
            <Pill tone={count(['BEFORE', 'BUY_DAY']) ? 'green' : 'muted'}>{count(['BEFORE', 'BUY_DAY'])} open to enter</Pill>
            <Pill tone={count(['HOLDING', 'SELL_DUE']) ? 'accent' : 'muted'}>{count(['HOLDING', 'SELL_DUE'])} held on paper</Pill>
            <Pill tone="muted">{s.settled ?? 0} settled · {signed(s.net)}</Pill>
            {d.quoteError && <Pill tone="amber">live prices unavailable: {String(d.quoteError).slice(0, 60)}</Pill>}
          </div>
        )}
        <span className="text-xs t-muted ml-auto">{d.lastSync?.syncedAt ? `NSE sync: ${d.lastSync.syncedAt} · ` : ''}{d.lastRun ? `auto check: ${d.lastRun}` : ''}</span>
      </div>
      {run.data && <div className="text-xs t-muted">Check: {(run.data.done || []).join('; ') || 'nothing due'}</div>}

      {tab === 'history' ? <History /> : q.isLoading ? <Panel><Empty>Loading…</Empty></Panel> : !live.length ? (
        <section className="rounded-3xl p-8 md:p-10 text-center relative overflow-hidden mp-up" style={{ background: 'var(--panel)', border: '1px dashed var(--panel-border)' }}>
          <div className="absolute inset-0 opacity-60" style={{ background: 'radial-gradient(500px 200px at 50% 0%, var(--accent-soft), transparent 70%)' }} />
          <div className="relative">
            <div className="mx-auto w-14 h-14 rounded-2xl flex items-center justify-center text-2xl" style={{ background: 'var(--accent-soft)', color: 'var(--accent)' }}>⏳</div>
            <div className="text-xl font-black t-text mt-3">No buyback open to enter right now</div>
            <div className="text-sm t-muted mt-1 max-w-xl mx-auto">
              An offer shows up here from the day it is added until its last buy day (the trading day before the record date), and stays while a paper position is held.
              {admin ? ' Add new ones from the letter of offer as they are announced.' : ''}
            </div>
            <div className="flex flex-wrap justify-center gap-2 mt-4">
              <button type="button" className="btn btn-primary text-xs" onClick={() => setTab('history')}>See how the last {pastCount} offers did →</button>
              {admin && <button type="button" className="btn text-xs" onClick={() => setForm(EMPTY)}>+ Add buyback</button>}
            </div>
          </div>
        </section>
      ) : (
        <div className="grid xl:grid-cols-2 gap-4 items-start">
          {live.map((o) => <Offer key={o.id} o={o} admin={admin} onEdit={(x) => { setForm(fromOffer(x)); window.scrollTo({ top: 0, behavior: 'smooth' }); }} />)}
        </div>
      )}
    </div>
  );
}
