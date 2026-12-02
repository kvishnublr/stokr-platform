import { Money, Pill } from '../ui';

const EXIT = { TARGET: ['Target', 'green'], STOP_PRICE: ['NIFTY stop', 'red'], MAX_LOSS: ['Loss stop', 'red'], TIME_EXIT: ['Time exit', 'accent'],
  EXPIRY_DAY_CLOSE: ['Expiry close', 'accent'], LOSS_LIMIT_STOP: ['Loss limit', 'red'], END_OF_TEST: ['End of test', 'muted'] };

export function exitLabel(r) {
  return EXIT[r] || [r || '—', 'muted'];
}

// One trade as a compact card: day, strikes, result, exit reason.
export default function TradeCard({ t, onClick }) {
  const shortPut = t.legs?.find((l) => l.side === 'SELL' && l.type === 'PE')?.strike;
  const shortCall = t.legs?.find((l) => l.side === 'SELL' && l.type === 'CE')?.strike;
  const [label, tone] = exitLabel(t.exitReason);
  const day = String(t.entryTime).slice(0, 10);
  const weekday = new Date(`${day}T00:00:00`).toLocaleDateString('en-IN', { weekday: 'short' });
  return (
    <button onClick={onClick} className="panel p-4 text-left w-full hover:-translate-y-0.5 transition-transform" style={{ borderLeft: `4px solid ${t.netPnl > 0 ? 'var(--green)' : 'var(--red)'}` }}>
      <div className="flex items-start justify-between gap-2">
        <div>
          <div className="font-bold t-text">{day} <span className="t-muted font-medium">{weekday}</span></div>
          <div className="text-xs t-muted num mt-0.5">{String(t.entryTime).slice(11, 16)} → {String(t.exitTime).slice(11, 16)}</div>
        </div>
        <Money v={t.netPnl} className="text-lg" />
      </div>
      <div className="flex items-center justify-between gap-2 mt-3">
        <div className="text-sm t-2 num">{shortPut ?? '—'} PE · {shortCall ?? '—'} CE{t.meta?.lots ? ` · ${t.meta.lots} lots` : ''}</div>
        <Pill tone={tone}>{label}</Pill>
      </div>
    </button>
  );
}
