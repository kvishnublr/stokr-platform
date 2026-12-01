import { lazy, Suspense } from 'react';
import { Routes, Route, Navigate } from 'react-router-dom';
import Layout from './components/Layout';
import ProtectedRoute from './components/ProtectedRoute';
import AdminRoute from './components/AdminRoute';

// Eager load auth pages (small, needed immediately)
import Login from './pages/Login';
import Register from './pages/Register';
import BrokerCallback from './pages/BrokerCallback';

const Overview = lazy(() => import('./pages/core/Overview'));
const Backtest = lazy(() => import('./pages/core/Backtest'));
const History = lazy(() => import('./pages/core/History'));
const StrategySettings = lazy(() => import('./pages/core/StrategySettings'));
const DataPage = lazy(() => import('./pages/core/Data'));
const Brokers = lazy(() => import('./pages/Brokers'));
const AdminUsers = lazy(() => import('./pages/admin/AdminUsers'));
const AdminBrokerHealth = lazy(() => import('./pages/admin/AdminBrokerHealth'));
const AdminKillSwitch = lazy(() => import('./pages/admin/AdminKillSwitch'));
const AdminErrorLogs = lazy(() => import('./pages/admin/AdminErrorLogs'));
const AdminOrders = lazy(() => import('./pages/admin/AdminOrders'));
const AdminAuditLog = lazy(() => import('./pages/admin/AdminAuditLog'));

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
        <Route path="/brokers/callback" element={<BrokerCallback />} />
        <Route element={<ProtectedRoute />}>
          <Route element={<Layout />}>
            <Route path="/" element={<Overview />} />
            <Route path="/backtest" element={<Backtest />} />
            <Route path="/history" element={<History />} />
            <Route path="/strategies" element={<StrategySettings />} />
            <Route path="/data" element={<DataPage />} />
            <Route path="/brokers" element={<Brokers />} />
            <Route element={<AdminRoute />}>
              <Route path="/admin/users" element={<AdminUsers />} />
              <Route path="/admin/brokers" element={<AdminBrokerHealth />} />
              <Route path="/admin/kill-switch" element={<AdminKillSwitch />} />
              <Route path="/admin/errors" element={<AdminErrorLogs />} />
              <Route path="/admin/orders" element={<AdminOrders />} />
              <Route path="/admin/audit-log" element={<AdminAuditLog />} />
            </Route>
          </Route>
        </Route>
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
    </Suspense>
  );
}
