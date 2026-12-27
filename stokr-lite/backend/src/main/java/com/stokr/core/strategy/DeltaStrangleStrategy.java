package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.BlackScholes;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;
import com.stokr.core.risk.RiskManager;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Intraday short strangle kept near delta-neutral. Sells the call and the put closest to {@code targetDelta} (0.15) on the
 * nearest weekly expiry. Whenever either short side's delta reaches {@code rollAt} (the index has moved towards it), the
 * whole strangle is closed and a fresh {@code targetDelta} pair is sold around the new price, up to {@code maxRolls} times
 * a day. Every position has a rupee stop of {@code stopCreditMultiple} x its credit; everything is flat by
 * {@code exitTime}. Deltas come from each quote's own implied volatility.
 */
public final class DeltaStrangleStrategy implements Strategy {

    public static final String ID = "DELTA_STRANGLE";
    /** Fewest strikes between a short leg and its protective wing; 0 (naked) is not allowed. */
    static final int MIN_WING_STEPS = 2;

    private final List<String> underlyings;
    private final LocalTime entryTime;
    private final LocalTime lastEntry;
    private final LocalTime exitTime;
    private final double targetDelta;
    private final double rollAt;
    private final int maxRolls;
    private final int maxDaysToExpiry;
    private final int minDaysToExpiry;
    private final double stopCreditMultiple;
    private final double targetCreditFraction;
    private final double minCreditPoints;
    private final double minVix;
    private final double maxVix;
    private final double maxGapPct;
    private final int wingSteps;
    private final int maxLots;
    private final Map<String, Object> params;

    private LocalDate day;
    private int rollsToday;
    private boolean doneToday;

