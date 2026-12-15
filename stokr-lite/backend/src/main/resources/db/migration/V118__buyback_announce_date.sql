-- When the board approved the buyback: the replay compares buying then (and riding the run-up) with buying the day before the record date.
ALTER TABLE buyback_offers ADD COLUMN IF NOT EXISTS announce_date DATE;
UPDATE buyback_offers SET announce_date = DATE '2026-12-02' WHERE symbol = 'SUKHJITS'   AND record_date = DATE '2026-12-08' AND announce_date IS NULL;
UPDATE buyback_offers SET announce_date = DATE '2026-11-12' WHERE symbol = 'ZEEL'       AND record_date = DATE '2026-11-25' AND announce_date IS NULL;
UPDATE buyback_offers SET announce_date = DATE '2026-10-27' WHERE symbol = 'FDC'        AND record_date = DATE '2026-11-13' AND announce_date IS NULL;
UPDATE buyback_offers SET announce_date = DATE '2026-04-23' WHERE symbol = 'ROLEXRINGS' AND record_date = DATE '2026-07-03' AND announce_date IS NULL;
UPDATE buyback_offers SET announce_date = DATE '2026-05-06' WHERE symbol = 'BAJAJ-AUTO' AND record_date = DATE '2026-06-24' AND announce_date IS NULL;
UPDATE buyback_offers SET announce_date = DATE '2026-04-23' WHERE symbol = 'CYIENT'     AND record_date = DATE '2026-06-17' AND announce_date IS NULL;
