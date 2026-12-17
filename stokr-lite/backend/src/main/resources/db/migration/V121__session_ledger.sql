-- Session-asymmetry experiment (record only, nothing is ever ordered).
-- Every minute of the session: bid/ask/depth of NIFTY weekly options near the money (two nearest expiries after today),
-- the two nearest NIFTY futures, the index and India VIX. Kept separate from option_quote_snapshots so the experiment's
-- inputs do not depend on which strategies happen to be enabled.
CREATE TABLE IF NOT EXISTS session_quotes (
    ts          TIMESTAMP        NOT NULL,   -- IST minute
    kind        VARCHAR(4)       NOT NULL,   -- OPT, FUT, SPOT, VIX
    expiry      DATE             NOT NULL,   -- 1970-01-01 for SPOT / VIX
    strike      INTEGER          NOT NULL,   -- 0 for FUT / SPOT / VIX
    option_type VARCHAR(2)       NOT NULL,   -- CE / PE, '-' otherwise
    bid         DOUBLE PRECISION,
    ask         DOUBLE PRECISION,
    bid_qty     BIGINT,
    ask_qty     BIGINT,
    ltp         DOUBLE PRECISION,
    PRIMARY KEY (ts, kind, expiry, strike, option_type)
);

-- Broker margin (Zerodha basket calculator, read-only) for each structure at the experiment's entry times.
CREATE TABLE IF NOT EXISTS session_margins (
    ts          TIMESTAMP        NOT NULL,
    structure   VARCHAR(16)      NOT NULL,   -- STRADDLE, FLY1, FLY2, FUT
    expiry      DATE,
    strike      INTEGER,
    wing        INTEGER,
    margin      DOUBLE PRECISION NOT NULL,   -- after hedge benefit, rupees for one lot
    PRIMARY KEY (ts, structure)
);

-- One row per day, session (DAY 09:20-15:25, NIGHT previous 15:25 - 09:20), structure and hedge: what a short
-- position would have made with real bid/ask fills and all charges, its worst mark on the way, and the context.
CREATE TABLE IF NOT EXISTS session_ledger (
    day             DATE             NOT NULL,
    session         VARCHAR(6)       NOT NULL,
    structure       VARCHAR(10)      NOT NULL,
    hedge           VARCHAR(8)       NOT NULL,   -- NONE, IDEAL (fractional index, no cost: research only), FUTLOT (whole futures lots at bid/ask)
    status          VARCHAR(10)      NOT NULL,   -- OK, MISSING
    reason          VARCHAR(200),
    expiry          DATE,
    strike          INTEGER,
    wing            INTEGER,
    lot             INTEGER,
    entry_at        TIMESTAMP,
    exit_at         TIMESTAMP,
    credit          DOUBLE PRECISION,           -- per unit, at bid/ask
    debit           DOUBLE PRECISION,           -- per unit, at bid/ask
    charges         DOUBLE PRECISION,           -- rupees, options both sides
    hedge_pnl       DOUBLE PRECISION,           -- rupees, after futures charges
    hedge_trades    INTEGER,
    max_fut_lots    INTEGER,
    pnl             DOUBLE PRECISION,           -- rupees per lot, net of everything
    pnl_mid         DOUBLE PRECISION,           -- rupees per lot at mid prices, no charges (for the spread's share)
    max_adverse     DOUBLE PRECISION,           -- worst executable mark during the session, rupees (<= 0)
    max_loss_design DOUBLE PRECISION,           -- the structure's own worst case at expiry, rupees (null: unlimited)
    margin          DOUBLE PRECISION,           -- broker margin for the options (null: not measured)
    fut_margin      DOUBLE PRECISION,           -- broker margin for one futures lot, when the hedge held one
    spot_in         DOUBLE PRECISION,
    spot_out        DOUBLE PRECISION,
    realized_var    DOUBLE PRECISION,           -- sum of squared log returns of the index over the session (minutes; one jump for NIGHT)
    atm_iv          DOUBLE PRECISION,           -- implied vol of the ATM straddle at entry (annual)
    vix             DOUBLE PRECISION,
    dte             INTEGER,                    -- calendar days from the day to expiry
    source          VARCHAR(20),
    flags           VARCHAR(200),
    computed_at     TIMESTAMP        NOT NULL DEFAULT NOW(),
    PRIMARY KEY (day, session, structure, hedge)
);
