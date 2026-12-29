-- Morning Movers quant stock scanner and out-of-sample verified paper book (PAPER ONLY).
CREATE TABLE IF NOT EXISTS mover_scans (
    day               DATE             NOT NULL,
    phase             VARCHAR(12)      NOT NULL,   -- PREOPEN / OPEN_5M
    symbol            VARCHAR(24)      NOT NULL,
    direction         VARCHAR(8),
    ltp               DOUBLE PRECISION,
    prev_close        DOUBLE PRECISION,
    vwap              DOUBLE PRECISION,
    gap_sigma         DOUBLE PRECISION,
    excess_gap_pct    DOUBLE PRECISION,
    rvol_5m           DOUBLE PRECISION,
    deliv_ratio       DOUBLE PRECISION,
    range_compression DOUBLE PRECISION,
    close_strength    DOUBLE PRECISION,
    spread_pct        DOUBLE PRECISION,
    avg_turnover_cr   DOUBLE PRECISION,
    score             DOUBLE PRECISION NOT NULL,
    status            VARCHAR(16)      NOT NULL,   -- CANDIDATE / SIGNAL / TAKEN / SKIPPED
    reason            TEXT,
    updated_at        TIMESTAMP        NOT NULL DEFAULT now(),
    PRIMARY KEY (day, phase, symbol)
);
CREATE INDEX IF NOT EXISTS idx_mover_scans_day ON mover_scans (day, score DESC);

CREATE TABLE IF NOT EXISTS mover_trades (
    id            BIGSERIAL        PRIMARY KEY,
    day           DATE             NOT NULL,
    symbol        VARCHAR(24)      NOT NULL,
    side          SMALLINT         NOT NULL,   -- 1 long, -1 short
    qty           INTEGER          NOT NULL,
    entry_at      TIMESTAMP        NOT NULL,
    entry         NUMERIC(12,2)    NOT NULL,
    initial_stop  NUMERIC(12,2)    NOT NULL,
    stop          NUMERIC(12,2)    NOT NULL,
    target        NUMERIC(12,2)    NOT NULL,
    score         DOUBLE PRECISION,
    info          TEXT,
    exit_at       TIMESTAMP,
    exit          NUMERIC(12,2),
    exit_reason   VARCHAR(20),
    charges       NUMERIC(12,2),
    net           NUMERIC(12,2),
    status        VARCHAR(10)      NOT NULL DEFAULT 'OPEN'
);
CREATE INDEX IF NOT EXISTS idx_mover_trades_day ON mover_trades (day);
