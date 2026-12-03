-- Triple Screen swing was dropped (10y backtest: 5.6%/yr, -34% worst fall, negative expectancy).
-- The month-end rotation keeps paper_books; stock daily bars stay in market_bars for research.
DROP TABLE IF EXISTS swing_backtests;
DROP TABLE IF EXISTS swing_universe;
DELETE FROM paper_books WHERE name = 'swing';
