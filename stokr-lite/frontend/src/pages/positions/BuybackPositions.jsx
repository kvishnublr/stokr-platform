// Positions › Buybacks: live NSE buyback tracker + paper positions + 2026 real-price replay proof.
// Paper only; never fabricates buyback prices (auto-synced offers show NEEDS PRICE until verified from the NSE PDF).
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel } from '../../components/ui';
import { inr, num } from '../../lib/format';
import { AnimatedNumber } from '../mispricing/MonitorVisuals';
import { PHASE, PositionCard, daysTo, short, signed, tone } from '../buybacks/shared';

const isAdmin = () => {
  try {
    return JSON.parse(atob(localStorage.getItem('token').split('.')[1])).role === 'ADMIN';
  } catch {
    return false;
  }
};

const LIVE_PHASES = ['BUY_DAY', 'BEFORE', 'DATES_MISSING', 'SELL_DUE', 'HOLDING'];

function statusBadge(o) {
  const bb = Number(o.buyback_price || 0);
  if (bb <= 0) {
    return { label: 'NEEDS PRICE', color: '#f59e0b', sub: 'verify NSE PDF' };
  }
  const ph = PHASE[o.phase] || PHASE.DATES_MISSING;
  const d = daysTo(o.buyBy);
  return {
    label: `${ph.label}${o.phase === 'BEFORE' && d != null ? ` · in ${d}d` : ''}`,
    color: ph.color,
    sub: o.verified ? 'verified' : 'unverified',
  };
}

function replayTotals(histOffers) {
  const keys = ['LAST_DAY', 'EARLY', 'RUNUP', 'AUTO'];
  const acc = Object.fromEntries(keys.map((k) => [k, { net: 0, count: 0, wins: 0, taken: 0 }]));
  const rows = [];
  for (const o of histOffers) {
    const c = o.check;
    if (!c || c.error || !c.strategies || Number(o.buyback_price || 0) <= 0) continue;
    rows.push(o);
    for (const k of keys) {
      const st = c.strategies[k];
      if (!st) continue;
      acc[k].net += Number(st.net || 0);
      acc[k].count += 1;
      if (k === 'AUTO') {
        if (st.taken) {
          acc[k].taken += 1;
          if (Number(st.net || 0) > 0) acc[k].wins += 1;
        }
      } else if (Number(st.net || 0) > 0) {
        acc[k].wins += 1;
      }
    }
  }
  return { acc, rows };
}

