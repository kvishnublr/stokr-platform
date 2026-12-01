# Stokr v10 core

A lean rebuild of stokr-lite: one trading engine that runs the same strategy code in backtests and
live (paper), one set of risk limits, and only strategies that have to prove themselves in a
backtest before they trade.

## What is in it

| Area | Where |
|---|---|
| Trading engine, exits, fills | `stokr-lite/backend/src/main/java/com/stokr/core/engine` |
| Risk limits | `core/risk` (risk per trade, daily and weekly loss stops, position and entry caps) |
| NSE charges | `core/cost/CostModel` (brokerage, STT, exchange, SEBI, stamp, GST, DP) |
| Strategies | `core/strategy`: `TREND_DEBIT_SPREAD`, `RANGE_EXPIRY_CONDOR`, `CASH_MOMENTUM_SWING`, chosen by `DayTypeClassifier` |
| Backtesting | `core/backtest`: minute replay, metrics, sweeps, walk-forward, Monte Carlo, pass/fail gate |
| Data | `core/data`: Zerodha history loader, quote client, NSE bhavcopy, model calibration |
| Live (paper) | `core/live`: runs every minute, records the option chain, persists trades |
| UI | `stokr-lite/frontend/src/pages/core`: Overview, Backtest, Trade History, Strategies & Risk, Market Data |

Everything trades in **PAPER** mode: real prices, simulated fills at bid/ask, no broker orders.

## Required settings (the app refuses to start without them)

| Variable | Notes |
|---|---|
| `JWT_SECRET` | 32+ random characters. The value that used to be in `application.yml` is rejected because it was public. Changing it signs everyone out once. |
| `SPRING_DATASOURCE_PASSWORD` | Database password (no default any more). |
| `SPRING_DATASOURCE_URL` | Defaults to `jdbc:postgresql://localhost:5432/stokr_lite`. |
| `ZERODHA_API_KEY` / `broker.zerodha.api-key` | Needed for history, quotes and the live runner. |

Optional: `STOKR_REGISTRATION_ENABLED=true` re-opens self sign-up (off by default; the first account
on an empty database becomes ADMIN). `stokr.core.live.enabled=false` stops the live runner;
`stokr.core.recorder.enabled=false` stops option-chain recording.

## Going live with v10 (checklist)

1. Rotate the root password, the Postgres password and the Zerodha / Motilal secrets.
2. Close port 8081 to the internet (only nginx on 443 should be public).
3. Add `JWT_SECRET` and `SPRING_DATASOURCE_PASSWORD` to the `stokr-lite` systemd unit
   (`Environment=` or an `EnvironmentFile`). The deploy script checks this and stops otherwise.
4. Close or let expire every position opened by the old code: v10 does not manage them, and the
   Overview page lists them until they are gone.
5. Fix the nightly database backup and test a restore.
6. Deploy: GitHub Actions, "Deploy to Contabo (manual)", run it on `Release_v10_core`. Pushes no
   longer deploy anything.
7. On the Market Data page load at least 12 months of history, then the NSE bhavcopy for the same
   period and check the model error.
8. Backtest each strategy (single run, then sweep, then walk-forward). Enable only those whose
   result passes the checklist, in paper mode, and compare paper results with the backtest for
   2 to 4 weeks before any real money.

## Building and testing

```bash
cd stokr-lite/backend && mvn test        # engine, strategies, backtester, security, parsers
cd stokr-lite/frontend && npm ci && npm run build
```

Note: the older migrations (before V100) do not all apply to an empty database; production is past
them. V100 (`V100__v10_core.sql`) adds everything v10 needs and is safe on the existing database.
