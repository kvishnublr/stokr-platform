package com.stokr.mispricing;

import com.stokr.core.model.Bar;

import java.time.LocalTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Same-day ("expiry-day") trades are the only ones that can be intraday without an exit order: they settle at 15:30 in
 * cash, so no exit spread and no futures STT. This scores them honestly.
 *
 * <p>Expiry settlement trades (bought or sold in 15:00-15:30 because the settlement is the time-average of the index over
 * that window, not the 15:30 print) are valued at the actual settlement, rebuilt from NIFTY 50 minute bars as the
 * average of the closes from 15:00 to 15:29. NSE averages traded prices; the minute-close average is a close proxy.
 */
public final class ExpiryStudy {

    private ExpiryStudy() {
    }

    static final LocalTime WINDOW_START = LocalTime.of(15, 0), WINDOW_END = LocalTime.of(15, 30);
    private static final Pattern SETTLE_DESC = Pattern.compile("(?i)(buy|sell)\\s+(\\d+)\\s+(CE|PE)");

    /** Average of minute closes in [15:00, 15:30); null when fewer than 25 of the 30 minutes are present. */
    public static Double settlementAverage(List<Bar> bars) {
        double sum = 0;
        int n = 0;
        for (Bar b : bars) {
            LocalTime t = b.time().toLocalTime();
            if (t.isBefore(WINDOW_START) || !t.isBefore(WINDOW_END)) continue;
            sum += b.close();
            n++;
        }
        return n >= 25 ? sum / n : null;
    }

    /** Result of one settlement-window trade at the actual settlement. */
    public record Scored(boolean buy, int strike, String type, double price, int units, double settlement, double payoff,
                         double charges, double exercise, double net) {
    }

    /**
     * Values a settlement trade (one option, bought or sold) at settlement {@code s}: the option pays its intrinsic value;
     * a long that finishes in the money also pays exercise STT. Null if the description is not a settlement trade.
     */
    public static Scored score(String description, double filled, int lots, int lot, double s, OptionCosts k) {
        Matcher m = SETTLE_DESC.matcher(description == null ? "" : description);
        if (!m.find() || lots < 1) return null;
        boolean buy = m.group(1).equalsIgnoreCase("buy");
        int strike = Integer.parseInt(m.group(2));
        String type = m.group(3).toUpperCase();
        int units = lots * lot;
        double payoff = Math.max(0, "CE".equals(type) ? s - strike : strike - s);
        double charges = k.option(buy, filled, units);
        double exercise = buy ? k.exercise(payoff, lot) * lots : 0;
        double net = (buy ? payoff - filled : filled - payoff) * units - charges - exercise;
        return new Scored(buy, strike, type, filled, units, s, payoff, charges, exercise, net);
    }

    /** One distinct settlement-window trade, ready for the capital replay. */
    public record Item(java.time.LocalDate day, java.time.LocalDateTime at, String description, boolean buy, int strike, String type,
                       double filled, int lots, double settlement) {
    }

    /** What the replay did with one item. */
    public record Booked(Item item, int lots, double capitalPerLot, double net, String note) {
    }

    /**
     * Replays distinct settlement-window trades through one account per expiry day: a bought option ties up its premium
     * (plus charges), a sold option the estimated margin ({@code shortMarginPct} of the index notional, which should include
     * the expiry-day extra exposure margin). Lots are cut to the capital still free; everything settles at 15:30, so the
     * capital is free again the next expiry. Trades before {@code from} (time of day) are skipped.
     */
    public static List<Booked> replay(List<Item> items, double capital, double shortMarginPct, int lot, LocalTime from, OptionCosts k) {
        return replay(items, capital, shortMarginPct, lot, from, LocalTime.of(15, 31), false, k);
    }

    /** As above, only entries in [from, to); with {@code buyOnly} sold options are skipped (their margin dwarfs their edge). */
    public static List<Booked> replay(List<Item> items, double capital, double shortMarginPct, int lot, LocalTime from, LocalTime to,
                                      boolean buyOnly, OptionCosts k) {
        List<Booked> out = new java.util.ArrayList<>();
        java.time.LocalDate day = null;
        double used = 0;
        for (Item it : items) {
            if (!it.day().equals(day)) {
                day = it.day();
                used = 0;
            }
            if (it.at().toLocalTime().isBefore(from) || !it.at().toLocalTime().isBefore(to)) {
                out.add(new Booked(it, 0, 0, 0, "outside " + from + "-" + to));
                continue;
            }
            if (buyOnly && !it.buy()) {
                out.add(new Booked(it, 0, 0, 0, "sell skipped (buy-only)"));
                continue;
            }
            double perLot = it.buy() ? it.filled() * lot + k.option(true, it.filled(), lot) : shortMarginPct * it.settlement() * lot;
            int lots = (int) Math.min(it.lots(), Math.floor((capital - used) / perLot));
            if (lots < 1) {
                out.add(new Booked(it, 0, perLot, 0, "no capital left"));
                continue;
            }
            Scored sc = score(it.description(), it.filled(), lots, lot, it.settlement(), k);
            used += lots * perLot;
            out.add(new Booked(it, lots, perLot, sc == null ? 0 : sc.net(), lots < it.lots() ? "cut to capital" : "taken"));
        }
        return out;
    }
}
