package com.stokr.core.engine;

import com.stokr.core.cost.CostModel;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Quote;
import com.stokr.core.risk.MarginModel;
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
 * Runs strategies against a market, one step per 1-minute bar, identically in backtests and live.
 *
 * <p>Each step: mark every open trade and apply its exit rules, then the daily/weekly/monthly loss
 * limits, then let strategies act. An exit check is never skipped: if a leg has no quote, the last
 * known price is used and the trade is flagged as estimated.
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

    /** One step at {@code market.now()}. */
    public void step(MarketView market) {
        this.market = market;
        LocalDate day = market.today();
        for (OpenTrade t : new ArrayList<>(open.values())) manage(t);
        if (risk.checkStops(day, open.values()) && risk.config().flattenOnDailyStop()) {
            for (OpenTrade t : new ArrayList<>(open.values())) closeTrade(t, "LOSS_LIMIT_STOP", null);
        }
        for (Strategy s : strategies) s.onBar(market, this);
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
        if (r.timeExit != null && !now.toLocalTime().isBefore(r.timeExit)) reason = "TIME_EXIT";
        if (reason == null && expiresToday(t, now)) reason = "EXPIRY_DAY_CLOSE";
        if (reason == null) {
            double px = market.price(t.reference);
            if (!Double.isNaN(px)) {
                if (r.priceStopBelow != null && px <= r.priceStopBelow) reason = "STOP_PRICE";
                else if (r.priceStopAbove != null && px >= r.priceStopAbove) reason = "STOP_PRICE";
            }
        }
        if (reason == null && r.maxLoss != null && t.lastPnl <= -r.maxLoss) reason = "MAX_LOSS";
        if (reason == null && r.target != null && t.lastPnl >= r.target) reason = "TARGET";
        if (reason == null && r.trailActivate != null && r.trailLockFraction != null
                && t.peakPnl >= r.trailActivate && t.lastPnl <= t.peakPnl * r.trailLockFraction) {
            reason = "TRAIL_STOP";
        }
        if (reason != null) closeTrade(t, reason, exitPx);
    }

    private static boolean expiresToday(OpenTrade t, LocalDateTime now) {
        for (Leg l : t.legs) {
            LocalDate exp = l.contract().expiry();
            if (exp.isBefore(now.toLocalDate())) return true;
            if (exp.equals(now.toLocalDate()) && !now.toLocalTime().isBefore(EXPIRY_DAY_CUTOFF)) return true;
        }
        return false;
    }

    private double[] markOnly(OpenTrade t) {
        boolean synthetic = false;
        double[] previous = lastExitPrices.get(t.id);
        double[] px = new double[t.legs.size()];
        for (int i = 0; i < t.legs.size(); i++) {
            Leg l = t.legs.get(i);
            Quote q = market.quote(l.contract());
            if (q == null || q.mid() <= 0) {
                // No price at all: keep managing on the last known (or entry) price rather than skipping.
                px[i] = previous != null ? previous[i] : t.entryPrices[i];
                synthetic = true;
            } else {
                px[i] = fills.price(q, l.side().opposite());
                synthetic |= q.synthetic();
            }
        }
        lastExitPrices.put(t.id, px);
        double pnl = t.grossPnl(px) - t.entryCharges - t.exitCharges(px, costs);
        t.lastPnl = pnl;
        t.peakPnl = Math.max(t.peakPnl, pnl);
        t.troughPnl = Math.min(t.troughPnl, pnl);
        t.lastMarkSynthetic = synthetic;
        t.lastMarkTime = market.now();
        t.lastMarks = px.clone();
        listener.onMark(t);
        return px;
    }

    private void closeTrade(OpenTrade t, String reason, double[] exitPx) {
        if (!open.containsKey(t.id)) return;
        double[] px = exitPx != null ? exitPx : markOnly(t);
        double gross = t.grossPnl(px);
        double charges = t.entryCharges + t.exitCharges(px, costs);
        Map<String, Object> meta = new LinkedHashMap<>(t.meta);
        meta.put("worstPnl", Math.round(t.troughPnl));
        meta.put("bestPnl", Math.round(t.peakPnl));
        ClosedTrade c = new ClosedTrade(t.id, t.strategyId, t.reference, t.legLabels(), t.entryPrices.clone(), px.clone(),
                t.entryTime, market.now(), gross, charges, gross - charges, t.riskRupees, t.reason, reason,
                t.syntheticEntry || t.lastMarkSynthetic, meta);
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
        boolean synthetic = false;
        for (int i = 0; i < plan.legs().size(); i++) {
            Leg l = plan.legs().get(i);
            Quote q = market.quote(l.contract());
            if (!fills.canEnter(q)) {
                listener.onRejected(plan, "No tradable quote for " + l.label());
                return Optional.empty();
            }
            px[i] = fills.price(q, l.side());
            synthetic |= q.synthetic();
        }
        // Never hold more than the pledged collateral could margin: scale down by whole lots, or refuse.
        double usable = MarginModel.usableCollateral(risk.config());
        double inUse = MarginModel.used(open.values(), market::price, day);
        double need = MarginModel.margin(plan.legs(), px, market::price, day);
        if (inUse + need > usable) {
            TradePlan smaller = scaleToMargin(plan, usable - inUse, need);
            if (smaller == null) {
                listener.onRejected(plan, String.format("Margin: needs ~Rs %,d, free ~Rs %,d of Rs %,d collateral",
                        Math.round(need), Math.round(Math.max(0, usable - inUse)), Math.round(usable)));
                return Optional.empty();
            }
            listener.onNote(plan.strategyId(), String.format("%s scaled to %d units for margin (~Rs %,d free)",
                    plan.reference(), smaller.legs().get(0).quantity(), Math.round(usable - inUse)));
            plan = smaller;
        }
        double charges = 0;
        for (int i = 0; i < plan.legs().size(); i++) {
            Leg l = plan.legs().get(i);
            charges += costs.orderCost(l.side(), px[i], l.quantity());
        }
        OpenTrade t = new OpenTrade(ids.get(), plan, px, market.now(), charges, synthetic);
        t.lastPnl = -charges;
        t.troughPnl = -charges;
        open.put(t.id, t);
        risk.recordEntry(day);
        entriesByDayKey.merge(day + "|" + plan.strategyId() + "|" + plan.reference(), 1, Integer::sum);
        listener.onOpen(t);
        return Optional.of(t);
    }

    /**
     * The plan with every leg's quantity cut to the same whole number of lots that fits {@code free}
     * margin; its risk and rupee exit limits scale with it. Null if not even one lot fits.
     */
    private TradePlan scaleToMargin(TradePlan plan, double free, double need) {
        if (free <= 0 || need <= 0) return null;
        Leg first = plan.legs().get(0);
        int lot = Math.max(1, market.lotSize(first.contract().underlying()));
        int lots = first.quantity() / lot;
        int fit = (int) Math.floor(lots * free / need);
        if (fit < 1 || fit >= lots) return null;
        double f = (double) fit / lots;
        List<Leg> legs = new ArrayList<>();
        for (Leg l : plan.legs()) legs.add(Leg.option(l.contract(), l.side(), (int) Math.round(l.quantity() * f)));
        ExitRules rules = (plan.rules() == null ? new ExitRules() : plan.rules()).scaled(f);
        Map<String, Object> meta = new LinkedHashMap<>(plan.meta());
        if (meta.get("lots") instanceof Number) meta.put("lots", fit);
        meta.put("scaledForMargin", true);
        return new TradePlan(plan.strategyId(), plan.reference(), legs, rules, plan.riskRupees() * f, plan.reason(), meta);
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
