package com.stokr.core.data;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.OptionType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How close the synthetic option model is to real NSE closing prices. Tells you how much to trust
 * an ESTIMATED backtest: errors are grouped by how far the strike is from spot.
 */
@Service
@RequiredArgsConstructor
public class ModelCalibration {

    private final MarketDataStore store;

    public Map<String, Object> report(String underlying, LocalDate from, LocalDate to) {
        SyntheticOptionModel model = new SyntheticOptionModel();
        List<Bar> spot = store.dailyBars(Instruments.barSymbol(underlying), from, to);
        List<Bar> vix = store.dailyBars(Instruments.VIX, from, to);
        Map<LocalDate, Double> spotBy = new HashMap<>(), vixBy = new HashMap<>();
        for (Bar b : spot) spotBy.put(b.time().toLocalDate(), b.close());
        for (Bar b : vix) vixBy.put(b.time().toLocalDate(), b.close());
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY);

        Map<String, double[]> buckets = new LinkedHashMap<>(); // bucket -> {n, sumAbsPct, sumSignedPct}
        for (String b : List.of("ATM (within 1%)", "1-3% OTM", "3-5% OTM")) buckets.put(b, new double[3]);
        int days = 0;
        for (LocalDate d : store.bhavcopyDays(underlying, from, to)) {
            Double s = spotBy.get(d), v = vixBy.get(d);
            if (s == null || v == null) continue;
            days++;
            for (MarketDataStore.BhavRow r : store.bhavcopy(underlying, d)) {
                if (r.volume() <= 0 || r.close() < 2 || !r.expiry().isAfter(d)) continue;
                OptionType t = OptionType.valueOf(r.type());
                double otm = t == OptionType.CE ? r.strike() / s - 1 : 1 - r.strike() / s;
                String bucket = Math.abs(otm) <= 0.01 ? "ATM (within 1%)" : otm > 0.01 && otm <= 0.03 ? "1-3% OTM"
                        : otm > 0.03 && otm <= 0.05 ? "3-5% OTM" : null;
                if (bucket == null) continue;
                Contract c = new Contract(underlying, r.expiry(), (int) Math.round(r.strike()), t);
                double years = SyntheticOptionModel.yearsToExpiry(d.atTime(15, 29), c, cal);
                double fair = model.fair(c, s, v, years);
                double errPct = (fair - r.close()) / r.close() * 100;
                double[] acc = buckets.get(bucket);
                acc[0]++;
                acc[1] += Math.abs(errPct);
                acc[2] += errPct;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", underlying);
        out.put("days", days);
        Map<String, Object> rows = new LinkedHashMap<>();
        buckets.forEach((k, acc) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contracts", (long) acc[0]);
            m.put("meanAbsErrorPct", acc[0] > 0 ? Math.round(acc[1] / acc[0] * 10) / 10.0 : null);
            m.put("biasPct", acc[0] > 0 ? Math.round(acc[2] / acc[0] * 10) / 10.0 : null);
            rows.put(k, m);
        });
        out.put("buckets", rows);
        out.put("note", days == 0
                ? "No overlapping bhavcopy, index and VIX days in this range: load them on the Data tab first."
                : "Positive bias = model prices options higher than the market closed them.");
        return out;
    }
}
