package com.stokr.buyback;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The small-shareholder tender-offer arithmetic. A "small shareholder" holds shares worth up to 2 lakh on the record date and
 * gets a reserved 15% of the buyback, where far fewer shares are usually tendered, so a larger share of each holding is
 * accepted. Buy just under 2 lakh worth before the record date, tender all, sell what is not accepted after the result.
 * Charges: delivery STT 0.1% on buy and on each sale (the tender included), stamp 0.015% on buy, exchange fees, DP charge on
 * each sale. Tax (buybacks announced from 1 April 2026): capital gains on the gain only, short-term at 20% when held under a
 * year (earlier buybacks were taxed as dividend on the whole payout, which this does not model).
 */
public final class BuybackCalculator {

    public static final double SMALL_HOLDER_LIMIT = 200_000;
    static final double STT = 0.001, STAMP = 0.00015, EXCHANGE = 0.0000297, DP = 15.93, STCG = 0.20;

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
        int acc = (int) Math.floor(n * Math.max(0, Math.min(1, acceptance)));
        int rest = n - acc;
        double exit = price * (1 - dropPct);
        double cost = n * price;
        double gross = acc * (bb - price) + rest * (exit - price);
        double charges = cost * (STT + STAMP + EXCHANGE)
                + acc * bb * (STT + EXCHANGE) + (acc > 0 ? DP : 0)
                + rest * exit * (STT + EXCHANGE) + (rest > 0 ? DP : 0);
        double tax = Math.max(0, gross - charges) * STCG;
        double net = gross - charges - tax;
        return new Scenario(label, acceptance, dropPct, acc, round(gross), round(charges), round(tax), round(net), round(cost > 0 ? net / cost * 100 : 0));
    }

    /** The scenario grid for one offer at the current price, plus the headline numbers. */
    public static Map<String, Object> evaluate(double price, double bb, Double entitlement, Double estAcceptance, LocalDate today,
                                               LocalDate recordDate, LocalDate payoutDate) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = shares(price);
        m.put("price", price);
        m.put("shares", n);
        m.put("investment", round(n * price));
        m.put("premiumPct", round(price > 0 ? (bb - price) / price * 100 : 0));
        double base = estAcceptance != null ? estAcceptance : entitlement != null ? entitlement : 0.5;
        m.put("baseAcceptance", base);
        List<Scenario> grid = new ArrayList<>();
        double[] acc = entitlement != null ? new double[]{entitlement, base, Math.min(1, base * 1.5), 1.0} : new double[]{0.25, base, 0.75, 1.0};
        for (double a : acc) for (double drop : new double[]{0, 0.05, 0.10})
            grid.add(scenario(String.format("%.0f%% accepted, rest %s", a * 100, drop == 0 ? "sold at today's price" : String.format("sold %.0f%% lower", drop * 100)),
                    n, price, bb, a, drop));
        m.put("scenarios", grid);
        Scenario expected = scenario("expected", n, price, bb, base, 0.05);
        m.put("expected", expected);
        Scenario worst = scenario("worst", n, price, bb, entitlement != null ? entitlement : 0.25, 0.10);
        m.put("worst", worst);
        // days the money is tied up: buy one trading day before the record date, paid about a week after the offer closes
        LocalDate buy = recordDate == null ? null : recordDate.minusDays(1);
        LocalDate paid = payoutDate != null ? payoutDate : recordDate == null ? null : recordDate.plusDays(21);
        if (buy != null && paid != null) {
            long days = Math.max(1, ChronoUnit.DAYS.between(buy, paid));
            m.put("buyBy", buy.toString());
            m.put("daysTiedUp", days);
            m.put("expectedAnnualPct", round(expected.returnPct() * 365.0 / days));
        }
        m.put("enterable", recordDate != null && !today.isAfter(recordDate.minusDays(1)));
        return m;
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
