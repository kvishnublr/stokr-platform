package com.stokr.mispricing;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks every recorded paper execution and replays them through one account that has to post margin.
 *
 * <p>The raw paper log counts every confirmed gap as a new trade at the depth the book showed, with no capital limit,
 * so the same reversal seen five times in a morning counts five times and the total needs crores of margin. Here each
 * trade is first re-priced from its own filled leg prices (same formula as {@link Detectors#conversions}) and checked;
 * then the book takes it only if (a) it is valid, (b) no position on the same strike and expiry is already held (a
 * locked conversion is held to expiry), and (c) the margin for its lots fits in the capital still free. Margin is
 * released after the expiry date. "Feasible" P&L is what such an account would have locked in.
 */
public final class PaperBook {

    public static final String TAKEN = "TAKEN", TAKEN_PARTIAL = "TAKEN_PARTIAL", REPEAT = "REPEAT", NO_MARGIN = "NO_MARGIN",
            INVALID = "INVALID", NOT_FILLED = "NOT_FILLED",
            BELOW_MIN = "BELOW_MIN";

    /** One leg as recorded: price seen at detection, price filled after the delay, and how old each quote was. */
    public record Leg(String symbol, boolean buy, boolean future, double seen, double filled, long ageSeenMs, long ageFilledMs) {
    }

    public record Trade(long id, String detector, String description, LocalDateTime detectedAt, LocalDateTime executedAt,
                        long delayMs, int lotsSeen, int lotsFilled, double expectedNet, double realizedNet, String status, List<Leg> legs) {
    }

    public record Check(String name, Boolean ok, String detail) {
    }

    /**
     * @param strike      conversion strike, or the lower strike of a box
     * @param strike2     upper strike of a box (null for conversions)
     * @param legStrikes  strike of each option leg by symbol
     * @param capitalPerLot rupees one lot ties up (null: the reversal margin setting); a buy box pays its debit, a sell box
     *                    is held at its width
     */
    public record Booked(Trade trade, String kind, Integer strike, Integer strike2, LocalDate expiry, Double recomputedNet, Double edgePts,
                         Double charges, Double discountFactor, Double cashAtExpiry, Map<String, Double> legCharges, Double exerciseStt,
                         Map<String, Integer> legStrikes, Double capitalPerLot, List<Check> checks, boolean valid, String bookStatus, int bookLots, double bookNet, double marginAfter) {
    }

    /** {@code minNet}: minimum net after all charges at the fill, per detector (₹1,000 with a futures leg, ₹500 options-only). */
    public record Settings(double capital, double marginPerLot, int lot, double rate, long maxLegAgeMs, double maxPlausibleEdgePts,
                           Map<String, Double> minNet) {
        public Settings(double capital, double marginPerLot, int lot, double rate, long maxLegAgeMs, double maxPlausibleEdgePts) {
            this(capital, marginPerLot, lot, rate, maxLegAgeMs, maxPlausibleEdgePts, Map.of());
        }

        double min(String detector) {
            return minNet == null ? 0 : minNet.getOrDefault(detector, 0.0);
        }
    }

    public record Result(Settings settings, List<Booked> trades, Map<String, Object> summary, List<Map<String, Object>> byDay) {
    }

    private static final Pattern DESC = Pattern.compile("(?i)(reversal|conversion)\\s+(\\d+)\\s+(\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern BOX_DESC = Pattern.compile("(?i)(buy|sell) box\\s+(\\d+)/(\\d+)\\s+(\\d{4}-\\d{2}-\\d{2})");
    private static final LocalTime OPEN = LocalTime.of(9, 15), CLOSE = LocalTime.of(15, 30);

    private PaperBook() {
    }

    public static Result run(List<Trade> trades, Settings s, OptionCosts k) {
        List<Trade> sorted = new ArrayList<>(trades);
        sorted.sort((a, b) -> a.executedAt().compareTo(b.executedAt()));
        Map<String, LocalDate> open = new LinkedHashMap<>();       // position key -> expiry
        Map<String, Double> openCap = new LinkedHashMap<>();        // position key -> rupees tied up
        List<Booked> out = new ArrayList<>();
        Map<LocalDate, double[]> days = new TreeMap<>();           // raw, feasible, taken
        double peakMargin = 0, raw = 0, feasible = 0, feasibleCash = 0;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String st : List.of(TAKEN, TAKEN_PARTIAL, BELOW_MIN, REPEAT, NO_MARGIN, INVALID, NOT_FILLED)) counts.put(st, 0);
        Map<String, Double> rawBy = new LinkedHashMap<>();
        for (String st : counts.keySet()) rawBy.put(st, 0.0);
        double cutAway = 0;
        double capDays = 0;                                          // rupee-days of capital tied up by taken trades
        LocalDateTime lastExpiry = null;

        for (Trade t : sorted) {
            LocalDate day = t.executedAt().toLocalDate();
            // margin of positions that expired before today is free again
            open.entrySet().removeIf(e -> {
                boolean expired = day.isAfter(e.getValue());
                if (expired) openCap.remove(e.getKey());
                return expired;
            });
            double used = openCap.values().stream().mapToDouble(Double::doubleValue).sum();

            Booked b = check(t, s, k);
            boolean filled = ("FILLED".equals(t.status()) || "PARTIAL".equals(t.status())) && t.lotsFilled() > 0;
            String key = b.kind() == null ? t.description() : b.kind() + " " + b.strike() + (b.strike2() == null ? "" : "/" + b.strike2()) + " " + b.expiry();
            double perLot = b.capitalPerLot() != null && b.capitalPerLot() > 0 ? b.capitalPerLot() : s.marginPerLot();
            String status;
            int lots = 0;
            double min = s.min(t.detector());
            // the minimum is judged on cash at expiry after every charge, never on the interest-inclusive logged figure
            double fillNet = b.cashAtExpiry() != null ? b.cashAtExpiry() : t.realizedNet();
            if (!filled) status = NOT_FILLED;
            else if (fillNet < min) status = BELOW_MIN;
            else if (!b.valid()) status = INVALID;
            else if (open.containsKey(key)) status = REPEAT;
            else {
                int fit = (int) Math.floor((s.capital() - used) / perLot);
                lots = Math.min(t.lotsFilled(), Math.max(0, fit));
                // fewer lots than filled must still clear the minimum
                if (lots > 0 && lots < t.lotsFilled() && fillNet * lots / t.lotsFilled() < min) lots = 0;
                status = lots < 1 ? NO_MARGIN : lots < t.lotsFilled() ? TAKEN_PARTIAL : TAKEN;
            }
            double net = lots > 0 ? fillNet * lots / t.lotsFilled() : 0;
            if (filled) {
                rawBy.merge(status, t.realizedNet(), Double::sum);
                if (lots > 0) cutAway += t.realizedNet() - net;
            }
            if (lots > 0) {
                open.put(key, b.expiry() != null ? b.expiry() : day);
                openCap.put(key, lots * perLot);
                LocalDateTime until = (b.expiry() != null ? b.expiry() : day).atTime(15, 30);
                capDays += lots * perLot * Math.max(0, Duration.between(t.executedAt(), until).toMinutes() / 1440.0);
                if (lastExpiry == null || until.isAfter(lastExpiry)) lastExpiry = until;
                used += lots * perLot;
                peakMargin = Math.max(peakMargin, used);
            }
            if (filled) raw += t.realizedNet();
            feasible += net;
            if (lots > 0 && b.cashAtExpiry() != null) feasibleCash += b.cashAtExpiry() * lots / t.lotsFilled();
            counts.merge(status, 1, Integer::sum);
            double[] d = days.computeIfAbsent(day, x -> new double[3]);
            if (filled) d[0] += t.realizedNet();
            d[1] += net;
            if (lots > 0) d[2]++;
            out.add(new Booked(t, b.kind(), b.strike(), b.strike2(), b.expiry(), b.recomputedNet(), b.edgePts(), b.charges(), b.discountFactor(), b.cashAtExpiry(),
                    b.legCharges(), b.exerciseStt(), b.legStrikes(), b.capitalPerLot(), b.checks(), b.valid(),
                    status, lots, round(net), round(used)));
        }

        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("trades", sorted.size());
        sum.put("rawRealized", round(raw));
        sum.put("feasibleNet", round(feasible));
        sum.put("feasibleCashAtExpiry", round(feasibleCash));
        sum.put("feasiblePctOfCapital", s.capital() > 0 ? round(feasible / s.capital() * 100) : 0);
        sum.put("peakMargin", round(peakMargin));
        sum.put("counts", counts);
        // returns: arbitrage on the capital it actually tied up, and on all capital if that capital sits in a liquid ETF
        // pledged as margin (earning about the same rate the parity discount uses) from the first trade to the last expiry
        if (!sorted.isEmpty() && capDays > 0 && lastExpiry != null) {
            double spanDays = Math.max(1, Duration.between(sorted.get(0).executedAt(), lastExpiry).toMinutes() / 1440.0);
            double onMargin = feasibleCash / capDays * 365 * 100;
            double onCapital = s.capital() > 0 ? feasibleCash / (s.capital() * spanDays) * 365 * 100 : 0;
            Map<String, Object> ret = new LinkedHashMap<>();
            ret.put("spanDays", round(spanDays));
            ret.put("arbitrageOnMarginPct", round(onMargin));
            ret.put("utilisationPct", round(capDays / (s.capital() * spanDays) * 100));
            ret.put("arbitrageOnCapitalPct", round(onCapital));
            ret.put("liquidPct", round(s.rate() * 100));
            ret.put("liquidInterest", round(s.capital() * s.rate() * spanDays / 365));
            ret.put("combinedPct", round(onCapital + s.rate() * 100));
            sum.put("returns", ret);
        }
        Map<String, Double> rb = new LinkedHashMap<>();
        rawBy.forEach((k2, v) -> rb.put(k2, round(v)));
        sum.put("rawByStatus", rb);
        sum.put("cutByMargin", round(cutAway));
        sum.put("minNet", s.minNet());
        sum.put("invalid", out.stream().filter(b -> !b.valid()).count());
        sum.put("openPositions", openCap.size());
        List<Map<String, Object>> byDay = new ArrayList<>();
        days.forEach((d, v) -> byDay.add(Map.of("day", d.toString(), "raw", round(v[0]), "feasible", round(v[1]), "taken", (int) v[2])));
        out.sort((a, b) -> b.trade().executedAt().compareTo(a.trade().executedAt()));
        return new Result(s, out, sum, byDay);
    }

    /** Re-prices one trade from its filled legs and runs the validity checks. */
    static Booked check(Trade t, Settings s, OptionCosts k) {
        List<Check> checks = new ArrayList<>();
        Matcher m = DESC.matcher(t.description() == null ? "" : t.description());
        String kind = null;
        Integer strike = null;
        LocalDate expiry = null;
        Double recomputed = null, edge = null, charges = null, df = null, cash = null, exercise = null;
        Map<String, Double> legCharges = null;
        Map<String, Integer> legStrikes = null;
        Integer strike2 = null;
        Double capitalPerLot = null;
        Matcher bm = BOX_DESC.matcher(t.description() == null ? "" : t.description());
        if (bm.find()) {
            kind = bm.group(1).toUpperCase() + "_BOX";
            strike = Integer.parseInt(bm.group(2));
            strike2 = Integer.parseInt(bm.group(3));
            expiry = LocalDate.parse(bm.group(4));
            double[] r = boxNet(kind, strike, strike2, expiry, t, s, k);
            if (r != null) {
                recomputed = round(r[0]);
                edge = round(r[1]);
                charges = round(r[2]);
                df = r[3];
                cash = round(r[4]);
                exercise = round(r[5]);
                capitalPerLot = round(r[6]);
                legCharges = new LinkedHashMap<>();
                legStrikes = new LinkedHashMap<>();
                for (int i = 0; i < 4; i++) {
                    legCharges.put(t.legs().get(i).symbol(), round(r[7 + i]));
                    legStrikes.put(t.legs().get(i).symbol(), i == 0 || i == 3 ? strike : strike2);
                }
            }
        } else if (m.find()) {
            kind = m.group(1).toUpperCase();
            strike = Integer.parseInt(m.group(2));
            expiry = LocalDate.parse(m.group(3));
            double[] r = conversionNet(kind, strike, expiry, t, s, k);
            if (r != null) {
                recomputed = round(r[0]);
                edge = round(r[1]);
                charges = round(r[2]);
                df = r[3];
                cash = round(r[4]);
                exercise = round(r[8]);
                legCharges = new LinkedHashMap<>();
                legStrikes = new LinkedHashMap<>();
                for (Leg l : t.legs()) {
                    legCharges.put(l.symbol(), round(l.future() ? r[5] : l.symbol().endsWith("CE") ? r[6] : r[7]));
                    if (!l.future()) legStrikes.put(l.symbol(), strike);
                }
            }
        }
        boolean filled = ("FILLED".equals(t.status()) || "PARTIAL".equals(t.status())) && t.lotsFilled() > 0;

        if (strike2 != null) {
            List<Leg> L = t.legs();
            boolean shape = L.size() == 4 && L.get(0).symbol().endsWith("CE") && L.get(1).symbol().endsWith("CE") && L.get(2).symbol().endsWith("PE")
                    && L.get(3).symbol().endsWith("PE") && base(L.get(0)).equals(base(L.get(3))) && base(L.get(1)).equals(base(L.get(2)))
                    && L.get(0).buy() == L.get(2).buy() && L.get(1).buy() == L.get(3).buy() && L.get(0).buy() != L.get(1).buy()
                    && L.get(0).buy() == "BUY_BOX".equals(kind);
            checks.add(new Check("Legs form a proper box", shape, "call and put at " + strike + " and " + strike2 + ", " + ("BUY_BOX".equals(kind)
                    ? "long the " + strike + " call and " + strike2 + " put" : "short the " + strike + " call and " + strike2 + " put")));
        }
        if (recomputed == null) checks.add(new Check("Re-priced from leg prices", null, "not re-priced for this kind"));
        else {
            double tol = Math.max(25, Math.abs(t.realizedNet()) * 0.02);
            boolean ok = !filled || Math.abs(recomputed - t.realizedNet()) <= tol;
            checks.add(new Check("Re-priced from leg prices", ok, "recomputed " + Math.round(recomputed) + " vs logged " + Math.round(t.realizedNet())));
        }
        long oldest = t.legs().stream().mapToLong(Leg::ageFilledMs).max().orElse(-1);
        boolean missingAge = t.legs().stream().anyMatch(l -> l.ageFilledMs() < 0);
        checks.add(new Check("Every leg quote fresh at fill", !missingAge && oldest <= s.maxLegAgeMs(),
                missingAge ? "a leg had no quote age" : "oldest quote " + oldest + " ms (limit " + s.maxLegAgeMs() + ")"));
        checks.add(new Check("Filled after the execution delay", t.delayMs() >= 500, "+" + t.delayMs() + " ms after seen"));
        LocalTime at = t.executedAt().toLocalTime();
        checks.add(new Check("Inside market hours", !at.isBefore(OPEN) && !at.isAfter(CLOSE), at.toString()));
        if (expiry != null)
            checks.add(new Check("Before the contract expired", !t.executedAt().toLocalDate().isAfter(expiry), "expiry " + expiry));
        if (cash != null && filled)
            checks.add(new Check("Profitable in cash at expiry", cash > 0, "₹" + Math.round(cash) + " cash at expiry before any interest; the logged net "
                    + (recomputed - cash >= 0 ? "also counts " : "is lower by ") + "6.5% a year on the net premium (₹" + Math.round(recomputed - cash) + ")"));
        if (edge != null)
            checks.add(new Check("Edge size plausible", edge <= s.maxPlausibleEdgePts(),
                    edge + " pts per unit (liquid NIFTY parity gaps are a few points; above " + s.maxPlausibleEdgePts() + " is suspect)"));
        boolean valid = checks.stream().allMatch(c -> c.ok() == null || c.ok());
        return new Booked(t, kind, strike, strike2, expiry, recomputed, edge, charges, df, cash, legCharges, exercise, legStrikes, capitalPerLot, checks, valid,
                null, 0, 0, 0);
    }

    /**
     * Net rupees and edge points of a conversion / reversal at the filled prices, as {@link Detectors#conversions}
     * values it: reversal = df*K - df*F + C - P, conversion = df*F - df*K - C + P, minus all charges and exercise STT.
     */
    static double[] conversionNet(String kind, int strike, LocalDate expiry, Trade t, Settings s, OptionCosts k) {
        Leg fut = null, call = null, put = null;
        for (Leg l : t.legs()) {
            if (l.future()) fut = l;
            else if (l.symbol().endsWith("CE")) call = l;
            else if (l.symbol().endsWith("PE")) put = l;
        }
        if (fut == null || call == null || put == null || t.lotsFilled() < 1) return null;
        double minutes = Math.max(1, Duration.between(t.executedAt(), expiry.atTime(15, 30)).toSeconds() / 60.0);
        double df = Math.exp(-s.rate() * minutes / (365.0 * 24 * 60));
        boolean rev = "REVERSAL".equals(kind);
        double pts = rev ? df * strike - df * fut.filled() + call.filled() - put.filled()
                         : df * fut.filled() - df * strike - call.filled() + put.filled();
        int units = s.lot() * t.lotsFilled();
        double cf = k.future(fut.buy(), fut.filled(), units), cc = k.option(call.buy(), call.filled(), units), cp = k.option(put.buy(), put.filled(), units);
        double charges = cf + cc + cp;
        double exercise = k.exercise(rev ? strike - fut.filled() : fut.filled() - strike, s.lot()) * t.lotsFilled();
        double cashPts = rev ? strike - fut.filled() + call.filled() - put.filled() : fut.filled() - strike - call.filled() + put.filled();
        return new double[]{pts * units - charges - exercise, pts, charges + exercise, df, cashPts * units - charges - exercise, cf, cc, cp, exercise};
    }

    private static String base(Leg l) {
        return l.symbol().substring(0, l.symbol().length() - 2);
    }

    /**
     * A box at the filled prices, as {@link Detectors#boxes} values it. Legs in the detector's order: K1 call, K2 call,
     * K2 put, K1 put. Buy box (long K1 call, short K2 call, long K2 put, short K1 put) pays the width K2-K1 at expiry for
     * the debit C1-C2+P2-P1; a sell box is the reverse. Returns {net, edge pts, charges, df, cash at expiry, exercise STT,
     * capital per lot, charges of leg 1..4}.
     */
    static double[] boxNet(String kind, int k1, int k2, LocalDate expiry, Trade t, Settings s, OptionCosts k) {
        List<Leg> L = t.legs();
        if (L.size() != 4 || t.lotsFilled() < 1) return null;
        double w = k2 - k1;
        double prem = L.get(0).filled() - L.get(1).filled() + L.get(2).filled() - L.get(3).filled();   // debit of a buy box
        double minutes = Math.max(1, Duration.between(t.executedAt(), expiry.atTime(15, 30)).toSeconds() / 60.0);
        double df = Math.exp(-s.rate() * minutes / (365.0 * 24 * 60));
        boolean buy = "BUY_BOX".equals(kind);
        double pts = buy ? w * df - prem : prem - w * df;
        double cashPts = buy ? w - prem : prem - w;
        int units = s.lot() * t.lotsFilled();
        double[] lc = new double[4];
        double charges = 0;
        for (int i = 0; i < 4; i++) {
            lc[i] = k.option(L.get(i).buy(), L.get(i).filled(), units);
            charges += lc[i];
        }
        double exercise = buy ? k.exercise(w, s.lot()) * t.lotsFilled() : 0;
        double capital = (buy ? Math.max(prem, 0) : w) * s.lot();
        return new double[]{pts * units - charges - exercise, pts, charges + exercise, df, cashPts * units - charges - exercise, exercise, capital,
                lc[0], lc[1], lc[2], lc[3]};
    }

    static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
