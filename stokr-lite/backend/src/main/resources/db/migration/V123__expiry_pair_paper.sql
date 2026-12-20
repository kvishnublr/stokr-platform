-- Expiry-day deep-ITM call + put pair: PAPER ONLY record of pairs the fixed rules would buy, and every minute scanned.
CREATE TABLE IF NOT EXISTS expiry_pair_trades (
    id            BIGSERIAL PRIMARY KEY,
    day           DATE          NOT NULL,
    underlying    VARCHAR(16)   NOT NULL,
    entered_at    TIMESTAMP     NOT NULL,
    call_symbol   VARCHAR(48),
    put_symbol    VARCHAR(48),
    call_strike   INTEGER       NOT NULL,
    put_strike    INTEGER       NOT NULL,
    lot           INTEGER       NOT NULL,
    spot          NUMERIC(12,2),
    call_price    NUMERIC(12,2) NOT NULL,
    put_price     NUMERIC(12,2) NOT NULL,
    call_ask_qty  BIGINT,
    put_ask_qty   BIGINT,
    entry_costs   NUMERIC(12,2) NOT NULL,
    cash          NUMERIC(14,2) NOT NULL,
    expected_net  NUMERIC(12,2) NOT NULL,
    settle_price  NUMERIC(12,2),
    net           NUMERIC(12,2),
    status        VARCHAR(12)   NOT NULL DEFAULT 'OPEN',
    settled_at    TIMESTAMP,
    UNIQUE (day, underlying, call_strike, put_strike)
);

CREATE TABLE IF NOT EXISTS expiry_pair_scans (
    ts          TIMESTAMP   NOT NULL,
    underlying  VARCHAR(16) NOT NULL,
    spot        NUMERIC(12,2),
    calls       INTEGER,
    puts        INTEGER,
    best_edge   NUMERIC(10,2),
    best_pair   VARCHAR(32),
    qualifying  INTEGER,
    taken       INTEGER,
    error       TEXT,
    PRIMARY KEY (ts, underlying)
);
