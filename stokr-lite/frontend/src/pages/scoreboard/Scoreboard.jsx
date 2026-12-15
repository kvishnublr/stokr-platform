// Scoreboard: every paper strategy against the pass/fail rule written down before the results came in. A strategy is
// judged only once it has enough evidence; until then it is "collecting". "Stuck" means it should be trading by now and
// is not. The bar to beat is simply leaving the money in the liquid ETF.
import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import client from '../../api/client';
import { Empty } from '../../components/ui';
import { inr, num } from '../../lib/format';

const V = {
  PASSING: { label: 'Passing', color: '#10b981', icon: '✓', hint: 'Enough evidence and it beats the bar.' },
  FAILING: { label: 'Failing', color: '#f43f5e', icon: '✕', hint: 'Enough evidence and it does not beat the bar: switch it off.' },
  COLLECTING: { label: 'Collecting', color: '#0ea5e9', icon: '◔', hint: 'Not enough evidence yet to judge.' },
  STUCK: { label: 'Stuck', color: '#f59e0b', icon: '!', hint: 'Should be trading by now and is not.' },
  NOT_STARTED: { label: 'Not started', color: '#64748b', icon: '○', hint: 'Nothing recorded yet.' },
  RETIRED: { label: 'Switched off', color: '#94a3b8', icon: '⊘', hint: 'Tested and not worth the risk; kept for the record.' },
  DORMANT: { label: 'Dormant', color: '#64748b', icon: '◌', hint: 'Waits for a rare opportunity; skipping is the right call.' },
};
const ORDER = ['STUCK', 'FAILING', 'PASSING', 'COLLECTING', 'NOT_STARTED', 'DORMANT', 'RETIRED'];
const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);
const tone = (v) => (v == null || Number(v) === 0 ? 'var(--muted)' : Number(v) > 0 ? 'var(--green)' : 'var(--red)');

function Progress({ have, need, color }) {
  const p = need ? Math.min(100, (have / need) * 100) : 0;
  return (
    <div className="h-2 rounded-full overflow-hidden" style={{ background: 'var(--panel-2)' }}>
      <div className="h-full rounded-full mp-grow" style={{ width: `${p}%`, background: color }} />
    </div>
  );
}

function Card({ s, i, etf }) {
  const v = V[s.verdict] || V.NOT_STARTED;
  const g = s.gate || {};
  const ret = s.annualPct ?? s.lockedAnnualPct;
  return (
    <section className="rounded-3xl overflow-hidden mp-up flex flex-col" style={{ animationDelay: `${i * 60}ms`, background: 'var(--panel)', border: '1px solid var(--panel-border)', boxShadow: '0 12px 30px -22px rgba(15,23,42,0.5)' }}>
      <div className="h-1.5" style={{ background: v.color }} />
      <div className="p-5 flex-1 flex flex-col gap-3">
        <div className="flex items-start gap-3">
          <span className="w-10 h-10 rounded-2xl flex items-center justify-center font-black text-white text-lg shrink-0" style={{ background: v.color }}>{v.icon}</span>
          <div className="min-w-0 flex-1">
            <Link to={s.page} className="font-black t-text hover:underline">{s.name}</Link>
            <div className="text-[11px] t-muted leading-snug">{s.how}</div>
          </div>
          <span className="text-[10px] font-extrabold px-2.5 py-1 rounded-full shrink-0" style={{ background: `color-mix(in srgb, ${v.color} 15%, transparent)`, color: v.color }}>{v.label}</span>
        </div>

        <div className="grid grid-cols-3 gap-2 text-xs">
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">Booked</div>
            <div className="font-black num" style={{ color: tone(s.net) }}>{signed(s.net)}</div>
            <div className="text-[10px] t-muted">{s.closed ?? 0} closed{s.closed ? ` · ${s.wins} won` : ''}</div>
          </div>
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">{s.lockedOpen != null ? 'Locked, open' : s.perExpiry != null ? 'Per expiry' : 'Open'}</div>
            <div className="font-black num t-text">{s.lockedOpen != null ? signed(s.lockedOpen) : s.perExpiry != null ? signed(s.perExpiry) : (s.open ?? 0)}</div>
            <div className="text-[10px] t-muted">{s.capitalNow ? `on ${inr(s.capitalNow)}${s.extraOverEtf ? ' (margin + MTM cash)' : ' margin'}` : s.expiryDays != null ? `${s.expiryDays} expiry days watched` : s.scanDays != null ? `${s.scanDays} scan days` : s.since ? `since ${s.since}` : '—'}</div>
          </div>
          <div className="rounded-xl p-2.5" style={{ background: 'var(--panel-2)' }}>
            <div className="text-[10px] uppercase font-bold t-muted">Per year</div>
            <div className="font-black num" style={{ color: ret == null ? 'var(--muted)' : ret >= (s.extraOverEtf ? s.extraBar : etf) ? 'var(--green)' : 'var(--red)' }}>{ret == null ? '—' : `${s.extraOverEtf ? '+' : ''}${num(ret, 1)}%`}</div>
            <div className="text-[10px] t-muted">{ret == null ? (s.vsLiquid != null ? `vs ETF ${signed(s.vsLiquid)}` : 'n/a') : s.extraOverEtf ? `on top of ETF ${etf}% · bar +${s.extraBar}%${s.annualPct == null ? ' · locked' : ''}` : `ETF ${etf}%${s.annualPct == null ? ' · locked' : ''}`}</div>
          </div>
        </div>

        {(s.series || []).length > 0 && (
          <div className="flex items-end gap-1 h-10">
            {s.series.map((x) => {
              const max = Math.max(...s.series.map((y) => Math.abs(y.net)), 1);
              return <div key={x.day} title={`${x.day}: ${signed(x.net)}`} className="flex-1 rounded-t" style={{ height: `${Math.max(8, (Math.abs(x.net) / max) * 100)}%`, background: x.net >= 0 ? '#10b981' : '#f43f5e' }} />;
            })}
          </div>
        )}

        <div className="mt-auto">
          <div className="flex items-center justify-between text-[11px] mb-1">
            <span className="font-extrabold t-muted uppercase tracking-wider text-[10px]">Evidence</span>
            <span className="font-black num t-text">{g.have}/{g.need} {g.unit}</span>
          </div>
          <Progress have={g.have} need={g.need} color={v.color} />
          <div className="text-[11px] t-muted mt-2 leading-snug"><b className="t-text">Pass rule:</b> {g.rule}</div>
          {s.why && <div className="text-[11px] mt-1.5 leading-snug font-bold" style={{ color: v.color }}>{s.why}</div>}
        </div>
      </div>
    </section>
  );
}

