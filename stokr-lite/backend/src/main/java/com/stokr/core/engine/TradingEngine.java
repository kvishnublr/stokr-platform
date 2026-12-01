package com.stokr.core.engine;

import com.stokr.core.cost.CostModel;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;
import com.stokr.core.risk.RiskManager;
import com.stokr.core.strategy.Strategy;
import com.stokr.core.strategy.StrategyContext;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Runs strategies against a market, one step per bar, identically in backtests and live.
 *
 * <p>Each step: mark every open trade and apply its exit rules, then the daily/weekly loss stops,
 * then let strategies act. An exit check is never skipped: if a leg has no quote, the last known
 * price is used and the trade is flagged as estimated.
 */
public final class TradingEngine implements StrategyContext {

    /** Option positions are always closed by this time on their expiry day (no settlement risk). */
    public static final LocalTime EXPIRY_DAY_CUTOFF = LocalTime.of(15, 15);

    private final List<Strategy> strategies;
    private final RiskManager risk;
    private final CostModel costs;
    private final FillModel fills;
    private final TradeListener listener;
    private final Supplier<String> ids;

    private final Map<String, OpenTrade> open = new LinkedHashMap<>();
    private final Map<String, double[]> lastExitPrices = new HashMap<>();
    private final Map<String, Integer> entriesByDayKey = new HashMap<>();
    private MarketView market;
    private Strategy.Frequency stepFrequency;
    private volatile String entryBlock;

    public TradingEngine(List<Strategy> strategies, RiskManager risk, CostModel costs, FillModel fills,
                         TradeListener listener, Supplier<String> ids) {
        this.strategies = List.copyOf(strategies);
        this.risk = risk;
        this.costs = costs;
        this.fills = fills;
        this.listener = listener == null ? new TradeListener() {} : listener;
        this.ids = ids;
    }

    /** Adopts a trade opened earlier (live restart). */
    public void restore(OpenTrade t) {
        open.put(t.id, t);
    }

    /** Records an entry made earlier today (live restart) so once-a-day rules still hold. */
    public void seedEntry(LocalDate day, String strategyId, String reference) {
        entriesByDayKey.merge(day + "|" + strategyId + "|" + reference, 1, Integer::sum);
        risk.recordEntry(day);
    }

    /** While set, every new entry is refused with this reason; exits keep running. */
    public void blockEntries(String reason) {
        this.entryBlock = reason;
    }

    public List<OpenTrade> openTrades() {
        return new ArrayList<>(open.values());
    }

    public List<Strategy> strategies() {
        return strategies;
    }

    /** One step at {@code market.now()} for the strategies of the given frequency. */
    public void step(MarketView market, Strategy.Frequency frequency) {
        this.market = market;
        this.stepFrequency = frequency;
        LocalDate day = market.today();

        for (OpenTrade t : new ArrayList<>(open.values())) manage(t);

        if (risk.checkStops(day, open.values()) && risk.config().flattenOnDailyStop()) {
            for (OpenTrade t : new ArrayList<>(open.values())) {
                if (!RiskManager.isPortfolio(t.meta)) closeTrade(t, "LOSS_LIMIT_STOP", null);
            }
        }

        for (Strategy s : strategies) {
            if (s.frequency() == frequency) s.onBar(market, this);
        }
    }

    /** Closes everything at current prices (end of a backtest, manual flatten). */
    public void closeAll(MarketView market, String reason) {
        this.market = market;
        for (OpenTrade t : new ArrayList<>(open.values())) closeTrade(t, reason, null);
    }

    // ------------------------------------------------------------------ exits

