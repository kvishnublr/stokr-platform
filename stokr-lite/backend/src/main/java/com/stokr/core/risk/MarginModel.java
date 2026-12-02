package com.stokr.core.risk;

import com.stokr.core.engine.OpenTrade;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * Conservative estimate of the broker margin an option position blocks, so trades are never sized
 * beyond what the account could hold. Not the exchange's SPAN calculation: the structure's worst loss
 * at expiry over a +/-25% move (naked shorts: 12% of notional), plus exposure margin of 2% of notional
 * on every short option, plus another 2% on short options expiring that day (SEBI's expiry-day extra
 * margin), plus premium paid for long options. Usable collateral is the capital less a 10% pledge haircut.
 */
public final class MarginModel {

    public static final double EXPOSURE_PCT = 0.02;
    public static final double EXPIRY_DAY_EXTRA_PCT = 0.02;
    public static final double NAKED_SHORT_PCT = 0.12;
    public static final double PLEDGE_HAIRCUT = 0.10;

    private MarginModel() {}

    public static double usableCollateral(RiskConfig cfg) {
        return cfg.capital() * (1 - PLEDGE_HAIRCUT);
    }

    /** Margin for these legs at the given prices; {@code spotOf} gives the underlying's level. */
    public static double margin(List<Leg> legs, double[] prices, ToDoubleFunction<String> spotOf, LocalDate today) {
        if (legs.isEmpty()) return 0;
        double spot = spotOf.applyAsDouble(legs.get(0).contract().underlying());
        if (Double.isNaN(spot) || spot <= 0) spot = legs.stream().mapToDouble(l -> l.contract().strike()).max().orElse(0);
        double exposure = 0, premiumPaid = 0, shortQty = 0;
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            if (l.side() == Side.SELL) {
                double notional = spot * l.quantity();
                exposure += notional * EXPOSURE_PCT;
                if (l.contract().expiry().equals(today)) exposure += notional * EXPIRY_DAY_EXTRA_PCT;
                shortQty += l.quantity();
            } else {
                premiumPaid += prices[i] * l.quantity();
            }
        }
        double worst = 0;
        for (double s = spot * 0.75; s <= spot * 1.25; s += spot * 0.0025) worst = Math.min(worst, payoff(legs, s));
        boolean unbounded = payoff(legs, spot * 1.25) < payoff(legs, spot * 1.24) - 1e-9
                || payoff(legs, spot * 0.75) < payoff(legs, spot * 0.76) - 1e-9;
        double span = unbounded ? Math.max(-worst, NAKED_SHORT_PCT * spot * shortQty) : -worst;
        return span + exposure + premiumPaid;
    }

    /** Margin already blocked by open trades (at their entry prices). */
    public static double used(Collection<OpenTrade> open, ToDoubleFunction<String> spotOf, LocalDate today) {
        double m = 0;
        for (OpenTrade t : open) m += margin(t.legs, t.entryPrices, spotOf, today);
        return m;
    }

    /** Value at expiry of all legs at index level {@code s} (premium excluded). */
    private static double payoff(List<Leg> legs, double s) {
        double v = 0;
        for (Leg l : legs) {
            double k = l.contract().strike();
            double intrinsic = l.contract().type() == OptionType.CE ? Math.max(0, s - k) : Math.max(0, k - s);
            v += l.side().sign * intrinsic * l.quantity();
        }
        return v;
    }
}
