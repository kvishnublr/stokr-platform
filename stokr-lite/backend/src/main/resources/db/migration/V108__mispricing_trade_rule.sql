-- Which confirmation rule produced each paper execution, so P&L is judged on the current rule only.
ALTER TABLE mispricing_trades ADD COLUMN IF NOT EXISTS rule VARCHAR(20);
UPDATE mispricing_trades SET rule = 'pre-confirm' WHERE rule IS NULL;
