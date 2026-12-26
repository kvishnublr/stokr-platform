-- Order flow (supply / demand) on index futures: PAPER ONLY. One-minute bars built from the live stream with an estimated
-- buy/sell split, the decisions taken at levels, and the paper trades. Nothing here places orders.
CREATE TABLE IF NOT EXISTS flow_bars (
    symbol      VARCHAR(16)   NOT NULL,   -- NIFTY / BANKNIFTY (the near-month future)
    ts          TIMESTAMP     NOT NULL,   -- IST minute the bar opened
    day         DATE          NOT NULL,
    contract    VARCHAR(40),
    open        NUMERIC(12,2) NOT NULL,
    high        NUMERIC(12,2) NOT NULL,
    low         NUMERIC(12,2) NOT NULL,
    close       NUMERIC(12,2) NOT NULL,
    volume      BIGINT        NOT NULL,
    buy_vol     BIGINT        NOT NULL,
    sell_vol    BIGINT        NOT NULL,
    oi          BIGINT,
    vwap        NUMERIC(12,2),
    PRIMARY KEY (symbol, ts)
);
CREATE INDEX IF NOT EXISTS idx_flow_bars_day ON flow_bars (day, symbol);

CREATE TABLE IF NOT EXISTS flow_decisions (
    id          BIGSERIAL PRIMARY KEY,
    day         DATE          NOT NULL,
    ts          TIMESTAMP     NOT NULL,
    symbol      VARCHAR(16)   NOT NULL,
    status      VARCHAR(12)   NOT NULL,   -- TAKEN / SKIPPED
    reason      TEXT,
    info        TEXT
);
CREATE INDEX IF NOT EXISTS idx_flow_decisions_day ON flow_decisions (day, symbol);

CREATE TABLE IF NOT EXISTS flow_trades (
    id            BIGSERIAL PRIMARY KEY,
    day           DATE          NOT NULL,
    symbol        VARCHAR(16)   NOT NULL,
    contract      VARCHAR(40)   NOT NULL,
    side          SMALLINT      NOT NULL,   -- 1 long, -1 short
    lots          INTEGER       NOT NULL,
    lot           INTEGER       NOT NULL,
    entry_at      TIMESTAMP     NOT NULL,
    entry         NUMERIC(12,2) NOT NULL,
    initial_stop  NUMERIC(12,2) NOT NULL,
    stop          NUMERIC(12,2) NOT NULL,
    target        NUMERIC(12,2) NOT NULL,
    risk_pts      NUMERIC(12,2) NOT NULL,
    level         VARCHAR(24),
    target_from   VARCHAR(60),
    info          TEXT,
    exit_at       TIMESTAMP,
    exit          NUMERIC(12,2),
    exit_reason   VARCHAR(16),
    points        NUMERIC(12,2),
    charges       NUMERIC(12,2),
    net           NUMERIC(12,2),
    status        VARCHAR(8)    NOT NULL DEFAULT 'OPEN'
);
CREATE INDEX IF NOT EXISTS idx_flow_trades_day ON flow_trades (day);
