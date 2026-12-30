package com.stokr.buyback;

import com.stokr.marketdata.MarketCalendar;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The small-shareholder tender-offer arithmetic. A "small shareholder" holds shares worth up to 2 lakh on the record date and
 * gets a reserved 15% of the buyback, where far fewer shares are usually tendered, so a larger share of each holding is
 * accepted. Buy just under 2 lakh worth on the last trading day before the record date (T+1 settlement), tender all, sell
 * what is not accepted once it comes back. Charges: delivery STT 0.1% on buy and on each sale (the tender included), stamp
 * 0.015% on buy, exchange fees, DP charge on each sale. Tax (buybacks announced from 1 April 2026): capital gains on the gain
 * only, short-term at 20% when held under a year (earlier buybacks were taxed as dividend on the whole payout, not modelled).
 *
 * <p>Acceptance: the entitlement ratio from the letter of offer is the floor (what is accepted even if every small holder
 * tenders); our estimate is never below it. With neither known the base is 20% (recent final small-holder acceptance ran 17-25%) and the floor 7% (recent entitlements 5-18%), both marked as assumed. After the
 * buyback the share usually falls back toward its old price, so the unaccepted shares are assumed sold 10% lower (expected)
 * and 20% lower (worst, with only the entitlement accepted).
 */
public final class BuybackCalculator {

    public static final double SMALL_HOLDER_LIMIT = 200_000;
    static final double STT = 0.001, STAMP = 0.00015, EXCHANGE = 0.0000297, DP = 15.93, STCG = 0.20;
    static final double ASSUMED_ACCEPTANCE = 0.20, ASSUMED_FLOOR = 0.07, EXPECTED_DROP = 0.10, WORST_DROP = 0.20;
    /** Trading days after the tender closes until the unaccepted shares are back and can be sold, when no payout date is given. */
    static final int RETURN_DAYS = 4;

    private BuybackCalculator() {
    }

    public record Scenario(String label, double acceptance, double dropPct, int accepted, double gross, double charges, double tax,
                           double net, double returnPct) {
    }

    /** Shares that keep the holding just under the small-shareholder limit at {@code price}. */
    public static int shares(double price) {
        return price <= 0 ? 0 : (int) Math.floor((SMALL_HOLDER_LIMIT * 0.995) / price);
    }

    /**
     * Result of buying {@code n} at {@code price}, {@code acceptance} of them accepted at {@code bb}, the rest sold after the
     * result at {@code price * (1 - dropPct)}.
     */
    public static Scenario scenario(String label, int n, double price, double bb, double acceptance, double dropPct) {
        return settle(label, n, price, bb, acceptance, price * (1 - dropPct));
    }

    /** Result of {@code n} bought at {@code price}, {@code acceptance} of them accepted at {@code bb}, the rest sold at {@code exit}. */
    public static Scenario settle(String label, int n, double price, double bb, double acceptance, double exit) {
        int acc = (int) Math.floor(n * Math.max(0, Math.min(1, acceptance)) + 1e-9);
        int rest = n - acc;
        double cost = n * price;
        double gross = acc * (bb - price) + rest * (exit - price);
        double charges = cost * (STT + STAMP + EXCHANGE)
                + acc * bb * (STT + EXCHANGE) + (acc > 0 ? DP : 0)
                + rest * exit * (STT + EXCHANGE) + (rest > 0 ? DP : 0);
        double tax = Math.max(0, gross - charges) * STCG;
        double net = gross - charges - tax;
        double drop = price > 0 ? 1 - exit / price : 0;
        return new Scenario(label, acceptance, round(drop), acc, round(gross), round(charges), round(tax), round(net), round(cost > 0 ? net / cost * 100 : 0));
    }

    /** The last trading day before {@code recordDate}: shares bought then settle (T+1) on the record date. */
    public static LocalDate buyBy(LocalDate recordDate) {
        if (recordDate == null) return null;
        LocalDate d = recordDate.minusDays(1);
        while (!MarketCalendar.isTradingDay(d)) d = d.minusDays(1);
        return d;
    }