    private void manage(OpenTrade t) {
        double[] exitPx = markOnly(t);
        LocalDateTime now = market.now();
        ExitRules r = t.rules;
        String reason = null;
        double[] override = null;

        LocalDate timeExitDay = r.timeExitDate != null ? r.timeExitDate : t.entryTime.toLocalDate();
        if (r.timeExit != null && !now.toLocalDate().isBefore(timeExitDay) && !now.toLocalTime().isBefore(r.timeExit)) {
            reason = "TIME_EXIT";
        }
        if (reason == null && expiresToday(t, now)) reason = "EXPIRY_DAY_CLOSE";
        if (reason == null && r.exitAtNextOpen && now.toLocalDate().isAfter(t.entryTime.toLocalDate())) {
            reason = "NEXT_OPEN";
            if (stepFrequency == Strategy.Frequency.DAILY) override = openFill(t);
        }

        boolean daily = !r.exitsOnDailyClose || stepFrequency == Strategy.Frequency.DAILY;
        if (reason == null && r.hardMaxLoss != null && t.lastPnl <= -r.hardMaxLoss) reason = "HARD_STOP";
        if (reason == null && daily && (r.priceStopBelow != null || r.priceStopAbove != null)) {
            List<Bar> bars = market.intradayBars(t.reference);
            Bar last = bars.isEmpty() ? null : bars.get(bars.size() - 1);
            double px = market.price(t.reference);
            if (stepFrequency == Strategy.Frequency.DAILY && last != null && t.product != CostModel.Product.OPTIONS) {
                // Cash on daily bars: the stop is hit if the day's range touched it; a gap through it fills at the open.
                if (r.priceStopBelow != null && last.low() <= r.priceStopBelow) {
                    reason = "STOP_PRICE";
                    override = equityStopFill(t, Math.min(last.open(), r.priceStopBelow));
                } else if (r.priceStopAbove != null && last.high() >= r.priceStopAbove) {
                    reason = "STOP_PRICE";
                    override = equityStopFill(t, Math.max(last.open(), r.priceStopAbove));
                }
            } else if (!Double.isNaN(px)) {
                if (r.priceStopBelow != null && px <= r.priceStopBelow) reason = "STOP_PRICE";
                else if (r.priceStopAbove != null && px >= r.priceStopAbove) reason = "STOP_PRICE";
            }
        }
        if (reason == null && daily && r.maxLoss != null && t.lastPnl <= -r.maxLoss) reason = "MAX_LOSS";
        if (reason == null && daily && r.target != null && t.lastPnl >= r.target) reason = "TARGET";
        if (reason == null && daily && r.trailActivate != null && r.trailLockFraction != null
                && t.peakPnl >= r.trailActivate && t.lastPnl <= t.peakPnl * r.trailLockFraction) {
            reason = "TRAIL_STOP";
        }
        if (reason == null && r.maxHoldDays != null
                && market.expiries().tradingDaysTo(t.entryTime.toLocalDate(), now.toLocalDate()) >= r.maxHoldDays) {
            reason = "MAX_HOLD";
        }
        if (reason != null) closeTrade(t, reason, override != null ? override : exitPx);
    }

    private boolean expiresToday(OpenTrade t, LocalDateTime now) {
        if (t.product != CostModel.Product.OPTIONS) return false;
        for (Leg l : t.legs) {
            LocalDate exp = l.contract().expiry();
            if (exp.isBefore(now.toLocalDate())) return true;
            if (exp.equals(now.toLocalDate()) && !now.toLocalTime().isBefore(EXPIRY_DAY_CUTOFF)) return true;
        }
        return false;
    }

    /** Exit prices at today's open for cash/futures legs (daily bars), with the quote's spread; null if unavailable. */
    private double[] openFill(OpenTrade t) {
        double[] px = new double[t.legs.size()];
        for (int i = 0; i < t.legs.size(); i++) {
            Leg l = t.legs.get(i);
            if (l.isOption()) return null;
            List<Bar> bars = market.intradayBars(l.equitySymbol());
            Quote q = market.equityQuote(l.equitySymbol());
            if (bars.isEmpty() || q == null) return null;
            double half = Math.max(0, (q.ask() - q.bid()) / 2);
            double open = bars.get(0).open();
            px[i] = l.side().opposite() == Side.SELL ? open - half : open + half;
        }
        return px;
    }

    /** For a single-leg cash position, the exit price at a stop level (minus slippage). */
    private double[] equityStopFill(OpenTrade t, double level) {
        if (t.legs.size() != 1 || t.legs.get(0).isOption()) return null;
        boolean selling = t.legs.get(0).side().opposite() == Side.SELL;
        double slip = FillModel.TICK;
        return new double[]{selling ? Math.max(FillModel.TICK, level - slip) : level + slip};
    }

