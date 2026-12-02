import { Area, AreaChart, CartesianGrid, ReferenceLine, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { inr } from '../../lib/format';
import { payoffAt } from './decision';

// Condor P&L at expiry across NIFTY levels, with NIFTY's current level marked.
export default function PayoffChart({ legs, spot, height = 220 }) {
  if (!legs?.length) return null;
  const strikes = legs.map((l) => l.strike);
  const lo = Math.min(...strikes), hi = Math.max(...strikes);
  const pad = Math.max(150, (hi - lo) * 0.45);
  const data = [];
  for (let s = lo - pad; s <= hi + pad; s += Math.max(5, Math.round((hi - lo + 2 * pad) / 120))) {
    const v = Math.round(payoffAt(legs, s));
    data.push({ s, pos: v > 0 ? v : 0, neg: v < 0 ? v : 0, v });
  }
  const breakevens = [];
  for (let i = 1; i < data.length; i++) {
    if (Math.sign(data[i - 1].v) !== Math.sign(data[i].v) && data[i].v !== 0) breakevens.push(data[i].s);
  }
  return (
    <div style={{ height }}>
      <ResponsiveContainer>
        <AreaChart data={data} margin={{ top: 22, right: 12, left: 4, bottom: 0 }}>
          <defs>
            <linearGradient id="payPos" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor="var(--green)" stopOpacity={0.55} /><stop offset="100%" stopColor="var(--green)" stopOpacity={0.05} />
            </linearGradient>
            <linearGradient id="payNeg" x1="0" y1="1" x2="0" y2="0">
              <stop offset="0%" stopColor="var(--red)" stopOpacity={0.55} /><stop offset="100%" stopColor="var(--red)" stopOpacity={0.05} />
            </linearGradient>
          </defs>
          <CartesianGrid stroke="var(--grid)" vertical={false} />
          <XAxis dataKey="s" type="number" domain={['dataMin', 'dataMax']} tickCount={7} />
          <YAxis width={64} tickFormatter={(v) => inr(v)} />
          <Tooltip formatter={(v, n) => (n === 'v' ? [inr(v), 'P&L at expiry'] : null)} labelFormatter={(s) => `NIFTY ${s}`} />
          <Area dataKey="pos" stroke="var(--green)" fill="url(#payPos)" strokeWidth={2} isAnimationActive={false} />
          <Area dataKey="neg" stroke="var(--red)" fill="url(#payNeg)" strokeWidth={2} isAnimationActive={false} />
          <Area dataKey="v" stroke="transparent" fill="transparent" isAnimationActive={false} />
          <ReferenceLine y={0} stroke="var(--muted)" />
          {breakevens.map((b) => <ReferenceLine key={b} x={b} stroke="var(--amber)" strokeDasharray="4 4" label={{ value: `BE ${b}`, fill: 'var(--amber)', fontSize: 11, position: 'top' }} />)}
          {spot && <ReferenceLine x={spot} stroke="var(--accent)" strokeWidth={2} label={{ value: `NIFTY ${Math.round(spot)}`, fill: 'var(--accent)', fontSize: 11, position: 'insideTopRight' }} />}
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}
