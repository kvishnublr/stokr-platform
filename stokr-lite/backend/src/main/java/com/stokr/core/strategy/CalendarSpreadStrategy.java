package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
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
 * Low-VIX defined-risk ATM calendar spread: sells the front weekly/monthly ATM option and buys the next monthly ATM
 * option at the same strike when India VIX is quiet ({@code <= maxVix}). Max loss is capped at the net debit paid,
 * profits from faster front-leg theta decay or a VIX pickup, and exits before front expiry gamma.
 */
public final class CalendarSpreadStrategy implements Strategy {

    public static final String ID = "CALENDAR_SPREAD";

    private final List<String> underlyings;
    private final OptionType optionType;
    private final LocalTime entryStart;
    private final LocalTime entryEnd;
    private final int minFrontDte;
    private final int maxFrontDte;
    private final int exitFrontDte;
    private final double minVix;
    private final double maxVix;
    private final double targetReturnFraction;
    private final double stopLossFraction;
    private final double spotMoveStopPct;
    private final int maxLots;
    private final Map<String, Object> params;

    public CalendarSpreadStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.underlyings = r.list("underlyings", List.of("NIFTY"));
        this.optionType = "PE".equalsIgnoreCase(r.str("optionType", "CE")) ? OptionType.PE : OptionType.CE;
        this.entryStart = r.time("entryStart", LocalTime.of(9, 45));
        this.entryEnd = r.time("entryEnd", LocalTime.of(15, 0));
        this.minFrontDte = r.integer("minFrontDte", 4);
        this.maxFrontDte = r.integer("maxFrontDte", 10);
        this.exitFrontDte = r.integer("exitFrontDte", 1);
        this.minVix = r.num("minVix", 8.0);
        this.maxVix = r.num("maxVix", 14.0);
        this.targetReturnFraction = r.num("targetReturnFraction", 0.25);
        this.stopLossFraction = r.num("stopLossFraction", 0.35);
        this.spotMoveStopPct = r.num("spotMoveStopPct", 0.03);
        this.maxLots = r.integer("maxLots", 2);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("optionType", optionType.name());
        p.put("entryStart", entryStart.toString());
        p.put("entryEnd", entryEnd.toString());
        p.put("minFrontDte", minFrontDte);
        p.put("maxFrontDte", maxFrontDte);
        p.put("exitFrontDte", exitFrontDte);
        p.put("minVix", minVix);
        p.put("maxVix", maxVix);
        p.put("targetReturnFraction", targetReturnFraction);
        p.put("stopLossFraction", stopLossFraction);
        p.put("spotMoveStopPct", spotMoveStopPct);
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
                LocalDate frontExp = open.legs.stream().filter(l -> l.side() == Side.SELL)
                        .map(l -> l.contract().expiry()).findFirst().orElse(open.legs.get(0).contract().expiry());
                int dteLeft = m.expiries().tradingDaysTo(today, frontExp);
                if (dteLeft <= exitFrontDte && !now.isBefore(LocalTime.of(15, 0))) {
                    ctx.close(open, "FRONT_DTE_EXIT");
                }
                continue;
            }
            if (now.isBefore(entryStart) || now.isAfter(entryEnd) || ctx.entriesToday(ID, u) > 0) continue;
            double vix = m.vix();
            if (Double.isNaN(vix) || vix < minVix || vix > maxVix) continue;

            LocalDate front = pickFrontExpiry(m, u, today);
            if (front == null) continue;
            LocalDate back = m.expiries().monthly(u, front.plusDays(1));
            int frontDte = m.expiries().tradingDaysTo(today, front);
            int backDte = m.expiries().tradingDaysTo(today, back);
            if (backDte - frontDte < 10) back = m.expiries().monthly(u, back.plusDays(1));

            double spot = m.price(u);
            if (Double.isNaN(spot) || spot <= 0) continue;
            int atm = Instruments.atmStrike(u, spot);

            Contract shortFront = new Contract(u, front, atm, optionType);
            Contract longBack = new Contract(u, back, atm, optionType);
            Quote qShort = m.quote(shortFront), qLong = m.quote(longBack);
            if (qShort == null || qLong == null) continue;

            double debit = qLong.buyPrice() - qShort.sellPrice();
            if (debit <= 1.0) continue;

            int lot = m.lotSize(u);
            double riskPerLot = debit * stopLossFraction * lot;
            int lots = ctx.risk().sizeFor(riskPerLot, maxLots);
            if (lots < 1) continue;
            int qty = lots * lot;

            ExitRules rules = new ExitRules();
            rules.maxLoss = debit * stopLossFraction * qty;
            rules.target = debit * targetReturnFraction * qty;
            rules.priceStopAbove = atm * (1 + spotMoveStopPct);
            rules.priceStopBelow = atm * (1 - spotMoveStopPct);

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("strike", atm);
            meta.put("frontExpiry", front.toString());
            meta.put("backExpiry", back.toString());
            meta.put("debit", round(debit));
            meta.put("lots", lots);
            meta.put("vix", round(vix));

            List<Leg> legs = List.of(Leg.option(longBack, Side.BUY, qty), Leg.option(shortFront, Side.SELL, qty));
            String desc = "ATM Calendar " + atm + " " + optionType + " (" + front + " / " + back + ")";
            ctx.open(new TradePlan(ID, u, legs, rules, rules.maxLoss, desc, meta));
        }
    }

    private LocalDate pickFrontExpiry(MarketView m, String u, LocalDate today) {
        LocalDate e = m.expiries().nearest(u, today);
        for (int i = 0; i < 4; i++) {
            int dte = m.expiries().tradingDaysTo(today, e);
            if (dte >= minFrontDte && dte <= maxFrontDte) return e;
            if (dte > maxFrontDte) return null;
            e = m.expiries().nextExpiry(u, e);
        }
        return null;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
