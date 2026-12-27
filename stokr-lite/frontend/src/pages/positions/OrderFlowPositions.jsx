// Positions › Order flow: supply / demand on NIFTY and BANKNIFTY futures with order-flow confirmation. PAPER ONLY.
// Live bias (price + open interest), the day's levels as a ladder, buying vs selling, the open paper trade, today's
// decisions, every paper trade, the fixed rules, and a backtest of those rules on Kite history.
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import client from '../../api/client';
import { Empty, Panel, Pill } from '../../components/ui';
import { inr, num, pnlClass } from '../../lib/format';

const BIAS = {
  LONG_BUILDUP: ['New buyers entering', 'var(--green, #16a34a)'],
  SHORT_COVERING: ['Sellers exiting', 'var(--green, #16a34a)'],
  SHORT_BUILDUP: ['New sellers entering', 'var(--red, #dc2626)'],
  LONG_UNWINDING: ['Buyers exiting', 'var(--red, #dc2626)'],
  NEUTRAL: ['No clear side', 'var(--muted, #64748b)'],
};

function signed(v) {
  const n = Number(v || 0);
  return (n > 0 ? '+' : n < 0 ? '−' : '') + inr(Math.abs(n)).replace('-', '');
}

function Tile({ label, value, sub, money }) {
  const n = Number(value || 0);
  return (
    <div className="rounded-2xl p-4" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
      <div className="label">{label}</div>
      <div className={`text-2xl font-extrabold num mt-1 ${money ? pnlClass(n) : ''}`}>{money ? signed(n) : value}</div>
      <div className="text-[11px] t-muted">{sub}</div>
    </div>
  );
}

function FlowBar({ buy, sell }) {
  const t = Number(buy || 0) + Number(sell || 0);
  const pb = t ? (Number(buy) / t) * 100 : 50;
  return (
    <div>
      <div className="flex justify-between text-[11px] t-muted mb-1">
        <span>Buying {t ? Math.round(pb) : '–'}%</span>
        <span>Selling {t ? Math.round(100 - pb) : '–'}%</span>
      </div>
      <div className="h-2.5 rounded-full overflow-hidden flex" style={{ background: 'var(--panel-border)' }}>
        <div style={{ width: `${pb}%`, background: '#16a34a' }} />
        <div style={{ width: `${100 - pb}%`, background: '#dc2626' }} />
      </div>
      <div className="text-[10px] t-muted mt-1">Estimated from ~1 s snapshots (not every trade)</div>
    </div>
  );
}

function Ladder({ levels, ltp, open }) {
  if (!levels?.length) return <div className="text-xs t-muted">Levels load at the open (previous day from Kite).</div>;
  const rows = [...levels];
  const px = Number(ltp || 0);
  let placed = false;
  const out = [];
  rows.forEach((l) => {
    if (!placed && px && px >= l.price) {
      out.push({ me: true });
      placed = true;
    }
    out.push(l);
  });
  if (!placed && px) out.push({ me: true });
  return (
    <div className="space-y-0.5 text-xs">
      {out.map((l, i) => l.me ? (
        <div key={`me${i}`} className="flex justify-between px-2 py-1 rounded font-bold" style={{ background: 'var(--accent)', color: 'white' }}>
          <span>Price now</span><span className="num">{num(px)}</span>
        </div>
      ) : (
        <div key={l.name + i} className="flex justify-between px-2 py-0.5 rounded" style={{ background: 'var(--panel-2)' }}>
          <span className="t-muted">{l.name}{open && open.level === l.name ? ' · entry level' : ''}</span>
          <span className="num">{num(l.price)}</span>
        </div>
      ))}
    </div>
  );
}

