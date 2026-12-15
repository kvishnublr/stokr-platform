import { lazy, Suspense } from 'react';
import { Routes, Route, Navigate } from 'react-router-dom';
import Layout from './components/Layout';
import ProtectedRoute from './components/ProtectedRoute';
import AdminRoute from './components/AdminRoute';

// Eager load auth pages (small, needed immediately)
import Login from './pages/Login';
import Register from './pages/Register';

const Cockpit = lazy(() => import('./pages/condor/Cockpit'));
const PaperTrades = lazy(() => import('./pages/condor/PaperTrades'));
const Rotation = lazy(() => import('./pages/rotation/Rotation'));
const Mispricing = lazy(() => import('./pages/mispricing/Mispricing'));
const Positions = lazy(() => import('./pages/positions/Positions'));
const Buybacks = lazy(() => import('./pages/buybacks/Buybacks'));
const Scoreboard = lazy(() => import('./pages/scoreboard/Scoreboard'));
const Backtest = lazy(() => import('./pages/core/Backtest'));
const StrategySettings = lazy(() => import('./pages/core/StrategySettings'));
const DataPage = lazy(() => import('./pages/core/Data'));
const Arbitrage = lazy(() => import('./pages/core/Arbitrage'));
const Zerodha = lazy(() => import('./pages/Zerodha'));
const AdminUsers = lazy(() => import('./pages/admin/AdminUsers'));
const AdminKillSwitch = lazy(() => import('./pages/admin/AdminKillSwitch'));

function PageLoader() {
  return (
    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', height: '60vh' }}>
      <div style={{ width: 32, height: 32, border: '3px solid #e5e7eb', borderTop: '3px solid #6366f1', borderRadius: '50%', animation: 'spin 0.7s linear infinite' }} />
      <style>{`@keyframes spin { to { transform: rotate(360deg); } }`}</style>
    </div>
  );
}

export default function App() {
  return (
    <Suspense fallback={<PageLoader />}>
      <Routes>
        <Route path="/login" element={<Login />} />
        <Route path="/register" element={<Register />} />
        <Route element={<ProtectedRoute />}>
          <Route element={<Layout />}>
            <Route path="/" element={<Cockpit />} />
            <Route path="/paper" element={<PaperTrades />} />
            <Route path="/backtest" element={<Backtest />} />
            <Route path="/rotation" element={<Rotation />} />
            <Route path="/mispricing" element={<Mispricing />} />
            <Route path="/positions" element={<Positions />} />
            <Route path="/buybacks" element={<Buybacks />} />
            <Route path="/scoreboard" element={<Scoreboard />} />
            <Route path="/swing" element={<Navigate to="/rotation" replace />} />
            <Route path="/history" element={<Navigate to="/paper" replace />} />
            <Route path="/strategies" element={<StrategySettings />} />
            <Route path="/data" element={<DataPage />} />
            <Route path="/arbitrage" element={<Arbitrage />} />
            <Route path="/brokers" element={<Zerodha />} />
            <Route element={<AdminRoute />}>
              <Route path="/admin/users" element={<AdminUsers />} />
              <Route path="/admin/kill-switch" element={<AdminKillSwitch />} />
            </Route>
          </Route>
        </Route>
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
    </Suspense>
  );
}
