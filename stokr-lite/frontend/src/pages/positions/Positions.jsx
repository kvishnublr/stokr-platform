// Positions: every position the platform holds, paper and live, in one place.
// Paper › Expiry book is the balanced settlement-window strategy traded on paper as real positions: what it bought,
// at what price and time, what it is worth now at the bid, what it pays at the (projected or official) settlement,
// the book's payoff across settlement levels, every decision (taken or skipped and why) and the record by expiry.
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';
import ReversalPositions from '../mispricing/Positions';

const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', weekday: 'short', day: '2-digit', month: 'short', year: 'numeric' });
const dayName = (d) => (d ? WD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`)) : '—');
const hms = (s) => (s ? String(s).slice(11, 19) : '—');
const INDICES = [
  { v: 'NIFTY', label: 'NIFTY · weekly Tue' },
  { v: 'SENSEX', label: 'SENSEX · weekly Thu' },
  { v: 'BANKNIFTY', label: 'BANKNIFTY · monthly' },
  { v: 'FINNIFTY', label: 'FINNIFTY · monthly' },
  { v: 'MIDCPNIFTY', label: 'MIDCPNIFTY · monthly' },
  { v: 'BANKEX', label: 'BANKEX · monthly' },
];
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
    <div className="inline-flex rounded-xl p-1 gap-1" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      {items.map((it) => (
        <button key={it.v} type="button" onClick={() => onChange(it.v)}
          className="px-3 py-1.5 rounded-lg text-xs font-bold transition"
          style={value === it.v ? { background: 'var(--accent)', color: '#fff' } : { color: 'var(--muted)' }}>
          {it.label}{it.count != null && <span className="ml-1.5 opacity-80">{it.count}</span>}
        </button>
      ))}
    </div>
  );
}

function Kpi({ label, value, sub, tone, children }) {
  const color = tone === 'green' ? 't-green' : tone === 'red' ? 't-red' : tone === 'amber' ? 't-amber' : 't-text';
  return (
    <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="label">{label}</div>
      <div className={`text-xl font-extrabold mt-1 num ${color}`}>{value}</div>
      {sub && <div className="text-[11px] t-muted mt-0.5">{sub}</div>}
      {children}
    </div>
  );
}

/** Gauge for the book's gain or loss per settlement point against the cap either way. */
function Lean({ value, cap }) {
  const v = Number(value || 0);
  const pct = Math.max(-1, Math.min(1, cap ? v / cap : 0));
  const left = pct < 0 ? 50 + pct * 50 : 50;
  const width = Math.abs(pct) * 50;
  return (
    <div className="mt-2">
      <div className="relative h-2 rounded-full" style={{ background: 'var(--panel-border)' }}>
        <div className="absolute top-0 h-2 rounded-full" style={{ left: `${left}%`, width: `${width}%`, background: Math.abs(pct) > 0.9 ? 'var(--amber)' : 'var(--accent)' }} />
        <div className="absolute -top-1 h-4 w-px" style={{ left: '50%', background: 'var(--muted)' }} />
      </div>
      <div className="flex justify-between text-[10px] t-muted mt-1"><span>gains if lower −{inr(cap)}</span><span>+{inr(cap)} gains if higher</span></div>
    </div>
  );
}

/** Book net (after all charges and exercise STT) across settlement levels, with the projected/actual settlement marked. */
function PayoffChart({ curve, centre, centreIs, spot }) {
  const [hover, setHover] = useState(null);
  if (!curve?.length) return <Empty>No positions to chart.</Empty>;
  const W = 720, H = 220, P = { l: 56, r: 12, t: 12, b: 28 };
  const xs = curve.map((p) => p.s), ys = curve.map((p) => p.net);
  const x0 = Math.min(...xs), x1 = Math.max(...xs);
  const yMin = Math.min(0, ...ys), yMax = Math.max(0, ...ys);
  const pad = (yMax - yMin) * 0.08 || 100;
  const y0 = yMin - pad, y1 = yMax + pad;
  const X = (s) => P.l + ((s - x0) / (x1 - x0 || 1)) * (W - P.l - P.r);
  const Y = (v) => P.t + (1 - (v - y0) / (y1 - y0 || 1)) * (H - P.t - P.b);
  const line = curve.map((p, i) => `${i ? 'L' : 'M'}${X(p.s).toFixed(1)},${Y(p.net).toFixed(1)}`).join(' ');
  const area = `${line} L${X(x1).toFixed(1)},${Y(0).toFixed(1)} L${X(x0).toFixed(1)},${Y(0).toFixed(1)} Z`;
  const ticks = [y0 + pad, (y0 + y1) / 2, y1 - pad];
  const onMove = (e) => {
    const r = e.currentTarget.getBoundingClientRect();
    const sx = x0 + ((e.clientX - r.left) / r.width * W - P.l) / (W - P.l - P.r) * (x1 - x0);
    let best = curve[0];
    for (const p of curve) if (Math.abs(p.s - sx) < Math.abs(best.s - sx)) best = p;
    setHover(best);
  };
  return (
    <div className="relative">
      <svg viewBox={`0 0 ${W} ${H}`} className="w-full h-auto" onMouseMove={onMove} onMouseLeave={() => setHover(null)} role="img" aria-label="Book payoff by settlement">
        <defs>
          <clipPath id="above"><rect x="0" y="0" width={W} height={Y(0)} /></clipPath>
          <clipPath id="below"><rect x="0" y={Y(0)} width={W} height={H} /></clipPath>
        </defs>
        {ticks.map((t) => (
          <g key={t}>
            <line x1={P.l} x2={W - P.r} y1={Y(t)} y2={Y(t)} stroke="var(--panel-border)" strokeDasharray="3 4" />
            <text x={P.l - 6} y={Y(t) + 4} textAnchor="end" fontSize="10" fill="var(--muted)">{inr(t)}</text>
          </g>
        ))}
        <path d={area} fill="var(--green)" opacity="0.14" clipPath="url(#above)" />
        <path d={area} fill="var(--red)" opacity="0.14" clipPath="url(#below)" />
        <line x1={P.l} x2={W - P.r} y1={Y(0)} y2={Y(0)} stroke="var(--muted)" strokeWidth="1" />
        <path d={line} fill="none" stroke="var(--accent)" strokeWidth="2.2" />
        {[x0, (x0 + x1) / 2, x1].map((s, i) => (
          <text key={s} x={X(s)} y={H - 8} textAnchor={i === 0 ? 'start' : i === 2 ? 'end' : 'middle'} fontSize="10" fill="var(--muted)">{num(s, 0)}</text>
        ))}
        {centre != null && (
          <g>
            <line x1={X(centre)} x2={X(centre)} y1={P.t} y2={H - P.b} stroke="var(--amber)" strokeWidth="1.5" strokeDasharray="4 3" />
            <text x={X(centre) + 4} y={P.t + 10} fontSize="10" fill="var(--amber)">{centreIs} {num(centre, 2)}</text>
          </g>
        )}
        {spot != null && spot >= x0 && spot <= x1 && (
          <line x1={X(spot)} x2={X(spot)} y1={P.t} y2={H - P.b} stroke="var(--muted)" strokeWidth="1" strokeDasharray="2 3" />
        )}
        {hover && (
          <g>
            <line x1={X(hover.s)} x2={X(hover.s)} y1={P.t} y2={H - P.b} stroke="var(--text-2)" strokeWidth="0.8" />
            <circle cx={X(hover.s)} cy={Y(hover.net)} r="3.5" fill="var(--accent)" />
          </g>
        )}
      </svg>
      {hover && (
        <div className="absolute top-2 right-3 text-xs rounded-lg px-2 py-1" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
          Settles {num(hover.s, 0)} → <b className={pnlClass(hover.net)}>{signed(hover.net)}</b>
        </div>
      )}
    </div>
  );
}

function ExpiryBook() {
  const [day, setDay] = useState('');
  const [und, setUnd] = useState('NIFTY');
  const q = useQuery({
    queryKey: ['expiry-book', und, day],
    queryFn: () => client.get('/mispricing/expiry-book', { params: { underlying: und, ...(day ? { day } : {}) } }).then((r) => r.data),
    refetchInterval: 3000,
  });
  if (q.isLoading) return <Panel><Empty>Loading the expiry book…</Empty></Panel>;
  if (q.isError) return <Panel><Empty>Could not load the expiry book.</Empty></Panel>;
  const d = q.data || {};
  const s = d.summary || {};
  const r = d.rules || {};
  const ls = d.liveSettlement;
  const hist = d.history || [];
  const total = hist.reduce((a, h) => a + (h.net || 0), 0);
  const settledDays = hist.filter((h) => h.net != null);
  const winDays = settledDays.filter((h) => h.net > 0).length;
  const worstDay = settledDays.length ? Math.min(...settledDays.map((h) => h.net)) : null;
  const open = (d.positions || []).filter((p) => p.status === 'OPEN');
  const state = s.settled ? (String(s.settlementSource || '').startsWith('NSE') ? 'SETTLED' : 'SETTLED (provisional)')
    : open.length ? 'HOLDING TO 15:30' : ls ? 'WINDOW LIVE' : 'WAITING FOR EXPIRY DAY';
  const stateTone = s.settled ? 'green' : open.length || ls ? 'amber' : 'muted';

  return (
    <div className="space-y-4">
      <Panel
        title={<span>{und} settlement book <span className="t-muted font-normal">· {dayName(d.day)}</span></span>}
        right={(
          <div className="flex flex-wrap items-center gap-2">
            <select className="btn text-xs" value={und} onChange={(e) => { setUnd(e.target.value); setDay(''); }} aria-label="Index">
              {INDICES.map((x) => <option key={x.v} value={x.v}>{x.label}</option>)}
            </select>
            <Pill tone="accent">PAPER</Pill>
            <Pill tone={stateTone} live={state === 'WINDOW LIVE' || state === 'HOLDING TO 15:30'}>{state}</Pill>
            <select className="btn text-xs" value={day} onChange={(e) => setDay(e.target.value)} aria-label="Expiry day">
              <option value="">Latest</option>
              {hist.map((h) => <option key={h.day} value={h.day}>{dayName(h.day)}</option>)}
            </select>
          </div>
        )}>
        <div className="text-xs t-muted mb-3 leading-relaxed">
          {und !== 'NIFTY' ? `${und}: settles at the index’s official close; the lean cap and the guard range scale with the index level. ` : ''}On expiry days, buys options the monitor finds cheap against the settlement average between <b className="t-text">{r.window}</b> and holds them to the 15:30 settlement
          (no exit order, no exit charges). Lots are cut to the capital ({inr(r.capital)}) and so the book never gains or loses more than <b className="t-text">{inr(r.maxPerPoint)} per point</b> of
          settlement either way, and no position costs more than {inr(r.maxPerPosition)}. Fills are priced realistically: {r.fills}; signals pass only if {r.filters}.
          No buy is taken if it could let the book lose more than <b className="t-text">{inr(r.worstCaseLimit)}</b> at any settlement within ±{r.worstCaseRange} points.
          New entries stop if the open book is down {inr(r.lossLimit)}. Valued at the minute-close average after 15:30, then at NSE&apos;s official settlement.
        </div>
        <div className="grid grid-cols-2 lg:grid-cols-6 gap-3">
          {s.settled
            ? <Kpi label="Result after all charges" value={signed(s.net)} tone={s.net >= 0 ? 'green' : 'red'} sub={`${s.wins}/${s.taken} options paid · settled ${num(s.settlement, 2)}`} />
            : <Kpi label={`At ${s.centreIs || 'settlement'}`} value={signed(s.atCentre)} tone={s.atCentre >= 0 ? 'green' : 'red'} sub={s.centre ? `if NIFTY settles ${num(s.centre, 2)}` : 'no positions'} />}
          <Kpi label="If sold now (at bid)" value={s.markedToBid == null ? '—' : signed(s.markedToBid)} tone={s.markedToBid >= 0 ? 'green' : 'red'} sub={open.length ? 'after selling charges and STT' : 'nothing open'} />
          <Kpi label="Capital used" value={inr(s.capitalUsed)} sub={`free ${inr(s.capitalFree)} of ${inr(r.capital)}`} />
          <Kpi label="Positions" value={`${s.taken || 0} · ${s.lots || 0} lots`} sub={`${s.skipped || 0} signals skipped`} />
          <Kpi label="Lean per point" value={`${Number(s.exposurePerPoint) > 0 ? '+' : ''}${inr(s.exposurePerPoint)}`} sub="judged at entry"><Lean value={s.exposurePerPoint} cap={r.maxPerPoint} /></Kpi>
          <Kpi label="Loss stop" value={s.stopped ? 'STOPPED' : 'armed'} tone={s.stopped ? 'red' : undefined} sub={`at −${inr(r.lossLimit)} open`} />
        </div>
        {ls && (
          <div className="mt-3 rounded-xl p-3 text-xs flex flex-wrap gap-x-6 gap-y-1" style={{ background: 'var(--accent-soft)' }}>
            <span>Running average <b className="t-text num">{num(ls.runningAverage, 2)}</b></span>
            <span>Window done <b className="t-text num">{num((ls.fractionDone || 0) * 100, 0)}%</b></span>
            <span>Projected settlement <b className="t-text num">{num(ls.expected, 2)}</b> ± {num(ls.sd, 1)}</span>
            <span>NIFTY <b className="t-text num">{num(ls.spot, 2)}</b></span>
          </div>
        )}
      </Panel>

      <div className="grid lg:grid-cols-3 gap-4">
        <Panel title="Payoff at settlement" className="lg:col-span-2"
          right={d.payoffRange && <span className="text-xs t-muted">range shown: worst {signed(d.payoffRange.worst)} · best {signed(d.payoffRange.best)}</span>}>
          <PayoffChart curve={d.payoff} centre={s.centre} centreIs={s.centreIs} spot={d.spot} />
          <div className="text-[11px] t-muted mt-1">Net of the whole book after buying charges and exercise STT, for each settlement level. Hover to read a level.</div>
        </Panel>
        <Panel title={`If settlement moves (from ${s.centreIs || '—'})`}>
          {!d.stress ? <Empty>No positions.</Empty> : (
            <table className="table-crystal text-sm">
              <tbody>
                {Object.entries(d.stress).map(([k, v]) => (
                  <tr key={k}><td className="t-muted">{k} points</td><td className={`text-right font-mono font-bold ${pnlClass(v)}`}>{signed(v)}</td></tr>
                ))}
              </tbody>
            </table>
          )}
        </Panel>
      </div>

      <Panel title="Positions" right={<span className="text-xs t-muted">held to the 15:30 settlement · bought at the ask</span>}>
        {!(d.positions || []).length ? <Empty>No positions on this day. The book trades between {r.window} on {und} expiry days ({(INDICES.find((x) => x.v === und) || {}).label?.split('· ')[1] || ''}).</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr>
                <th>Entry</th><th>Option</th><th className="text-right">Lots</th><th className="text-right">Bought</th><th className="text-right">Capital</th>
                <th className="text-right">Bid / ask</th><th className="text-right">If sold now</th><th className="text-right">Settles at</th>
                <th className="text-right">Exercise STT</th><th className="text-right">Net</th><th>Exit</th><th>Note</th>
              </tr></thead>
              <tbody>
                {d.positions.map((p) => (
                  <tr key={p.id}>
                    <td className="font-mono">{hms(p.at)}</td>
                    <td className="t-text font-bold">Buy {p.strike} {p.type}</td>
                    <td className="text-right">{p.lots}</td>
                    <td className="text-right font-mono">{num(p.entry, 2)}</td>
                    <td className="text-right font-mono t-muted">{inr(p.capital)}</td>
                    <td className="text-right font-mono">{p.bid != null ? `${num(p.bid, 2)} / ${num(p.ask, 2)}` : '—'}</td>
                    <td className={`text-right font-mono ${pnlClass(p.ifSoldNow)}`}>{signed(p.ifSoldNow)}</td>
                    <td className="text-right font-mono">{p.payoff != null ? num(p.payoff, 2) : '—'}</td>
                    <td className="text-right font-mono t-muted">{p.exerciseStt != null ? inr(p.exerciseStt) : '—'}</td>
                    <td className={`text-right font-mono font-bold ${pnlClass(p.net ?? p.atCentre)}`}>{p.net != null ? signed(p.net) : <span title="at the projected settlement">{signed(p.atCentre)}*</span>}</td>
                    <td className="text-[11px]">{p.status === 'SETTLED' ? `15:30 settlement${String(p.settlementSource || '').startsWith('NSE') ? '' : ' (prov.)'}` : 'open'}</td>
                    <td className="text-[11px] t-muted">{p.note}</td>
                  </tr>
                ))}
              </tbody>
              <tfoot>
                <tr>
                  <td colSpan={2} className="font-bold t-text">Total</td>
                  <td className="text-right font-bold">{s.lots}</td><td />
                  <td className="text-right font-mono">{inr(s.capitalUsed)}</td><td />
                  <td className={`text-right font-mono ${pnlClass(s.markedToBid)}`}>{signed(s.markedToBid)}</td><td /><td />
                  <td className={`text-right font-mono font-bold ${pnlClass(s.net ?? s.atCentre)}`}>{signed(s.net ?? s.atCentre)}</td><td colSpan={2} />
                </tr>
              </tfoot>
            </table>
            {!s.settled && <div className="text-[11px] t-muted mt-2">* not settled yet: value if NIFTY settles at the {s.centreIs} ({num(s.centre, 2)}).</div>}
          </div>
        )}
      </Panel>

      <Panel title="Decisions" right={<span className="text-xs t-muted">every signal in the window, first sighting per option</span>}>
        {!(d.decisions || []).length ? <Empty>No signals on this day.</Empty> : (
          <div className="overflow-x-auto max-h-80 overflow-y-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Time</th><th>Signal</th><th className="text-right">Price</th><th className="text-right">Projected at entry</th><th className="text-right">Lots</th><th className="text-right">Lean ₹/pt</th><th>Decision</th></tr></thead>
              <tbody>
                {d.decisions.map((x) => (
                  <tr key={x.id}>
                    <td className="font-mono">{hms(x.at)}</td>
                    <td className="t-text">{x.side === 'BUY' ? 'Buy' : 'Sell'} {x.strike} {x.type}</td>
                    <td className="text-right font-mono">{num(x.entry, 2)}</td>
                    <td className="text-right font-mono t-muted">{x.projectedAtEntry != null ? num(x.projectedAtEntry, 2) : '—'}</td>
                    <td className="text-right">{x.lots || '—'}</td>
                    <td className="text-right font-mono">{x.held ? inr(x.exposurePerPoint) : '—'}</td>
                    <td>{x.held ? <Pill tone="green">{x.note}</Pill> : <span className="t-muted">skipped · {x.note}</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      <Panel title="Record by expiry" right={<span className="text-xs t-muted">{settledDays.length} settled · {winDays} profitable · worst {signed(worstDay)} · total <b className={pnlClass(total)}>{signed(total)}</b></span>}>
        {!hist.length ? <Empty>No expiry traded yet. First live paper day: the next expiry (Tuesday).</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Expiry</th><th className="text-right">Positions</th><th className="text-right">Lots</th><th className="text-right">Capital</th><th className="text-right">Lean ₹/pt</th><th className="text-right">Settlement</th><th className="text-right">Paid</th><th className="text-right">Net</th><th>Source</th></tr></thead>
              <tbody>
                {hist.map((h) => (
                  <tr key={h.day} className="cursor-pointer" onClick={() => setDay(h.day)} style={(day || d.day) === h.day ? { background: 'var(--accent-soft)' } : undefined}>
                    <td className="t-text font-bold">{dayName(h.day)}</td>
                    <td className="text-right">{h.taken}<span className="t-muted"> ({h.skipped} skipped)</span></td>
                    <td className="text-right">{h.lots}</td>
                    <td className="text-right font-mono">{inr(h.capital)}</td>
                    <td className="text-right font-mono">{inr(h.exposurePerPoint)}</td>
                    <td className="text-right font-mono">{h.settlement != null ? num(h.settlement, 2) : '—'}</td>
                    <td className="text-right">{h.net != null ? `${h.wins}/${h.taken}` : '—'}</td>
                    <td className={`text-right font-mono font-bold ${pnlClass(h.net)}`}>{h.net != null ? signed(h.net) : (h.open ? 'open' : '—')}</td>
                    <td className="text-[11px] t-muted">{h.source || '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            <div className="text-[11px] t-muted mt-2">Days before the book went live are replays of that day&apos;s recorded paper fills through the same rule (marked “replay” in Decisions). Paper fills assume the quantity shown was available at the price shown.</div>
          </div>
        )}
      </Panel>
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
          <Kpi label="Liquid ETF (all capital)" value={inr(p.capital)} sub={`≈ ${inr((p.capital || 0) * (p.liquidRatePct || 0) / 100 / 52)} a week`} />
          {(p.slices || []).map((sl) => (
            <Kpi key={sl.name} label={sl.name} value={inr(sl.amount)} sub={sl.how} />
          ))}
        </div>
        <div className="grid sm:grid-cols-3 gap-3 mt-3">
          <Kpi label="Reversal margin in use" value={inr(n.reversalMarginUsed)} tone={n.reversalOverBy > 0 ? 'amber' : undefined}
            sub={n.reversalOverBy > 0 ? `${inr(n.reversalOverBy)} over its ${inr(n.reversalSlice)} slice` : `within its ${inr(n.reversalSlice)} slice`} />
          <Kpi label="Reversals locked, paid at expiry" value={signed(n.reversalLockedOpen)} tone="green" sub="open positions" />
          <Kpi label="Since the plan started" value={signed(t.total)} tone={t.total >= 0 ? 'green' : 'red'} sub={`${num(t.returnPct, 2)}% of capital · from ${p.start}`} />
        </div>
      </Panel>

      <Panel title="Coming expiries" right={<span className="text-xs t-muted">the expiry books trade 15:10–15:20 on these days</span>}>
        <div className="flex flex-wrap gap-2">
          {(d.upcoming || []).map((u) => (
            <span key={u.index} className="rounded-lg px-3 py-1.5 text-xs" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
              <b className="t-text">{u.index}</b> <span className="t-muted">{u.next}</span>
            </span>
          ))}
        </div>
      </Panel>

      <Panel title="Week by week" right={<span className="text-xs t-muted">this week {signed(thisWeek.total)}{thisWeek.partial ? ' so far' : ''}</span>}>
        {!weeks.length ? <Empty>No weeks yet.</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Week of</th><th className="text-right">Liquid ETF</th><th className="text-right">Expiry books</th><th>By index</th><th className="text-right">Reversals locked</th><th className="text-right">Total</th><th className="text-right">% of capital</th></tr></thead>
              <tbody>
                {weeks.map((w) => (
                  <tr key={w.week}>
                    <td className="t-text font-bold">{dayName(w.week)}{w.partial ? <span className="t-muted font-normal"> · so far</span> : ''}</td>
                    <td className="text-right font-mono">{signed(w.liquidInterest)}</td>
                    <td className={`text-right font-mono ${pnlClass(w.expiryBooks)}`}>{signed(w.expiryBooks)}{w.expiryOpen ? <span className="t-muted"> ({w.expiryOpen} open)</span> : ''}</td>
                    <td className="text-[11px] t-muted">{Object.entries(w.expiryByIndex || {}).map(([k, v]) => `${k} ${signed(v)}`).join(' · ') || '—'}</td>
                    <td className="text-right font-mono">{signed(w.reversalsLocked)}</td>
                    <td className={`text-right font-mono font-bold ${pnlClass(w.total)}`}>{signed(w.total)}</td>
                    <td className="text-right font-mono">{num(w.returnPct, 2)}%</td>
                  </tr>
                ))}
              </tbody>
              <tfoot><tr>
                <td className="font-bold">Total</td>
                <td className="text-right font-mono">{signed(t.liquidInterest)}</td>
                <td className={`text-right font-mono ${pnlClass(t.expiryBooks)}`}>{signed(t.expiryBooks)}</td><td />
                <td className="text-right font-mono">{signed(t.reversalsLocked)}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(t.total)}`}>{signed(t.total)}</td>
                <td className="text-right font-mono">{num(t.returnPct, 2)}%</td>
              </tr></tfoot>
            </table>
          </div>
        )}
        <ul className="text-[11px] t-muted mt-2 list-disc pl-4 space-y-0.5">{(d.notes || []).map((x) => <li key={x}>{x}</li>)}</ul>
      </Panel>
    </div>
  );
}

