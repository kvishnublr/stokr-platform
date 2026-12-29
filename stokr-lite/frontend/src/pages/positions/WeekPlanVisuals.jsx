// Visual pieces of the weekly capital plan: the coming-expiries timeline and the week-by-week breakdown.
import { ResponsiveContainer, ComposedChart, Bar, Line, XAxis, YAxis, Tooltip, CartesianGrid, ReferenceLine } from 'recharts';
import { inr, num, pnlClass } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';

const signed = (v) => (v == null ? '—' : `${Number(v) > 0 ? '+' : ''}${inr(v)}`);
const EXCHANGE = { SENSEX: 'BSE', BANKEX: 'BSE' };
const COLOR = { NIFTY: '#6366f1', SENSEX: '#f59e0b', BANKEX: '#ef4444', BANKNIFTY: '#10b981', FINNIFTY: '#06b6d4', MIDCPNIFTY: '#a855f7' };
const MON = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** "2026-12-17 THU (484, lot 20)" -> parts. */
function parseNext(s) {
  const m = /(\d{4})-(\d{2})-(\d{2})\s*(\w{3})?\s*(?:\(([^)]*)\))?/.exec(String(s || ''));
  if (!m) return null;
  const extra = m[5] || '';
  const lot = /lot\s*(\d+)/.exec(extra)?.[1];
  const strikes = /^(\d+)/.exec(extra)?.[1];
  return { date: `${m[1]}-${m[2]}-${m[3]}`, day: Number(m[3]), mon: MON[Number(m[2]) - 1], wd: m[4], weekly: /weekly/.test(extra), lot, strikes };
}

function daysUntil(iso) {
  const today = new Date(new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata' }).format(new Date()) + 'T00:00:00Z');
  return Math.round((new Date(`${iso}T00:00:00Z`) - today) / 86400000);
}

export function ExpiryTimeline({ upcoming }) {
  const rows = (upcoming || []).map((u) => ({ ...u, p: parseNext(u.next) })).filter((u) => u.p)
    .map((u) => ({ ...u, left: daysUntil(u.p.date) })).sort((a, b) => a.p.date.localeCompare(b.p.date) || a.index.localeCompare(b.index));
  if (!rows.length) return <div className="text-sm t-muted py-4 text-center">No expiries listed.</div>;
  return (
    <div className="relative">
      <div className="absolute left-0 right-0 top-[52px] h-[2px] hidden md:block" style={{ background: 'linear-gradient(90deg, var(--accent), var(--panel-border))' }} />
      <div className="grid gap-3 grid-cols-2 md:grid-cols-3 xl:grid-cols-6 relative">
        {rows.map((u, i) => {
          const c = COLOR[u.index] || 'var(--accent)';
          const today = u.left === 0, soon = u.left > 0 && u.left <= 2;
          return (
            <div key={u.index} className="mp-up rounded-2xl p-3 relative overflow-hidden" style={{ animationDelay: `${i * 70}ms`, background: 'var(--panel)', border: `1px solid ${today ? c : 'var(--panel-border)'}`, boxShadow: today ? `0 0 0 3px color-mix(in srgb, ${c} 25%, transparent)` : 'none' }}>
              <div className="absolute inset-x-0 top-0 h-1" style={{ background: c }} />
              <div className="flex items-start justify-between">
                <div>
                  <div className="text-[11px] font-bold uppercase tracking-wider" style={{ color: c }}>{u.p.wd} · {u.p.mon}</div>
                  <div className="text-4xl font-extrabold t-text leading-none mt-1 num">{u.p.day}</div>
                </div>
                <span className="relative w-3 h-3 mt-1">
                  {today && <span className="mp-ring" style={{ borderColor: c }} />}
                  <span className="absolute inset-0 rounded-full" style={{ background: c }} />
                </span>
              </div>
              <div className="font-extrabold t-text mt-2 truncate">{u.index}</div>
              <div className="flex flex-wrap gap-1 mt-1">
                <span className="pill pill-muted" style={{ padding: '1px 6px', fontSize: 10 }}>{EXCHANGE[u.index] || 'NSE'}</span>
                {u.p.weekly && <span className="pill pill-accent" style={{ padding: '1px 6px', fontSize: 10 }}>weekly</span>}
                {u.p.lot && <span className="pill pill-muted" style={{ padding: '1px 6px', fontSize: 10 }}>lot {u.p.lot}</span>}
              </div>
              <div className={`mt-2 text-xs font-bold ${today ? 't-green' : soon ? 't-amber' : 't-muted'}`}>
                {today ? 'Today · 15:10–15:20' : u.left === 1 ? 'Tomorrow' : u.left > 0 ? `in ${u.left} days` : `${-u.left} days ago`}
              </div>
              {u.p.strikes && <div className="text-[10px] t-muted">{u.p.strikes} strikes listed</div>}
            </div>
          );
        })}
      </div>
    </div>
  );
}

const SRC = [
  ['liquidInterest', 'Liquid ETF', 'var(--accent)'],
  ['expiryBooks', 'Expiry books', 'var(--amber)'],
  ['reversalsLocked', 'Reversals', 'var(--green)'],
  ['buybacks', 'Buybacks', '#0ea5e9'],
  ['strategyEngine', 'Options engine', '#8b5cf6'],
  ['morningMovers', 'Morning movers', '#ec4899'],
];
const WD = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });
const wk = (d) => WD.format(new Date(`${String(d).slice(0, 10)}T12:00:00+05:30`));

