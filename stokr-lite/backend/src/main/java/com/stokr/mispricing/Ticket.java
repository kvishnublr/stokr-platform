package com.stokr.mispricing;

import java.util.List;
import java.util.function.Function;

/** Values a ticket's legs at given prices: points, charges and net rupees for a number of lots. */
public final class Ticket {

    private Ticket() {
    }

    public static double points(double constant, List<Detection.LegSpec> legs, Function<Detection.LegSpec, Double> price) {
        double v = constant;
        for (Detection.LegSpec l : legs) v += (l.buy() ? -1 : 1) * l.weight() * price.apply(l);
        return v;
    }

    public static double charges(List<Detection.LegSpec> legs, Function<Detection.LegSpec, Double> price, int units, OptionCosts k) {
        double c = 0;
        for (Detection.LegSpec l : legs) c += l.future() ? k.future(l.buy(), price.apply(l), units) : k.option(l.buy(), price.apply(l), units);
        return c;
    }

    public static double net(double constant, double fixedPerLot, List<Detection.LegSpec> legs, Function<Detection.LegSpec, Double> price,
                             int lot, int lots, OptionCosts k) {
        return points(constant, legs, price) * lot * lots - charges(legs, price, lot * lots, k) - fixedPerLot * lots;
    }

    /** Lots every leg can fill at its quoted price, capped at {@code maxLots}. */
    public static int lots(List<Detection.LegSpec> legs, int lot, int maxLots) {
        long q = Long.MAX_VALUE;
        for (Detection.LegSpec l : legs) q = Math.min(q, l.qty());
        return (int) Math.min(maxLots, q / lot);
    }
}