    /** The trading day the unaccepted shares can be sold: the payout date, else {@link #RETURN_DAYS} trading days after close. */
    public static LocalDate sellDay(LocalDate closeDate, LocalDate payoutDate) {
        LocalDate d;
        if (payoutDate != null) d = payoutDate;
        else if (closeDate != null) {
            d = closeDate;
            for (int n = 0; n < RETURN_DAYS; ) {
                d = d.plusDays(1);
                if (MarketCalendar.isTradingDay(d)) n++;
            }
        } else return null;
        while (!MarketCalendar.isTradingDay(d)) d = d.plusDays(1);
        return d;
    }

    /** Acceptance used for the plan: our estimate (or historical 20% base when only entitlement floor is known), never below entitlement. */
    public static double baseAcceptance(Double entitlement, Double estimate) {
        if (estimate != null && entitlement != null) return Math.max(estimate, entitlement);
        if (estimate != null) return estimate;
        if (entitlement != null) return Math.max(entitlement, ASSUMED_ACCEPTANCE);
        return ASSUMED_ACCEPTANCE;
    }

    public static double floorAcceptance(Double entitlement) {
        return entitlement != null ? entitlement : ASSUMED_FLOOR;
    }

    /**
     * Where an offer stands today: BEFORE (buy day ahead), BUY_DAY, MISSED (the buy day has passed with no position),
     * or, with a position, HOLDING (tender running / result awaited), SELL_DUE, SETTLED, or SKIPPED when the automatic buy declined. DATES_MISSING without a record date.
     */
    public static String phase(LocalDate today, LocalDate recordDate, LocalDate sellDay, String paperStatus) {
        if (paperStatus != null) {
            if ("SETTLED".equals(paperStatus) || "SKIPPED".equals(paperStatus)) return paperStatus;
            if (sellDay != null && !today.isBefore(sellDay)) return "SELL_DUE";
            return "HOLDING";
        }
        if (recordDate == null) return "DATES_MISSING";
        LocalDate buy = buyBy(recordDate);
        if (today.isBefore(buy)) return "BEFORE";
        if (today.equals(buy)) return "BUY_DAY";
        return "MISSED";
    }

    /** The plan for one offer at the current price: shares, premium, expected and worst outcome, the scenario grid. */
    public static Map<String, Object> evaluate(double price, double bb, Double entitlement, Double estAcceptance, LocalDate today,
                                               LocalDate recordDate, LocalDate closeDate, LocalDate payoutDate) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = shares(price);
        m.put("price", price);
        m.put("shares", n);
        m.put("investment", round(n * price));
        m.put("premiumPct", round(price > 0 ? (bb - price) / price * 100 : 0));
        double base = baseAcceptance(entitlement, estAcceptance), floor = floorAcceptance(entitlement);
        m.put("baseAcceptance", base);
        m.put("floorAcceptance", floor);
        m.put("acceptanceAssumed", entitlement == null && estAcceptance == null);
        m.put("floorAssumed", entitlement == null);
        List<Scenario> grid = new ArrayList<>();
        double[] acc = {floor, base, Math.min(1, Math.max(base * 1.5, base + 0.1)), 1.0};
        for (double a : java.util.Arrays.stream(acc).distinct().toArray())
            for (double drop : new double[]{0, EXPECTED_DROP, WORST_DROP})
                grid.add(scenario(String.format("%.0f%% accepted, rest %s", a * 100, drop == 0 ? "sold at today's price" : String.format("sold %.0f%% lower", drop * 100)),
                        n, price, bb, a, drop));
        m.put("scenarios", grid);
        Scenario expected = scenario("expected", n, price, bb, base, EXPECTED_DROP);
        Scenario worst = scenario("worst", n, price, bb, floor, WORST_DROP);
        m.put("expected", expected);
        m.put("worst", worst);
        // break-even: the fall in the unaccepted shares the expected acceptance can absorb
        int acc0 = (int) Math.floor(n * base), rest0 = n - acc0;
        m.put("breakEvenDropPct", rest0 > 0 && price > 0 ? round(acc0 * (bb - price) / (rest0 * price) * 100) : null);
        LocalDate buy = buyBy(recordDate), sell = sellDay(closeDate, payoutDate);
        if (buy != null) m.put("buyBy", buy.toString());
        if (sell != null) m.put("sellDay", sell.toString());
        if (buy != null && sell != null) m.put("daysTiedUp", Math.max(1, ChronoUnit.DAYS.between(buy, sell)));
        m.put("enterable", buy != null && !today.isAfter(buy));
        return m;
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
