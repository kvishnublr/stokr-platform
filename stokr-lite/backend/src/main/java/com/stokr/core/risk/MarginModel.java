package com.stokr.core.risk;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * Conservative estimate of the broker margin a position blocks, so trades are never sized beyond
 * what the account could actually hold. Not the exchange's SPAN calculation:
 *
 * <ul>
 *   <li>Options: the structure's worst loss at expiry over a +/-25% move (the "SPAN" part; naked shorts
 *       use 12% of notional), plus exposure margin of 2% of notional on every short option, plus another
 *       2% on short options expiring that day (SEBI's expiry-day extra margin). Premium paid for long
 *       options counts too.</li>
 *   <li>Futures: 12% of notional. Cash delivery: the full value.</li>
 * </ul>
 * Usable collateral is the capital less a 10% pledge haircut.
 */
public final class MarginModel {

    public static final double EXPOSURE_PCT = 0.02;
    public static final double EXPIRY_DAY_EXTRA_PCT = 0.02;
    public static final double NAKED_SHORT_PCT = 0.12;
    public static final double FUTURES_PCT = 0.12;
    public static final double PLEDGE_HAIRCUT = 0.10;

    private MarginModel() {}

    public static double usableCollateral(RiskConfig cfg) {
        return cfg.capital() * (1 - PLEDGE_HAIRCUT);
    }

    /** Margin for legs at the given entry prices; {@code spotOf} gives the underlying's price. */
    public static double margin(CostModel.Product product, List<Leg> legs, double[] prices,
                                ToDoubleFunction<String> spotOf, LocalDate today) {
        if (product == CostModel.Product.EQUITY_DELIVERY) {
            double v = 0;
            for (int i = 0; i < legs.size(); i++) v += prices[i] * legs.get(i).quantity();
            return v;
        }
        if (product != CostModel.Product.OPTIONS) {
            double v = 0;
            for (int i = 0; i < legs.size(); i++) v += prices[i] * legs.get(i).quantity() * FUTURES_PCT;
            return v;
        }
        double spot = Double.NaN;
        for (Leg l : legs) {
            if (l.isOption()) {
                spot = spotOf.applyAsDouble(l.contract().underlying());
                break;
            }
        }
        if (Double.isNaN(spot) || spot <= 0) spot = maxStrike(legs);

        double exposure = 0, premiumPaid = 0;
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            if (!l.isOption()) continue;
            if (l.side() == Side.SELL) {
                double notional = spot * l.quantity();
                exposure += notional * EXPOSURE_PCT;
                if (l.contract().expiry().equals(today)) exposure += notional * EXPIRY_DAY_EXTRA_PCT;
            } else {
                premiumPaid += prices[i] * l.quantity();
            }
        }
        // Worst expiry payoff of the structure (premium excluded) over a +/-25% move.
        double worst = 0;
        for (double s = spot * 0.75; s <= spot * 1.25; s += spot * 0.0025) worst = Math.min(worst, payoff(legs, s));
        boolean unbounded = payoff(legs, spot * 1.25) < payoff(legs, spot * 1.24) - 1e-9
                || payoff(legs, spot * 0.75) < payoff(legs, spot * 0.76) - 1e-9;
        double span = unbounded ? Math.max(-worst, NAKED_SHORT_PCT * spot * shortQty(legs)) : -worst;
        return span + exposure + premiumPaid;
    }

    /** Margin already blocked by open trades (marked at entry prices). */
    public static double used(Collection<OpenTrade> open, ToDoubleFunction<String> spotOf, LocalDate today) {
        double m = 0;
        for (OpenTrade t : open) m += margin(t.product, t.legs, t.entryPrices, spotOf, today);
        return m;
    }

    public static double margin(TradePlan plan, double[] prices, ToDoubleFunction<String> spotOf, LocalDate today) {
        return margin(plan.product(), plan.legs(), prices, spotOf, today);
    }

    private static double payoff(List<Leg> legs, double s) {
        double v = 0;
        for (Leg l : legs) {
            if (!l.isOption()) continue;
            double k = l.contract().strike();
            double intrinsic = l.contract().type() == OptionType.CE ? Math.max(0, s - k) : Math.max(0, k - s);
            v += l.side().sign * intrinsic * l.quantity();
        }
        return v;
    }

    private static double shortQty(List<Leg> legs) {
        double q = 0;
        for (Leg l : legs) if (l.isOption() && l.side() == Side.SELL) q += l.quantity();
        return q;
    }

    private static double maxStrike(List<Leg> legs) {
        double k = 0;
        for (Leg l : legs) if (l.isOption()) k = Math.max(k, l.contract().strike());
        return k;
    }
}
