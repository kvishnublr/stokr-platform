-- Reversal gap meter: options-implied forward minus the future, per minute (mid level and best executable edge).
CREATE TABLE IF NOT EXISTS mispricing_gap_minutes (
    minute     TIMESTAMP PRIMARY KEY,
    day        DATE NOT NULL,
    expiry     DATE,
    days_left  INT,
    gap_mid    DOUBLE PRECISION NOT NULL,
    best_exec  DOUBLE PRECISION,
    strikes    INT,
    future     DOUBLE PRECISION,
    spot       DOUBLE PRECISION
);
CREATE INDEX IF NOT EXISTS idx_mispricing_gap_day ON mispricing_gap_minutes (day);