/** Diverging bar: gains to the right of the centre line, losses to the left, one segment per source. */
function SplitBar({ w, max }) {
  const part = (side) => SRC.map(([k, , color]) => ({ k, color, v: Number(w[k] || 0) })).filter((x) => (side > 0 ? x.v > 0 : x.v < 0));
  const seg = (xs) => xs.map((x) => <div key={x.k} className="h-full mp-grow" style={{ width: `${(Math.abs(x.v) / max) * 100}%`, background: x.color }} title={`${x.k} ${signed(x.v)}`} />);
  return (
    <div className="flex items-center h-3">
      <div className="flex-1 flex justify-end h-full rounded-l-full overflow-hidden" style={{ background: 'var(--red-soft)' }}>{seg(part(-1))}</div>
      <div className="w-[2px] h-5" style={{ background: 'var(--text)' }} />
      <div className="flex-1 flex h-full rounded-r-full overflow-hidden" style={{ background: 'var(--green-soft)' }}>{seg(part(1))}</div>
    </div>
  );
}

export function WeekByWeek({ weeks, totals, capital, notes }) {
  const t = totals || {};
  const list = weeks || [];
  const max = Math.max(1, ...list.flatMap((w) => [SRC.reduce((a, [k]) => a + Math.max(0, Number(w[k] || 0)), 0), SRC.reduce((a, [k]) => a + Math.max(0, -Number(w[k] || 0)), 0)]));
  const chart = [...list].reverse().map((w) => ({ week: wk(w.week), ...Object.fromEntries(SRC.map(([k]) => [k, Number(w[k] || 0)])), total: Number(w.total || 0) }));
  const best = list.reduce((a, w) => (a == null || Number(w.total) > Number(a.total) ? w : a), null);
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 lg:grid-cols-6 gap-2.5">
        {[
          ['Total so far', t.total, pnlClass(t.total), `${num(t.returnPct, 2)}% of ${inr(capital)}`],
          ['Liquid ETF', t.liquidInterest, 't-accent', 'daily yield on capital'],
          ['Expiry books', t.expiryBooks, pnlClass(t.expiryBooks), '15:10-15:20 settlement'],
          ['Reversals', t.reversalsLocked, pnlClass(t.reversalsLocked), 'locked to expiry'],
          ['Options engine', t.strategyEngine, pnlClass(t.strategyEngine), 'DELTA_STRANGLE'],
          ['Movers / Buybacks', Number(t.morningMovers || 0) + Number(t.buybacks || 0), pnlClass(Number(t.morningMovers || 0) + Number(t.buybacks || 0)), 'stocks + tenders'],
        ].map(([label, v, cls, sub], i) => (
          <div key={label} className="rounded-2xl p-4 mp-up" style={{ animationDelay: `${i * 70}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            <div className="label">{label}</div>
            <div className={`text-2xl font-extrabold num mt-1 ${cls}`}><AnimatedNumber value={Number(v || 0)} format={(x) => signed(Math.round(x))} /></div>
            <div className="text-[11px] t-muted">{sub}</div>
          </div>
        ))}
      </div>

      {chart.length > 0 && (
        <div className="rounded-2xl p-3" style={{ background: 'var(--panel-2)' }}>
          <div className="flex flex-wrap gap-4 text-xs t-muted mb-1 px-1">
            {SRC.map(([k, label, c]) => <span key={k}><span className="inline-block w-2.5 h-2.5 rounded-sm mr-1" style={{ background: c }} />{label}</span>)}
            <span><span className="inline-block w-3 h-0.5 mr-1 align-middle" style={{ background: 'var(--text)' }} />week total</span>
          </div>
          <div style={{ height: 200 }}>
            <ResponsiveContainer>
              <ComposedChart data={chart} stackOffset="sign" margin={{ top: 8, right: 8, bottom: 0, left: 0 }}>
                <CartesianGrid stroke="var(--panel-border)" vertical={false} />
                <XAxis dataKey="week" stroke="var(--muted)" fontSize={11} />
                <YAxis stroke="var(--muted)" fontSize={10} tickFormatter={(v) => `₹${Math.abs(v) >= 1000 ? `${(v / 1000).toFixed(1)}k` : v}`} />
                <ReferenceLine y={0} stroke="var(--muted)" />
                <Tooltip cursor={{ fill: 'var(--accent-soft)' }} content={({ active, payload, label }) => {
                  const p = active && payload?.[0]?.payload;
                  if (!p) return null;
                  return (
                    <div className="panel panel-pad text-xs" style={{ padding: 8 }}>
                      <div className="font-bold t-text mb-1">Week of {label}</div>
                      {SRC.map(([k, l, c]) => <div key={k} style={{ color: c }}>{l}: {signed(p[k])}</div>)}
                      <div className={`font-bold mt-1 ${pnlClass(p.total)}`}>Total {signed(p.total)}</div>
                    </div>
                  );
                }} />
                {SRC.map(([k, label, c]) => <Bar key={k} dataKey={k} name={label} stackId="a" fill={c} maxBarSize={56} isAnimationActive animationDuration={900} />)}
                <Line type="monotone" dataKey="total" stroke="var(--text)" strokeWidth={2} dot={{ r: 4, fill: 'var(--text)' }} />
              </ComposedChart>
            </ResponsiveContainer>
          </div>
        </div>
      )}

      <div className="space-y-3">
        {list.map((w, i) => (
          <div key={w.week} className="rounded-2xl p-4 mp-up" style={{ animationDelay: `${i * 60}ms`, background: 'var(--panel)', border: '1px solid var(--panel-border)', borderLeft: `4px solid ${Number(w.total) >= 0 ? 'var(--green)' : 'var(--red)'}` }}>
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div>
                <div className="font-extrabold t-text">Week of {wk(w.week)}</div>
                <div className="flex gap-1 mt-1">
                  {w.partial && <span className="pill pill-amber" style={{ fontSize: 10 }}><span className="dot dot-live" />in progress</span>}
                  {best && best.week === w.week && list.length > 1 && <span className="pill pill-green" style={{ fontSize: 10 }}>best week</span>}
                  {w.expiryOpen ? <span className="pill pill-accent" style={{ fontSize: 10 }}>{w.expiryOpen} open</span> : null}
                </div>
              </div>
              <div className="text-right">
                <div className={`text-2xl font-extrabold num ${pnlClass(w.total)}`}>{signed(w.total)}</div>
                <div className={`text-xs num ${pnlClass(w.returnPct)}`}>{num(w.returnPct, 2)}% of capital</div>
              </div>
            </div>
            <div className="mt-3"><SplitBar w={w} max={max} /></div>
            <div className="flex justify-between text-[10px] t-muted mt-0.5"><span>← cost</span><span>earned →</span></div>
            <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2 mt-2">
              {SRC.map(([k, label, c]) => (
                <div key={k} className="rounded-lg px-2 py-1.5" style={{ background: 'var(--panel-2)' }}>
                  <div className="text-[10px] font-bold uppercase tracking-wide" style={{ color: c }}>{label}</div>
                  <div className={`font-bold num text-sm ${pnlClass(w[k])}`}>{signed(w[k])}</div>
                </div>
              ))}
            </div>
            {Object.keys(w.expiryByIndex || {}).length > 0 && (
              <div className="flex flex-wrap gap-1.5 mt-2">
                {Object.entries(w.expiryByIndex).map(([k, v]) => (
                  <span key={k} className="rounded-full px-2.5 py-0.5 text-[11px] font-semibold" style={{ background: Number(v) >= 0 ? 'var(--green-soft)' : 'var(--red-soft)', color: Number(v) >= 0 ? 'var(--green)' : 'var(--red)' }}>
                    <span className="inline-block w-1.5 h-1.5 rounded-full mr-1 align-middle" style={{ background: COLOR[k] || 'var(--accent)' }} />{k} {signed(v)}
                  </span>
                ))}
              </div>
            )}
          </div>
        ))}
      </div>

      {notes?.length > 0 && (
        <details className="rounded-xl px-3 py-2 text-xs t-muted" style={{ background: 'var(--panel-2)' }}>
          <summary className="cursor-pointer font-semibold t-2">How this is counted</summary>
          <ul className="list-disc pl-4 mt-2 space-y-1">{notes.map((x) => <li key={x}>{x}</li>)}</ul>
        </details>
      )}
    </div>
  );
}
