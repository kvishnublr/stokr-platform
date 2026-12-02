import { inr } from '../../lib/format';

// Where P&L sits between the stop (left) and the target (right).
export default function PnlGauge({ pnl, maxLoss, target }) {
  const lo = -(maxLoss || 1), hi = target || 1;
  const clamp = Math.max(lo, Math.min(hi, pnl));
  const pct = ((clamp - lo) / (hi - lo)) * 100;
  const zero = ((0 - lo) / (hi - lo)) * 100;
  const positive = pnl >= 0;
  return (
    <div>
      <div className="relative bar-track" style={{ height: 14 }}>
        <div className="bar-fill" style={{ left: `${Math.min(zero, pct)}%`, width: `${Math.abs(pct - zero)}%`, background: positive ? 'var(--green)' : 'var(--red)' }} />
        <div style={{ position: 'absolute', left: `${zero}%`, top: -3, bottom: -3, width: 2, background: 'var(--muted)' }} />
        <div style={{ position: 'absolute', left: `calc(${pct}% - 7px)`, top: -1, width: 14, height: 14, borderRadius: 7, background: 'var(--panel)', border: `3px solid ${positive ? 'var(--green)' : 'var(--red)'}` }} />
      </div>
      <div className="flex justify-between text-xs mt-2 num">
        <span className="t-red">Stop −{inr(maxLoss)}</span>
        <span className="t-muted">0</span>
        <span className="t-green">Target +{inr(target)}</span>
      </div>
    </div>
  );
}
