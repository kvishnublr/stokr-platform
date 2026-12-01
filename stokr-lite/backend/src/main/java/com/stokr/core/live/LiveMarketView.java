package com.stokr.core.live;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Quote;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The live market for one engine step, built from data fetched at the start of the minute.
 * Option quotes missing from the prefetched chain are fetched on demand; if that also fails,
 * a synthetic quote keeps exits working (entries refuse synthetic quotes).
 */
final class LiveMarketView implements MarketView {

    private final LocalDateTime now;
    private final Map<String, List<Bar>> todayBars;
    private final Function<String, List<Bar>> dailyHistory;
    private final double vix;
    private final double vixPrevClose;
    private final Map<String, Quote> quotes;
    private final Function<String, Quote> fetchOne;
    private final ExpiryCalendar expiries;
    private final SyntheticOptionModel model;
    private final Function<String, Integer> lotSizes;
    int syntheticQuotes;

    LiveMarketView(LocalDateTime now, Map<String, List<Bar>> todayBars, Function<String, List<Bar>> dailyHistory,
                   double vix, double vixPrevClose, Map<String, Quote> quotes, Function<String, Quote> fetchOne,
                   ExpiryCalendar expiries, SyntheticOptionModel model, Function<String, Integer> lotSizes) {
        this.now = now;
        this.todayBars = todayBars;
        this.dailyHistory = dailyHistory;
        this.vix = vix;
        this.vixPrevClose = vixPrevClose;
        this.quotes = quotes;
        this.fetchOne = fetchOne;
        this.expiries = expiries;
        this.model = model;
        this.lotSizes = lotSizes;
    }

    @Override public LocalDateTime now() { return now; }

    @Override
    public List<Bar> intradayBars(String instrument) {
        return todayBars.getOrDefault(instrument, List.of());
    }

    @Override
    public List<Bar> dailyBars(String instrument, int count) {
        List<Bar> d = dailyHistory.apply(instrument);
        return d.subList(Math.max(0, d.size() - count), d.size());
    }

    @Override
    public double price(String instrument) {
        List<Bar> b = intradayBars(instrument);
        if (!b.isEmpty()) return b.get(b.size() - 1).close();
        Quote q = quotes.get("EQ|" + instrument);
        return q != null && q.ltp() > 0 ? q.ltp() : Double.NaN;
    }

    @Override public double vix() { return vix; }

    @Override public double vixPrevClose() { return vixPrevClose; }

    @Override
    public Quote quote(Contract c) {
        Quote q = quotes.get(c.key());
        if (q == null) {
            q = fetchOne.apply(c.key());
            if (q != null) quotes.put(c.key(), q);
        }
        if (q != null && q.mid() > 0) return q;
        double spot = price(c.underlying());
        double v = Double.isNaN(vix) ? vixPrevClose : vix;
        if (Double.isNaN(spot) || Double.isNaN(v)) return null;
        syntheticQuotes++;
        return model.quote(c, spot, v, now, expiries);
    }

    @Override
    public Quote equityQuote(String symbol) {
        String key = "EQ|" + symbol;
        Quote q = quotes.get(key);
        if (q == null) {
            q = fetchOne.apply(key);
            if (q != null) quotes.put(key, q);
        }
        return q;
    }

    @Override public ExpiryCalendar expiries() { return expiries; }

    @Override
    public int lotSize(String underlying) {
        Integer l = lotSizes.apply(underlying);
        return l != null && l > 0 ? l : Instruments.defaultLotSize(underlying);
    }
}