export default function BuybackPositions() {
  const admin = isAdmin();
  const qc = useQueryClient();
  const [showAllOffers, setShowAllOffers] = useState(false);
  const [actionMsg, setActionMsg] = useState(null);

  const paperQ = useQuery({
    queryKey: ['buyback-paper'],
    queryFn: () => client.get('/buybacks/paper').then((r) => r.data),
    refetchInterval: 30000,
  });
  const offersQ = useQuery({
    queryKey: ['buybacks'],
    queryFn: () => client.get('/buybacks').then((r) => r.data),
    refetchInterval: 30000,
  });
  const histQ = useQuery({
    queryKey: ['buyback-history'],
    queryFn: () => client.get('/buybacks/history').then((r) => r.data),
    refetchInterval: 120000,
  });

  const invalidateAll = () => {
    qc.invalidateQueries({ queryKey: ['buyback-paper'] });
    qc.invalidateQueries({ queryKey: ['buybacks'] });
    qc.invalidateQueries({ queryKey: ['buyback-history'] });
  };

  const syncMut = useMutation({
    mutationFn: () => client.post('/admin/buybacks/sync').then((r) => r.data),
    onSuccess: (res) => {
      const s = res?.sync || {};
      setActionMsg(
        s.error
          ? { ok: false, text: `NSE sync warning: ${s.error}` }
          : { ok: true, text: `NSE synced at ${s.syncedAt || 'now'} · CA +${s.caAdded ?? 0} (upd ${s.caUpdated ?? 0}) · Ann +${s.annAdded ?? 0} (upd ${s.annUpdated ?? 0})` },
      );
      invalidateAll();
    },
    onError: (e) => setActionMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
  });

  const runMut = useMutation({
    mutationFn: () => client.post('/admin/buybacks/run').then((r) => r.data),
    onSuccess: (res) => {
      const done = res?.done || [];
      setActionMsg({ ok: true, text: done.length ? `Check done: ${done.join('; ')}` : 'Check done: nothing due right now.' });
      invalidateAll();
    },
    onError: (e) => setActionMsg({ ok: false, text: String(e?.response?.data?.message || e?.message || e) }),
  });

  const d = paperQ.data || {};
  const s = d.summary || {};
  const rows = d.positions || [];
  const open = rows.filter((r) => r.status === 'OPEN');
  const openMark = open.reduce((a, r) => a + Number(r.markNet || 0), 0);

  const allOffers = offersQ.data?.offers || [];
  const liveOffers = allOffers
    .filter((o) => LIVE_PHASES.includes(o.phase))
    .sort((a, b) => LIVE_PHASES.indexOf(a.phase) - LIVE_PHASES.indexOf(b.phase));
  const needsPriceCount = liveOffers.filter((o) => Number(o.buyback_price || 0) <= 0).length;
  const visibleOffers = showAllOffers ? allOffers : liveOffers;

  const { acc: replayAcc, rows: replayRows } = replayTotals(histQ.data?.offers || []);
  const lastDayNet = replayAcc.LAST_DAY.net;
  const lastSync = d.lastSync || offersQ.data?.lastSync;

  const tiles = [
    ['Settled result', Number(s.net || 0), `${s.wins ?? 0} of ${s.settled ?? 0} profitable · ${s.skipped ?? 0} skipped`, true],
    ['Open paper (marked)', openMark, `${open.length} held · ${inr(s.capital_in_use)} in use`, true],
    ['Upcoming / live offers', liveOffers.length, needsPriceCount ? `${needsPriceCount} need price from NSE PDF` : `${allOffers.length} total tracked`, false],
    ['Replay net (LAST_DAY)', lastDayNet, replayAcc.LAST_DAY.count ? `${replayAcc.LAST_DAY.wins}/${replayAcc.LAST_DAY.count} wins on real Kite prices` : 'enter verified prices to replay', true],
  ];

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3">
        {tiles.map(([k, v, sub, money], i) => (
          <div key={k} className="rounded-2xl p-4 mp-up" style={{ animationDelay: `${i * 60}ms`, background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
            <div className="label">{k}</div>
            <div className="text-2xl font-extrabold num mt-1" style={{ color: money ? tone(v) : 'var(--text)' }}>
              {money ? <AnimatedNumber value={v} format={(x) => signed(Math.round(x))} /> : v}
            </div>
            <div className="text-[11px] t-muted">{sub}</div>
          </div>
        ))}
      </div>

      <Panel
        title="Upcoming & recently announced buybacks"
        right={(
          <div className="flex flex-wrap items-center gap-2">
            {admin && (
              <>
                <button
                  type="button"
                  onClick={() => syncMut.mutate()}
                  disabled={syncMut.isPending}
                  className="text-[11px] font-bold px-2.5 py-1 rounded-lg border cursor-pointer disabled:opacity-50"
                  style={{ borderColor: 'var(--panel-border)', background: 'var(--panel-2)', color: 'var(--text)' }}
                >
                  {syncMut.isPending ? 'Syncing NSE…' : 'Sync NSE Now'}
                </button>
                <button
                  type="button"
                  onClick={() => runMut.mutate()}
                  disabled={runMut.isPending}
                  className="text-[11px] font-bold px-2.5 py-1 rounded-lg border cursor-pointer disabled:opacity-50"
                  style={{ borderColor: 'var(--panel-border)', background: 'var(--panel-2)', color: 'var(--text)' }}
                >
                  {runMut.isPending ? 'Checking…' : 'Run Check Now'}
                </button>
              </>
            )}
            <button
              type="button"
              onClick={() => setShowAllOffers((x) => !x)}
              className="text-[11px] font-bold px-2.5 py-1 rounded-lg border cursor-pointer"
              style={{ borderColor: 'var(--panel-border)', background: showAllOffers ? 'var(--accent)' : 'var(--panel-2)', color: showAllOffers ? '#fff' : 'var(--text)' }}
            >
              {showAllOffers ? `Live only (${liveOffers.length})` : `Show all (${allOffers.length})`}
            </button>
            <Link to="/buybacks" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>All offers →</Link>
          </div>
        )}
      >
        <div className="text-[11px] t-muted mb-3 flex flex-wrap gap-x-4 gap-y-1">
          <span>Auto-synced read-only from official NSE Corporate Actions &amp; Announcements (never guesses buyback prices).</span>
          <span>Last check: <b>{d.lastRun || 'not run yet'}</b>.</span>
          {lastSync?.syncedAt && (
            <span>
              Last NSE sync: <b>{lastSync.syncedAt}</b> (CA +{lastSync.caAdded ?? 0}, Ann +{lastSync.annAdded ?? 0}{lastSync.error ? `, err: ${lastSync.error}` : ''}).
            </span>
          )}
        </div>

        {actionMsg && (
          <div
            className="text-xs rounded-xl px-3 py-2 mb-3 font-medium"
            style={{
              background: actionMsg.ok ? 'rgba(16,185,129,0.12)' : 'rgba(244,63,94,0.12)',
              color: actionMsg.ok ? 'var(--green)' : 'var(--red)',
              border: `1px solid ${actionMsg.ok ? 'rgba(16,185,129,0.3)' : 'rgba(244,63,94,0.3)'}`,
            }}
          >
            {actionMsg.text}
          </div>
        )}

        {offersQ.isLoading ? (
          <Empty>Loading NSE buyback offers…</Empty>
        ) : !visibleOffers.length ? (
          <Empty>No active or upcoming buybacks right now. Click “Show all” to inspect past offers or “Sync NSE Now” to check official filings.</Empty>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-xs">
              <thead>
                <tr className="text-left t-muted border-b" style={{ borderColor: 'var(--panel-border)' }}>
                  <th className="py-2 pr-3 font-bold">Stock / Filing</th>
                  <th className="py-2 pr-3 font-bold">Status</th>
                  <th className="py-2 pr-3 font-bold">Buy By / Record</th>
                  <th className="py-2 pr-3 font-bold text-right">Buyback Price</th>
                  <th className="py-2 pr-3 font-bold text-right">Live LTP</th>
                  <th className="py-2 pr-3 font-bold text-right">Gap %</th>
                  <th className="py-2 pr-3 font-bold text-right">Exp. Net</th>
                  <th className="py-2 font-bold text-right">Worst Case</th>
                </tr>
              </thead>
              <tbody>
                {visibleOffers.map((o) => {
                  const badge = statusBadge(o);
                  const bb = Number(o.buyback_price || 0);
                  const ltp = o.ltp != null && Number(o.ltp) > 0 ? Number(o.ltp) : null;
                  const gap = bb > 0 && ltp ? ((bb - ltp) / ltp) * 100 : null;
                  const expNet = o.calc?.expected?.net;
                  const worstNet = o.calc?.worst?.net;
                  const dLeft = daysTo(o.buyBy);
                  return (
                    <tr key={o.id} className="border-b last:border-b-0" style={{ borderColor: 'var(--panel-border)' }}>
                      <td className="py-2.5 pr-3 align-top">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="font-extrabold t-text">{o.symbol}</span>
                          {o.source_url && (
                            <a
                              href={o.source_url}
                              target="_blank"
                              rel="noreferrer"
                              className="text-[10px] font-bold px-1.5 py-0.5 rounded"
                              style={{ background: 'rgba(14,165,233,0.14)', color: '#0ea5e9' }}
                            >
                              NSE PDF ↗
                            </a>
                          )}
                        </div>
                        <div className="text-[11px] t-muted truncate max-w-[230px]">{o.company}</div>
                      </td>
                      <td className="py-2.5 pr-3 align-top">
                        <span
                          className="inline-block text-[10px] font-extrabold px-2 py-0.5 rounded-full whitespace-nowrap"
                          style={{ background: `color-mix(in srgb, ${badge.color} 16%, transparent)`, color: badge.color }}
                        >
                          {badge.label}
                        </span>
                        <div className="text-[10px] t-muted mt-0.5">{badge.sub}</div>
                      </td>
                      <td className="py-2.5 pr-3 align-top whitespace-nowrap num">
                        <div className="font-bold t-text">{o.buyBy ? short(o.buyBy) : 'TBA'}{dLeft != null && dLeft >= 0 ? ` (${dLeft}d)` : ''}</div>
                        <div className="text-[10px] t-muted">
                          {o.record_date ? `Rec ${short(o.record_date)}` : o.announce_date ? `Ann ${short(o.announce_date)}` : 'dates pending'}
                        </div>
                      </td>
                      <td className="py-2.5 pr-3 align-top text-right num whitespace-nowrap">
                        {bb > 0 ? <span className="font-bold t-text">₹{num(bb, 2)}</span> : <span className="text-[11px] font-semibold" style={{ color: '#f59e0b' }}>Verify PDF</span>}
                      </td>
                      <td className="py-2.5 pr-3 align-top text-right num whitespace-nowrap">
                        {ltp ? `₹${num(ltp, 2)}` : <span className="t-muted">—</span>}
                      </td>
                      <td className="py-2.5 pr-3 align-top text-right num whitespace-nowrap" style={{ color: gap == null ? 'var(--muted)' : gap > 0 ? 'var(--green)' : 'var(--red)' }}>
                        {gap != null ? `${gap > 0 ? '+' : ''}${num(gap, 1)}%` : '—'}
                      </td>
                      <td className="py-2.5 pr-3 align-top text-right num whitespace-nowrap font-bold" style={{ color: tone(expNet) }}>
                        {expNet != null ? signed(Math.round(expNet)) : <span className="t-muted font-normal">—</span>}
                      </td>
                      <td className="py-2.5 align-top text-right num whitespace-nowrap" style={{ color: tone(worstNet) }}>
                        {worstNet != null ? signed(Math.round(worstNet)) : <span className="t-muted">—</span>}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      <Panel title="Paper positions" right={<Link to="/buybacks" className="text-xs font-bold" style={{ color: 'var(--accent)' }}>Manage / enter price →</Link>}>
        <div className="text-xs t-muted mb-3">
          Bought automatically 15:15–15:25 on the last trading day before the record date when verified, entitlement/acceptance is entered, expected net ≥ ₹1,000, and worst-case loss stays within −₹5,000 (≈₹2 lakh at the ask).
        </div>
        {paperQ.isLoading ? (
          <Empty>Loading…</Empty>
        ) : !rows.length ? (
          <Empty>
            No live paper positions yet — earlier 2026 offers were seeded after their buy-by dates. Open an upcoming offer’s NSE PDF above, click “All offers →” to enter the verified buyback price, and the scheduler will evaluate it automatically on the buy day.
          </Empty>
        ) : (
          <div className="grid xl:grid-cols-2 gap-3">{rows.map((p) => <PositionCard key={p.id} p={p} />)}</div>
        )}
      </Panel>

      <Panel title="2026 real-price replay proof" right={<span className="text-[11px] t-muted">Kite daily OHLC · ₹2L small-holder sizing · post charges &amp; tax</span>}>
        {histQ.isLoading ? (
          <Empty>Replaying past verified offers on real daily prices…</Empty>
        ) : !replayRows.length ? (
          <Empty>No past verified offers with Kite price replay yet. Enter verified buyback prices for past 2026 offers on the Buybacks page to see real strategy comparisons.</Empty>
        ) : (
          <div className="space-y-3">
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-2.5">
              {[
                ['LAST_DAY', 'Buy 1d before rec, tender', replayAcc.LAST_DAY],
                ['AUTO', 'LAST_DAY only when plan > 0', replayAcc.AUTO],
                ['EARLY', 'Buy after ann, trim to ₹2L', replayAcc.EARLY],
                ['RUNUP', 'Buy after ann, sell pre-rec', replayAcc.RUNUP],
              ].map(([k, desc, st]) => (
                <div key={k} className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
                  <div className="text-[10px] font-extrabold tracking-wider t-muted">{k}</div>
                  <div className="text-lg font-black num mt-0.5" style={{ color: tone(st.net) }}>{signed(Math.round(st.net))}</div>
                  <div className="text-[10px] t-muted">
                    {k === 'AUTO' ? `${st.taken}/${st.count} taken · ${st.wins} wins` : `${st.wins}/${st.count} profitable`} · {desc}
                  </div>
                </div>
              ))}
            </div>
            <div className="overflow-x-auto">
              <table className="w-full text-xs">
                <thead>
                  <tr className="text-left t-muted border-b" style={{ borderColor: 'var(--panel-border)' }}>
                    <th className="py-1.5 pr-3 font-bold">Offer</th>
                    <th className="py-1.5 pr-3 font-bold">Record</th>
                    <th className="py-1.5 pr-3 font-bold text-right">BB Price</th>
                    <th className="py-1.5 pr-3 font-bold text-right">Entry → Exit</th>
                    <th className="py-1.5 pr-3 font-bold text-right">LAST_DAY</th>
                    <th className="py-1.5 pr-3 font-bold text-right">AUTO</th>
                    <th className="py-1.5 pr-3 font-bold text-right">EARLY</th>
                    <th className="py-1.5 font-bold text-right">RUNUP</th>
                  </tr>
                </thead>
                <tbody>
                  {replayRows.map((o) => {
                    const c = o.check;
                    const st = c.strategies || {};
                    return (
                      <tr key={o.id} className="border-b last:border-b-0" style={{ borderColor: 'var(--panel-border)' }}>
                        <td className="py-2 pr-3 font-bold t-text">{o.symbol}</td>
                        <td className="py-2 pr-3 t-muted whitespace-nowrap">{short(o.record_date)}</td>
                        <td className="py-2 pr-3 text-right num">₹{num(o.buyback_price, 0)}</td>
                        <td className="py-2 pr-3 text-right num whitespace-nowrap t-muted">₹{num(c.entry, 0)} → ₹{num(c.exit, 0)}</td>
                        <td className="py-2 pr-3 text-right num font-bold" style={{ color: tone(st.LAST_DAY?.net) }}>{signed(Math.round(st.LAST_DAY?.net || 0))}</td>
                        <td className="py-2 pr-3 text-right num" style={{ color: st.AUTO?.taken ? tone(st.AUTO?.net) : 'var(--muted)' }}>
                          {st.AUTO?.taken ? signed(Math.round(st.AUTO?.net || 0)) : 'skipped'}
                        </td>
                        <td className="py-2 pr-3 text-right num" style={{ color: st.EARLY ? tone(st.EARLY.net) : 'var(--muted)' }}>
                          {st.EARLY ? signed(Math.round(st.EARLY.net)) : '—'}
                        </td>
                        <td className="py-2 text-right num" style={{ color: st.RUNUP ? tone(st.RUNUP.net) : 'var(--muted)' }}>
                          {st.RUNUP ? signed(Math.round(st.RUNUP.net)) : '—'}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </Panel>
    </div>
  );
}