function Instrument({ x }) {
  const [label, color] = BIAS[x.bias] || BIAS.NEUTRAL;
  const o = x.open;
  return (
    <div className="rounded-2xl p-4 space-y-3" style={{ background: 'var(--panel)', border: '1px solid var(--panel-border)' }}>
      <div className="flex items-start justify-between gap-2">
        <div>
          <div className="text-lg font-extrabold t-text">{x.symbol} <span className="text-xs t-muted font-normal">{x.contract || '—'} · lot {x.lot || '—'}</span></div>
          <div className="text-2xl font-extrabold num">{x.ltp ? num(x.ltp) : '—'}</div>
          <div className="text-[11px] t-muted">bid {x.bid ? num(x.bid) : '—'} · ask {x.ask ? num(x.ask) : '—'} · VWAP {x.vwap ? num(x.vwap) : '—'}</div>
        </div>
        <div className="text-right">
          <div className="text-[10px] t-muted uppercase tracking-wide">Last 15 min (price + OI)</div>
          <div className="font-bold text-sm" style={{ color }}>{label}</div>
          <div className="text-[10px] t-muted">{x.bias || 'NEUTRAL'}</div>
        </div>
      </div>
      <FlowBar buy={x.dayBuyVol} sell={x.daySellVol} />
      {o ? (
        <div className="rounded-xl p-3" style={{ background: 'var(--panel-2)', border: '1px solid var(--accent)' }}>
          <div className="flex justify-between text-sm font-bold">
            <span>{o.side} at {o.level}</span>
            <span className={pnlClass(o.unrealized)}>{o.unrealized != null ? signed(o.unrealized) : '—'}</span>
          </div>
          <div className="text-[11px] t-muted num">entry {num(o.entry)} · stop {num(o.stop)} · target {num(o.target)} · now {o.mark ? num(o.mark) : '—'}</div>
        </div>
      ) : (
        <div className="text-xs t-muted">No open trade. Trades today: {x.tradesToday || 0} of 2{x.lossesToday ? ' · stopped after a loss' : ''}.</div>
      )}
      {x.lastDecision && (
        <div className="text-[11px]"><span className="t-muted">Last at a level ({x.lastDecision.at}):</span> <b>{x.lastDecision.status}</b> — {x.lastDecision.reason}</div>
      )}
      <div>
        <div className="label mb-1">Levels (supply above, demand below)</div>
        <Ladder levels={x.levels} ltp={x.ltp} open={o} />
        {x.levelsNote && <div className="text-[10px] t-muted mt-1">{x.levelsNote}</div>}
      </div>
    </div>
  );
}

