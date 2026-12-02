import { Pill } from '../ui';
import { inr } from '../../lib/format';
import { statusOf } from './decision';

// Today's verdict, the day-type checklist and the trade it would place.
export default function DecisionPanel({ decision, nextExpiry }) {
  const d = decision || {};
  const st = statusOf(d.status);
  const checks = d.checks || [];
  const c = d.candidate;
  return (
    <section className="panel panel-pad">
      <div className="flex items-center justify-between gap-2 mb-1">
        <h3 className="font-bold t-text text-[15px]">Today&apos;s decision</h3>
        {d.time && <span className="text-xs t-muted num">as of {String(d.time).slice(0, 5)}</span>}
      </div>
      <div className="flex items-center gap-3 mt-2">
        <div className="text-3xl">{st.icon}</div>
        <div className="min-w-0">
          <Pill tone={st.tone} live={['WAITING', 'READY', 'ENTRY'].includes(d.status)}>{st.label}</Pill>
          <div className="text-sm t-2 mt-1">{d.reason || (nextExpiry ? `Next expiry ${nextExpiry.date} (${nextExpiry.tradingDaysAway} trading days)` : 'Waiting for the first market minute.')}</div>
        </div>
      </div>
      {d.dayType && (
        <div className="mt-3 text-xs t-muted">Day type: <b className="t-text">{d.dayType}</b>{d.why ? ` · ${d.why}` : ''}</div>
      )}
      {checks.length > 0 && (
        <ul className="mt-4 space-y-2">
          {checks.map((k) => (
            <li key={k.name} className="flex items-center justify-between gap-3 panel-2 px-3 py-2">
              <div className="flex items-center gap-2 min-w-0">
                <span className={k.pass ? 't-green' : 't-red'}>{k.pass ? '✔' : '✖'}</span>
                <span className="text-sm t-text truncate">{k.name}</span>
              </div>
              <div className="text-right text-xs num shrink-0">
                <div className="t-text font-semibold">{k.value}</div>
                <div className="t-muted">{k.limit}</div>
              </div>
            </li>
          ))}
        </ul>
      )}
      {c && (
        <div className="mt-4 panel-2 p-3">
          <div className="label mb-2">{d.status === 'TRADED' ? 'Trade placed' : 'Trade it would place now'}</div>
          <div className="grid grid-cols-2 gap-x-4 gap-y-1 text-sm num">
            <span className="t-muted">Put wing / short</span><span className="t-text text-right">{c.longPut} / <b>{c.shortPut}</b> PE</span>
            <span className="t-muted">Call short / wing</span><span className="t-text text-right"><b>{c.shortCall}</b> / {c.longCall} CE</span>
            <span className="t-muted">Credit</span><span className="t-text text-right">₹{c.credit} × {c.qty} ({c.lots} lots)</span>
            <span className="t-muted">Target / stop</span><span className="text-right"><span className="t-green">+{inr(c.target)}</span> / <span className="t-red">−{inr(c.risk)}</span></span>
            <span className="t-muted">NIFTY stops</span><span className="t-text text-right">{Math.round(c.stopBelow)} – {Math.round(c.stopAbove)}</span>
          </div>
        </div>
      )}
    </section>
  );
}
