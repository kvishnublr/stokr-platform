-- Tender-offer buybacks tracked for the small-shareholder (holding up to 2 lakh) arbitrage, and paper positions in them.
CREATE TABLE IF NOT EXISTS buyback_offers (
    id                    BIGSERIAL PRIMARY KEY,
    symbol                VARCHAR(30)      NOT NULL,
    company               VARCHAR(120)     NOT NULL,
    exchange              VARCHAR(5)       NOT NULL DEFAULT 'NSE',
    buyback_price         DOUBLE PRECISION NOT NULL,
    offer_shares          BIGINT,
    offer_size_cr         DOUBLE PRECISION,
    record_date           DATE,
    open_date             DATE,
    close_date            DATE,
    payout_date           DATE,
    reserved_pct          DOUBLE PRECISION NOT NULL DEFAULT 15,
    entitlement_small     DOUBLE PRECISION,          -- shares accepted per share held in the reserved category (letter of offer)
    est_acceptance_small  DOUBLE PRECISION,          -- our estimate of the share actually accepted (0..1)
    actual_acceptance     DOUBLE PRECISION,          -- once the result is out
    status                VARCHAR(16)      NOT NULL DEFAULT 'ANNOUNCED',
    verified              BOOLEAN          NOT NULL DEFAULT FALSE,
    source_url            VARCHAR(400),
    notes                 VARCHAR(600),
    created_at            TIMESTAMP        NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS buyback_paper (
    id               BIGSERIAL PRIMARY KEY,
    offer_id         BIGINT           NOT NULL REFERENCES buyback_offers(id),
    shares           INTEGER          NOT NULL,
    buy_price        DOUBLE PRECISION NOT NULL,
    buy_date         DATE             NOT NULL,
    accepted_shares  INTEGER,
    exit_price       DOUBLE PRECISION,           -- price the unaccepted shares were sold at
    net              DOUBLE PRECISION,
    status           VARCHAR(12)      NOT NULL DEFAULT 'OPEN',
    created_at       TIMESTAMP        NOT NULL DEFAULT NOW()
);

-- Recent offers for reference (record dates already past: not enterable). From public aggregators, to be verified.
INSERT INTO buyback_offers (symbol, company, buyback_price, offer_size_cr, offer_shares, record_date, open_date, close_date, status, verified, source_url, notes)
VALUES
 ('SUKHJITS', 'Sukhjit Starch & Chemicals', 250, 45, 1800000, '2026-12-08', '2026-12-14', '2026-12-18', 'RECORD_PASSED', FALSE,
  'https://www.multibagg.ai/market-pulse/articles/sukhjit-starch-buyback-letter-offer-cmxh9gipo000r28mgsppt1vs4', 'Seeded from a web search; verify symbol and dates on NSE/BSE.'),
 ('ZEEL', 'Zee Entertainment Enterprises', 91, NULL, NULL, '2026-11-25', '2026-12-01', '2026-12-07', 'RECORD_PASSED', FALSE,
  'https://nsearchives.nseindia.com/corporate/ZEEL_27112026192715_fSELOFTenderoffersigned.pdf', 'Seeded from a web search; settlement reported as 11 Dec 2026.');
