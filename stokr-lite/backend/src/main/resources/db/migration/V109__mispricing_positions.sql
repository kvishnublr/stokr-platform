-- Paper positions of the mispricing monitor: opened from qualifying paper executions within the risk capital's margin,
-- closed early when unwinding beats holding to expiry, else settled at expiry.
CREATE TABLE IF NOT EXISTS mispricing_positions (
    id          BIGSERIAL PRIMARY KEY,
    trade_id    BIGINT,
    detector    VARCHAR(20)  NOT NULL,
    kind        VARCHAR(20)  NOT NULL,
    strike      INT          NOT NULL,
    expiry      DATE         NOT NULL,
    lots        INT          NOT NULL,
    lot         INT          NOT NULL,
    legs        TEXT         NOT NULL,
    entry_at    TIMESTAMP    NOT NULL,
    entry_net   DOUBLE PRECISION NOT NULL,
    hold_cash   DOUBLE PRECISION NOT NULL,
    margin      DOUBLE PRECISION NOT NULL,
    status      VARCHAR(12)  NOT NULL,        -- OPEN, UNWOUND, EXPIRED
    exit_at     TIMESTAMP,
    exit_legs   TEXT,
    exit_net    DOUBLE PRECISION,
    exit_reason VARCHAR(200),
    best_unwind DOUBLE PRECISION,
    best_unwind_at TIMESTAMP,
    source      VARCHAR(20)  NOT NULL DEFAULT 'live'
);
CREATE INDEX IF NOT EXISTS mispricing_positions_status ON mispricing_positions (status, expiry);
