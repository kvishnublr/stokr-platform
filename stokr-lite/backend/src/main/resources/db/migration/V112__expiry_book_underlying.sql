-- The expiry book runs per index (NIFTY on NSE, SENSEX on BSE).
ALTER TABLE expiry_positions ADD COLUMN IF NOT EXISTS underlying VARCHAR(20) NOT NULL DEFAULT 'NIFTY';
CREATE INDEX IF NOT EXISTS idx_expiry_positions_underlying_day ON expiry_positions (underlying, day);
