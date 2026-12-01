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

    static final List<String> MONEYNESS = List.of("ATM (<=0.3%)", "0.3-1% OTM", "1-2% OTM", "2-4% OTM");
    static final List<String> DTE = List.of("expiry day", "1 day", "2-3 days", "4+ days");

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
            double otm = c.type() == OptionType.CE ? c.strike() / spot - 1 : 1 - c.strike() / spot;
            String mny = Math.abs(otm) <= 0.003 ? MONEYNESS.get(0) : otm > 0.003 && otm <= 0.01 ? MONEYNESS.get(1)
                    : otm > 0.01 && otm <= 0.02 ? MONEYNESS.get(2) : otm > 0.02 && otm <= 0.04 ? MONEYNESS.get(3) : null;
            if (mny == null) return;
            int dte = cal.tradingDaysTo(at.toLocalDate(), c.expiry());
            String d = dte == 0 ? DTE.get(0) : dte == 1 ? DTE.get(1) : dte <= 3 ? DTE.get(2) : DTE.get(3);
            double fair = model.fair(c, spot, vix * Instruments.ivMultiplier(c.underlying()),
                    SyntheticOptionModel.yearsToExpiry(at, c, cal));
            double err = (fair - market) / market * 100;
            double[] a = cells.computeIfAbsent(d + " | " + mny, k -> new double[3]);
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
