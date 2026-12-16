// How each condor decision status is shown.
export const STATUS = {
  NOT_TODAY: { label: 'Not a trading day', tone: 'muted', icon: '🗓️' },
  WAITING: { label: 'Waiting for the opening range', tone: 'accent', icon: '⏳' },
  READY: { label: 'Range day so far: entry window next', tone: 'green', icon: '🟢' },
  ENTRY: { label: 'Entering', tone: 'green', icon: '🟢' },
  TRADED: { label: 'Condor opened', tone: 'green', icon: '✅' },
  SITTING_OUT: { label: 'Sitting out', tone: 'amber', icon: '✋' },
  SKIPPED: { label: 'Skipped', tone: 'amber', icon: '⏭️' },
  REFUSED: { label: 'Refused by risk rules', tone: 'red', icon: '⛔' },
  WINDOW_CLOSED: { label: 'Entry window closed', tone: 'muted', icon: '🔒' },
  PAUSED: { label: 'Paused', tone: 'amber', icon: '⏸️' },
};

export function statusOf(s) {
  return STATUS[s] || { label: s || 'No decision yet', tone: 'muted', icon: '📅' };
}

/** Legs of a backtest trade label ("SELL 195 NIFTY 2025-12-02 26250CE") in the paper-trade shape. */
export function legFromLabel(label, entry, exit) {
  const m = String(label).match(/^(BUY|SELL)\s+(\d+)\s+\S+\s+(\S+)\s+(\d+)(CE|PE)$/);
  if (!m) return null;
  return { side: m[1], qty: Number(m[2]), expiry: m[3], strike: Number(m[4]), type: m[5], entry, exit };
}

/** A backtest trade in the same shape the paper trades API returns. */
export function fromBacktestTrade(t, i) {
  const legs = (t.legs || []).map((l, k) => legFromLabel(l, t.entryPrices?.[k], t.exitPrices?.[k])).filter(Boolean);
  return {
    id: `bt-${i}`, backtest: true, underlying: t.reference, entryTime: t.entryTime, exitTime: t.exitTime,
    exitReason: t.exitReason, netPnl: t.netPnl, grossPnl: t.grossPnl, charges: t.charges, reason: t.entryReason,
    plannedRisk: t.rMultiple ? Math.round(t.netPnl / t.rMultiple) : null,
    bestPnl: t.meta?.bestPnl, worstPnl: t.meta?.worstPnl, meta: t.meta || {}, legs,
  };
}

/** P&L at expiry of option legs if NIFTY settles at {@code s}. */
export function payoffAt(legs, s) {
  return legs.reduce((sum, l) => {
    const intrinsic = l.type === 'CE' ? Math.max(0, s - l.strike) : Math.max(0, l.strike - s);
    return sum + (l.side === 'SELL' ? Number(l.entry) - intrinsic : intrinsic - Number(l.entry)) * l.qty;
  }, 0);
}