function Backtest() {
  const [run, setRun] = useState(false);
  const q = useQuery({ queryKey: ['flow-backtest'], queryFn: () => client.get('/flow/backtest?days=45', { timeout: 300000 }).then((r) => r.data), enabled: run, staleTime: 30 * 60000 });
  const r = q.data?.rules;
  const w = q.data?.withoutOiRule;
  return (
    <Panel title="Backtest of these rules (Kite history, last 45 days)" right={!run && <button className="btn" onClick={() => setRun(true)}>Run backtest</button>}>
      {!run ? <div className="text-xs t-muted">Replays the exact rules on the current near-month futures' minute candles with open interest. Takes up to a minute.</div>
        : q.isLoading ? <Empty>Running… fetching Kite candles</Empty>
          : q.isError ? <Empty>Backtest failed (Zerodha must be connected).</Empty> : (
            <div className="space-y-3">
              <div className="grid grid-cols-2 md:grid-cols-5 gap-2">
                <Tile label="Net after charges" value={r.net} money sub={`${r.trades} trades · ${r.daysTested} index-days (2 indices)`} />
                <Tile label="Win rate" value={r.winRatePct != null ? `${r.winRatePct}%` : '—'} sub={`${r.wins} won`} />
                <Tile label="Profit factor" value={r.profitFactor ?? '—'} sub="gross win ÷ gross loss" />
                <Tile label="Max drawdown" value={inr(r.maxDrawdown)} sub={`worst day ${inr(r.worstDay)}`} />
                <Tile label="Without OI rule" value={w?.net} money sub={`${w?.trades} trades, ${w?.winRatePct ?? '—'}% won (comparison only)`} />
              </div>
              <div className="text-[11px] t-muted">{q.data.note}</div>
              {r.trades_list?.length > 0 && (
                <div className="overflow-x-auto">
                  <table className="table-crystal text-xs">
                    <thead><tr><th>Day</th><th>Index</th><th>Side</th><th>Level</th><th>Entry</th><th>Exit</th><th>Why</th><th className="text-right">Net</th></tr></thead>
                    <tbody>
                      {[...r.trades_list].reverse().map((t, i) => (
                        <tr key={i}>
                          <td>{t.day}</td><td>{t.symbol}</td><td>{t.side > 0 ? 'LONG' : 'SHORT'}</td><td>{t.level}</td>
                          <td className="num">{num(t.entry)}</td><td className="num">{num(t.exit)}</td><td>{t.exitReason}</td>
                          <td className={`num text-right ${pnlClass(t.net)}`}>{signed(t.net)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          )}
    </Panel>
  );
}

export default function OrderFlowPositions() {
  const st = useQuery({ queryKey: ['flow-status'], queryFn: () => client.get('/flow/status').then((r) => r.data), refetchInterval: 3000 });
  const tr = useQuery({ queryKey: ['flow-trades'], queryFn: () => client.get('/flow/trades?days=60').then((r) => r.data), refetchInterval: 15000 });
  const dc = useQuery({ queryKey: ['flow-decisions'], queryFn: () => client.get('/flow/decisions').then((r) => r.data), refetchInterval: 15000 });
  const d = st.data || {};
  const s = d.summary || {};
  const trades = tr.data || [];
  const today = new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Kolkata' });
  const todayNet = trades.filter((t) => String(t.day).startsWith(today) && t.status === 'CLOSED').reduce((a, t) => a + Number(t.net || 0), 0);
  const openNow = (d.instruments || []).reduce((a, x) => a + Number(x.open?.unrealized || 0), 0);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs">
        <Pill tone="accent">{d.paperTrades ? 'PAPER' : 'RECORD ONLY'}</Pill>
        <Pill tone={d.feedLive ? 'green' : 'muted'} live={d.feedLive}>{d.feedLive ? 'Feed live' : 'Feed idle'}</Pill>
        <span className="t-muted">{d.marketOpen ? 'Market open' : 'Market closed'} · one lot each · nothing places orders</span>
        {d.problem && <span className="text-red-500">{d.problem}</span>}
      </div>
      {d.paperTrades === false && (
        <div className="rounded-xl p-3 text-xs" style={{ background: 'var(--panel-2)', border: '1px solid var(--panel-border)' }}>
          <b>Record only.</b> No rule set passed the variant test (profitable in both Oct–Nov and December after charges), so this
          book takes no paper trades. It keeps recording real tick-by-tick buying and selling, and logs a full setup as a SIGNAL with
          its entry, stop and target, so a new rule (e.g. absorption) can be tested on real data later.
        </div>
      )}
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        <Tile label="All paper trades" value={s.net} money sub={`${s.trades || 0} closed · ${s.wins || 0} won${s.since ? ` · since ${s.since}` : ''}`} />
        <Tile label="Today (closed)" value={todayNet} money sub="after charges" />
        <Tile label="Open now" value={openNow} money sub={`${s.open || 0} open`} />
        <Tile label="Win rate" value={s.trades ? `${Math.round((100 * s.wins) / s.trades)}%` : '—'} sub="needs 30+ trades to mean anything" />
      </div>
      <div className="grid xl:grid-cols-2 gap-3">
        {(d.instruments || []).length ? d.instruments.map((x) => <Instrument key={x.symbol} x={x} />)
          : <Empty>{st.isLoading ? 'Loading…' : 'Starts at 09:10 on trading days (needs Zerodha connected).'}</Empty>}
      </div>
      <Panel title="Paper trades">
        {!trades.length ? <Empty>No paper trades yet. Entries 09:45–14:45 only when every rule agrees, so many days will have none.</Empty> : (
          <div className="overflow-x-auto">
            <table className="table-crystal text-xs">
              <thead><tr><th>Day</th><th>Index</th><th>Side</th><th>Level</th><th>Entry</th><th>Stop</th><th>Target</th><th>Exit</th><th>Why</th><th className="text-right">Charges</th><th className="text-right">Net</th></tr></thead>
              <tbody>
                {trades.map((t) => (
                  <tr key={t.id}>
                    <td>{String(t.day).slice(0, 10)} {String(t.entry_at).slice(11, 16)}</td><td>{t.symbol}</td><td>{t.side > 0 ? 'LONG' : 'SHORT'}</td><td>{t.level}</td>
                    <td className="num">{num(t.entry)}</td><td className="num">{num(t.initial_stop)}</td><td className="num">{num(t.target)}</td>
                    <td className="num">{t.exit != null ? num(t.exit) : 'open'}</td><td>{t.exit_reason || '—'}</td>
                    <td className="num text-right">{t.charges != null ? inr(t.charges) : '—'}</td>
                    <td className={`num text-right ${pnlClass(t.net)}`}>{t.net != null ? signed(t.net) : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>
      <Panel title="Today at the levels">
        {!(dc.data || []).length ? <Empty>Nothing reached a level with a decision yet today.</Empty> : (
          <div className="space-y-1 text-xs max-h-72 overflow-y-auto">
            {dc.data.map((x, i) => (
              <div key={i} className="flex gap-2">
                <span className="t-muted num w-12">{String(x.ts).slice(11, 16)}</span>
                <span className="w-20">{x.symbol}</span>
                <span className={`w-16 font-bold ${x.status === 'TAKEN' || x.status === 'SIGNAL' ? 'text-green-600' : 't-muted'}`}>{x.status}</span>
                <span className="flex-1">{x.reason}</span>
              </div>
            ))}
          </div>
        )}
      </Panel>
      <Panel title="The rules (fixed before any result)">
        <div className="grid md:grid-cols-2 gap-x-6 gap-y-1 text-xs">
          {Object.entries(d.rules || {}).map(([k, v]) => (
            <div key={k}><span className="font-bold capitalize">{k}:</span> <span className="t-muted">{String(v)}</span></div>
          ))}
        </div>
      </Panel>
      <Backtest />
    </div>
  );
}
