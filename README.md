# Stokr

One strategy, run the same way in backtests and live (paper): the **NIFTY range-day expiry iron condor**.

On NIFTY expiry day only, when the session is a quiet RANGE day, it sells strikes
outside the opening range plus a straddle-based buffer, with wings that cap the loss. It takes profit at
70% of the credit, stops when the credit is lost or the index reaches a short strike, and is always out
the same day. Everything runs in **PAPER** mode: live prices, simulated fills at bid/ask, no broker orders.

## Layout (`stokr-lite/backend/src/main/java/com/stokr`)

| Package | What |
|---|---|
| `core/strategy` | `RangeExpiryCondorStrategy`, `DayTypeClassifier`, indicators |
| `core/engine` | `TradingEngine` (exits, fills, margin-capped sizing), trades |
| `core/risk` | `RiskConfig`, `RiskManager` (per-trade risk capped by the monthly room; daily / weekly / monthly stops), `MarginModel` |
| `core/cost` | Zerodha + statutory option charges |
| `core/market` | NIFTY expiry calendar, option pricing model (Black-Scholes on India VIX), NSE symbols |
| `core/backtest` | Minute replay, metrics, sweeps, walk-forward, Monte Carlo, pass/fail gate |
| `core/data` | Zerodha history and quotes, NSE bhavcopy, pricing-model calibration |
| `core/live` | Runs every minute in market hours, records the NIFTY option chain, stores trades |
| `arbitrage` | Cash-futures arbitrage scanner (paper): every 5 minutes, opens only above the net yield threshold |
| `zerodha` | Kite login (browser or 08:30 auto-login with TOTP) for market data |
| `auth`, `config`, `admin`, `risk` | Sign-in, security, users, kill switch |

UI (`stokr-lite/frontend`): Overview, Backtest, Trade History, Strategies & Risk, Market Data, Zerodha,
and admin Users / Kill Switch.

## Default risk (Rs 5 lakh)

1.5% risk per trade, capped by what is left of the month's 1.5% loss limit; daily stop 1.5%, weekly 3%;
at most 2 open trades and 3 entries a day; lots cut to what pledged collateral (capital less a 10% haircut)
could margin. Collateral yield (6.5%/yr on a pledged liquid ETF) is shown next to trading P&L.

## Settings

| Variable | Notes |
|---|---|
| `JWT_SECRET` | Required, 32+ random characters. |
| `SPRING_DATASOURCE_PASSWORD` | Required. `SPRING_DATASOURCE_URL` defaults to `jdbc:postgresql://localhost:5432/stokr_lite`. |
| `ZERODHA_API_KEY`, `ZERODHA_API_SECRET` | Kite Connect app. Its redirect URL must be `https://<host>/api/broker/zerodha/callback`. |
| `STOKR_REGISTRATION_ENABLED` | Optional; sign-up is off except for the first (admin) account. |
| `STOKR_MARKET_HOLIDAYS` | Optional extra holidays (yyyy-MM-dd, comma-separated). |

`stokr.core.live.enabled=false` stops the live runner; `stokr.core.recorder.enabled=false` stops chain recording.

## Operations (GitHub Actions, "Deploy to Contabo (manual)")

| Mode | Does |
|---|---|
| `deploy` | Builds and releases the branch; rolls back if the health check fails |
| `diagnose` | Read-only server report |
| `research` | Runs `scripts/research_plan.json` backtests on the server |
| `report` | Paper trades with planned risk, worst/best marks, events |
| `enable` | Enables strategies / sets risk (`_RISK_:key=value+...`), paper only |

## Build and test

```bash
cd stokr-lite/backend && mvn test
cd stokr-lite/frontend && npm ci && npm run build
```
