package com.stokr.regime;

import com.stokr.mispricing.OptionCosts;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Regime-switching allocator on NIFTY, replayed on daily closes. Everything below (thresholds, sizing, management, pass
 * rule) was fixed before the first run.
 *
 * <p>Every morning-equivalent (each day's close) the market is put in one regime:
 * <ul>
 *   <li><b>SHOCK</b>: India VIX above 22, or up more than 20% in 5 days. No new positions.</li>
 *   <li><b>TREND</b>: close more than 2% from its 20-day average and that average moving more than 0.5% in 5 days the
 *       same way. A momentum position in the trend's direction (futures-equivalent), sized to 10% yearly volatility.</li>
 *   <li><b>CALM</b>: all of: VIX 10-20; VIX at least 1.1x the 10-day realised volatility (options overpriced); close
 *       within 2% of the 20-day average and the average moving less than 1% in 5 days; VIX not up more than 10% in 5 days.
 *       A weekly iron condor may be sold, if the probability and expected-value checks also pass.</li>
 *   <li>Anything else: cash.</li>
 * </ul>
 *
 * <p>Iron condor: short strikes {@code k} expected moves away (EM = spot x VIX x sqrt(days/365)), wings 1% of spot
 * further, narrowed to the widest 50-point width whose worst case fits the 2% risk budget for one lot (changed after the
 * first run: at 1% the worst case of one lot was above the budget from about 2017, so no condor could be sized). Entered once per weekly expiry, on the first close of the cycle, only when (a) no budget or general-election
 * result day falls inside the week, (b) in past weeks with a similar VIX level and trend (known at that date only), at
 * least {@code minProb} finished inside the short strikes (30+ samples), and (c) the expected value after charges from
 * those same past weeks is above zero. Managed at each close: take profit at 50% of the credit, stop when the loss reaches
 * 2x the credit, and once per cycle move the threatened side out when price comes within 0.25 EM of a short strike.
 *
 * <p>Risk: each condor risks at most 2% of equity at its worst case (wings make it known before entry); half size after a
 * 5% drawdown; a 20-day pause after 8%, then half size until the drawdown is back under 5%. Idle cash is shown with and
 * without 6.5% a year of liquid-fund interest.
 *
 * <p>Prices: NSE bhavcopy closes when the contract is in the database (sold at close minus 2% (min 0.5), bought at
 * close plus 2%); otherwise Black-Scholes at VIX, with sold legs at 85% and bought legs at 115% of the model price.
 * Charges at today's rates for every year. Limits: daily closes only (no intraday stops; the wings cap the loss), a
 * fixed lot of 65, futures roll and basis ignored for the momentum leg.
 */
public final class RegimeLab {

    private RegimeLab() {
    }

    public static final double CAPITAL = 500_000, RISK = 0.02, LIQUID = 0.065, RATE = 0.065, DIV = 0.012;
    public static final int LOT = 65;
    /** Budget days and general-election result days (no condor over these). */
    public static final Set<LocalDate> EVENTS = Set.of(
            LocalDate.of(2015, 2, 28), LocalDate.of(2016, 2, 29), LocalDate.of(2017, 2, 1), LocalDate.of(2018, 2, 1),
            LocalDate.of(2019, 2, 1), LocalDate.of(2019, 5, 23), LocalDate.of(2019, 7, 5), LocalDate.of(2020, 2, 1),
            LocalDate.of(2021, 2, 1), LocalDate.of(2022, 2, 1), LocalDate.of(2023, 2, 1), LocalDate.of(2024, 2, 1),
            LocalDate.of(2024, 6, 4), LocalDate.of(2024, 7, 23), LocalDate.of(2025, 2, 1), LocalDate.of(2026, 2, 1));

    public record Day(LocalDate d, double open, double high, double low, double close, double vix) {
    }

    /** Real option prices: a close, or null when not stored; and the nearest stored expiry at least minDays out. */
    public interface Chain {
        Double close(LocalDate d, LocalDate expiry, double strike, String type);

        LocalDate expiryAfter(LocalDate d, int minDays);
    }

    public static final Chain NONE = new Chain() {
        public Double close(LocalDate d, LocalDate e, double k, String t) {
            return null;
        }

        public LocalDate expiryAfter(LocalDate d, int m) {
            return null;
        }
    };

    /**
     * @param regime     false = sell a condor every week with no checks (control)
     * @param momentum   take the TREND momentum position
     * @param manage     take profit / stop / move the threatened side
     * @param fixedRisk  size off the starting capital with no drawdown brakes (used for the walk-forward grid)
     */
    public record Params(String name, double k, double minProb, boolean regime, boolean momentum, boolean manage, boolean fixedRisk) {
    }

    public record Trade(String kind, LocalDate entry, LocalDate exit, LocalDate expiry, int lots, String strikes, double credit,
                        double maxLoss, String exitReason, double net, double charges, boolean realPrices, String regime) {
    }

    // ------------------------------------------------------------------ indicators

    static final class Ind {
        double rv10, rv20, sma20, trend, slope, vix5;
        boolean ok;
    }

    static Ind[] indicators(List<Day> days) {
        Ind[] out = new Ind[days.size()];
        for (int i = 0; i < days.size(); i++) {
            Ind x = new Ind();
            out[i] = x;
            if (i < 25) continue;
            x.rv10 = rv(days, i, 10);
            x.rv20 = rv(days, i, 20);
            double s = 0;
            for (int j = i - 19; j <= i; j++) s += days.get(j).close();
            x.sma20 = s / 20;
            double s5 = 0;
            for (int j = i - 24; j <= i - 5; j++) s5 += days.get(j).close();
            x.trend = days.get(i).close() / x.sma20 - 1;
            x.slope = x.sma20 / (s5 / 20) - 1;
            x.vix5 = days.get(i - 5).vix() > 0 ? days.get(i).vix() / days.get(i - 5).vix() - 1 : 0;
            x.ok = days.get(i).vix() > 0;
        }
        return out;
    }

    static double rv(List<Day> days, int i, int n) {
        double[] r = new double[n];
        double m = 0;
        for (int j = 0; j < n; j++) {
            r[j] = Math.log(days.get(i - j).close() / days.get(i - j - 1).close());
            m += r[j];
        }
        m /= n;
        double v = 0;
        for (double x : r) v += (x - m) * (x - m);
        return Math.sqrt(v / (n - 1)) * Math.sqrt(252) * 100;
    }

    static String regime(Day day, Ind x) {
        if (!x.ok) return "WARMUP";
        if (day.vix() > 22 || x.vix5 > 0.20) return "SHOCK";
        if (Math.abs(x.trend) > 0.02 && Math.abs(x.slope) > 0.005 && Math.signum(x.trend) == Math.signum(x.slope)) return "TREND";
        if (day.vix() >= 10 && day.vix() <= 20 && day.vix() >= 1.1 * x.rv10 && Math.abs(x.trend) <= 0.02 && Math.abs(x.slope) <= 0.01
                && x.vix5 <= 0.10) return "CALM";
        return "MIXED";
    }

    static String why(Day day, Ind x) {
        List<String> w = new ArrayList<>();
        if (day.vix() < 10 || day.vix() > 20) w.add("VIX " + r2(day.vix()) + " outside 10-20");
        if (day.vix() < 1.1 * x.rv10) w.add("options not overpriced (VIX " + r2(day.vix()) + " vs realised " + r2(x.rv10) + ")");
        if (Math.abs(x.trend) > 0.02 || Math.abs(x.slope) > 0.01) w.add("not sideways");
        if (x.vix5 > 0.10) w.add("VIX rising");
        return String.join("; ", w);
    }

    // ------------------------------------------------------------------ pricing

    static double bs(boolean call, double s, double k, double t, double iv) {
        if (t <= 0 || iv <= 0) return Math.max(0, call ? s - k : k - s);
        double sq = iv * Math.sqrt(t);
        double d1 = (Math.log(s / k) + (RATE - DIV + iv * iv / 2) * t) / sq, d2 = d1 - sq;
        return call ? s * Math.exp(-DIV * t) * cnd(d1) - k * Math.exp(-RATE * t) * cnd(d2)
                : k * Math.exp(-RATE * t) * cnd(-d2) - s * Math.exp(-DIV * t) * cnd(-d1);
    }

    static double cnd(double x) {
        double t = 1 / (1 + 0.2316419 * Math.abs(x));
        double y = 1 - Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI)
                * t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))));
        return x >= 0 ? y : 1 - y;
    }

    static final class Leg {
        final double strike;
        final String type;
        final int side;   // +1 bought, -1 sold
        double entry;
        boolean real;

        Leg(double strike, String type, int side) {
            this.strike = strike;
            this.type = type;
            this.side = side;
        }
    }

    /** Fill price for an order: buy = true when we pay. Returns {price, real?1:0}. */
    static double[] fill(Chain c, LocalDate d, LocalDate exp, Leg l, double s, double vix, boolean buy) {
        Double px = c.close(d, exp, l.strike, l.type);
        if (px != null && px > 0) {
            double slip = Math.max(0.5, 0.02 * px);
            return new double[]{Math.max(0.05, buy ? px + slip : px - slip), 1};
        }
        double m = model(d, exp, l, s, vix);
        return new double[]{Math.max(0.05, buy ? m * 1.15 : m * 0.85), 0};
    }

    static double mark(Chain c, LocalDate d, LocalDate exp, Leg l, double s, double vix) {
        Double px = c.close(d, exp, l.strike, l.type);
        return px != null && px > 0 ? px : model(d, exp, l, s, vix);
    }

    static double model(LocalDate d, LocalDate exp, Leg l, double s, double vix) {
        long days = ChronoUnit.DAYS.between(d, exp);
        return bs("CE".equals(l.type), s, l.strike, Math.max(days, 0.25) / 365.0, vix / 100);
    }

    // ------------------------------------------------------------------ the replay

    static final class Condor {
        List<Leg> legs = new ArrayList<>();
        LocalDate entry, expiry;
        int lots, qty;
        double credit, maxLoss, em0, realized, charges, w;
        boolean rolled, allReal = true;
        String regime;
    }

    public static final class Result {
        public final Params p;
        public final List<Trade> trades = new ArrayList<>();
        public final TreeMap<LocalDate, double[]> equity = new TreeMap<>();   // {strategy equity, with interest, deployedFraction}
        public final Map<String, Integer> skips = new TreeMap<>();
        public final Map<String, Integer> regimeDays = new TreeMap<>();
        public int realLegs, modelLegs;
        public final List<double[]> calib = new ArrayList<>();   // {type CE=1/PE=0, real, model} at entry for sold legs

        Result(Params p) {
            this.p = p;
        }
    }

    public static Result run(List<Day> days, Chain chain, Params p, OptionCosts k) {
        Result res = new Result(p);
        Ind[] ind = indicators(days);
        Set<LocalDate> dates = new HashSet<>();
        for (Day d : days) dates.add(d.d());
        LocalDate lastDate = days.get(days.size() - 1).d();
        double cash = CAPITAL, interest = 0, peak = CAPITAL;
        Condor open = null;
        int momDir = 0, momQty = 0;
        double momEntry = 0, momRealized = 0, momCharges = 0;
        LocalDate momFrom = null;
        String momRegime = null;
        Set<LocalDate> decided = new HashSet<>();
        int pauseUntil = -1;
        boolean halfAfterPause = false;
        for (int i = 1; i < days.size(); i++) {
            Day day = days.get(i);
            Ind x = ind[i];
            String reg = regime(day, x);
            res.regimeDays.merge(reg, 1, Integer::sum);
            double s = day.close();

            // 1. manage the open condor
            if (open != null && day.d().isAfter(open.entry)) {
                Condor c = open;
                if (!day.d().isBefore(c.expiry)) {
                    for (Leg l : c.legs) {
                        double intr = Math.max(0, "CE".equals(l.type) ? s - l.strike : l.strike - s);
                        c.realized += l.side * (intr - l.entry) * c.qty;
                        if (l.side > 0) c.charges += k.exercise(intr, c.qty);
                    }
                    res.trades.add(closeTrade(c, day.d(), "EXPIRY"));
                    cash += c.realized - c.charges;
                    open = null;
                } else if (p.manage()) {
                    // whole-condor P&L (including any side already moved), before charges
                    double v = c.realized;
                    for (Leg l : c.legs) v += l.side * (mark(chain, day.d(), c.expiry, l, s, day.vix()) - l.entry) * c.qty;
                    double cr = c.credit * c.qty;
                    if (v >= 0.5 * cr || v <= -2 * cr) {
                        String why = v >= 0.5 * cr ? "TAKE_PROFIT" : "STOP";
                        closeLegs(c, c.legs, chain, day, s, k);
                        res.trades.add(closeTrade(c, day.d(), why));
                        cash += c.realized - c.charges;
                        open = null;
                    } else if (!c.rolled && ChronoUnit.DAYS.between(day.d(), c.expiry) >= 2) {
                        double sc = c.legs.stream().filter(l -> l.side < 0 && "CE".equals(l.type)).mapToDouble(l -> l.strike).findFirst().orElse(0);
                        double sp = c.legs.stream().filter(l -> l.side < 0 && "PE".equals(l.type)).mapToDouble(l -> l.strike).findFirst().orElse(0);
                        String side = s >= sc - 0.25 * c.em0 ? "CE" : s <= sp + 0.25 * c.em0 ? "PE" : null;
                        if (side != null) {
                            List<Leg> old = c.legs.stream().filter(l -> side.equals(l.type)).toList();
                            closeLegs(c, old, chain, day, s, k);
                            c.legs.removeAll(old);
                            double em = s * day.vix() / 100 * Math.sqrt(Math.max(1, ChronoUnit.DAYS.between(day.d(), c.expiry)) / 365.0);
                            double w = c.w;
                            Leg sh = side.equals("CE") ? new Leg(ceil50(s + p.k() * em), "CE", -1) : new Leg(floor50(s - p.k() * em), "PE", -1);
                            Leg lg = new Leg(sh.strike + (side.equals("CE") ? w : -w), side, 1);
                            openLegs(c, List.of(sh, lg), chain, day, s, k, res);
                            c.rolled = true;
                        }
                    }
                }
            }

            // 2. momentum leg
            if (momDir != 0) {
                boolean exit = reg.equals("SHOCK") || Math.signum(x.trend) != momDir || Math.abs(x.trend) < 0.01;
                if (exit) {
                    momRealized = momDir * (s - momEntry) * momQty;
                    momCharges += k.future(momDir < 0, s, momQty);
                    cash += momRealized - momCharges;
                    res.trades.add(new Trade("MOMENTUM", momFrom, day.d(), null, momQty, (momQty + " units ") + (momDir > 0 ? "LONG" : "SHORT"), 0, 0, "TREND_END",
                            r2(momRealized - momCharges), r2(momCharges), true, momRegime));
                    momDir = 0;
                }
            }

            // mark-to-market equity and the drawdown brakes
            double mtm = cash;
            double deployed = 0;
            if (open != null) {
                double v = open.realized - open.charges;
                for (Leg l : open.legs) v += l.side * (mark(chain, day.d(), open.expiry, l, s, day.vix()) - l.entry) * open.qty;
                mtm += v;
                deployed += open.maxLoss * 1.2;
            }
            if (momDir != 0) {
                mtm += momDir * (s - momEntry) * momQty - momCharges;
                deployed += 0.15 * s * momQty;
            }
            peak = Math.max(peak, mtm);
            double dd = peak > 0 ? 1 - mtm / peak : 0;
            double free = Math.max(0, mtm - deployed);
            if (i > 1) interest += free * LIQUID * ChronoUnit.DAYS.between(days.get(i - 1).d(), day.d()) / 365.0;
            res.equity.put(day.d(), new double[]{r2(mtm), r2(mtm + interest), mtm > 0 ? Math.min(1, deployed / mtm) : 0});
            double size = 1;
            if (!p.fixedRisk()) {
                if (dd > 0.08 && pauseUntil < i && !halfAfterPause) {
                    pauseUntil = i + 20;
                    halfAfterPause = true;
                }
                if (halfAfterPause && dd < 0.05 && i > pauseUntil) halfAfterPause = false;
                if (i <= pauseUntil) size = 0;
                else if (halfAfterPause || dd > 0.05) size = 0.5;
            }
            double base = p.fixedRisk() ? CAPITAL : mtm;

            // 3. new momentum position
            if (p.regime() && p.momentum() && momDir == 0 && reg.equals("TREND") && size > 0 && x.rv20 > 0) {
                double notional = base * Math.min(1, 10 / x.rv20) * size;
                int q = (int) Math.floor(notional / s);
                if (q > 0) {
                    momDir = (int) Math.signum(x.trend);
                    momQty = q;
                    momEntry = s;
                    momFrom = day.d();
                    momRealized = 0;
                    momCharges = k.future(momDir > 0, s, q);
                    momRegime = reg;
                }
            }

            // 4. new condor, once per weekly expiry
            if (open == null && x.ok) {
                LocalDate real = chain.expiryAfter(day.d(), 2);
                LocalDate exp = real != null && !real.isAfter(day.d().plusDays(9)) ? real : synthetic(day.d(), dates, lastDate);
                if (exp == null || decided.contains(exp)) continue;
                decided.add(exp);
                String skip = null;
                double em = s * day.vix() / 100 * Math.sqrt(ChronoUnit.DAYS.between(day.d(), exp) / 365.0);
                double base0 = p.fixedRisk() ? CAPITAL : mtm;
                double w = Math.min(width(s), Math.floor(RISK * base0 * size / LOT / 50) * 50);
                double sp = floor50(s - p.k() * em), sc = ceil50(s + p.k() * em);
                if (size == 0) skip = "paused after drawdown";
                else if (w < 50) skip = "risk budget too small for a 50-point wing";
                else if (p.regime()) {
                    if (!reg.equals("CALM")) skip = reg.equals("MIXED") ? "mixed: " + why(day, x) : reg.toLowerCase() + " market";
                    else if (EVENTS.stream().anyMatch(e -> !e.isBefore(day.d()) && !e.isAfter(exp))) skip = "event in the week";
                }
                Condor c = new Condor();
                if (skip == null) {
                    c.legs.add(new Leg(sp, "PE", -1));
                    c.legs.add(new Leg(sp - w, "PE", 1));
                    c.legs.add(new Leg(sc, "CE", -1));
                    c.legs.add(new Leg(sc + w, "CE", 1));
                    double credit = 0;
                    boolean allReal = true;
                    for (Leg l : c.legs) {
                        double[] f = fill(chain, day.d(), exp, l, s, day.vix(), l.side > 0);
                        l.entry = f[0];
                        l.real = f[1] > 0;
                        allReal &= l.real;
                        credit -= l.side * f[0];
                    }
                    double maxLossUnit = w - credit;
                    if (credit <= 0 || maxLossUnit <= 0) skip = "no credit at these strikes";
                    else {
                        int lots = (int) Math.floor(RISK * base * size / (maxLossUnit * LOT));
                        double charges = 0;
                        for (Leg l : c.legs) charges += k.option(l.side > 0, l.entry, LOT);
                        if (lots < 1) skip = "worst case above the 2% risk budget for one lot";
                        else if (p.regime()) {
                            double[] pe = probEv(days, ind, i, exp, s, sp, sc, w, credit, day.vix(), charges / LOT * 2);
                            if (pe == null) skip = "fewer than 30 similar past weeks";
                            else if (pe[0] < p.minProb()) skip = "probability " + Math.round(pe[0] * 100) + "% below " + Math.round(p.minProb() * 100) + "%";
                            else if (pe[1] <= 0) skip = "expected value after charges not positive";
                        }
                        if (skip == null) {
                            c.entry = day.d();
                            c.expiry = exp;
                            c.lots = lots;
                            c.qty = lots * LOT;
                            c.credit = credit;
                            c.maxLoss = maxLossUnit * c.qty;
                            c.em0 = em;
                            c.w = w;
                            c.allReal = allReal;
                            c.regime = reg;
                            for (Leg l : c.legs) {
                                c.charges += k.option(l.side > 0, l.entry, c.qty);
                                if (l.real) res.realLegs++;
                                else res.modelLegs++;
                                Double px = chain.close(day.d(), exp, l.strike, l.type);
                                if (l.side < 0 && px != null && px > 0)
                                    res.calib.add(new double[]{"CE".equals(l.type) ? 1 : 0, px, model(day.d(), exp, l, s, day.vix())});
                            }
                            open = c;
                        }
                    }
                }
                if (skip != null) res.skips.merge(skip.replaceAll("[0-9.]+", "#"), 1, Integer::sum);
            }
        }
        return res;
    }

    static void closeLegs(Condor c, List<Leg> legs, Chain chain, Day day, double s, OptionCosts k) {
        for (Leg l : legs) {
            double[] f = fill(chain, day.d(), c.expiry, l, s, day.vix(), l.side < 0);
            c.realized += l.side * (f[0] - l.entry) * c.qty;
            c.charges += k.option(l.side < 0, f[0], c.qty);
            c.allReal &= f[1] > 0;
        }
    }

    static void openLegs(Condor c, List<Leg> legs, Chain chain, Day day, double s, OptionCosts k, Result res) {
        for (Leg l : legs) {
            double[] f = fill(chain, day.d(), c.expiry, l, s, day.vix(), l.side > 0);
            l.entry = f[0];
            l.real = f[1] > 0;
            c.allReal &= l.real;
            c.charges += k.option(l.side > 0, f[0], c.qty);
            c.legs.add(l);
            if (l.real) res.realLegs++;
            else res.modelLegs++;
        }
    }

    static Trade closeTrade(Condor c, LocalDate d, String why) {
        StringBuilder sb = new StringBuilder();
        for (Leg l : c.legs) sb.append(l.side > 0 ? "+" : "-").append((long) l.strike).append(l.type).append(' ');
        return new Trade("CONDOR", c.entry, d, c.expiry, c.lots, sb.toString().trim() + (c.rolled ? " (moved)" : ""), r2(c.credit),
                r2(c.maxLoss), why, r2(c.realized - c.charges), r2(c.charges), c.allReal, c.regime);
    }

    /**
     * From windows that started on earlier days and ended by today (no look-ahead) with a similar VIX level and trend:
     * {share that finished inside the short strikes, expected value per unit after charges}; null under 30 samples.
     */
    static double[] probEv(List<Day> days, Ind[] ind, int i, LocalDate exp, double s, double sp, double sc, double w,
                           double credit, double vix, double chargesPerUnit) {
        int h = 0;
        for (int j = i + 1; j < days.size() && !days.get(j).d().isAfter(exp); j++) h++;
        h = Math.max(1, Math.min(h == 0 ? 4 : h, 5));
        double emNow = vix / 100 * Math.sqrt(ChronoUnit.DAYS.between(days.get(i).d(), exp) / 365.0);
        int vb = vixBucket(vix), tb = trendBucket(ind[i].trend);
        int n = 0, inside = 0;
        double payoff = 0;
        for (int t = 26; t + h <= i; t++) {
            if (!ind[t].ok || vixBucket(days.get(t).vix()) != vb || trendBucket(ind[t].trend) != tb) continue;
            double emT = days.get(t).vix() / 100 * Math.sqrt((h * 7 / 5.0) / 365.0);
            double m = (days.get(t + h).close() / days.get(t).close() - 1) / emT;
            double st = s * (1 + m * emNow);
            n++;
            if (st > sp && st < sc) inside++;
            double loss = Math.min(w, Math.max(0, sp - st)) + Math.min(w, Math.max(0, st - sc));
            payoff += credit - loss;
        }
        if (n < 30) return null;
        return new double[]{(double) inside / n, payoff / n - chargesPerUnit};
    }

    static int vixBucket(double v) {
        return v < 13 ? 0 : v < 16 ? 1 : v < 20 ? 2 : 3;
    }

    static int trendBucket(double t) {
        double a = Math.abs(t);
        return a < 0.01 ? 0 : a < 0.02 ? 1 : 2;
    }

    /** Weekly expiry where the bhavcopy has none: Thursday (Tuesday from Sep 2025), moved back over holidays. */
    static LocalDate synthetic(LocalDate d, Set<LocalDate> dates, LocalDate lastDate) {
        DayOfWeek dow = d.isBefore(LocalDate.of(2025, 9, 1)) ? DayOfWeek.THURSDAY : DayOfWeek.TUESDAY;
        LocalDate e = d.plusDays(2);
        while (e.getDayOfWeek() != dow) e = e.plusDays(1);
        if (e.isAfter(lastDate)) return e;   // beyond the data: keep the scheduled day
        for (LocalDate x = e; x.isAfter(d.plusDays(1)); x = x.minusDays(1)) if (dates.contains(x)) return x;
        return null;
    }

    static double width(double s) {
        return Math.max(50, Math.round(0.01 * s / 50) * 50);
    }

    static double floor50(double x) {
        return Math.floor(x / 50) * 50;
    }

    static double ceil50(double x) {
        return Math.ceil(x / 50) * 50;
    }

    static double r2(double x) {
        return Math.round(x * 100) / 100.0;
    }

    // ------------------------------------------------------------------ summaries

    /** Numbers for trades entered and equity between from (inclusive) and to (exclusive). */
    public static Map<String, Object> period(Result r, LocalDate from, LocalDate to) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Trade> ts = r.trades.stream().filter(t -> !t.entry().isBefore(from) && t.entry().isBefore(to)).toList();
        List<Trade> cs = ts.stream().filter(t -> t.kind().equals("CONDOR")).toList();
        List<Trade> ms = ts.stream().filter(t -> t.kind().equals("MOMENTUM")).toList();
        int wins = (int) cs.stream().filter(t -> t.net() > 0).count();
        double gw = cs.stream().filter(t -> t.net() > 0).mapToDouble(Trade::net).sum();
        double gl = -cs.stream().filter(t -> t.net() <= 0).mapToDouble(Trade::net).sum();
        m.put("condors", cs.size());
        m.put("condorWinRatePct", cs.isEmpty() ? null : r2(100.0 * wins / cs.size()));
        m.put("condorNet", r2(cs.stream().mapToDouble(Trade::net).sum()));
        m.put("condorProfitFactor", gl > 0 ? r2(gw / gl) : null);
        m.put("avgWin", wins == 0 ? null : r2(gw / wins));
        m.put("avgLoss", cs.size() == wins ? null : r2(-gl / (cs.size() - wins)));
        m.put("worstTrade", r2(cs.stream().mapToDouble(Trade::net).min().orElse(0)));
        m.put("momentumTrades", ms.size());
        m.put("momentumNet", r2(ms.stream().mapToDouble(Trade::net).sum()));
        m.put("charges", r2(ts.stream().mapToDouble(Trade::charges).sum()));
        Map<String, Integer> exits = new TreeMap<>();
        cs.forEach(t -> exits.merge(t.exitReason(), 1, Integer::sum));
        m.put("exits", exits);
        m.put("realPriceTradesPct", cs.isEmpty() ? null : r2(100.0 * cs.stream().filter(Trade::realPrices).count() / cs.size()));
        var eq = r.equity.subMap(from, to);
        if (eq.size() > 2) {
            double[] a = eq.firstEntry().getValue(), b = eq.lastEntry().getValue();
            double years = ChronoUnit.DAYS.between(eq.firstKey(), eq.lastKey()) / 365.25;
            m.put("startEquity", a[0]);
            m.put("net", r2(b[0] - a[0]));
            m.put("cagrPct", years > 0.2 && b[0] > 0 && a[0] > 0 ? r2(100 * (Math.pow(b[0] / a[0], 1 / years) - 1)) : null);
            m.put("cagrWithInterestPct", years > 0.2 && b[1] > 0 && a[1] > 0 ? r2(100 * (Math.pow(b[1] / a[1], 1 / years) - 1)) : null);
            double peak = 0, dd = 0;
            for (double[] v : eq.values()) {
                peak = Math.max(peak, v[0]);
                dd = Math.max(dd, peak > 0 ? 1 - v[0] / peak : 0);
            }
            m.put("maxDrawdownPct", r2(100 * dd));
            Map<YearMonth, double[]> months = new TreeMap<>();
            for (var e : eq.entrySet()) {
                YearMonth ym = YearMonth.from(e.getKey());
                months.computeIfAbsent(ym, z -> new double[]{e.getValue()[0], 0})[1] = e.getValue()[0];
            }
            double prev = Double.NaN, worst = 0;
            int up = 0, n = 0;
            for (double[] v : months.values()) {
                double start = Double.isNaN(prev) ? v[0] : prev, chg = v[1] - start;
                worst = Math.min(worst, chg);
                if (chg > 0) up++;
                n++;
                prev = v[1];
            }
            m.put("worstMonth", r2(worst));
            m.put("positiveMonthsPct", n == 0 ? null : r2(100.0 * up / n));
            m.put("avgDeployedPct", r2(100 * eq.values().stream().mapToDouble(v -> v[2]).average().orElse(0)));
        }
        return m;
    }

    /** Buy-and-hold NIFTY over the same window. */
    public static Map<String, Object> hold(List<Day> days, LocalDate from, LocalDate to) {
        List<Day> w = days.stream().filter(d -> !d.d().isBefore(from) && d.d().isBefore(to)).toList();
        Map<String, Object> m = new LinkedHashMap<>();
        if (w.size() < 3) return m;
        double years = ChronoUnit.DAYS.between(w.get(0).d(), w.get(w.size() - 1).d()) / 365.25;
        m.put("cagrPct", r2(100 * (Math.pow(w.get(w.size() - 1).close() / w.get(0).close(), 1 / years) - 1)));
        double peak = 0, dd = 0;
        for (Day d : w) {
            peak = Math.max(peak, d.close());
            dd = Math.max(dd, 1 - d.close() / peak);
        }
        m.put("maxDrawdownPct", r2(100 * dd));
        return m;
    }

    /** Monthly strategy P&L (no interest), for the walk-forward pick. */
    public static Map<YearMonth, Double> monthly(Result r) {
        Map<YearMonth, Double> out = new TreeMap<>();
        Double prev = null;
        YearMonth cur = null;
        double start = 0, last = 0;
        for (var e : r.equity.entrySet()) {
            YearMonth ym = YearMonth.from(e.getKey());
            if (!ym.equals(cur)) {
                if (cur != null) out.put(cur, last - start);
                start = prev == null ? e.getValue()[0] : prev;
                cur = ym;
            }
            last = e.getValue()[0];
            prev = last;
        }
        if (cur != null) out.put(cur, last - start);
        return out;
    }
}
