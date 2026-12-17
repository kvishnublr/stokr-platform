-- Two RECORD-ONLY research experiments (nothing here is ever ordered; no strategy reads these tables).
--
-- 1. ETF price gaps: ETFs holding the same asset (Nifty 50, gold, silver) recorded every minute with 5-level depth and
--    exchange timestamps, so gaps can be tested at executable prices and stale/asynchronous quotes rejected.
-- 2. Post-drop stocks: daily bars of the F&O stock list as it stood each day (point-in-time eligibility), and a paper
--    ledger of rules fixed on 17 Dec 2026 before any of this data was collected.

CREATE TABLE IF NOT EXISTS etf_quotes (
    ts             TIMESTAMP        NOT NULL,   -- IST minute the snapshot belongs to
    symbol         VARCHAR(30)      NOT NULL,   -- NSE trading symbol, or the index ('NIFTY 50')
    fetched_at     TIMESTAMP        NOT NULL,   -- when our request returned (IST, ms)
    exch_ts        TIMESTAMP,                   -- exchange timestamp of the quote
    last_trade_ts  TIMESTAMP,
    ltp            DOUBLE PRECISION,
    volume         BIGINT,
    bid_px         DOUBLE PRECISION[],          -- 5 levels, best first
    bid_qty        BIGINT[],
    ask_px         DOUBLE PRECISION[],
    ask_qty        BIGINT[],
    total_buy_qty  BIGINT,
    total_sell_qty BIGINT,
    PRIMARY KEY (ts, symbol)
);

-- Broker permission checks (Zerodha order-margin calculator, read-only: nothing is placed).
CREATE TABLE IF NOT EXISTS etf_checks (
    day      DATE         NOT NULL,
    symbol   VARCHAR(30)  NOT NULL,
    product  VARCHAR(8)   NOT NULL,   -- MIS / CNC
    side     VARCHAR(4)   NOT NULL,   -- BUY / SELL
    ok       BOOLEAN      NOT NULL,
    margin   DOUBLE PRECISION,
    leverage DOUBLE PRECISION,
    detail   TEXT,
    PRIMARY KEY (day, symbol, product, side)
);

-- Daily NAV of exchange-traded schemes published by AMFI (end of day; there is no free intraday iNAV feed).
CREATE TABLE IF NOT EXISTS etf_nav (
    nav_date    DATE          NOT NULL,
    scheme_code VARCHAR(20)   NOT NULL,
    isin        VARCHAR(20),
    name        TEXT,
    nav         DOUBLE PRECISION,
    PRIMARY KEY (nav_date, scheme_code)
);

-- Every signal the fixed rules produce, with what happened: TRADED, or why not (STALE, ASYNC, NOT_FILLABLE, ...).
CREATE TABLE IF NOT EXISTS etf_gap_events (
    day          DATE         NOT NULL,
    pair         VARCHAR(40)  NOT NULL,
    signal_ts    TIMESTAMP    NOT NULL,
    side         VARCHAR(12)  NOT NULL,   -- LONG_B (B cheap) / SHORT_B (B rich)
    edge_bps     DOUBLE PRECISION,        -- executable edge at the signal minute
    status       VARCHAR(16)  NOT NULL,
    reason       TEXT,
    entry_ts     TIMESTAMP,
    exit_ts      TIMESTAMP,
    qty_a        BIGINT,
    qty_b        BIGINT,
    entry_a      DOUBLE PRECISION,
    entry_b      DOUBLE PRECISION,
    exit_a       DOUBLE PRECISION,
    exit_b       DOUBLE PRECISION,
    gross        DOUBLE PRECISION,
    charges      DOUBLE PRECISION,
    net          DOUBLE PRECISION,
    leg_move_bps DOUBLE PRECISION,        -- how far the legs moved between signal and fill (legging risk)
    exit_reason  VARCHAR(16),
    shortable    BOOLEAN,                 -- false: the short leg is not allowed intraday -> only a holder could do it
    flags        TEXT,
    PRIMARY KEY (day, pair, signal_ts)
);

CREATE TABLE IF NOT EXISTS postdrop_bars (
    day    DATE             NOT NULL,
    symbol VARCHAR(30)      NOT NULL,
    open   DOUBLE PRECISION NOT NULL,
    high   DOUBLE PRECISION NOT NULL,
    low    DOUBLE PRECISION NOT NULL,
    close  DOUBLE PRECISION NOT NULL,
    volume BIGINT           NOT NULL,
    PRIMARY KEY (day, symbol)
);

-- Stocks with F&O contracts on that day (the eligibility list as it stood, so the test has no survivorship bias).
CREATE TABLE IF NOT EXISTS postdrop_universe (
    day    DATE        NOT NULL,
    symbol VARCHAR(30) NOT NULL,
    PRIMARY KEY (day, symbol)
);

CREATE TABLE IF NOT EXISTS postdrop_ledger (
    signal_day   DATE         NOT NULL,
    symbol       VARCHAR(30)  NOT NULL,
    variant      VARCHAR(8)   NOT NULL,   -- MID (the hypothesis), QUIET / LOUD (controls)
    in_portfolio BOOLEAN      NOT NULL,   -- false: no free slot (MID) or a control -> tracked in the shadow book only
    excess_ret   DOUBLE PRECISION,
    vol_ratio    DOUBLE PRECISION,
    status       VARCHAR(12)  NOT NULL,   -- PENDING / OPEN / CLOSED / NO_DATA
    entry_day    DATE,
    entry_price  DOUBLE PRECISION,
    qty          INTEGER,
    exit_day     DATE,
    exit_price   DOUBLE PRECISION,
    exit_reason  VARCHAR(12),
    gross        DOUBLE PRECISION,
    charges      DOUBLE PRECISION,
    net          DOUBLE PRECISION,
    max_adverse  DOUBLE PRECISION,        -- worst close vs entry while held, rupees
    market_ret   DOUBLE PRECISION,        -- NIFTYBEES over the same holding
    PRIMARY KEY (signal_day, symbol)
);

-- Every run of every research recorder: duration and failures, to see their cost to the rest of the data collection.
CREATE TABLE IF NOT EXISTS research_health (
    ts       TIMESTAMP    NOT NULL,
    recorder VARCHAR(24)  NOT NULL,
    ok       BOOLEAN      NOT NULL,
    ms       INTEGER,
    items    INTEGER,
    missing  INTEGER,
    error    TEXT,
    PRIMARY KEY (ts, recorder)
);
