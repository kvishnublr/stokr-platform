-- Past tender-offer buybacks (announced after 1 Apr 2026, so the capital-gains tax model applies) for the History tab and its
-- performance numbers; replayed on Kite's daily prices. Terms from public aggregators and filings; not verified on the exchange.
-- Entitlement = reserved-category shares accepted per share held (letter of offer); actual = final small-holder acceptance.
INSERT INTO buyback_offers (symbol, company, buyback_price, offer_size_cr, offer_shares, record_date, open_date, close_date, payout_date,
                            entitlement_small, actual_acceptance, status, verified, source_url, notes)
SELECT * FROM (VALUES
 ('CYIENT', 'Cyient', 1125::float8, 720::float8, 6400000::bigint, DATE '2026-06-17', DATE '2026-06-23', DATE '2026-06-30', DATE '2026-07-07',
  2.0/19, 0.25::float8, 'ANNOUNCED', FALSE, 'https://www.chittorgarh.com/buyback/cyient-ltd-buyback-2026/222/',
  'Entitlement 2 for 19. Final acceptance ~25%: small holders tendered 4.00x their quota (derived, not a published ratio).'),
 ('BAJAJ-AUTO', 'Bajaj Auto', 12000, 5632.8, 4694000, DATE '2026-06-24', DATE '2026-07-01', DATE '2026-07-07', DATE '2026-07-14',
  NULL, NULL, 'ANNOUNCED', FALSE, 'https://www.chittorgarh.com/buyback/bajaj-auto-buyback-2026/225/',
  'Entitlement and final acceptance not found; replay uses the default assumptions.'),
 ('ROLEXRINGS', 'Rolex Rings', 180, 180, 10000000, DATE '2026-07-03', DATE '2026-07-09', DATE '2026-07-15', DATE '2026-07-22',
  26.0/327, 0.1725, 'ANNOUNCED', FALSE, 'https://www.ipoji.com/buyback/rolex-rings-buyback-2026',
  'Entitlement 26 for 327. Final small-holder acceptance 17.25% (one aggregator; offer 5.71x subscribed).'),
 ('FDC', 'FDC', 500, 120, 2400000, DATE '2026-11-13', DATE '2026-11-19', DATE '2026-11-26', DATE '2026-12-03',
  NULL, 0.1682, 'ANNOUNCED', FALSE, 'https://www.chittorgarh.com/buyback/fdc-buyback-october-2026/255/',
  'Final small-holder acceptance 16.82% (general 10%), payment 3 Dec 2026.')
) AS v(symbol, company, buyback_price, offer_size_cr, offer_shares, record_date, open_date, close_date, payout_date, entitlement_small,
       actual_acceptance, status, verified, source_url, notes)
WHERE NOT EXISTS (SELECT 1 FROM buyback_offers b WHERE b.symbol = v.symbol AND b.record_date = v.record_date);

-- Entitlement ratios found for the two seeded earlier (Zee: 1 for 14; Sukhjit: 29 for 546, one aggregator), only if still empty.
UPDATE buyback_offers SET entitlement_small = 1.0/14,
       notes = LEFT(COALESCE(notes, '') || ' Entitlement 1 for 14 (letter of offer); tender 1-7 Dec.', 600)
 WHERE symbol = 'ZEEL' AND record_date = DATE '2026-11-25' AND entitlement_small IS NULL;
UPDATE buyback_offers SET entitlement_small = 29.0/546,
       notes = LEFT(COALESCE(notes, '') || ' Entitlement 29 for 546 (one aggregator).', 600)
 WHERE symbol = 'SUKHJITS' AND record_date = DATE '2026-12-08' AND entitlement_small IS NULL;
