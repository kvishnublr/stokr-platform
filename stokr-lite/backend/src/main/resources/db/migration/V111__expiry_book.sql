-- Balanced expiry-day settlement book (paper): every decision on a settlement-window signal, taken or skipped,
-- and each taken option held to the 15:30 settlement.
CREATE TABLE IF NOT EXISTS expiry_positions (
    id                  BIGSERIAL PRIMARY KEY,
    day                 DATE             NOT NULL,
    trade_id            BIGINT,
    entered_at          TIMESTAMP        NOT NULL,
    symbol              VARCHAR(40)      NOT NULL,
    strike              INTEGER          NOT NULL,
    option_type         VARCHAR(2)       NOT NULL,
    side                VARCHAR(4)       NOT NULL,
    lots                INTEGER          NOT NULL,
    lot                 INTEGER          NOT NULL,
    entry_price         DOUBLE PRECISION NOT NULL,
    entry_charges       DOUBLE PRECISION NOT NULL DEFAULT 0,
    capital             DOUBLE PRECISION NOT NULL DEFAULT 0,
    projected_at_entry  DOUBLE PRECISION,
    exposure_per_point  DOUBLE PRECISION NOT NULL DEFAULT 0,
    status              VARCHAR(12)      NOT NULL,   -- OPEN, SETTLED, SKIPPED
    note                VARCHAR(200),
    settlement          DOUBLE PRECISION,
    settlement_source   VARCHAR(60),
    payoff              DOUBLE PRECISION,
    exercise_stt        DOUBLE PRECISION,
    net                 DOUBLE PRECISION,
    settled_at          TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_expiry_positions_day ON expiry_positions (day, status);