    public DeltaStrangleStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        entryTime = r.time("entryTime", LocalTime.of(9, 30));
        lastEntry = r.time("lastEntry", LocalTime.of(14, 30));
        exitTime = r.time("exitTime", LocalTime.of(15, 10));
        targetDelta = r.num("targetDelta", 0.15);
        rollAt = r.num("rollAt", 0.30);
        maxRolls = r.integer("maxRolls", 2);
        maxDaysToExpiry = r.integer("maxDaysToExpiry", 6);
        minDaysToExpiry = r.integer("minDaysToExpiry", 0);
        stopCreditMultiple = r.num("stopCreditMultiple", 1.5);
        targetCreditFraction = r.num("targetCreditFraction", 0);
        minCreditPoints = r.num("minCreditPoints", 5);
        minVix = r.num("minVix", 0);
        maxVix = r.num("maxVix", 0);
        maxGapPct = r.num("maxGapPct", 0);
        // protective wings are mandatory: a naked strangle's loss on a spike has no floor
        wingSteps = Math.max(MIN_WING_STEPS, r.integer("wingSteps", 8));
        maxLots = r.integer("maxLots", 1);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("entryTime", entryTime.toString());
        p.put("lastEntry", lastEntry.toString());
        p.put("exitTime", exitTime.toString());
        p.put("targetDelta", targetDelta);
        p.put("rollAt", rollAt);
        p.put("maxRolls", maxRolls);
        p.put("maxDaysToExpiry", maxDaysToExpiry);
        p.put("minDaysToExpiry", minDaysToExpiry);
        p.put("stopCreditMultiple", stopCreditMultiple);
        p.put("targetCreditFraction", targetCreditFraction);
        p.put("minCreditPoints", minCreditPoints);
        p.put("minVix", minVix);
        p.put("maxVix", maxVix);
        p.put("maxGapPct", maxGapPct);
        p.put("wingSteps", wingSteps);
        p.put("maxLots", maxLots);
        params = p;
    }

    @Override public String id() { return ID; }

    @Override public List<String> instruments() { return underlyings; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        LocalDate today = m.today();
        if (!today.equals(day)) {
            day = today;
            rollsToday = 0;
            doneToday = false;
        }
        LocalTime now = m.now().toLocalTime();
        if (now.isBefore(entryTime)) return;
        for (String u : underlyings) {
            OpenTrade open = ctx.openTrades(ID).stream().filter(t -> t.reference.equals(u)).findFirst().orElse(null);
            if (open != null) {
                double[] d = shortDeltas(m, open);
                if (d == null) continue;
                if (Math.max(Math.abs(d[0]), Math.abs(d[1])) < rollAt) continue;
                boolean canReopen = rollsToday < maxRolls && now.isBefore(lastEntry);
                ctx.close(open, canReopen ? "ROLL" : "DELTA_LIMIT");
                if (!canReopen) {
                    doneToday = true;
                    continue;
                }
                rollsToday++;
                enter(u, m, ctx, "re-centred after a short side reached " + round(Math.max(Math.abs(d[0]), Math.abs(d[1]))) + " delta");
                continue;
            }
            // flat: the first entry of the day only; after a stop, target or time exit it stays flat
            if (doneToday || ctx.entriesToday(ID, u) > 0 || !now.isBefore(lastEntry)) continue;
            if (!passesSafetyFilters(u, m, ctx)) {
                doneToday = true;
                continue;
            }
            enter(u, m, ctx, "opening strangle");
        }
    }

    private boolean passesSafetyFilters(String u, MarketView m, StrategyContext ctx) {
        double vix = m.vix();
        if (minVix > 0 && !Double.isNaN(vix) && vix < minVix) {
            ctx.note(ID, u + ": skipped, VIX " + round(vix) + " below minVix " + minVix);
            return false;
        }
        if (maxVix > 0 && !Double.isNaN(vix) && vix > maxVix) {
            ctx.note(ID, u + ": skipped, VIX " + round(vix) + " above maxVix " + maxVix);
            return false;
        }
        if (maxGapPct > 0) {
            List<Bar> daily = m.dailyBars(u, 2);
            List<Bar> intra = m.intradayBars(u);
            if (!daily.isEmpty() && !intra.isEmpty()) {
                double prevClose = daily.get(daily.size() - 1).close();
                double openToday = intra.get(0).open();
                if (prevClose > 0) {
                    double gapPct = Math.abs((openToday - prevClose) / prevClose * 100.0);
                    if (gapPct > maxGapPct) {
                        ctx.note(ID, u + ": skipped, opening gap " + round(gapPct) + "% exceeds maxGapPct " + maxGapPct + "%");
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void enter(String u, MarketView m, StrategyContext ctx, String why) {
        LocalDate today = m.today();
        LocalDate expiry = m.expiries().nearest(u, today);
        int dte = m.expiries().tradingDaysTo(today, expiry);
        if (dte > maxDaysToExpiry || dte < minDaysToExpiry) {
            doneToday = true;
            return;
        }
        double spot = m.price(u);
        if (Double.isNaN(spot)) return;
        Pick ce = pick(m, u, expiry, spot, OptionType.CE);
        Pick pe = pick(m, u, expiry, spot, OptionType.PE);
        if (ce == null || pe == null) {
            ctx.note(ID, u + ": no strike near " + targetDelta + " delta");
            return;
        }
        double credit = ce.quote.sellPrice() + pe.quote.sellPrice();
        int step = Instruments.strikeStep(u);
        Contract lc = null, lp = null;
        if (wingSteps > 0) {
            lc = new Contract(u, expiry, ce.strike + wingSteps * step, OptionType.CE);
            lp = new Contract(u, expiry, pe.strike - wingSteps * step, OptionType.PE);
            Quote qlc = m.quote(lc), qlp = m.quote(lp);
            if (qlc == null || qlp == null) {
                ctx.note(ID, u + ": wing quote missing for +" + wingSteps + " steps");
                return;
            }
            credit -= (qlc.buyPrice() + qlp.buyPrice());
        }
        if (credit < minCreditPoints) {
            ctx.note(ID, u + ": credit " + round(credit) + " below " + minCreditPoints);
            doneToday = true;
            return;
        }
        int lot = m.lotSize(u);
        double stopPerLot = credit * stopCreditMultiple * lot;
        double worstPerLot = Math.max(1, wingSteps * step - credit) * lot;   // stop jumped: the loss runs to the wing
        stopPerLot = Math.min(stopPerLot, worstPerLot);
        int lots = ctx.risk().sizeFor(stopPerLot, worstPerLot, maxLots);
        if (lots < 1) {
            double worstCap = RiskManager.WORST_CASE_CAP_PCT * ctx.risk().config().capital();
            String whyRisk = stopPerLot > ctx.risk().tradeBudget()
                    ? u + ": one lot risks " + Math.round(stopPerLot) + ", above the trade budget"
                    : u + ": worst-case wing loss " + Math.round(worstPerLot) + " exceeds 5% cap (" + Math.round(worstCap) + ")";
            ctx.note(ID, whyRisk);
            doneToday = true;
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.maxLoss = stopPerLot * lots;
        if (targetCreditFraction > 0) rules.target = credit * targetCreditFraction * qty;
        rules.timeExit = exitTime;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("lots", lots);
        meta.put("expiry", expiry.toString());
        meta.put("daysToExpiry", dte);
        meta.put("spot", round(spot));
        meta.put("callStrike", ce.strike);
        meta.put("putStrike", pe.strike);
        meta.put("callDelta", round(ce.delta));
        meta.put("putDelta", round(pe.delta));
        meta.put("credit", round(credit));
        meta.put("wingSteps", wingSteps);
        meta.put("roll", rollsToday);
        List<Leg> legs = wingSteps > 0
                ? List.of(Leg.option(new Contract(u, expiry, ce.strike, OptionType.CE), Side.SELL, qty),
                Leg.option(lc, Side.BUY, qty),
                Leg.option(new Contract(u, expiry, pe.strike, OptionType.PE), Side.SELL, qty),
                Leg.option(lp, Side.BUY, qty))
                : List.of(Leg.option(new Contract(u, expiry, ce.strike, OptionType.CE), Side.SELL, qty),
                Leg.option(new Contract(u, expiry, pe.strike, OptionType.PE), Side.SELL, qty));
        TradePlan plan = new TradePlan(ID, u, legs,
                rules, rules.maxLoss, (wingSteps > 0 ? "Winged strangle " : "Strangle ") + pe.strike + "PE/" + ce.strike + "CE at ~" + targetDelta + " delta, " + dte + " DTE: " + why, meta);
        if (ctx.open(plan).isEmpty()) doneToday = true;
    }

    private record Pick(int strike, Quote quote, double delta) {}

    /** The strike on this side whose delta is the first at or below the target, walking out from the money. */
    private Pick pick(MarketView m, String u, LocalDate expiry, double spot, OptionType type) {
        int step = Instruments.strikeStep(u);
        int atm = Instruments.atmStrike(u, spot);
        int maxSteps = (int) Math.ceil(spot * 0.15 / step);   // never further than 15% from the index
        for (int i = 0; i <= maxSteps; i++) {
            int k = type == OptionType.CE ? atm + i * step : atm - i * step;
            Contract c = new Contract(u, expiry, k, type);
            Quote q = m.quote(c);
            if (q == null) continue;
            double d = delta(m, c, q, spot);
            if (Double.isNaN(d)) continue;
            if (Math.abs(d) <= targetDelta) return q.sellPrice() > 0 ? new Pick(k, q, d) : null;
        }
        return null;
    }

    /** Current deltas of the short call and put of an open strangle; null when a quote is missing. */
    private double[] shortDeltas(MarketView m, OpenTrade t) {
        double spot = m.price(t.reference);
        if (Double.isNaN(spot)) return null;
        double dc = Double.NaN, dp = Double.NaN;
        for (Leg l : t.legs) {
            if (l.side() != Side.SELL) continue;
            Quote q = m.quote(l.contract());
            if (q == null) return null;
            double d = delta(m, l.contract(), q, spot);
            if (l.contract().type() == OptionType.CE) dc = d; else dp = d;
        }
        return Double.isNaN(dc) || Double.isNaN(dp) ? null : new double[]{dc, dp};
    }

    private static double delta(MarketView m, Contract c, Quote q, double spot) {
        double years = SyntheticOptionModel.yearsToExpiry(m.now(), c, m.expiries());
        if (years <= 0) return Double.NaN;
        double mid = q.mid();
        double vol = mid > 0 ? BlackScholes.impliedVol(mid, spot, c.strike(), years, SyntheticOptionModel.RATE, c.type()) : Double.NaN;
        if (Double.isNaN(vol)) vol = Double.isNaN(m.vix()) ? 0.13 : m.vix() / 100;
        return BlackScholes.delta(spot, c.strike(), years, SyntheticOptionModel.RATE, vol, c.type());
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