function CoreStrategies() {
  const to = new Date(Date.now() + 5.5 * 3600 * 1000).toISOString().slice(0, 10);
  const from = new Date(Date.now() + 5.5 * 3600 * 1000 - 60 * 86400000).toISOString().slice(0, 10);
  const pos = useQuery({ queryKey: ['core-positions'], queryFn: () => client.get('/core/positions').then((r) => r.data), refetchInterval: 5000 });
  const tr = useQuery({ queryKey: ['core-trades', from, to], queryFn: () => client.get('/core/trades', { params: { from, to, coreOnly: true } }).then((r) => r.data), refetchInterval: 30000 });
  const open = pos.data || [];
  const closed = tr.data || [];
  const total = closed.reduce((a, t) => a + Number(t.pnl || 0), 0);
  return (
    <div className="space-y-4">
      <Panel title="Open" right={<Pill tone="accent">PAPER</Pill>}>
        {!open.length ? <Empty>No open position in the strategy engine.</Empty> : (
          <table className="table-crystal text-xs">
            <thead><tr><th>Entry</th><th>Strategy</th><th>Legs</th><th className="text-right">P&amp;L now</th><th className="text-right">Best</th><th>Why</th></tr></thead>
            <tbody>{open.map((p) => (
              <tr key={p.id}>
                <td className="font-mono">{String(p.entryTime).replace('T', ' ').slice(0, 16)}</td>
                <td className="t-text font-bold">{p.strategy}</td>
                <td className="text-[11px]">{(p.legs || []).join(' · ')}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(p.pnl)}`}>{signed(p.pnl)}{p.estimatedMark ? '*' : ''}</td>
                <td className="text-right font-mono">{signed(p.peakPnl)}</td>
                <td className="text-[11px] t-muted">{p.reason}</td>
              </tr>
            ))}</tbody>
          </table>
        )}
      </Panel>
      <Panel title="Closed · last 60 days" right={<span className="text-xs t-muted">{closed.length} trades · <b className={pnlClass(total)}>{signed(total)}</b></span>}>
        {!closed.length ? <Empty>No closed trades.</Empty> : (
          <table className="table-crystal text-xs">
            <thead><tr><th>Entry</th><th>Exit</th><th>Strategy</th><th>Exit reason</th><th className="text-right">Net</th></tr></thead>
            <tbody>{closed.map((t) => (
              <tr key={t.id}>
                <td className="font-mono">{String(t.entered_at).replace('T', ' ').slice(0, 16)}</td>
                <td className="font-mono">{String(t.exited_at).replace('T', ' ').slice(0, 16)}</td>
                <td className="t-text">{t.strategy}</td>
                <td>{t.exit_reason}</td>
                <td className={`text-right font-mono font-bold ${pnlClass(t.pnl)}`}>{signed(t.pnl)}</td>
              </tr>
            ))}</tbody>
          </table>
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
  const lv = useQuery({ queryKey: ['mispricing-live'], queryFn: () => client.get('/mispricing/live').then((r) => r.data), refetchInterval: 2000, enabled: mode === 'PAPER' && tab === 'reversals' });
  const live = useMemo(() => lv.data?.live || {}, [lv.data]);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-extrabold t-text">Positions</h1>
          <div className="text-sm t-muted">Everything held, what it is worth now, what it pays at expiry, and how it ended.</div>
        </div>
        <Seg value={mode} onChange={setMode} items={[{ v: 'PAPER', label: 'Paper' }, { v: 'LIVE', label: 'Live' }]} />
      </div>
      {mode === 'LIVE' ? <LivePositions /> : (
        <>
          <Seg value={tab} onChange={setTab} items={[
            { v: 'plan', label: 'Weekly plan' },
            { v: 'expiry', label: 'Expiry books' },
            { v: 'reversals', label: 'Reversals' },
            { v: 'core', label: 'Strategy engine' },
          ]} />
          {tab === 'plan' && <WeeklyPlan />}
          {tab === 'expiry' && <ExpiryBook />}
          {tab === 'reversals' && <ReversalPositions live={live} />}
          {tab === 'core' && <CoreStrategies />}
        </>
      )}
    </div>
  );
}
