package com.stokr.mispricing;

import com.stokr.core.data.MarketDataStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** The NIFTY expiry settlement price: NSE's official figure from the bhavcopy, or the minute-close average until it is in. */
final class SettlementPrice {

    private SettlementPrice() {
    }

    /** Average of the NIFTY minute closes 15:00-15:29 on {@code day} (null with too few minutes). */
    static Double proxy(MarketDataStore bars, LocalDate day) {
        return ExpiryStudy.settlementAverage(bars.minuteBars("NIFTY_50", day.atTime(14, 59), day.atTime(15, 31)));
    }

    /** Average of an index's stored minute closes 15:00-15:29 (e.g. SENSEX, saved after the close by its watcher). */
    static Double proxy(MarketDataStore bars, String symbol, LocalDate day) {
        return ExpiryStudy.settlementAverage(bars.minuteBars(symbol, day.atTime(14, 59), day.atTime(15, 31)));
    }

    /** The index's official close for the day (its expiry settlement), from the stored daily bar; only within 1% of the proxy. */
    static Double officialClose(MarketDataStore bars, String symbol, LocalDate day, Double proxy) {
        try {
            for (com.stokr.core.model.Bar b : bars.dailyBars(symbol, day, day)) {
                if (!b.time().toLocalDate().equals(day) || b.close() <= 0) continue;
                if (proxy == null || Math.abs(b.close() - proxy) <= proxy * 0.01) return b.close();
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /**
     * Official final settlement of NIFTY options expiring on {@code day}, from NSE's bhavcopy. For expiring options the
     * settlement column carries either the index settlement itself or the option's intrinsic value, so both readings
     * are tried (settle, strike + settle for calls); only values within 1% of the minute-bar proxy count, median taken.
     */
    static Double official(MarketDataStore bars, LocalDate day, Double proxy) {
        try {
            List<Double> v = new ArrayList<>();
            for (MarketDataStore.BhavRow r : bars.bhavcopy("NIFTY", day)) {
                if (!day.equals(r.expiry()) || r.settle() <= 0) continue;
                for (double c : new double[]{r.settle(), "CE".equals(r.type()) ? r.strike() + r.settle() : r.strike() - r.settle()})
                    if (proxy == null ? c > 1000 : Math.abs(c - proxy) <= proxy * 0.01) v.add(c);
            }
            if (v.size() < 3) return null;
            v.sort(Double::compare);
            return v.get(v.size() / 2);
        } catch (Exception e) {
            return null;
        }
    }
}
