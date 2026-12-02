import { inr } from '../../lib/format';

// Months as rows of day cells: green for a profit, red for a loss, outlined for a skipped expiry.
export default function CalendarHeatmap({ trades = [], skipped = [], onPick }) {
  const byDay = new Map();
  trades.forEach((t) => {
    const d = String(t.entryTime).slice(0, 10);
    byDay.set(d, { ...(byDay.get(d) || {}), pnl: (byDay.get(d)?.pnl || 0) + Number(t.netPnl), trade: t });
  });
  skipped.forEach((s) => { if (!byDay.has(s.day)) byDay.set(s.day, { skipped: s }); });
  const days = [...byDay.keys()].sort();
  if (!days.length) return <div className="text-sm t-muted">Nothing yet.</div>;
  const max = Math.max(1, ...[...byDay.values()].map((v) => Math.abs(v.pnl || 0)));
  const months = [];
  const start = new Date(`${days[0].slice(0, 7)}-01T00:00:00`);
  const end = new Date(`${days[days.length - 1]}T00:00:00`);
  for (let d = new Date(start); d <= end; d.setMonth(d.getMonth() + 1)) months.push(new Date(d));
  return (
    <div className="flex flex-wrap gap-5">
      {months.map((mo) => {
        const y = mo.getFullYear(), m = mo.getMonth();
        const n = new Date(y, m + 1, 0).getDate();
        const lead = (new Date(y, m, 1).getDay() + 6) % 7; // Monday first
        const cells = Array.from({ length: lead }, (_, i) => <span key={`b${i}`} />);
        let total = 0;
        for (let i = 1; i <= n; i++) {
          const key = `${y}-${String(m + 1).padStart(2, '0')}-${String(i).padStart(2, '0')}`;
          const v = byDay.get(key);
          if (v?.pnl) total += v.pnl;
          const alpha = v?.pnl ? 35 + 65 * Math.min(1, Math.abs(v.pnl) / max) : 0;
          const bg = v?.pnl > 0 ? `color-mix(in srgb, var(--green) ${alpha}%, transparent)` : v?.pnl < 0 ? `color-mix(in srgb, var(--red) ${alpha}%, transparent)` : 'var(--panel-2)';
          cells.push(
            <button key={key} title={v?.pnl ? `${key}: ${inr(v.pnl)}` : v?.skipped ? `${key}: sat out (${v.skipped.reason})` : key}
              onClick={() => v?.trade && onPick?.(v.trade)}
              className="text-[9px] num t-muted"
              style={{ width: 22, height: 22, borderRadius: 5, background: bg, border: v?.skipped ? '1.5px dashed var(--amber)' : '1px solid var(--panel-border)', cursor: v?.trade ? 'pointer' : 'default', color: v?.pnl ? '#fff' : undefined }}>{i}</button>,
          );
        }
        return (
          <div key={`${y}-${m}`}>
            <div className="flex justify-between items-baseline mb-1.5">
              <span className="text-xs font-bold t-2">{mo.toLocaleDateString('en-IN', { month: 'short', year: 'numeric' })}</span>
              <span className={`text-xs font-bold num ${total > 0 ? 't-green' : total < 0 ? 't-red' : 't-muted'}`}>{total ? inr(total) : ''}</span>
            </div>
            <div className="grid grid-cols-7 gap-1">
              {['M', 'T', 'W', 'T', 'F', 'S', 'S'].map((d, i) => <span key={i} className="text-[9px] t-muted text-center">{d}</span>)}
              {cells}
            </div>
          </div>
        );
      })}
    </div>
  );
}
