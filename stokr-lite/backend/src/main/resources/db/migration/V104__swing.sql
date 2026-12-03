-- Triple Screen swing strategy and month-end rotation (PAPER).
CREATE TABLE IF NOT EXISTS swing_universe (
    symbol      VARCHAR(40) PRIMARY KEY,
    token       VARCHAR(20) NOT NULL,
    kind        VARCHAR(10) NOT NULL,
    updated_at  TIMESTAMP   NOT NULL
);

-- Paper books stored whole as JSON (one row per book: 'swing', 'rotation').
CREATE TABLE IF NOT EXISTS paper_books (
    name        VARCHAR(20) PRIMARY KEY,
    book        TEXT        NOT NULL,
    updated_at  TIMESTAMP   NOT NULL
);

CREATE TABLE IF NOT EXISTS swing_backtests (
    id          BIGSERIAL PRIMARY KEY,
    created_at  TIMESTAMP NOT NULL,
    request     TEXT      NOT NULL,
    result      TEXT      NOT NULL
);
