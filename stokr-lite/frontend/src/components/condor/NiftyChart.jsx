import { Area, ComposedChart, CartesianGrid, ReferenceArea, ReferenceLine, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';

// NIFTY 1-minute closes with the opening range band, short strikes, stops and the entry time.
export default function NiftyChart({ bars = [], orHigh, orLow, shortPut, shortCall, stopBelow, stopAbove, entry, exit, height = 300 }) {
  if (!bars.length) return <div className="t-muted text-sm flex items-center justify-center" style={{ height }}>No NIFTY bars yet for this day.</div>;
  const data = bars.map((b) => ({ t: String(b.t).slice(0, 5), c: b.c, h: b.h, l: b.l }));
  const levels = [...data.map((d) => d.h), ...data.map((d) => d.l), shortPut, shortCall].filter((x) => x != null && !Number.isNaN(Number(x)));
  const lo = Math.min(...levels), hi = Math.max(...levels);
  const pad = Math.max(10, (hi - lo) * 0.06);
  const first = data[0].c, last = data[data.length - 1].c;
  const up = last >= first;
  return (
    <div style={{ height }}>
      <ResponsiveContainer>
        <ComposedChart data={data} margin={{ top: 22, right: 12, left: 4, bottom: 0 }}>
          <defs>
            <linearGradient id="niftyFill" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor={up ? 'var(--green)' : 'var(--red)'} stopOpacity={0.3} />
              <stop offset="100%" stopColor={up ? 'var(--green)' : 'var(--red)'} stopOpacity={0.02} />
            </linearGradient>
          </defs>
          <CartesianGrid stroke="var(--grid)" vertical={false} />
          <XAxis dataKey="t" interval={Math.max(1, Math.floor(data.length / 8))} />
          <YAxis domain={[Math.floor(lo - pad), Math.ceil(hi + pad)]} width={56} />
          <Tooltip formatter={(v) => [Number(v).toFixed(2), 'NIFTY']} />
          {orHigh != null && orLow != null && (
            <ReferenceArea y1={orLow} y2={orHigh} fill="var(--accent)" fillOpacity={0.08} stroke="var(--accent)" strokeOpacity={0.3}
              label={{ value: 'Opening range', fill: 'var(--accent)', fontSize: 11, position: 'insideTopLeft' }} />
          )}
          {shortCall != null && <ReferenceLine y={shortCall} stroke="var(--red)" strokeWidth={1.5} label={{ value: `Short ${shortCall} CE`, fill: 'var(--red)', fontSize: 11, position: 'insideTopRight' }} />}
          {shortPut != null && <ReferenceLine y={shortPut} stroke="var(--red)" strokeWidth={1.5} label={{ value: `Short ${shortPut} PE`, fill: 'var(--red)', fontSize: 11, position: 'insideBottomRight' }} />}
          {stopAbove != null && <ReferenceLine y={stopAbove} stroke="var(--amber)" strokeDasharray="5 4" />}
          {stopBelow != null && <ReferenceLine y={stopBelow} stroke="var(--amber)" strokeDasharray="5 4" />}
          {entry && <ReferenceLine x={entry} stroke="var(--green)" strokeDasharray="3 3" label={{ value: 'Entry', fill: 'var(--green)', fontSize: 11, position: 'top' }} />}
          {exit && <ReferenceLine x={exit} stroke="var(--muted)" strokeDasharray="3 3" label={{ value: 'Exit', fill: 'var(--muted)', fontSize: 11, position: 'top' }} />}
          <Area dataKey="c" stroke={up ? 'var(--green)' : 'var(--red)'} strokeWidth={2} fill="url(#niftyFill)" isAnimationActive={false} dot={false} />
        </ComposedChart>
      </ResponsiveContainer>
    </div>
  );
}
