package com.stokr.research;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * ETF price-gap experiment, pure arithmetic (no I/O). RECORD ONLY: nothing here places or suggests orders.
 * <p>
 * Rules fixed on 17 Dec 2026, before any of the minute data existed:
 * <ul>
 *   <li>Pair (A, B): two ETFs holding the same asset. Baseline beta = median mid-price ratio B/A over the previous recorded
 *       trading day (at least {@link #MIN_BASE_MINUTES} clean minutes), so the signal never uses the day it trades.</li>
 *   <li>Executable edge at minute t: LONG_B = ln(beta * bidA / askB) (buy B at ask, sell A at bid), SHORT_B =
 *       ln(bidB / (beta * askA)). A signal needs edge >= round-trip charges + {@link #BUFFER_BPS}.</li>
 *   <li>Both quotes must be fresh and synchronous ({@link #stale}); a signal on bad quotes is logged and not traded.</li>
 *   <li>Fill at the NEXT recorded minute's books (we cannot react inside the minute), Rs {@link #LEG_RUPEES} per leg,
 *       walking up to 5 depth levels; if either leg cannot fill completely the signal is NOT_FILLABLE.</li>
 *   <li>Exit when the mid deviation is back at or past the baseline, decided at minute u, filled at u+1; forced exit
 *       decided at 15:19. At most {@link #MAX_TRADES_PER_DAY} trades per pair per day, one at a time.</li>
 * </ul>
 */
public final class EtfGapMath {

    public static final double LEG_RUPEES = 100_000;
    public static final double BUFFER_BPS = 10;
    public static final int MIN_BASE_MINUTES = 200;
    public static final int MAX_TRADES_PER_DAY = 3;
    public static final LocalTime FIRST = LocalTime.of(9, 20), LAST_ENTRY = LocalTime.of(15, 0), FORCE = LocalTime.of(15, 19);
    static final long MAX_AGE_SEC = 10, MAX_ASYNC_SEC = 3, MAX_NO_TRADE_SEC = 120;
    static final double MAX_SPREAD_BPS = 60;

    private EtfGapMath() {
    }

    /** One recorded snapshot: 5 levels each side, best first. */
    public record Book(LocalDateTime minute, LocalDateTime fetched, LocalDateTime exch, LocalDateTime lastTrade,
                       double[] bidPx, long[] bidQty, double[] askPx, long[] askQty) {
        public double bid() {
            return bidPx.length > 0 ? bidPx[0] : 0;
        }

        public double ask() {
            return askPx.length > 0 ? askPx[0] : 0;
        }

        public double mid() {
            return (bid() + ask()) / 2;
        }
    }

    /** Why a quote cannot be trusted, or null. */
    public static String stale(Book b) {
        if (b == null) return "missing";
        if (b.bid() <= 0 || b.ask() <= 0 || b.bidQty.length == 0 || b.askQty.length == 0 || b.bidQty[0] <= 0 || b.askQty[0] <= 0)
            return "empty book";
        if (b.ask() < b.bid()) return "crossed book";
        if ((b.ask() - b.bid()) / b.mid() * 1e4 > MAX_SPREAD_BPS) return "spread too wide";
        if (b.exch == null || Duration.between(b.exch, b.fetched).getSeconds() > MAX_AGE_SEC) return "quote older than " + MAX_AGE_SEC + "s";
        if (b.lastTrade == null || Duration.between(b.lastTrade, b.fetched).getSeconds() > MAX_NO_TRADE_SEC) return "no trade in " + MAX_NO_TRADE_SEC + "s";
        return null;
    }

    /** Why a pair of quotes cannot be compared, or null. */
    public static String stale(Book a, Book b) {
        String s = stale(a);
        if (s != null) return "A " + s;
        s = stale(b);
        if (s != null) return "B " + s;
        if (Math.abs(Duration.between(a.exch, b.exch).getSeconds()) > MAX_ASYNC_SEC) return "asynchronous quotes";
        return null;
    }

    /** Average price for qty walking the given side; complete=false if the 5 levels hold less. */
    public record Fill(double avg, long qty, boolean complete) {
    }

    public static Fill walk(double[] px, long[] q, long qty) {
        long left = qty;
        double cost = 0;
        for (int i = 0; i < px.length && i < q.length && left > 0; i++) {
            if (px[i] <= 0 || q[i] <= 0) break;
            long take = Math.min(left, q[i]);
            cost += take * px[i];
            left -= take;
        }
        long got = qty - left;
        return new Fill(got > 0 ? cost / got : 0, got, left == 0);
    }

    /**
     * Zerodha intraday (MIS) equity charges for one order: brokerage min(Rs 20, 0.03%), STT 0.025% on the sell side for
     * equity ETFs (gold/silver ETFs are not equity-oriented: none), exchange 0.00297%, SEBI Rs 10/crore, GST 18% on
     * brokerage + exchange + SEBI, stamp 0.003% on the buy side.
     */
    public static double charges(double value, boolean buy, boolean equityEtf) {
        double brokerage = Math.min(20, 0.0003 * value);
        double stt = !buy && equityEtf ? 0.00025 * value : 0;
        double exch = 0.0000297 * value, sebi = 0.000001 * value;
        double gst = 0.18 * (brokerage + exch + sebi);
        double stamp = buy ? 0.00003 * value : 0;
        return brokerage + stt + exch + sebi + gst + stamp;
    }

    /**
     * Where a leg trades, for its charges. MCX_FUT (Zerodha commodity futures): brokerage min(Rs 20, 0.03%), CTT 0.01% on
     * the sell side (non-agricultural), MCX exchange 0.0021%, SEBI Rs 10/crore, stamp 0.002% on the buy side, GST 18% on
     * brokerage + exchange + SEBI. Added 17 Dec 2026, before any MCX data was recorded.
     */
    public enum Venue {
        EQUITY_ETF, COMMODITY_ETF, MCX_FUT;

        public double charges(double value, boolean buy) {
            if (this != MCX_FUT) return EtfGapMath.charges(value, buy, this == EQUITY_ETF);
            double brokerage = Math.min(20, 0.0003 * value);
            double ctt = buy ? 0 : 0.0001 * value;
            double exch = 0.000021 * value, sebi = 0.000001 * value;
            double gst = 0.18 * (brokerage + exch + sebi);
            double stamp = buy ? 0.00002 * value : 0;
            return brokerage + ctt + exch + sebi + gst + stamp;
        }
    }

    /** Round-trip charges (4 orders) in bps of one leg's value. */
    public static double roundTripBps(boolean equityEtf) {
        Venue v = equityEtf ? Venue.EQUITY_ETF : Venue.COMMODITY_ETF;
        return roundTripBps(v, v);
    }

    public static double roundTripBps(Venue a, Venue b) {
        double v = LEG_RUPEES;
        return (a.charges(v, true) + a.charges(v, false) + b.charges(v, true) + b.charges(v, false)) / v * 1e4;
    }

    /** Median mid ratio B/A over clean synchronous minutes, or NaN if fewer than MIN_BASE_MINUTES. */
    public static double baseline(List<Book[]> minutes) {
        List<Double> r = new ArrayList<>();
        for (Book[] m : minutes) if (stale(m[0], m[1]) == null) r.add(m[1].mid() / m[0].mid());
        if (r.size() < MIN_BASE_MINUTES) return Double.NaN;
        Collections.sort(r);
        return r.get(r.size() / 2);
    }

    /**
     * Futures basis (added 17 Dec 2026, before any MCX data): a future trades at about spot * e^(r*T), so the ETF/future
     * ratio rises by e^(r*days/365) as the contract ages, even with no mispricing. The previous day's baseline is
     * rolled forward by the calendar days elapsed so ordinary basis decay is not counted as a gap.
     */
    public static final double DEFAULT_CARRY = 0.065;

    public static double carryAdjust(double beta, double annualRate, long calendarDays) {
        return beta * Math.exp(annualRate * calendarDays / 365.0);
    }

    /**
     * Carry rate implied by two futures of the same metal: ln(farPrice / nearPrice) / years between their expiries.
     * Falls back to DEFAULT_CARRY when it cannot be measured or is outside 0-15% a year.
     */
    public static double impliedCarry(double farOverNear, long daysBetweenExpiries) {
        if (Double.isNaN(farOverNear) || farOverNear <= 0 || daysBetweenExpiries < 15) return DEFAULT_CARRY;
        double r = Math.log(farOverNear) / (daysBetweenExpiries / 365.0);
        return r >= 0 && r <= 0.15 ? r : DEFAULT_CARRY;
    }

    public static double edgeLongB(Book a, Book b, double beta) {
        return Math.log(beta * a.bid() / b.ask()) * 1e4;
    }

    public static double edgeShortB(Book a, Book b, double beta) {
        return Math.log(b.bid() / (beta * a.ask())) * 1e4;
    }

    /** One signal and what came of it (mirrors etf_gap_events). */
    public record Event(LocalDateTime signal, String side, double edgeBps, String status, String reason,
                        LocalDateTime entry, LocalDateTime exit, long qa, long qb, double entryA, double entryB,
                        double exitA, double exitB, double gross, double charges, double net, double legMoveBps,
                        String exitReason, String flags) {
    }

    /**
     * Run the fixed rules over one day of one pair. {@code minutes} are [A, B] books ordered by minute (either may be
     * null when not recorded).
     */
    public static List<Event> day(List<Book[]> minutes, double beta, boolean equityEtf) {
        Venue v = equityEtf ? Venue.EQUITY_ETF : Venue.COMMODITY_ETF;
        return day(minutes, beta, v, v);
    }

    /**
     * Leg A's quantity is floor(Rs LEG_RUPEES / price), at least 1 (an MCX micro lot can exceed the target); leg B's is
     * matched to A's value so the pair carries no net exposure to the asset.
     */
    public static List<Event> day(List<Book[]> minutes, double beta, Venue va, Venue vb) {
        List<Event> out = new ArrayList<>();
        if (Double.isNaN(beta) || minutes.size() < 2) return out;
        double need = roundTripBps(va, vb) + BUFFER_BPS;
        int trades = 0;
        int i = 0;
        while (i < minutes.size() - 1 && trades < MAX_TRADES_PER_DAY) {
            Book[] m = minutes.get(i);
            LocalTime t = m[0] != null ? m[0].minute.toLocalTime() : m[1] != null ? m[1].minute.toLocalTime() : null;
            if (t == null || t.isBefore(FIRST) || t.isAfter(LAST_ENTRY) || m[0] == null || m[1] == null || m[0].bid() <= 0 || m[1].bid() <= 0
                    || m[0].ask() <= 0 || m[1].ask() <= 0) {
                i++;
                continue;
            }
            double eL = edgeLongB(m[0], m[1], beta), eS = edgeShortB(m[0], m[1], beta);
            String side = eL >= need ? "LONG_B" : eS >= need ? "SHORT_B" : null;
            if (side == null) {
                i++;
                continue;
            }
            double edge = side.equals("LONG_B") ? eL : eS;
            String bad = stale(m[0], m[1]);
            if (bad != null) {
                out.add(reject(m[0].minute, side, edge, bad.contains("asynchronous") ? "ASYNC" : "STALE", bad));
                i++;
                continue;
            }
            Book[] n = minutes.get(i + 1);
            String badN = n[0] == null || n[1] == null ? "no next-minute quote" : stale(n[0], n[1]);
            if (badN != null) {
                out.add(reject(m[0].minute, side, edge, "NO_FILL_QUOTE", badN));
                i++;
                continue;
            }
            boolean longB = side.equals("LONG_B");
            long qa = Math.max(1, (long) Math.floor(LEG_RUPEES / n[0].mid()));
            long qb = Math.max(1, Math.round(qa * n[0].mid() / n[1].mid()));
            Fill fa = longB ? walk(n[0].bidPx, n[0].bidQty, qa) : walk(n[0].askPx, n[0].askQty, qa);
            Fill fb = longB ? walk(n[1].askPx, n[1].askQty, qb) : walk(n[1].bidPx, n[1].bidQty, qb);
            if (qa <= 0 || qb <= 0 || !fa.complete || !fb.complete) {
                out.add(reject(m[0].minute, side, edge, "NOT_FILLABLE", "depth A " + fa.qty + "/" + qa + ", B " + fb.qty + "/" + qb));
                i++;
                continue;
            }
            double legMove = (Math.abs(Math.log(n[0].mid() / m[0].mid())) + Math.abs(Math.log(n[1].mid() / m[1].mid()))) * 1e4;
            // hold until the mid deviation is back at the baseline, or the forced exit
            int j = i + 2;
            int exitAt = -1;
            String why = null;
            List<String> flags = new ArrayList<>();
            for (; j < minutes.size(); j++) {
                Book[] u = minutes.get(j - 1);
                LocalDateTime ut = u[0] != null ? u[0].minute : u[1] != null ? u[1].minute : null;
                if (ut == null) continue;
                boolean force = !ut.toLocalTime().isBefore(FORCE);
                boolean back = false;
                if (u[0] != null && u[1] != null && u[0].mid() > 0 && u[1].mid() > 0 && stale(u[0], u[1]) == null) {
                    double dev = Math.log(u[1].mid() / (beta * u[0].mid()));
                    back = longB ? dev >= 0 : dev <= 0;
                }
                if (back || force) {
                    Book[] x = minutes.get(j);
                    if (x[0] == null || x[1] == null || x[0].bid() <= 0 || x[1].bid() <= 0) {
                        if (force) flags.add("exit quote missing at " + ut.toLocalTime());
                        continue;   // try the next minute
                    }
                    exitAt = j;
                    why = back ? "REVERTED" : "FORCED";
                    break;
                }
            }
            if (exitAt < 0) {
                // no usable exit quote before the day's data ended: close at the last available books, flagged
                for (int k = minutes.size() - 1; k > i + 1; k--) {
                    Book[] x = minutes.get(k);
                    if (x[0] != null && x[1] != null && x[0].bid() > 0 && x[1].bid() > 0) {
                        exitAt = k;
                        why = "LAST_QUOTE";
                        flags.add("closed on the last recorded quote");
                        break;
                    }
                }
            }
            if (exitAt < 0) {
                out.add(reject(m[0].minute, side, edge, "NO_EXIT", "no quote to exit on"));
                break;
            }
            Book[] x = minutes.get(exitAt);
            Fill xa = longB ? walk(x[0].askPx, x[0].askQty, qa) : walk(x[0].bidPx, x[0].bidQty, qa);
            Fill xb = longB ? walk(x[1].bidPx, x[1].bidQty, qb) : walk(x[1].askPx, x[1].askQty, qb);
            // depth short at exit: the rest is assumed to cost a further 0.5% beyond the 5th level (partial-fill risk)
            double exA = exitPrice(xa, qa, longB ? x[0].askPx : x[0].bidPx, longB);
            double exB = exitPrice(xb, qb, longB ? x[1].bidPx : x[1].askPx, !longB);
            if (!xa.complete || !xb.complete) flags.add("exit depth short, rest priced 0.5% beyond level 5");
            double gross = longB
                    ? qb * (exB - fb.avg) + qa * (fa.avg - exA)
                    : qb * (fb.avg - exB) + qa * (exA - fa.avg);
            double ch = longB
                    ? vb.charges(qb * fb.avg, true) + va.charges(qa * fa.avg, false) + vb.charges(qb * exB, false) + va.charges(qa * exA, true)
                    : vb.charges(qb * fb.avg, false) + va.charges(qa * fa.avg, true) + vb.charges(qb * exB, true) + va.charges(qa * exA, false);
            out.add(new Event(m[0].minute, side, edge, "TRADED", null, n[0].minute, x[0].minute, qa, qb,
                    fa.avg, fb.avg, exA, exB, gross, ch, gross - ch, legMove, why, String.join("; ", flags)));
            trades++;
            i = exitAt + 1;
        }
        return out;
    }

    /** Exit average with any unfilled remainder priced 0.5% worse than the deepest level seen. */
    static double exitPrice(Fill f, long qty, double[] px, boolean buying) {
        if (f.complete) return f.avg;
        double deepest = 0;
        for (double p : px) if (p > 0) deepest = p;
        if (deepest <= 0) deepest = f.avg;
        double worse = buying ? deepest * 1.005 : deepest * 0.995;
        long rest = qty - f.qty;
        return (f.avg * f.qty + worse * rest) / qty;
    }

    private static Event reject(LocalDateTime t, String side, double edge, String status, String reason) {
        return new Event(t, side, edge, status, reason, null, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, null);
    }

    // ------------------------------------------------------------------ verdict (fixed 17 Dec 2026)

    public static final int MIN_DAYS = 40;

    /**
     * Pass rules, applied to trades whose short leg is allowed intraday (what a Rs 2L account can actually do):
     * P1 mean net per trade > 0 with t >= 2; P2 both halves of the days positive; P3 worst trade >= -Rs 1,000 and worst
     * day >= -Rs 2,000; P4 at least 20 trades and at least half of all signals fillable; P5 at most 25% of signals on
     * stale/asynchronous quotes (else the data cannot answer: INCONCLUSIVE); P6 median net per trade >= Rs 100.
     */
    public static Map<String, Object> verdict(List<LocalDate> tradeDays, List<Double> nets, int signals, int fillable, int staleOrAsync, int days) {
        Map<String, Object> v = new LinkedHashMap<>();
        int n = nets.size();
        double mean = n > 0 ? nets.stream().mapToDouble(d -> d).average().orElse(0) : 0;
        double sd = n > 1 ? Math.sqrt(nets.stream().mapToDouble(d -> (d - mean) * (d - mean)).sum() / (n - 1)) : 0;
        double t = sd > 0 ? mean / sd * Math.sqrt(n) : 0;
        List<Double> sorted = new ArrayList<>(nets);
        Collections.sort(sorted);
        double median = n > 0 ? sorted.get(n / 2) : 0;
        Map<LocalDate, Double> byDay = new TreeMap<>();
        for (int i = 0; i < n; i++) byDay.merge(tradeDays.get(i), nets.get(i), Double::sum);
        List<LocalDate> ds = new ArrayList<>(byDay.keySet());
        double h1 = 0, h2 = 0;
        for (int i = 0; i < ds.size(); i++) {
            if (i < ds.size() / 2) h1 += byDay.get(ds.get(i));
            else h2 += byDay.get(ds.get(i));
        }
        double worstTrade = n > 0 ? sorted.get(0) : 0;
        double worstDay = byDay.values().stream().mapToDouble(d -> d).min().orElse(0);
        double staleShare = signals > 0 ? (double) staleOrAsync / signals : 0;
        boolean p1 = n > 0 && mean > 0 && t >= 2, p2 = h1 > 0 && h2 > 0, p3 = worstTrade >= -1000 && worstDay >= -2000,
                p4 = n >= 20 && signals > 0 && (double) fillable / signals >= 0.5, p5 = staleShare <= 0.25, p6 = median >= 100;
        v.put("days", days);
        v.put("trades", n);
        v.put("meanNet", mean);
        v.put("t", t);
        v.put("medianNet", median);
        v.put("firstHalf", h1);
        v.put("secondHalf", h2);
        v.put("worstTrade", worstTrade);
        v.put("worstDay", worstDay);
        v.put("signals", signals);
        v.put("fillableShare", signals > 0 ? (double) fillable / signals : 0);
        v.put("staleShare", staleShare);
        v.put("P1_mean_t", p1);
        v.put("P2_halves", p2);
        v.put("P3_worst", p3);
        v.put("P4_enough_fillable", p4);
        v.put("P5_quotes_usable", p5);
        v.put("P6_meaningful", p6);
        String verdict = days < MIN_DAYS ? "COLLECTING (" + days + "/" + MIN_DAYS + " days)"
                : !p5 ? "INCONCLUSIVE (too many stale/asynchronous quotes)"
                : p1 && p2 && p3 && p4 && p6 ? "PASS (still paper only; real money needs your explicit approval)" : "REJECT";
        v.put("verdict", verdict);
        return v;
    }
}
