package com.stokr.mispricing;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * The reversal gap: how far the options-implied forward (K + (C - P) e^{rT}) sits above the real future, for the
 * future's own expiry, over strikes within {@code BAND} points of the future. Measured two ways each check:
 * at mid prices (the market-wide level) and at executable prices for a reversal (future at the ask, call sold at the
 * bid, put bought at the ask: what you could actually lock, before charges). Averaged per minute for recording.
 */
public final class GapMeter {

    static final double BAND = 300;

    /** One reading: median mid gap, best executable reversal edge, strikes used, future mid, days to expiry. */
    public record Reading(double mid, double bestExec, int strikes, double future, LocalDate expiry, long daysLeft) {
    }

    /** One recorded minute. */
    public record Minute(LocalDateTime minute, double mid, double bestExec, int strikes, double future, double spot, LocalDate expiry, long daysLeft) {
    }

    private LocalDateTime minute;
    private double sumMid, sumExec, sumFut, sumSpot, maxExec = Double.NEGATIVE_INFINITY;
    private int n, strikes;
    private LocalDate expiry;
    private long daysLeft;
    private final List<Minute> today = new ArrayList<>();
    private Reading last;

    public static Reading read(Chain c, double rate) {
        Chain.Leg f = c.future();
        if (f == null || !f.ok()) return null;
        Chain.Expiry e = c.expiries().stream().filter(x -> x.date().equals(c.futureExpiry())).findFirst().orElse(null);
        if (e == null) return null;
        double grow = Math.exp(rate * e.years()), fm = f.mid();
        List<Double> mids = new ArrayList<>();
        double best = Double.NEGATIVE_INFINITY;
        for (Chain.Strike s : e.strikes().values()) {
            if (Math.abs(s.strike() - fm) > BAND || !s.call().ok() || !s.put().ok()) continue;
            mids.add(s.strike() + (s.call().mid() - s.put().mid()) * grow - fm);
            best = Math.max(best, s.strike() + (s.call().bid() - s.put().ask()) * grow - f.ask());
        }
        if (mids.isEmpty()) return null;
        mids.sort(Double::compare);
        double med = mids.size() % 2 == 1 ? mids.get(mids.size() / 2) : (mids.get(mids.size() / 2 - 1) + mids.get(mids.size() / 2)) / 2;
        long days = ChronoUnit.DAYS.between(c.at().toLocalDate(), e.date());
        return new Reading(Detectors.round(med), Detectors.round(best), mids.size(), fm, e.date(), days);
    }

    /** Adds a reading; returns the finished minute when the clock moves into a new one. */
    public Minute add(LocalDateTime at, Reading r, double spot) {
        last = r;
        LocalDateTime m = at.truncatedTo(ChronoUnit.MINUTES);
        Minute done = null;
        if (minute != null && !m.equals(minute) && n > 0) {
            done = new Minute(minute, Detectors.round(sumMid / n), Detectors.round(maxExec), strikes, Detectors.round(sumFut / n),
                    Detectors.round(sumSpot / n), expiry, daysLeft);
            today.add(done);
        }
        if (!m.equals(minute)) {
            minute = m;
            sumMid = sumExec = sumFut = sumSpot = 0;
            maxExec = Double.NEGATIVE_INFINITY;
            n = 0;
        }
        n++;
        sumMid += r.mid();
        sumFut += r.future();
        sumSpot += spot;
        maxExec = Math.max(maxExec, r.bestExec());
        strikes = r.strikes();
        expiry = r.expiry();
        daysLeft = r.daysLeft();
        return done;
    }

    /** Flushes any in-progress minute (e.g. the final 15:29 minute at market close) so it is not lost. */
    public Minute flush() {
        if (minute == null || n == 0) return null;
        Minute done = new Minute(minute, Detectors.round(sumMid / n), Detectors.round(maxExec), strikes, Detectors.round(sumFut / n),
                Detectors.round(sumSpot / n), expiry, daysLeft);
        today.add(done);
        minute = null;
        n = 0;
        return done;
    }

    public Reading last() {
        return last;
    }

    public List<Minute> today() {
        return List.copyOf(today);
    }

    public void reset() {
        today.clear();
        minute = null;
        n = 0;
        last = null;
    }
}
