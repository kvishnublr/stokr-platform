import { Area, AreaChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { inr } from '../../lib/format';

// Cumulative net P&L trade by trade.
export default function EquityCurve({ trades = [], height = 220 }) {
  const sorted = [...trades].sort((a, b) => String(a.exitTime).localeCompare(String(b.exitTime)));
  let cum = 0;
  const data = [{ x: 'start', v: 0 }, ...sorted.map((t) => { cum += Number(t.netPnl); return { x: String(t.exitTime).slice(0, 10), v: Math.round(cum) }; })];
  return (
    <div style={{ height }}>
      <ResponsiveContainer>
        <AreaChart data={data} margin={{ top: 10, right: 10, left: 4, bottom: 0 }}>
          <defs><linearGradient id="eq" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor="var(--accent)" stopOpacity={0.45} /><stop offset="100%" stopColor="var(--accent)" stopOpacity={0.02} /></linearGradient></defs>
          <CartesianGrid stroke="var(--grid)" vertical={false} />
          <XAxis dataKey="x" interval={Math.max(0, Math.floor(data.length / 8))} />
          <YAxis width={70} tickFormatter={(v) => inr(v)} />
          <Tooltip formatter={(v) => [inr(v), 'Cumulative P&L']} />
          <Area dataKey="v" stroke="var(--accent)" strokeWidth={2} fill="url(#eq)" isAnimationActive={false} />
        </AreaChart>
      </ResponsiveContainer>
    </div>
  );
}
