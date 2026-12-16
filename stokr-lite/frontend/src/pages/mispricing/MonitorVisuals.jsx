// Visual building blocks of the Mispricing Monitor: status orb with countdown, KPI tiles with animated numbers,
// the reversal gap gauge and charts, and the signal-to-trade funnel.
import { useEffect, useRef, useState } from 'react';
import { ResponsiveContainer, ComposedChart, Area, Line, Bar, XAxis, YAxis, Tooltip, CartesianGrid, ReferenceLine, Cell } from 'recharts';
import { inr, num } from '../../lib/format';

/** Counts up/down to a new value over ~600 ms. */
export function AnimatedNumber({ value, format = (v) => num(v, 0) }) {
  const [shown, setShown] = useState(Number(value) || 0);
  const from = useRef(Number(value) || 0);
  useEffect(() => {
    const to = Number(value) || 0;
    const start = performance.now();
    const a = from.current;
    let raf;
    const step = (t) => {
      const p = Math.min(1, (t - start) / 600);
      const e = 1 - (1 - p) ** 3;
      setShown(a + (to - a) * e);
      if (p < 1) raf = requestAnimationFrame(step);
      else from.current = to;
    };
    raf = requestAnimationFrame(step);
    return () => cancelAnimationFrame(raf);
  }, [value]);
  return <>{format(shown)}</>;
}

// ---------------------------------------------------------------- icons (inline, no dependency)
const P = { fill: 'none', stroke: 'currentColor', strokeWidth: 2, strokeLinecap: 'round', strokeLinejoin: 'round' };
export const Icon = {
  wallet: <svg viewBox="0 0 24 24" {...P}><path d="M3 7h15a3 3 0 0 1 3 3v7a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3z" /><path d="M3 7l12-4v4" /><circle cx="16.5" cy="13.5" r="1.2" /></svg>,
  gauge: <svg viewBox="0 0 24 24" {...P}><path d="M4 18a8 8 0 1 1 16 0" /><path d="M12 18l4-6" /></svg>,
  layers: <svg viewBox="0 0 24 24" {...P}><path d="M12 3l9 5-9 5-9-5z" /><path d="M3 13l9 5 9-5" /></svg>,
  radar: <svg viewBox="0 0 24 24" {...P}><circle cx="12" cy="12" r="9" /><circle cx="12" cy="12" r="5" /><path d="M12 12l6-6" /></svg>,
  bolt: <svg viewBox="0 0 24 24" {...P}><path d="M13 2L4 14h7l-1 8 9-12h-7z" /></svg>,
  clock: <svg viewBox="0 0 24 24" {...P}><circle cx="12" cy="12" r="9" /><path d="M12 7v5l3 2" /></svg>,
};

// ---------------------------------------------------------------- status

