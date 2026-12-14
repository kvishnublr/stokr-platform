-- Buyback paper trading made automatic: who/what opened it, the planned and actual sell day, the money split, and why an
-- offer was skipped. Offers get the trading day the unaccepted shares come back (when known).
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS source      VARCHAR(10) NOT NULL DEFAULT 'MANUAL';  -- AUTO / MANUAL
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS sell_date   DATE;
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS gross       DOUBLE PRECISION;
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS charges     DOUBLE PRECISION;
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS tax         DOUBLE PRECISION;
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS acceptance  DOUBLE PRECISION;
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS notes       VARCHAR(400);
ALTER TABLE buyback_paper ADD COLUMN IF NOT EXISTS settled_at  TIMESTAMP;

-- the seeded offers were never verified: reset their status so the page works it out from the dates
UPDATE buyback_offers SET status = 'ANNOUNCED' WHERE status = 'RECORD_PASSED';
