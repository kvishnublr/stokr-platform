import { useEffect, useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import client from '../../api/client';
import PageHeader from './PageHeader';
import { isAdmin, errorText, inr } from '../../lib/format';

function StrategyCard({ info, setting, admin }) {
  const qc = useQueryClient();
  const [enabled, setEnabled] = useState(setting?.enabled || false);
  const [text, setText] = useState(JSON.stringify(setting?.params || {}, null, 2));
  const [msg, setMsg] = useState(null);
  useEffect(() => { setEnabled(setting?.enabled || false); setText(JSON.stringify(setting?.params || {}, null, 2)); }, [setting]);

  const save = useMutation({
    mutationFn: () => {
      let params;
      try { params = JSON.parse(text || '{}'); } catch { throw new Error('Parameters must be valid JSON'); }
      return client.put(`/admin/core/strategies/${info.id}`, { enabled, params });
    },
    onSuccess: () => { setMsg('Saved. The live engine picks this up on its next minute.'); qc.invalidateQueries({ queryKey: ['core-settings'] }); },
    onError: (e) => setMsg(errorText(e)),
  });

  return (
    <div className="card-crystal p-5">
      <div className="flex items-start justify-between gap-3">
        <div>
          <h3 className="font-bold text-slate-800">{info.name}</h3>
          <p className="text-sm text-slate-500 mt-1">{info.description}</p>
        </div>
        <label className="flex items-center gap-2 text-sm font-semibold whitespace-nowrap">
          <input type="checkbox" disabled={!admin} checked={enabled} onChange={(e) => setEnabled(e.target.checked)} />
          {enabled ? 'Enabled (paper)' : 'Disabled'}
        </label>
      </div>
      <details className="mt-3">
        <summary className="text-sm font-semibold cursor-pointer">Parameter overrides (empty = defaults)</summary>
        <p className="text-xs text-slate-500 mt-1">Defaults: <code>{JSON.stringify(info.defaults)}</code></p>
        <textarea rows={6} disabled={!admin} className="input-crystal w-full mt-2 px-3 py-2 rounded-lg border border-slate-200 font-mono text-xs" value={text} onChange={(e) => setText(e.target.value)} />
      </details>
      {admin && (
        <div className="flex items-center gap-3 mt-3">
          <button onClick={() => save.mutate()} className="px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold">Save</button>
          {msg && <span className="text-sm text-slate-600">{msg}</span>}
        </div>
      )}
    </div>
  );
}

function RiskCard({ risk, admin }) {
  const qc = useQueryClient();
  const [r, setR] = useState(risk);
  const [msg, setMsg] = useState(null);
  useEffect(() => setR(risk), [risk]);
  const save = useMutation({
    mutationFn: () => client.put('/admin/core/risk', {
      ...r, capital: Number(r.capital), riskPerTradePct: Number(r.riskPerTradePct), maxDailyLossPct: Number(r.maxDailyLossPct),
      maxWeeklyLossPct: Number(r.maxWeeklyLossPct), maxOpenOptions: Number(r.maxOpenOptions), maxOpenEquity: Number(r.maxOpenEquity),
      maxEntriesPerDay: Number(r.maxEntriesPerDay), maxLotsPerTrade: Number(r.maxLotsPerTrade),
      maxMonthlyLossPct: Number(r.maxMonthlyLossPct), collateralYieldPct: Number(r.collateralYieldPct),
    }),
    onSuccess: () => { setMsg('Saved.'); qc.invalidateQueries({ queryKey: ['core-settings'] }); },
    onError: (e) => setMsg(errorText(e)),
  });
  if (!r) return null;
  const field = (k, label, step = 1, pct = false) => (
    <label className="text-sm font-semibold">{label}
      <input type="number" step={step} disabled={!admin} className="input-crystal w-full px-3 py-2 rounded-lg border border-slate-200 text-sm"
        value={pct ? Math.round(r[k] * 10000) / 100 : r[k]} onChange={(e) => setR({ ...r, [k]: pct ? Number(e.target.value) / 100 : e.target.value })} />
    </label>
  );
  return (
    <div className="card-crystal p-5">
      <h3 className="font-bold text-slate-800">Risk limits (one set for everything)</h3>
      <p className="text-sm text-slate-500 mt-1">
        Risk per trade {inr(r.capital * r.riskPerTradePct)} · daily stop {inr(r.capital * r.maxDailyLossPct)} · weekly stop {inr(r.capital * r.maxWeeklyLossPct)} · monthly stop {inr(r.capital * r.maxMonthlyLossPct)}.
        Hitting a stop closes open positions and blocks entries (the monthly stop: until next month).
      </p>
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mt-3">
        {field('capital', 'Capital ₹', 10000)}
        {field('riskPerTradePct', 'Risk per trade %', 0.05, true)}
        {field('maxDailyLossPct', 'Daily loss stop %', 0.1, true)}
        {field('maxWeeklyLossPct', 'Weekly loss stop %', 0.1, true)}
        {field('maxOpenOptions', 'Max open option positions')}
        {field('maxOpenEquity', 'Max open cash positions')}
        {field('maxEntriesPerDay', 'Max entries per day')}
        {field('maxLotsPerTrade', 'Max lots per trade')}
        {field('maxMonthlyLossPct', 'Monthly loss stop %', 0.1, true)}
        {field('collateralYieldPct', 'Collateral yield %/yr', 0.1, true)}
      </div>
      {admin && (
        <div className="flex items-center gap-3 mt-3">
          <button onClick={() => save.mutate()} className="px-4 py-2 rounded-lg bg-indigo-600 text-white text-sm font-bold">Save risk limits</button>
          {msg && <span className="text-sm text-slate-600">{msg}</span>}
        </div>
      )}
    </div>
  );
}

export default function StrategySettings() {
  const admin = isAdmin();
  const { data: strategies = [] } = useQuery({ queryKey: ['bt-strategies'], queryFn: () => client.get('/backtest/strategies').then((r) => r.data) });
  const { data: settings } = useQuery({ queryKey: ['core-settings'], queryFn: () => client.get('/core/settings').then((r) => r.data) });
  const byId = Object.fromEntries((settings?.strategies || []).map((s) => [s.strategyId, s]));
  return (
    <div>
      <PageHeader title="Strategies & Risk" subtitle="Enable a strategy only after its backtest passes. Everything runs in PAPER mode; no broker orders are placed." />
      {!admin && <div className="text-sm text-amber-700 mb-4">Only an admin can change these settings.</div>}
      <div className="space-y-4">
        <RiskCard risk={settings?.risk} admin={admin} />
        {strategies.map((s) => <StrategyCard key={s.id} info={s} setting={byId[s.id]} admin={admin} />)}
      </div>
    </div>
  );
}
