-- v10 core: history for backtests, recorded option quotes, backtest runs, core settings.
-- Numbered 100 so it cannot collide with migrations applied from code that never reached git.

-- Bars for backtests. Kept apart from candle_data, whose nightly cleanup deletes old 1-minute rows.
CREATE TABLE IF NOT EXISTS market_bars (
    symbol     VARCHAR(40)      NOT NULL,
    timeframe  VARCHAR(10)      NOT NULL,   -- 'minute' or 'day'
    ts         TIMESTAMP        NOT NULL,   -- IST wall-clock bar start
    open       DOUBLE PRECISION NOT NULL,
    high       DOUBLE PRECISION NOT NULL,
    low        DOUBLE PRECISION NOT NULL,
    close      DOUBLE PRECISION NOT NULL,
    volume     BIGINT           NOT NULL DEFAULT 0,
    PRIMARY KEY (symbol, timeframe, ts)
);

-- One row per option per minute, recorded live, so later backtests use real bid/ask.
CREATE TABLE IF NOT EXISTS option_quote_snapshots (
    ts          TIMESTAMP        NOT NULL,  -- IST wall-clock minute the quote was taken
    underlying  VARCHAR(20)      NOT NULL,
    expiry      DATE             NOT NULL,
    strike      INTEGER          NOT NULL,
    option_type VARCHAR(2)       NOT NULL,
    bid         DOUBLE PRECISION,
    ask         DOUBLE PRECISION,
    ltp         DOUBLE PRECISION,
    volume      BIGINT,
    oi          BIGINT,
    PRIMARY KEY (underlying, ts, expiry, strike, option_type)
);

-- NSE F&O end-of-day bhavcopy (index options), used to check the synthetic pricing model.
CREATE TABLE IF NOT EXISTS fo_bhavcopy (
    trade_date  DATE             NOT NULL,
    symbol      VARCHAR(20)      NOT NULL,
    expiry      DATE             NOT NULL,
    strike      DOUBLE PRECISION NOT NULL,
    option_type VARCHAR(2)       NOT NULL,
    open        DOUBLE PRECISION,
    high        DOUBLE PRECISION,
    low         DOUBLE PRECISION,
    close       DOUBLE PRECISION,
    settle      DOUBLE PRECISION,
    volume      BIGINT,
    oi          BIGINT,
    PRIMARY KEY (trade_date, symbol, expiry, strike, option_type)
);

CREATE TABLE IF NOT EXISTS backtest_runs (
    id           BIGSERIAL PRIMARY KEY,
    strategy_id  VARCHAR(60)  NOT NULL,
    mode         VARCHAR(20)  NOT NULL,     -- SINGLE, SWEEP, WALK_FORWARD
    status       VARCHAR(20)  NOT NULL,     -- QUEUED, RUNNING, DONE, FAILED
    request      TEXT         NOT NULL,     -- JSON of what was asked
    summary      TEXT,                      -- JSON: metrics, gate, data quality
    result       TEXT,                      -- JSON: trades, equity, folds / sweep rows
    error        TEXT,
    created_by   BIGINT,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at  TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_backtest_runs_created ON backtest_runs (created_at DESC);

-- Which core strategies run live (paper) and with what parameters; risk limits under key '_RISK_'.
CREATE TABLE IF NOT EXISTS core_settings (
    setting_key  VARCHAR(80)  PRIMARY KEY,
    enabled      BOOLEAN      NOT NULL DEFAULT FALSE,
    value        TEXT,
    updated_by   BIGINT,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Open v10 trades survive restarts: the engine's state is stored next to the position.
ALTER TABLE live_positions ADD COLUMN IF NOT EXISTS engine_trade_id VARCHAR(64);
ALTER TABLE live_positions ADD COLUMN IF NOT EXISTS engine_state TEXT;
ALTER TABLE cash_positions ADD COLUMN IF NOT EXISTS engine_trade_id VARCHAR(64);
ALTER TABLE cash_positions ADD COLUMN IF NOT EXISTS engine_state TEXT;
CREATE INDEX IF NOT EXISTS idx_live_positions_engine_trade ON live_positions (engine_trade_id);
CREATE INDEX IF NOT EXISTS idx_cash_positions_engine_trade ON cash_positions (engine_trade_id);