const IST = 'Asia/Kolkata';
function istParts(d = new Date()) {
  const f = new Intl.DateTimeFormat('en-GB', { timeZone: IST, weekday: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
  const o = Object.fromEntries(f.formatToParts(d).map((p) => [p.type, p.value]));
  return { wd: o.weekday, secs: Number(o.hour) * 3600 + Number(o.minute) * 60 + Number(o.second) };
}
const OPEN_S = 9 * 3600 + 15 * 60, CLOSE_S = 15 * 3600 + 30 * 60;
const WEEK = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];

/** Seconds until the next 09:15 weekday open (holidays not known here), or until 15:30 while open. */
export function sessionClock(now = new Date()) {
  const { wd, secs } = istParts(now);
  const i = WEEK.indexOf(wd);
  const weekday = i < 5;
  if (weekday && secs >= OPEN_S && secs < CLOSE_S) return { open: true, left: CLOSE_S - secs };
  let days = 0;
  if (weekday && secs < OPEN_S) days = 0;
  else days = i === 4 ? 3 : i === 5 ? 2 : 1;
  return { open: false, left: days * 86400 + OPEN_S - secs };
}
export const dur = (s) => {
  const d = Math.floor(s / 86400), h = Math.floor((s % 86400) / 3600), m = Math.floor((s % 3600) / 60), x = Math.floor(s % 60);
  return d ? `${d}d ${h}h ${m}m` : h ? `${h}h ${m}m` : `${m}m ${String(x).padStart(2, '0')}s`;
};

export function useTick(ms = 1000) {
  const [, set] = useState(0);
  useEffect(() => {
    const t = setInterval(() => set((n) => n + 1), ms);
    return () => clearInterval(t);
  }, [ms]);
}

const STATE = {
  RUNNING: { label: 'LIVE', color: 'var(--green)', soft: 'var(--green-soft)' },
  WAITING: { label: 'WAITING', color: 'var(--amber)', soft: 'var(--amber-soft)' },
  CLOSED: { label: 'CLOSED', color: 'var(--muted)', soft: 'var(--panel-2)' },
  NOT_STARTED: { label: 'STANDBY', color: 'var(--accent)', soft: 'var(--accent-soft)' },
  OFFLINE: { label: 'NOT CONNECTED', color: 'var(--red)', soft: 'var(--red-soft)' },
};

/** Big status badge: pulsing ring while live, and a countdown to the close or the next open. */
/** Market session from the server's exchange calendar (holidays included), counted down locally between polls. */
function serverClock(session, receivedAt) {
  if (!session || session.secondsLeft == null) return null;
  const left = Math.max(0, session.secondsLeft - (Date.now() - receivedAt) / 1000);
  return { open: Boolean(session.open), left, holiday: session.tradingDay === false };
}

export function StatusOrb({ state, problem, session, receivedAt }) {
  useTick(1000);
  const key = problem && /zerodha/i.test(problem) ? 'OFFLINE' : STATE[state] ? state : 'NOT_STARTED';
  const s = STATE[key];
  const c = serverClock(session, receivedAt) || sessionClock();
  return (
    <div className="flex items-center gap-4">
      <div className="relative w-16 h-16 shrink-0">
        {key === 'RUNNING' && <span className="mp-ring" style={{ borderColor: s.color }} />}
        <div className="absolute inset-0 rounded-full flex items-center justify-center" style={{ background: s.soft, border: `2px solid ${s.color}` }}>
          <span className="w-4 h-4 rounded-full" style={{ background: s.color, boxShadow: `0 0 18px ${s.color}` }} />
        </div>
      </div>
      <div>
        <div className="text-xl font-extrabold tracking-wide" style={{ color: s.color }}>{s.label}</div>
        <div className="text-sm t-muted flex items-center gap-1">
          <span className="w-4 h-4 inline-block">{Icon.clock}</span>
          {c.open ? <>closes in <b className="t-text num">{dur(c.left)}</b></> : <>{c.holiday ? 'market holiday · ' : ''}opens in <b className="t-text num">{dur(c.left)}</b></>}
        </div>
      </div>
    </div>
  );
}

/** Five bars like a signal meter: how fresh the stream is. */
export function FeedMeter({ live }) {
  const f = live?.feed || {};
  const stream = live?.source === 'STREAM';
  const age = f.lastMessageAgeMs ?? -1;
  const level = !stream || age < 0 ? (live?.source === 'REST' ? 2 : 0) : age < 300 ? 5 : age < 700 ? 4 : age < 1500 ? 3 : age < 5000 ? 2 : 1;
  const color = level >= 4 ? 'var(--green)' : level >= 2 ? 'var(--amber)' : 'var(--muted)';
  return (
    <div className="flex items-center gap-3">
      <div className="flex items-end gap-[3px] h-7">
        {[1, 2, 3, 4, 5].map((i) => (
          <span key={i} className="w-[5px] rounded-sm transition-all duration-500" style={{ height: `${i * 20}%`, background: i <= level ? color : 'var(--panel-border)' }} />
        ))}
      </div>
      <div className="text-xs leading-tight">
        <div className="font-bold t-text">{stream ? 'Streaming' : live?.source === 'REST' ? 'Polling (fallback)' : 'Feed idle'}</div>
        <div className="t-muted num">{stream ? `${num(f.ticksPerSecond, 0)} ticks/s · ${age} ms old` : '—'}</div>
      </div>
    </div>
  );
}

/** KPI tile with an icon, an animated value and a one-line caption. */
export function Kpi({ icon, label, value, format, caption, tone = 'var(--accent)', children }) {
  return (
    <div className="panel panel-pad mp-up relative overflow-hidden">
      <div className="absolute -right-6 -top-6 w-24 h-24 rounded-full opacity-10" style={{ background: tone }} />
      <div className="flex items-center gap-2">
        <span className="w-8 h-8 rounded-lg p-1.5" style={{ background: `color-mix(in srgb, ${tone} 15%, transparent)`, color: tone }}>{icon}</span>
        <span className="label">{label}</span>
      </div>
      <div className="text-3xl font-extrabold num mt-2" style={{ color: tone }}>
        {typeof value === 'number' ? <AnimatedNumber value={value} format={format} /> : value}
      </div>
      {caption && <div className="text-xs t-muted mt-1">{caption}</div>}
      {children}
    </div>
  );
}

// ---------------------------------------------------------------- gap

/**
 * Half-circle gauge of the reversal gap (points the future sits below the options-implied forward). The needle
 * swings with a CSS transition; the green arc starts where a trade clears its minimum ({@code need}).
 */
export function GapGauge({ gap, need = 7, max = 14 }) {
  const v = gap?.mid;
  const exec = gap?.bestExec;
  const clamp = (x) => Math.max(-max / 2, Math.min(max, x));
  const ang = (x) => -90 + ((clamp(x) + max / 2) / (max * 1.5)) * 180;   // scale -max/2 .. max
  const arc = (a0, a1, r) => {
    const p = (a) => [100 + r * Math.sin((a * Math.PI) / 180), 100 - r * Math.cos((a * Math.PI) / 180)];
    const [x0, y0] = p(a0), [x1, y1] = p(a1);
    return `M ${x0} ${y0} A ${r} ${r} 0 ${a1 - a0 > 180 ? 1 : 0} 1 ${x1} ${y1}`;
  };
  const ok = exec != null && exec >= need;
  return (
    <div className="flex flex-col items-center">
      <svg viewBox="0 0 200 118" className="w-full max-w-[320px]">
        <path d={arc(-90, ang(0), 80)} stroke="var(--red-soft)" strokeWidth="16" fill="none" />
        <path d={arc(ang(0), ang(need), 80)} stroke="var(--amber-soft)" strokeWidth="16" fill="none" />
        <path d={arc(ang(need), 90, 80)} stroke="var(--green-soft)" strokeWidth="16" fill="none" />
        <path d={arc(ang(need), 90, 80)} stroke="var(--green)" strokeWidth="3" fill="none" />
        {[0, need].map((t) => {
          const a = (ang(t) * Math.PI) / 180;
          return <text key={t} x={100 + 98 * Math.sin(a)} y={104 - 98 * Math.cos(a)} fontSize="9" textAnchor="middle" fill="var(--muted)">{t}</text>;
        })}
        {exec != null && (() => {
          const a = (ang(exec) * Math.PI) / 180;
          return <circle cx={100 + 80 * Math.sin(a)} cy={100 - 80 * Math.cos(a)} r="5" fill={ok ? 'var(--green)' : 'var(--amber)'} stroke="var(--panel)" strokeWidth="2" style={{ transition: 'all .6s ease' }} />;
        })()}
        <g style={{ transform: `rotate(${v == null ? -90 : ang(v)}deg)`, transformOrigin: '100px 100px', transition: 'transform .8s cubic-bezier(.2,.9,.3,1.2)' }}>
          <line x1="100" y1="100" x2="100" y2="34" stroke="var(--text)" strokeWidth="3" strokeLinecap="round" />
        </g>
        <circle cx="100" cy="100" r="7" fill="var(--text)" />
      </svg>
      <div className="text-center -mt-2">
        <div className="text-4xl font-extrabold num t-text">{v == null ? '—' : <AnimatedNumber value={v} format={(x) => `${x >= 0 ? '+' : ''}${num(x, 1)}`} />}<span className="text-base t-muted"> pts</span></div>
        <div className="text-xs t-muted">future below the options' price · needle = market level</div>
        <div className={`text-xs mt-1 font-semibold ${ok ? 't-green' : 't-amber'}`}>
          {exec == null ? 'waiting for prices' : <>● tradeable now {num(exec, 1)} pts {ok ? '— clears' : '— needs'} {need}</>}
        </div>
      </div>
    </div>
  );
}

const tip = ({ active, payload, label }) => {
  if (!active || !payload?.length) return null;
  return (
    <div className="panel panel-pad text-xs" style={{ padding: 8 }}>
      <div className="font-bold t-text mb-1">{label}</div>
      {payload.map((p) => <div key={p.dataKey} style={{ color: p.color }}>{p.name}: {num(p.value, 1)} pts</div>)}
    </div>
  );
};

/** Minute-by-minute gap through the day: market level (area) and best tradeable (line), with the "needed" line. */
export function GapDayChart({ rows, need = 7 }) {
  if (!rows?.length) return <div className="text-sm t-muted py-10 text-center">The gap is recorded every minute from 09:15 — the chart fills in as the day goes.</div>;
  return (
    <div style={{ height: 220 }}>
      <ResponsiveContainer>
        <ComposedChart data={rows.map((r) => (String(r.t) < '09:17' ? { ...r, exec: null } : r))} margin={{ top: 8, right: 8, bottom: 0, left: -18 }}>
          <defs>
            <linearGradient id="gapFill" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor="var(--accent)" stopOpacity={0.35} />
              <stop offset="100%" stopColor="var(--accent)" stopOpacity={0} />
            </linearGradient>
          </defs>
          <CartesianGrid stroke="var(--panel-border)" vertical={false} />
          <XAxis dataKey="t" stroke="var(--muted)" fontSize={10} minTickGap={40} />
          <YAxis stroke="var(--muted)" fontSize={10} />
          <Tooltip content={tip} />
          <ReferenceLine y={need} stroke="var(--green)" strokeDasharray="5 4" label={{ value: `needed ${need}`, fill: 'var(--green)', fontSize: 10, position: 'insideBottomLeft' }} />
          <ReferenceLine y={0} stroke="var(--muted)" />
          <Area type="monotone" dataKey="mid" name="Market level" stroke="var(--accent)" fill="url(#gapFill)" strokeWidth={2} isAnimationActive animationDuration={900} />
          <Line type="monotone" dataKey="exec" name="Best tradeable" stroke="var(--green)" dot={false} strokeWidth={1.5} isAnimationActive animationDuration={900} />
        </ComposedChart>
      </ResponsiveContainer>
    </div>
  );
}

/** One bar per recorded day: median gap, coloured by how many minutes were tradeable. */
export function GapHistoryChart({ days, need = 7 }) {
  if (!days?.length) return null;
  const rows = days.map((d) => ({
    ...d,
    day: String(d.day).slice(5),
    median: d.median == null ? null : Number(d.median),
    best: d.best_exec == null ? null : Number(d.best_exec),
    tradeable: Number(d.minutes_tradeable || 0),
  }));
  return (
    <>
    <div className="flex flex-wrap gap-4 text-xs t-muted mb-2">
      <span><span className="inline-block w-2.5 h-2.5 rounded-sm mr-1" style={{ background: 'var(--green)' }} />bar: median gap, day had tradeable minutes</span>
      <span><span className="inline-block w-2.5 h-2.5 rounded-sm mr-1" style={{ background: 'var(--accent)' }} />gap there, never enough to trade</span>
      <span><span className="inline-block w-2.5 h-0.5 mr-1 align-middle" style={{ background: 'var(--amber)' }} />best tradeable that day</span>
    </div>
    <div style={{ height: 240 }}>
      <ResponsiveContainer>
        <ComposedChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -18 }}>
          <CartesianGrid stroke="var(--panel-border)" vertical={false} />
          <XAxis dataKey="day" stroke="var(--muted)" fontSize={10} />
          <YAxis stroke="var(--muted)" fontSize={10} />
          <Tooltip content={({ active, payload, label }) => {
            const p = active && payload?.[0]?.payload;
            if (!p) return null;
            return (
              <div className="panel panel-pad text-xs" style={{ padding: 8 }}>
                <div className="font-bold t-text">{label} · {p.days_left} days to expiry</div>
                <div>median {num(p.median, 1)} pts (range {num(p.low, 1)} to {num(p.high, 1)})</div>
                <div className="t-green">best tradeable {num(p.best, 1)} · {p.tradeable} of {p.minutes} minutes ≥ {need}</div>
              </div>
            );
          }} />
          <ReferenceLine y={need} stroke="var(--green)" strokeDasharray="5 4" />
          <Bar dataKey="median" name="Median gap" radius={[6, 6, 0, 0]} isAnimationActive animationDuration={900}>
            {rows.map((r, i) => <Cell key={i} fill={r.tradeable > 0 ? 'var(--green)' : r.median > 0 ? 'var(--accent)' : 'var(--muted)'} />)}
          </Bar>
          <Line type="monotone" dataKey="best" name="Best tradeable" stroke="var(--amber)" strokeWidth={2} dot={{ r: 3 }} />
        </ComposedChart>
      </ResponsiveContainer>
    </div>
    </>
  );
}

