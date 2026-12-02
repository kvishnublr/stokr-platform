-- The system now runs only the NIFTY range-day expiry condor (paper). Positions left OPEN by the old
-- (pre-v10) code are not managed by anything: mark them ARCHIVED so nothing treats them as live.
-- Rows are kept, only their status changes; broker-side positions are not touched.
UPDATE live_positions SET status = 'ARCHIVED' WHERE status = 'OPEN' AND engine_trade_id IS NULL;
UPDATE cash_positions SET status = 'ARCHIVED' WHERE status = 'OPEN';

-- Settings of strategies that no longer exist.
DELETE FROM core_settings WHERE setting_key NOT IN ('RANGE_EXPIRY_CONDOR', '_RISK_');
