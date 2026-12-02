// Small shared building blocks for the redesigned pages.
import { inr, pnlClass } from '../lib/format';

export function Panel({ title, right, children, className = '', pad = true }) {
  return (
    <section className={`panel ${pad ? 'panel-pad' : ''} ${className}`}>
      {(title || right) && (
        <div className="flex items-center justify-between gap-3 mb-3">
          {title && <h3 className="font-bold t-text text-[15px]">{title}</h3>}
          {right}
        </div>
      )}
      {children}
    </section>
  );
}

export function Stat({ label, value, sub, tone }) {
  const color = tone === 'green' ? 't-green' : tone === 'red' ? 't-red' : tone === 'amber' ? 't-amber' : 't-text';
  return (
    <div className="panel panel-pad">
      <div className="label">{label}</div>
      <div className={`text-2xl font-extrabold mt-1 num ${color}`}>{value}</div>
      {sub && <div className="text-xs t-muted mt-1">{sub}</div>}
    </div>
  );
}

export function Money({ v, className = '' }) {
  return <span className={`num font-bold ${pnlClass(v)} ${className}`}>{Number(v) > 0 ? '+' : ''}{inr(v)}</span>;
}

export function Pill({ tone = 'muted', children, live }) {
  return <span className={`pill pill-${tone}`}>{live && <span className="dot dot-live" />}{children}</span>;
}

export function Empty({ children }) {
  return <div className="text-sm t-muted py-6 text-center">{children}</div>;
}

export function Progress({ value, max, tone = 'accent' }) {
  const pct = Math.max(0, Math.min(100, max ? (value / max) * 100 : 0));
  const color = tone === 'red' ? 'var(--red)' : tone === 'amber' ? 'var(--amber)' : tone === 'green' ? 'var(--green)' : 'var(--accent)';
  return (
    <div className="bar-track"><div className="bar-fill" style={{ left: 0, width: `${pct}%`, background: color }} /></div>
  );
}
