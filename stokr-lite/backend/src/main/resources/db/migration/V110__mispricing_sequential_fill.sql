-- Second paper fill of each execution, leg by leg (options first, future last, seq_gap_ms apart) at each leg's own
-- live price and size; extra lots of earlier legs are closed at once and their cost counted (legging loss).
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_status VARCHAR(12);
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_lots INT;
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_net DOUBLE PRECISION;
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_legging DOUBLE PRECISION;
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_legs TEXT;
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS seq_gap_ms INT;
