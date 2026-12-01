package com.stokr.core.data;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.OptionType;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How close the synthetic option model is to real prices, so you know how far to trust an
 * ESTIMATED backtest. Two sources: NSE closing prices (bhavcopy) and the intraday quotes the live
 * recorder stored (sampled on the hour and half hour, mid of bid/ask). Errors are grouped by trading
 * days to expiry and by how far the strike is out of the money. Positive bias = the model prices
 * options higher than the market did, which flatters a backtest that sells them.
 */
@Service
@RequiredArgsConstructor
public class ModelCalibration {

    static final List<String> MONEYNESS = SyntheticOptionModel.MONEYNESS;
    static final List<String> DTE = SyntheticOptionModel.DTE;
    /** Fewest closes a bucket needs before its correction is used. */
    static final int MIN_SAMPLES = 100;

    private final MarketDataStore store;

    public Map<String, Object> report(String underlying, LocalDate from, LocalDate to) {
        SyntheticOptionModel model = new SyntheticOptionModel();
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek() != DayOfWeek.SATURDAY
                && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", underlying);
        out.put("closes", closes(underlying, from, to, model, cal));
        out.put("intraday", intraday(underlying, from, to, model, cal));
        out.put("note", "biasPct > 0: model price above the market's (a selling backtest collects too much credit). "
                + "'closes' = NSE end-of-day prices; 'intraday' = recorded live quotes (mid), sampled every 30 minutes.");
        return out;
    }

    private Map<String, Object> closes(String u, LocalDate from, LocalDate to, SyntheticOptionModel model, ExpiryCalendar cal) {
        Map<LocalDate, Double> spot = byDay(store.dailyBars(Instruments.barSymbol(u), from, to));
        Map<LocalDate, Double> vix = byDay(store.dailyBars(Instruments.VIX, from, to));
        Acc acc = new Acc();
        int days = 0;
        for (LocalDate d : store.bhavcopyDays(u, from, to)) {
            Double s = spot.get(d), v = vix.get(d);
            if (s == null || v == null) continue;
            days++;
            for (MarketDataStore.BhavRow r : store.bhavcopy(u, d)) {
                if (r.volume() <= 0 || r.close() < 2 || !r.expiry().isAfter(d)) continue;
                Contract c = new Contract(u, r.expiry(), (int) Math.round(r.strike()), OptionType.valueOf(r.type()));
                acc.add(c, d.atTime(15, 29), s, v, r.close(), model, cal);
            }
        }
        Map<String, Object> m = acc.table();
        m.put("days", days);
        return m;
    }

    private Map<String, Object> intraday(String u, LocalDate from, LocalDate to, SyntheticOptionModel model, ExpiryCalendar cal) {
        Map<LocalDateTime, Double> spot = byMinute(store.minuteBars(Instruments.barSymbol(u), from.atStartOfDay(), to.plusDays(1).atStartOfDay()));
        Map<LocalDateTime, Double> vix = byMinute(store.minuteBars(Instruments.VIX, from.atStartOfDay(), to.plusDays(1).atStartOfDay()));
        Acc acc = new Acc();
        java.util.Set<LocalDate> days = new java.util.HashSet<>();
        for (MarketDataStore.SnapshotRow r : store.snapshotSample(u, from, to)) {
            LocalDateTime t = r.ts().withSecond(0).withNano(0);
            Double s = spot.get(t.minusMinutes(1)), v = vix.get(t.minusMinutes(1)); // last closed 1-minute bar
            if (s == null || v == null || r.bid() <= 0 || r.ask() < r.bid()) continue;
            double mid = (r.bid() + r.ask()) / 2;
            if (mid < 2) continue;
            days.add(t.toLocalDate());
            acc.add(r.contract(), t, s, v, mid, model, cal);
        }
        Map<String, Object> m = acc.table();
        m.put("days", days.size());
        return m;
    }

