-- Paper executions of mispricing opportunities: re-priced a fixed delay after detection at the book then.
CREATE TABLE IF NOT EXISTS mispricing_trades (
    id           BIGSERIAL PRIMARY KEY,
    day          DATE NOT NULL,
    detector     VARCHAR(20) NOT NULL,
    description  TEXT,
    detected_at  TIMESTAMP NOT NULL,
    executed_at  TIMESTAMP NOT NULL,
    delay_ms     BIGINT,
    lots_seen    INT,
    lots_filled  INT,
    expected_net DOUBLE PRECISION,
    realized_net DOUBLE PRECISION,
    status       VARCHAR(12) NOT NULL,
    legs         TEXT
);
CREATE INDEX IF NOT EXISTS idx_mispricing_trades_day ON mispricing_trades (day, detector);
