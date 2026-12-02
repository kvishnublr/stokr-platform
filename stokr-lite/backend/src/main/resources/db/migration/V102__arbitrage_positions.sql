-- Paper positions of the cash-futures arbitrage scanner: long stock, short its future, unwound on expiry day.
CREATE TABLE IF NOT EXISTS arb_positions (
    id              BIGSERIAL PRIMARY KEY,
    symbol          VARCHAR(40)    NOT NULL,
    fut_symbol      VARCHAR(60)    NOT NULL,
    expiry          DATE           NOT NULL,
    lot_size        INT            NOT NULL,
    lots            INT            NOT NULL,
    qty             INT            NOT NULL,
    entered_at      TIMESTAMP      NOT NULL,
    spot_entry      NUMERIC(14, 2) NOT NULL,
    fut_entry       NUMERIC(14, 2) NOT NULL,
    capital         NUMERIC(14, 2) NOT NULL,
    expected_net    NUMERIC(14, 2) NOT NULL,
    annual_pct      NUMERIC(8, 2)  NOT NULL,
    status          VARCHAR(10)    NOT NULL DEFAULT 'OPEN',
    exited_at       TIMESTAMP,
    spot_exit       NUMERIC(14, 2),
    fut_exit        NUMERIC(14, 2),
    gross_pnl       NUMERIC(14, 2),
    charges         NUMERIC(14, 2),
    net_pnl         NUMERIC(14, 2),
    exit_reason     VARCHAR(30)
);
CREATE INDEX IF NOT EXISTS idx_arb_positions_status ON arb_positions (status);