export default function Scoreboard() {
  const q = useQuery({ queryKey: ['scoreboard'], queryFn: () => client.get('/scoreboard').then((r) => r.data), refetchInterval: 120000 });
  const d = q.data || {};
  const rows = [...(d.strategies || [])].sort((a, b) => ORDER.indexOf(a.verdict) - ORDER.indexOf(b.verdict));
  const counts = d.counts || {};
  const booked = rows.reduce((a, r) => a + (Number(r.net) || 0), 0);
  return (
    <div className="space-y-4">
      <div>
        <h1 className="text-2xl font-extrabold t-text">Scoreboard</h1>
        <div className="text-sm t-muted">Every paper strategy against the rule it must pass before real money. The bar: beat leaving the money in the liquid ETF ({d.etfPct ?? 6.5}%/yr).</div>
      </div>

      <section className="rounded-3xl p-5 md:p-6 text-white relative overflow-hidden" style={{ color: '#fff', background: 'radial-gradient(700px 240px at 0% 0%, #6366f155, transparent 60%), radial-gradient(600px 220px at 100% 100%, #10b98140, transparent 60%), linear-gradient(135deg, #0b1020, #131f3a)' }}>
        <div className="flex flex-wrap items-end gap-6">
          <div>
            <div className="text-[11px] font-extrabold uppercase tracking-[0.18em]" style={{ color: 'rgba(255,255,255,0.6)' }}>Booked on paper, all strategies</div>
            <div className="text-4xl font-black num" style={{ color: booked >= 0 ? '#34d399' : '#fb7185' }}>{signed(booked)}</div>
          </div>
          <div className="flex flex-wrap gap-2 ml-auto">
            {ORDER.filter((k) => counts[k]).map((k) => (
              <span key={k} className="px-3 py-1.5 rounded-xl text-xs font-extrabold" style={{ background: `color-mix(in srgb, ${V[k].color} 30%, transparent)`, border: `1px solid ${V[k].color}` }} title={V[k].hint}>
                {V[k].icon} {counts[k]} {V[k].label.toLowerCase()}
              </span>
            ))}
          </div>
        </div>
        <div className="grid sm:grid-cols-3 gap-3 mt-4 text-xs" style={{ color: 'rgba(255,255,255,0.75)' }}>
          <div><b className="text-white">Collecting</b> — judged only once the evidence is in; early results say little.</div>
          <div><b className="text-white">Stuck</b> — should be trading by now and is not: something to fix, not to wait on.</div>
          <div><b className="text-white">Failing</b> — enough evidence and it does not beat the ETF: switch it off.</div>
        </div>
      </section>

      {q.isLoading ? <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-4">{[0, 1, 2].map((i) => <div key={i} className="h-72 rounded-3xl mp-shimmer" />)}</div>
        : q.isError ? <Empty>Scoreboard unavailable.</Empty>
          : <div className="grid md:grid-cols-2 xl:grid-cols-3 gap-4 items-stretch">{rows.map((s, i) => <Card key={s.key} s={s} i={i} etf={d.etfPct ?? 6.5} />)}</div>}
    </div>
  );
}