    private double[] markOnly(OpenTrade t) {
        List<Quote> quotes = new ArrayList<>();
        boolean synthetic = false;
        double[] previous = lastExitPrices.get(t.id);
        double[] px = new double[t.legs.size()];
        for (int i = 0; i < t.legs.size(); i++) {
            Leg l = t.legs.get(i);
            Quote q = l.isOption() ? market.quote(l.contract()) : market.equityQuote(l.equitySymbol());
            if (q == null || q.mid() <= 0) {
                // No price at all: keep managing on the last known (or entry) price rather than skipping.
                px[i] = previous != null ? previous[i] : t.entryPrices[i];
                synthetic = true;
            } else {
                px[i] = fills.price(q, l.side().opposite());
                synthetic |= q.synthetic();
            }
            quotes.add(q);
        }
        lastExitPrices.put(t.id, px);
        double pnl = t.grossPnl(px) - t.entryCharges - t.exitCharges(px, costs);
        t.lastPnl = pnl;
        t.peakPnl = Math.max(t.peakPnl, pnl);
        t.lastMarkSynthetic = synthetic;
        t.lastMarkTime = market.now();
        listener.onMark(t);
        return px;
    }

    private void closeTrade(OpenTrade t, String reason, double[] exitPx) {
        if (!open.containsKey(t.id)) return;
        double[] px = exitPx != null ? exitPx : markOnly(t);
        double gross = t.grossPnl(px);
        double charges = t.entryCharges + t.exitCharges(px, costs);
        ClosedTrade c = new ClosedTrade(t.id, t.strategyId, t.reference, t.product.name(), t.legLabels(),
                t.entryPrices.clone(), px.clone(), t.entryTime, market.now(), gross, charges, gross - charges,
                t.riskRupees, t.reason, reason, t.syntheticEntry || t.lastMarkSynthetic, new LinkedHashMap<>(t.meta));
        open.remove(t.id);
        lastExitPrices.remove(t.id);
        risk.recordClose(c);
        listener.onClose(t, c);
    }

    // ------------------------------------------------------------------ StrategyContext

    @Override
    public List<OpenTrade> openTrades(String strategyId) {
        return open.values().stream().filter(t -> t.strategyId.equals(strategyId)).toList();
    }

    @Override
    public int entriesToday(String strategyId, String reference) {
        return entriesByDayKey.getOrDefault(market.today() + "|" + strategyId + "|" + reference, 0);
    }

    @Override
    public Optional<OpenTrade> open(TradePlan plan) {
        LocalDate day = market.today();
        String reject = entryBlock != null ? entryBlock : risk.rejectReason(plan, day, open.values());
        if (reject != null) {
            listener.onRejected(plan, reject);
            return Optional.empty();
        }
        double[] px = new double[plan.legs().size()];
        double charges = 0;
        boolean synthetic = false;
        for (int i = 0; i < plan.legs().size(); i++) {
            Leg l = plan.legs().get(i);
            Quote q = l.isOption() ? market.quote(l.contract()) : market.equityQuote(l.equitySymbol());
            if (!fills.canEnter(q)) {
                listener.onRejected(plan, "No tradable quote for " + l.label());
                return Optional.empty();
            }
            px[i] = fills.price(q, l.side());
            charges += costs.orderCost(plan.product(), l.side(), px[i], l.quantity());
            synthetic |= q.synthetic();
        }
        OpenTrade t = new OpenTrade(ids.get(), plan, px, market.now(), charges, synthetic);
        t.lastPnl = -charges;
        open.put(t.id, t);
        if (!RiskManager.isPortfolio(plan.meta())) risk.recordEntry(day);
        entriesByDayKey.merge(day + "|" + plan.strategyId() + "|" + plan.reference(), 1, Integer::sum);
        listener.onOpen(t);
        return Optional.of(t);
    }

    @Override
    public void close(OpenTrade trade, String reason) {
        closeTrade(trade, reason, null);
    }

    @Override
    public RiskManager risk() {
        return risk;
    }

    @Override
    public void note(String strategyId, String message) {
        listener.onNote(strategyId, message);
    }
}