    /**
     * Price multipliers that make the model match NSE closes on average, per bucket (needs
     * {@value #MIN_SAMPLES}+ closes). Closes never cover expiry day itself, so expiry-day buckets use the
     * 1-day multipliers; the live recorder's intraday quotes show expiry-day errors are at least that large.
     */
    public Map<String, Double> corrections(String underlying, LocalDate from, LocalDate to) {
        SyntheticOptionModel model = new SyntheticOptionModel();
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek() != DayOfWeek.SATURDAY
                && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d));
        Map<LocalDate, Double> spot = byDay(store.dailyBars(Instruments.barSymbol(underlying), from, to));
        Map<LocalDate, Double> vix = byDay(store.dailyBars(Instruments.VIX, from, to));
        Map<String, double[]> sums = new HashMap<>(); // key -> {n, sum(market), sum(model)}
        for (LocalDate d : store.bhavcopyDays(underlying, from, to)) {
            Double s = spot.get(d), v = vix.get(d);
            if (s == null || v == null) continue;
            for (MarketDataStore.BhavRow r : store.bhavcopy(underlying, d)) {
                if (r.volume() <= 0 || r.close() < 1 || !r.expiry().isAfter(d)) continue;
                Contract c = new Contract(underlying, r.expiry(), (int) Math.round(r.strike()), OptionType.valueOf(r.type()));
                LocalDateTime at = d.atTime(15, 29);
                String key = SyntheticOptionModel.bucket(c, s, cal.tradingDaysTo(d, c.expiry()));
                if (key == null) continue;
                double fair = model.fair(c, s, v * Instruments.ivMultiplier(underlying), SyntheticOptionModel.yearsToExpiry(at, c, cal));
                if (fair <= 0) continue;
                double[] a = sums.computeIfAbsent(key, k -> new double[3]);
                a[0]++;
                a[1] += r.close();
                a[2] += fair;
            }
        }
        Map<String, Double> out = new LinkedHashMap<>();
        sums.forEach((k, a) -> {
            if (a[0] >= MIN_SAMPLES) out.put(k, Math.max(0.25, Math.min(4.0, a[1] / a[2])));
        });
        for (String mny : MONEYNESS) {
            Double oneDay = out.get(DTE.get(1) + " | " + mny);
            if (oneDay != null) out.putIfAbsent(DTE.get(0) + " | " + mny, oneDay);
        }
        return out;
    }

    private static Map<LocalDate, Double> byDay(List<Bar> bars) {
        Map<LocalDate, Double> m = new HashMap<>();
        for (Bar b : bars) m.put(b.time().toLocalDate(), b.close());
        return m;
    }

    private static Map<LocalDateTime, Double> byMinute(List<Bar> bars) {
        Map<LocalDateTime, Double> m = new HashMap<>();
        for (Bar b : bars) m.put(b.time(), b.close());
        return m;
    }

    /** Error accumulator by (days to expiry, moneyness). */
    static final class Acc {
        final Map<String, double[]> cells = new LinkedHashMap<>(); // key -> {n, sumAbsPct, sumSignedPct}

        void add(Contract c, LocalDateTime at, double spot, double vix, double market, SyntheticOptionModel model, ExpiryCalendar cal) {
            String key = SyntheticOptionModel.bucket(c, spot, cal.tradingDaysTo(at.toLocalDate(), c.expiry()));
            if (key == null) return;
            double fair = model.fair(c, spot, vix * Instruments.ivMultiplier(c.underlying()),
                    SyntheticOptionModel.yearsToExpiry(at, c, cal));
            double err = (fair - market) / market * 100;
            double[] a = cells.computeIfAbsent(key, k -> new double[3]);
            a[0]++;
            a[1] += Math.abs(err);
            a[2] += err;
        }

        Map<String, Object> table() {
            Map<String, Object> rows = new LinkedHashMap<>();
            for (String d : DTE) {
                for (String mny : MONEYNESS) {
                    double[] a = cells.get(d + " | " + mny);
                    if (a == null || a[0] == 0) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("n", (long) a[0]);
                    m.put("meanAbsErrorPct", Math.round(a[1] / a[0] * 10) / 10.0);
                    m.put("biasPct", Math.round(a[2] / a[0] * 10) / 10.0);
                    rows.put(d + " | " + mny, m);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("cells", rows);
            return out;
        }
    }
}
