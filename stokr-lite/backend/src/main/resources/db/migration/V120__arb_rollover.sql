-- Track futures rollover count when cash-futures arbitrage rolls forward into the next-month contract on expiry day.
ALTER TABLE arb_positions ADD COLUMN IF NOT EXISTS roll_count INT NOT NULL DEFAULT 0;
