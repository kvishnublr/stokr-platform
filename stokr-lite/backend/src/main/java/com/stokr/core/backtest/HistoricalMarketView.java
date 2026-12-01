package com.stokr.core.backtest;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Quote;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A replayed market for one trading day. {@link #advanceTo} moves the clock; strategies only
 * ever see bars up to the current index. Option quotes come from recorded snapshots when present,
 * otherwise from {@link SyntheticOptionModel} using the index and India VIX at that minute.
 */
final class HistoricalMarketView implements MarketView {

    private final LocalDate day;
    private final Map<String, List<Bar>> todayBars;      // instrument -> today's bars (minute or one daily bar)
    private final Map<String, List<Bar>> dailyHistory;   // instrument -> completed daily bars before today
    private final List<Bar> vixToday;
    private final double vixPrevClose;
    private final Map<LocalDateTime, Map<String, Quote>> recorded;
    private final ExpiryCalendar expiries;
    private final SyntheticOptionModel model;
    private final Map<String, Integer> lotSizes;
    private final boolean dailyMode;
    private final double equityHalfSpreadPct;

    private LocalDateTime now;
    int syntheticQuotes;
    int recordedQuotesUsed;

    HistoricalMarketView(LocalDate day, Map<String, List<Bar>> todayBars, Map<String, List<Bar>> dailyHistory,
                         List<Bar> vixToday, double vixPrevClose, Map<LocalDateTime, Map<String, Quote>> recorded,
                         ExpiryCalendar expiries, SyntheticOptionModel model, Map<String, Integer> lotSizes,
                         boolean dailyMode, double equityHalfSpreadPct) {
        this.day = day;
        this.todayBars = todayBars;
        this.dailyHistory = dailyHistory;
        this.vixToday = vixToday;
        this.vixPrevClose = vixPrevClose;
        this.recorded = recorded == null ? Map.of() : recorded;
        this.expiries = expiries;
        this.model = model;
        this.lotSizes = lotSizes;
        this.dailyMode = dailyMode;
        this.equityHalfSpreadPct = equityHalfSpreadPct;
    }

    /**
     * Moves the clock to {@code time}: the moment a bar has just closed (a 1-minute bar starting
     * 09:15 is visible from 09:16). In daily mode this is the decision time near the close.
     */
    void advanceTo(LocalDateTime time) {
        this.now = time;
    }

    @Override public LocalDateTime now() { return now; }

    @Override public LocalDate today() { return day; }

    @Override
    public List<Bar> intradayBars(String instrument) {
        List<Bar> bars = todayBars.getOrDefault(instrument, List.of());
        if (dailyMode) return bars;
        int n = countUpTo(bars);
        return n == 0 ? List.of() : Collections.unmodifiableList(bars.subList(0, n));
    }

    @Override
    public List<Bar> dailyBars(String instrument, int count) {
        List<Bar> d = dailyHistory.getOrDefault(instrument, List.of());
        return d.subList(Math.max(0, d.size() - count), d.size());
    }

    @Override
    public double price(String instrument) {
        List<Bar> b = intradayBars(instrument);
        return b.isEmpty() ? Double.NaN : b.get(b.size() - 1).close();
    }

    @Override
    public double vix() {
        if (vixToday.isEmpty()) return vixPrevClose;
        int n = countUpTo(vixToday);
        return n == 0 ? vixPrevClose : vixToday.get(n - 1).close();
    }

    @Override public double vixPrevClose() { return vixPrevClose; }

    @Override
    public Quote quote(Contract c) {
        Map<String, Quote> snap = recorded.get(now);
        if (snap != null) {
            Quote q = snap.get(c.key());
            if (q != null) {
                recordedQuotesUsed++;
                return q;
            }
        }
        double spot = price(c.underlying());
        double v = vix();
        if (Double.isNaN(spot) || Double.isNaN(v)) return null;
        syntheticQuotes++;
        return model.quote(c, spot, v, now, expiries);
    }

    @Override
    public Quote equityQuote(String symbol) {
        double p = price(symbol);
        if (Double.isNaN(p)) return null;
        // Index futures trade with a far tighter spread than single stocks (~1-3 points on NIFTY).
        double half = Instruments.isIndex(symbol) ? p * 0.0001 : p * equityHalfSpreadPct;
        return Quote.synthetic(p, half, now);
    }

    @Override public ExpiryCalendar expiries() { return expiries; }

    @Override
    public int lotSize(String underlying) {
        return lotSizes.getOrDefault(underlying, Instruments.defaultLotSize(underlying));
    }

    /** Number of 1-minute bars that have closed by now (bar start strictly before now). */
    private int countUpTo(List<Bar> bars) {
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).time().isBefore(now)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
