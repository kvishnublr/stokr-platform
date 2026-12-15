-- What the cash-futures arbitrage scanner saw on every scan (the best 15 by yield, plus the best one that fits the capital),
-- so the achievable yield and the capital it needs can be judged over weeks instead of from one in-memory snapshot.
CREATE TABLE IF NOT EXISTS arb_scan_log (
    id            BIGSERIAL PRIMARY KEY,
    at            TIMESTAMP        NOT NULL,
    symbol        VARCHAR(40)      NOT NULL,
    fut_symbol    VARCHAR(60)      NOT NULL,
    expiry        DATE             NOT NULL,
    days          INT              NOT NULL,
    lot_size      INT              NOT NULL,
    lot_capital   DOUBLE PRECISION NOT NULL,   -- capital one lot ties up (stock + futures margin cushion)
    basis_pct     DOUBLE PRECISION NOT NULL,
    net_pct       DOUBLE PRECISION NOT NULL,
    annual_pct    DOUBLE PRECISION NOT NULL,
    affordable    BOOLEAN          NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_arb_scan_log_at ON arb_scan_log (at);
