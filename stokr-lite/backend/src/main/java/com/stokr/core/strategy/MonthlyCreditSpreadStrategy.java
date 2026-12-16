package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.BlackScholes;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 25-45 calendar-day defined-risk monthly option income strategy (wide Iron Condor or Bull Put spread).
 * Sells ~12-delta strikes with protective wings only when India VIX is above {@code minVix}, takes profit at
 * {@code targetCreditFraction} (50% default), and exits cleanly {@code exitDte} trading days before expiry to
 * avoid final-week gamma spikes.
 */
public final class MonthlyCreditSpreadStrategy implements Strategy {

    public static final String ID = "MONTHLY_CREDIT_SPREAD";

    private final List<String> underlyings;
    private final String mode; // CONDOR or BULL_PUT
    private final LocalTime entryStart;
    private final LocalTime entryEnd;
    private final int minDte;
    private final int maxDte;
    private final int exitDte;
    private final double minVix;
    private final double maxVix;
    private final double targetDelta;
    private final int wingSteps;
    private final double minCreditToWidth;
    private final double targetCreditFraction;
    private final double stopCreditMultiple;
    private final int maxLots;
    private final Map<String, Object> params;

    public MonthlyCreditSpreadStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.underlyings = r.list("underlyings", List.of("NIFTY"));
        this.mode = r.str("mode", "CONDOR").toUpperCase();
        this.entryStart = r.time("entryStart", LocalTime.of(9, 45));
        this.entryEnd = r.time("entryEnd", LocalTime.of(15, 0));
        this.minDte = r.integer("minDte", 14);
        this.maxDte = r.integer("maxDte", 35);
        this.exitDte = r.integer("exitDte", 5);
        this.minVix = r.num("minVix", 12.5);
        this.maxVix = r.num("maxVix", 26.0);
        this.targetDelta = r.num("targetDelta", 0.12);
        this.wingSteps = r.integer("wingSteps", 6);
        this.minCreditToWidth = r.num("minCreditToWidth", 0.10);
        this.targetCreditFraction = r.num("targetCreditFraction", 0.50);
        this.stopCreditMultiple = r.num("stopCreditMultiple", 1.5);
        this.maxLots = r.integer("maxLots", 2);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("mode", mode);
        p.put("entryStart", entryStart.toString());
        p.put("entryEnd", entryEnd.toString());
        p.put("minDte", minDte);
        p.put("maxDte", maxDte);
        p.put("exitDte", exitDte);
        p.put("minVix", minVix);
        p.put("maxVix", maxVix);
        p.put("targetDelta", targetDelta);
        p.put("wingSteps", wingSteps);
        p.put("minCreditToWidth", minCreditToWidth);
        p.put("targetCreditFraction", targetCreditFraction);
        p.put("stopCreditMultiple", stopCreditMultiple);
        p.put("maxLots", maxLots);
        this.params = p;
    }

    @Override public String id() { return ID; }

    @Override public List<String> instruments() { return underlyings; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        LocalDate today = m.today();
        LocalTime now = m.now().toLocalTime();
        for (String u : underlyings) {
            OpenTrade open = ctx.openTrades(ID).stream().filter(t -> t.reference.equals(u)).findFirst().orElse(null);
            if (open != null) {
                LocalDate exp = open.legs.get(0).contract().expiry();
                int dteLeft = m.expiries().tradingDaysTo(today, exp);
                if (dteLeft <= exitDte && !now.isBefore(LocalTime.of(15, 0))) {
                    ctx.close(open, "DTE_EXIT");
                }
                continue;
            }
            if (now.isBefore(entryStart) || now.isAfter(entryEnd) || ctx.entriesToday(ID, u) > 0) continue;
            double vix = m.vix();
            if (Double.isNaN(vix) || vix < minVix || vix > maxVix) continue;

            LocalDate expiry = pickMonthlyExpiry(m, u, today);
            if (expiry == null) continue;
            int dte = m.expiries().tradingDaysTo(today, expiry);
            double spot = m.price(u);
            if (Double.isNaN(spot) || spot <= 0) continue;

            int step = Instruments.strikeStep(u);
            double years = Math.max(1, dte) / 252.0;
            double vol = Math.max(0.08, vix / 100.0);
            int width = wingSteps * step;

            int shortPut = strikeForDelta(spot, years, vol, OptionType.PE, -targetDelta, step);
            int longPut = shortPut - width;
            Contract sp = new Contract(u, expiry, shortPut, OptionType.PE);
            Contract lp = new Contract(u, expiry, longPut, OptionType.PE);
            Quote qsp = m.quote(sp), qlp = m.quote(lp);
            if (qsp == null || qlp == null) continue;

            List<Leg> legs;
            double credit;
            String desc;
            if ("BULL_PUT".equals(mode)) {
                credit = qsp.sellPrice() - qlp.buyPrice();
                if (credit < minCreditToWidth * width) continue;
                legs = List.of(Leg.option(sp, Side.SELL, 1), Leg.option(lp, Side.BUY, 1));
                desc = "Monthly Bull Put " + longPut + "/" + shortPut + " " + expiry + " (" + dte + " DTE)";
            } else {
                int shortCall = strikeForDelta(spot, years, vol, OptionType.CE, targetDelta, step);
                int longCall = shortCall + width;
                if (shortCall <= shortPut + 2 * step) continue;
                Contract sc = new Contract(u, expiry, shortCall, OptionType.CE);
                Contract lc = new Contract(u, expiry, longCall, OptionType.CE);
                Quote qsc = m.quote(sc), qlc = m.quote(lc);
                if (qsc == null || qlc == null) continue;
                credit = qsp.sellPrice() + qsc.sellPrice() - qlp.buyPrice() - qlc.buyPrice();
                if (credit < minCreditToWidth * width) continue;
                legs = List.of(Leg.option(sc, Side.SELL, 1), Leg.option(lc, Side.BUY, 1),
                        Leg.option(sp, Side.SELL, 1), Leg.option(lp, Side.BUY, 1));
                desc = "Monthly Condor " + shortPut + "/" + shortCall + " " + expiry + " (" + dte + " DTE)";
            }

            int lot = m.lotSize(u);
            double maxLossPerLot = Math.min(credit * stopCreditMultiple, Math.max(1, width - credit)) * lot;
            int lots = ctx.risk().sizeFor(maxLossPerLot, maxLots);
            if (lots < 1) continue;
            int qty = lots * lot;
            List<Leg> sized = legs.stream().map(l -> Leg.option(l.contract(), l.side(), qty)).toList();

            ExitRules rules = new ExitRules();
            rules.maxLoss = maxLossPerLot * lots;
            rules.target = credit * targetCreditFraction * qty;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("mode", mode);
            meta.put("expiry", expiry.toString());
            meta.put("dte", dte);
            meta.put("credit", round(credit));
            meta.put("lots", lots);
            meta.put("vix", round(vix));
            ctx.open(new TradePlan(ID, u, sized, rules, rules.maxLoss, desc, meta));
        }
    }

    private LocalDate pickMonthlyExpiry(MarketView m, String u, LocalDate today) {
        LocalDate e1 = m.expiries().monthly(u, today);
        int d1 = m.expiries().tradingDaysTo(today, e1);
        if (d1 >= minDte && d1 <= maxDte) return e1;
        if (d1 < minDte) {
            LocalDate e2 = m.expiries().monthly(u, e1.plusDays(1));
            int d2 = m.expiries().tradingDaysTo(today, e2);
            if (d2 >= minDte && d2 <= maxDte) return e2;
        }
        return null;
    }

    /** Picks the closest option strike whose Black-Scholes delta is nearest {@code targetDelta}. */
    static int strikeForDelta(double spot, double years, double vol, OptionType type, double targetDelta, int step) {
        int atm = (int) (Math.round(spot / step) * step);
        int bestStrike = atm;
        double bestDiff = Double.POSITIVE_INFINITY;
        int dir = type == OptionType.CE ? 1 : -1;
        for (int i = 1; i <= 40; i++) {
            int k = atm + dir * i * step;
            if (k <= 0) break;
            double d = BlackScholes.delta(spot, k, years, 0.065, vol, type);
            double diff = Math.abs(d - targetDelta);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestStrike = k;
            }
        }
        return bestStrike;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
