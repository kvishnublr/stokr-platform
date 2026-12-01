package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Quote;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Shared pieces for the daily (end-of-day) neutral option strategies. */
final class NeutralOptions {

    private NeutralOptions() {}

    /** Completed daily bars plus today's bar (the daily step sees today's bar via intradayBars). */
    static List<Bar> withToday(MarketView m, String instrument, int count) {
        List<Bar> out = new ArrayList<>(m.dailyBars(instrument, count));
        List<Bar> today = m.intradayBars(instrument);
        if (!today.isEmpty()) out.add(today.get(today.size() - 1));
        return out;
    }

    /** Annualized close-to-close volatility (%) of the last {@code n} daily returns. */
    static double realizedVolPct(List<Bar> bars, int n) {
        List<Double> r = new ArrayList<>();
        for (int i = Math.max(1, bars.size() - n); i < bars.size(); i++) r.add(Math.log(bars.get(i).close() / bars.get(i - 1).close()));
        if (r.size() < 2) return Double.NaN;
        double mean = r.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = r.stream().mapToDouble(x -> (x - mean) * (x - mean)).sum() / (r.size() - 1);
        return Math.sqrt(var * 252) * 100;
    }

    /** Nearest expiry at least {@code minDte} trading days away, or null if that is more than {@code maxDte}. */
    static LocalDate expiryWithin(MarketView m, String u, int minDte, int maxDte) {
        ExpiryCalendar cal = m.expiries();
        LocalDate today = m.today();
        LocalDate e = cal.nearest(u, today);
        while (cal.tradingDaysTo(today, e) < minDte) e = cal.nearest(u, e.plusDays(1));
        return cal.tradingDaysTo(today, e) > maxDte ? null : e;
    }

    /** The expiry after {@code e}. */
    static LocalDate nextExpiry(MarketView m, String u, LocalDate e) {
        return m.expiries().nearest(u, e.plusDays(1));
    }

    /** One standard deviation move (points) to {@code expiry} implied by India VIX. */
    static double expectedMove(MarketView m, String u, double spot, LocalDate expiry) {
        long days = Math.max(1, expiry.toEpochDay() - m.today().toEpochDay());
        return spot * m.vix() * Instruments.ivMultiplier(u) / 100 * Math.sqrt(days / 365.0);
    }

    static int strikeAbove(String u, double level) {
        int step = Instruments.strikeStep(u);
        return (int) (Math.ceil(level / step) * step);
    }

    static int strikeBelow(String u, double level) {
        int step = Instruments.strikeStep(u);
        return (int) (Math.floor(level / step) * step);
    }

    /** Net premium received (positive) or paid (negative) per unit, at the prices a fill would get. */
    static Double netCredit(MarketView m, List<Leg> legsPerUnit) {
        double net = 0;
        for (Leg l : legsPerUnit) {
            Quote q = m.quote(l.contract());
            if (q == null || q.mid() <= 0) return null;
            net += l.side() == com.stokr.core.model.Side.SELL ? q.sellPrice() : -q.buyPrice();
        }
        return net;
    }

    /** Lots that fit the per-trade stop budget and the gap-loss cap; 0 if none. */
    static int lots(StrategyContext ctx, double stopPerLot, double worstPerLot, double maxGapLossPct, int maxLots) {
        int lots = ctx.risk().sizeFor(stopPerLot, maxLots);
        if (worstPerLot > 0) {
            lots = Math.min(lots, (int) Math.floor(ctx.risk().config().capital() * maxGapLossPct / 100 / worstPerLot));
        }
        return Math.max(0, lots);
    }

    static List<Leg> scale(List<Leg> perUnit, int qty) {
        List<Leg> out = new ArrayList<>();
        for (Leg l : perUnit) out.add(Leg.option(l.contract(), l.side(), qty));
        return out;
    }

    static TradePlan plan(String id, String u, List<Leg> legs, ExitRules rules, double risk, String reason, Map<String, Object> meta) {
        return new TradePlan(id, u, CostModel.Product.OPTIONS, legs, rules, risk, reason, meta);
    }

    /** Earliest expiry among a trade's legs. */
    static LocalDate firstExpiry(OpenTrade t) {
        LocalDate e = null;
        for (Leg l : t.legs) {
            LocalDate x = l.contract().expiry();
            if (e == null || x.isBefore(e)) e = x;
        }
        return e;
    }

    static Contract call(String u, LocalDate e, int k) {
        return new Contract(u, e, k, com.stokr.core.model.OptionType.CE);
    }

    static Contract put(String u, LocalDate e, int k) {
        return new Contract(u, e, k, com.stokr.core.model.OptionType.PE);
    }

    static double r2(double x) {
        return Math.round(x * 100) / 100.0;
    }
}
