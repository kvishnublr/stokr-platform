-- One row per trading day and underlying: what the condor decided that day and why (live paper runner).
CREATE TABLE IF NOT EXISTS condor_decisions (
    day         DATE        NOT NULL,
    underlying  VARCHAR(20) NOT NULL,
    status      VARCHAR(20) NOT NULL,
    reason      TEXT,
    info        TEXT        NOT NULL,
    updated_at  TIMESTAMP   NOT NULL DEFAULT now(),
    PRIMARY KEY (day, underlying)
);
