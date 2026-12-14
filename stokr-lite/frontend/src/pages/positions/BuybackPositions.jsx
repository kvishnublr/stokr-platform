// Positions › Buybacks: every buyback paper position (bought automatically on the last trading day before the record date,
// or by hand), open ones marked to the live price, settled ones booked after charges and tax. Paper only.
import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel } from '../../components/ui';
import { inr } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';
import { PositionCard, signed, tone } from '../buybacks/shared';

export default function BuybackPositions() {
  const q = useQuery({ queryKey: ['buyback-paper'], queryFn: () => client.get('/buybacks/paper').then((r) => r.data), refetchInterval: 30000 });
  const d = q.data || {};
  const s = d.summary || {};
  const rows = d.positions || [];
  const open = rows.filter((r) => r.status === 'OPEN');
  const openMark = open.reduce((a, r) => a + Number(r.markNet || 0), 0);
  const tiles = [
    ['Settled result', Number(s.net || 0), `${s.wins ?? 0} of ${s.settled ?? 0} profitable`, true],
    ['Open now (marked)', openMark, `${open.length} held · ${inr(s.capital_in_use)} in use`, true],
    ['Skipped by the rules', Number(s.skipped || 0), 'buy day came, did not pay', false],
  ];
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
        {tiles.map(([k, v, sub, money], i) => (
          <div key={k} className="rounded-2xl p-4 mp-up" style={{ animationDelay: `${i * 70}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            <div className="label">{k}</div>
            <div className="text-2xl font-extrabold num mt-1" style={{ color: money ? tone(v) : 'var(--text)' }}>
              {money ? <AnimatedNumber value={v} format={(x) => signed(Math.round(x))} /> : v}
            </div>
            <div className="text-[11px] t-muted">{sub}</div>
          </div>
        ))}
      </div>
      <Panel title="Buyback paper positions" right={<Link to="/buybacks" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>All offers →</Link>}>
        <div className="text-xs t-muted mb-3">
          Bought automatically 15:15–15:25 on the last trading day before the record date when the expected case pays (≈₹2 lakh at the ask). The rest is sold on the
          payout day once the acceptance ratio is entered on the Buybacks page. {d.lastRun && <span>Last check: {d.lastRun}.</span>}
        </div>
        {q.isLoading ? <Empty>Loading…</Empty> : !rows.length ? (
          <Empty>No buyback positions yet. The next one is bought automatically on its buy day — add offers on the Buybacks page.</Empty>
        ) : (
          <div className="grid xl:grid-cols-2 gap-3">{rows.map((p) => <PositionCard key={p.id} p={p} />)}</div>
        )}
      </Panel>
    </div>
  );
}
