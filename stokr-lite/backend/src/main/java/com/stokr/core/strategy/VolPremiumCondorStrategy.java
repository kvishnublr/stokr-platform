package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Volatility-premium iron condor (positional, defined risk). Options usually price in bigger moves
 * than the index then makes; this sells that gap only when it is clearly there: India VIX is in a
 * normal band and well above the index's recent realized volatility, and today was not a big move.
 *
 * <p>About a week or two before an expiry, sells a call and a put roughly one expected move away
 * (from VIX and days left) with wings for a hard loss cap. Checked once a day at the close: takes
 * profit at half the credit, stops when 1.5x the credit is lost or on a close beyond a short strike, and is
 * always out the day before expiry. A hard stop also runs intraday in live trading.
 */
public final class VolPremiumCondorStrategy implements Strategy {

    public static final String ID = "VOL_PREMIUM_CONDOR";

    private final List<String> underlyings;
    private final int minDte, maxDte, exitDte, rvDays, wingSteps, maxLots;
    private final double vixMin, vixMax, ivRvMin, maxDayMovePct, emMultiple, minCreditToWidth;
    private final double targetCreditFraction, stopCreditMultiple, hardLossFraction, maxGapLossPct;
    private final Map<String, Object> params;

    public VolPremiumCondorStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        minDte = r.integer("minDte", 5);
        maxDte = r.integer("maxDte", 12);
        exitDte = r.integer("exitDte", 1);
        rvDays = r.integer("rvDays", 20);
        vixMin = r.num("vixMin", 11);
        vixMax = r.num("vixMax", 24);
        ivRvMin = r.num("ivRvMin", 1.15);
        maxDayMovePct = r.num("maxDayMovePct", 1.2);
        emMultiple = r.num("emMultiple", 1.0);
        wingSteps = r.integer("wingSteps", 4);
        minCreditToWidth = r.num("minCreditToWidth", 0.12);
        targetCreditFraction = r.num("targetCreditFraction", 0.5);
        stopCreditMultiple = r.num("stopCreditMultiple", 1.5);
        hardLossFraction = r.num("hardLossFraction", 0.8);
        maxGapLossPct = r.num("maxGapLossPct", 3.0);
        maxLots = r.integer("maxLots", 4);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("minDte", minDte);
        p.put("maxDte", maxDte);
        p.put("exitDte", exitDte);
        p.put("rvDays", rvDays);
        p.put("vixMin", vixMin);
        p.put("vixMax", vixMax);
        p.put("ivRvMin", ivRvMin);
        p.put("maxDayMovePct", maxDayMovePct);
        p.put("emMultiple", emMultiple);
        p.put("wingSteps", wingSteps);
        p.put("minCreditToWidth", minCreditToWidth);
        p.put("targetCreditFraction", targetCreditFraction);
        p.put("stopCreditMultiple", stopCreditMultiple);
        p.put("hardLossFraction", hardLossFraction);
        p.put("maxGapLossPct", maxGapLossPct);
        p.put("maxLots", maxLots);
        params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.DAILY; }

    @Override public List<String> instruments() { return underlyings; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        for (OpenTrade t : ctx.openTrades(ID)) {
            LocalDate expiry = t.legs.get(0).contract().expiry();
            if (m.expiries().tradingDaysTo(m.today(), expiry) <= exitDte) ctx.close(t, "BEFORE_EXPIRY");
        }
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().noneMatch(t -> t.reference.equals(u))) tryEnter(u, m, ctx);
        }
    }

    private void tryEnter(String u, MarketView m, StrategyContext ctx) {
        List<Bar> bars = withToday(m, u, rvDays + 5);
        if (bars.size() < rvDays + 2 || m.intradayBars(u).isEmpty()) return;
        double spot = bars.get(bars.size() - 1).close();
        double prev = bars.get(bars.size() - 2).close();
        double vix = m.vix() * Instruments.ivMultiplier(u);
        if (Double.isNaN(vix) || vix < vixMin || vix > vixMax) return;
        if (Math.abs(spot / prev - 1) * 100 > maxDayMovePct) return;
        double rv = realizedVolPct(bars, rvDays);
        if (!(rv > 0) || vix / rv < ivRvMin) return;

        ExpiryCalendar cal = m.expiries();
        LocalDate today = m.today();
        LocalDate expiry = cal.nearest(u, today.plusDays(1));
        while (cal.tradingDaysTo(today, expiry) < minDte) expiry = cal.nearest(u, expiry.plusDays(1));
        if (cal.tradingDaysTo(today, expiry) > maxDte) return;

        long calDays = expiry.toEpochDay() - today.toEpochDay();
        double em = spot * vix / 100 * Math.sqrt(calDays / 365.0) * emMultiple;
        int step = Instruments.strikeStep(u);
        int shortCall = (int) (Math.ceil((spot + em) / step) * step);
        int shortPut = (int) (Math.floor((spot - em) / step) * step);
        int width = wingSteps * step;
        Contract sc = new Contract(u, expiry, shortCall, OptionType.CE), lc = new Contract(u, expiry, shortCall + width, OptionType.CE);
        Contract sp = new Contract(u, expiry, shortPut, OptionType.PE), lp = new Contract(u, expiry, shortPut - width, OptionType.PE);
        Quote qsc = m.quote(sc), qlc = m.quote(lc), qsp = m.quote(sp), qlp = m.quote(lp);
        if (qsc == null || qlc == null || qsp == null || qlp == null) return;
        double credit = qsc.sellPrice() + qsp.sellPrice() - qlc.buyPrice() - qlp.buyPrice();
        if (credit < minCreditToWidth * width) return;

        int lot = m.lotSize(u);
        int lots = ctx.risk().sizeFor(stopCreditMultiple * credit * lot, maxLots);
        int gapCap = (int) Math.floor(ctx.risk().config().capital() * maxGapLossPct / 100 / ((width - credit) * lot));
        lots = Math.min(lots, gapCap);
        if (lots < 1) {
            ctx.note(ID, String.format("%s skipped: credit %.1f, one lot's stop (%.0f) or gap risk (%.0f) is over budget",
                    u, credit, stopCreditMultiple * credit * lot, (width - credit) * lot));
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.exitsOnDailyClose = true;
        rules.target = targetCreditFraction * credit * qty;
        rules.maxLoss = stopCreditMultiple * credit * qty;
        rules.priceStopAbove = (double) shortCall;
        rules.priceStopBelow = (double) shortPut;
        rules.hardMaxLoss = hardLossFraction * (width - credit) * qty;

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("credit", Math.round(credit * 100) / 100.0);
        meta.put("vix", Math.round(vix * 10) / 10.0);
        meta.put("realizedVol", Math.round(rv * 10) / 10.0);
        meta.put("expectedMove", Math.round(em));
        meta.put("lots", lots);
        meta.put("expiry", expiry.toString());
        ctx.open(new TradePlan(ID, u, CostModel.Product.OPTIONS,
                List.of(Leg.option(sc, Side.SELL, qty), Leg.option(lc, Side.BUY, qty),
                        Leg.option(sp, Side.SELL, qty), Leg.option(lp, Side.BUY, qty)),
                rules, rules.maxLoss,
                String.format("VIX %.1f vs realized %.1f: sell %d/%d condor to %s for %.1f", vix, rv, shortPut, shortCall, expiry, credit),
                meta));
    }

    /** Annualized close-to-close volatility (%) of the last {@code n} daily returns. */
    static double realizedVolPct(List<Bar> bars, int n) {
        List<Double> r = new ArrayList<>();
        for (int i = Math.max(1, bars.size() - n); i < bars.size(); i++) r.add(Math.log(bars.get(i).close() / bars.get(i - 1).close()));
        if (r.size() < 2) return Double.NaN;
        double mean = r.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = r.stream().mapToDouble(x -> (x - mean) * (x - mean)).sum() / (r.size() - 1);
        return Math.sqrt(var * 252) * 100;
    }

    /** Completed daily bars plus today's bar (the daily step sees today's bar via intradayBars). */
    static List<Bar> withToday(MarketView m, String instrument, int count) {
        List<Bar> out = new ArrayList<>(m.dailyBars(instrument, count));
        List<Bar> today = m.intradayBars(instrument);
        if (!today.isEmpty()) out.add(today.get(today.size() - 1));
        return out;
    }
}