// ---------------------------------------------------------------- funnel

const STAGES = [
  ['INVALID', 'Stale or failed checks', 'var(--red)'],
  ['BELOW_MIN', 'Below the minimum profit', 'var(--amber)'],
  ['REPEAT', 'Same trade seen again', 'var(--muted)'],
  ['NO_MARGIN', 'No capital left', 'var(--accent-2)'],
  ['NOT_FILLED', 'Book too thin to fill', 'var(--muted)'],
];

/** From every signal to the trades the capital could really take, as shrinking animated bars. */
export function Funnel({ counts }) {
  const c = counts || {};
  const total = Object.values(c).reduce((a, b) => a + Number(b || 0), 0);
  if (!total) return <div className="text-sm t-muted py-6 text-center">No signals in this period.</div>;
  let left = total;
  const taken = Number(c.TAKEN || 0) + Number(c.TAKEN_PARTIAL || 0);
  const rows = [{ label: 'All signals', n: total, color: 'var(--accent)', drop: null }];
  for (const [k, label, color] of STAGES) {
    const d = Number(c[k] || 0);
    if (!d) continue;
    left -= d;
    rows.push({ label, n: left, color, drop: d });
  }
  return (
    <div className="space-y-2">
      {rows.map((r, i) => (
        <div key={r.label} className="mp-up" style={{ animationDelay: `${i * 80}ms` }}>
          <div className="flex justify-between text-xs mb-0.5">
            <span className="t-2">{r.drop != null ? <><span style={{ color: r.color }}>−{num(r.drop, 0)}</span> {r.label}</> : <b className="t-text">{r.label}</b>}</span>
            <span className="num t-muted">{num(r.n, 0)}</span>
          </div>
          <div className="h-3 rounded-full overflow-hidden" style={{ background: 'var(--panel-2)' }}>
            <div className="h-full rounded-full mp-grow" style={{ width: `${Math.max(1.5, (r.n / total) * 100)}%`, background: i === 0 ? 'var(--accent)' : 'color-mix(in srgb, var(--accent) 70%, transparent)' }} />
          </div>
        </div>
      ))}
      <div className="flex items-center justify-between rounded-xl p-3 mt-2" style={{ background: 'var(--green-soft)' }}>
        <span className="font-bold t-green">Taken with your capital</span>
        <span className="text-2xl font-extrabold t-green num"><AnimatedNumber value={taken} /></span>
      </div>
    </div>
  );
}

export { inr };
