-- Paper mispricing monitor: one row per detected gap (from first to last snapshot it was seen), and per-day counters.
CREATE TABLE IF NOT EXISTS mispricing_events (
    id            BIGSERIAL PRIMARY KEY,
    day           DATE NOT NULL,
    detector      VARCHAR(20) NOT NULL,
    event_key     TEXT NOT NULL,
    description   TEXT,
    first_at      TIMESTAMP NOT NULL,
    last_at       TIMESTAMP NOT NULL,
    snapshots     INT NOT NULL,
    best_net      DOUBLE PRECISION NOT NULL,
    last_net      DOUBLE PRECISION,
    best_edge_pts DOUBLE PRECISION,
    lots          INT,
    details       TEXT
);
CREATE INDEX IF NOT EXISTS idx_mispricing_events_day ON mispricing_events (day, detector);

CREATE TABLE IF NOT EXISTS mispricing_days (
    day        DATE PRIMARY KEY,
    snapshots  INT NOT NULL,
    errors     INT NOT NULL,
    last_error TEXT,
    updated_at TIMESTAMP
);
