package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pairs mean reversion with stock futures (market-neutral). For stocks that usually move together,
 * the log-price spread (hedge ratio from a rolling regression) is turned into a z-score. When it
 * stretches past {@code entryZ}, sells the rich leg and buys the cheap one in equal rupee amounts;
 * closes when the spread is back inside {@code exitZ}, stops past {@code stopZ}, and gives up after
 * {@code maxHoldDays}. Decides once a day at the close.
 *
 * <p>Sized in units; real stock futures trade in lots (often Rs 5-10 lakh notional per leg).
 */
public final class PairsReversionStrategy implements Strategy {

    public static final String ID = "PAIRS_REVERSION";

    static final String DEFAULT_PAIRS = "HDFCBANK/ICICIBANK,KOTAKBANK/AXISBANK,TCS/INFY,HCLTECH/INFY,TATASTEEL/JSWSTEEL,"
            + "NTPC/POWERGRID,BAJFINANCE/BAJAJFINSV,ULTRACEMCO/GRASIM,MARUTI/M&M,SBIN/ICICIBANK,HINDALCO/TATASTEEL,"
            + "HDFCLIFE/SBILIFE";

    private final List<String[]> pairs = new ArrayList<>();
    private final List<String> symbols;
    private final int lookback, betaDays, maxHoldDays;
    private final double entryZ, exitZ, stopZ, legPct, stopLossPct;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public PairsReversionStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        List<String> raw = r.list("pairs", List.of(DEFAULT_PAIRS.split(",")));
        Set<String> syms = new LinkedHashSet<>();
        for (String p : raw) {
            String[] ab = p.trim().split("/");
            if (ab.length != 2) throw new IllegalArgumentException("pair must look like A/B: " + p);
            pairs.add(ab);
            syms.add(ab[0]);
            syms.add(ab[1]);
        }
        symbols = List.copyOf(syms);
        lookback = r.integer("lookback", 60);
        betaDays = r.integer("betaDays", 120);
        entryZ = r.num("entryZ", 2.0);
        exitZ = r.num("exitZ", 0.5);
        stopZ = r.num("stopZ", 3.5);
        maxHoldDays = r.integer("maxHoldDays", 20);
        legPct = r.num("legPct", 20);
        stopLossPct = r.num("stopLossPct", 4);
        params.put("pairs", raw);
        params.put("lookback", lookback);
        params.put("betaDays", betaDays);
        params.put("entryZ", entryZ);
        params.put("exitZ", exitZ);
        params.put("stopZ", stopZ);
        params.put("maxHoldDays", maxHoldDays);
        params.put("legPct", legPct);
        params.put("stopLossPct", stopLossPct);
    }

    @Override public String id() { return ID; }
    @Override public Frequency frequency() { return Frequency.DAILY; }
    @Override public List<String> instruments() { return symbols; }
    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        for (OpenTrade t : ctx.openTrades(ID)) {
            String[] ab = t.reference.split("/");
            Double z = zScore(m, ab[0], ab[1]);
            if (z == null) continue;
            double entry = ((Number) t.meta.get("entryZ")).doubleValue();
            double towardMean = z * Math.signum(entry);
            if (towardMean < exitZ) ctx.close(t, "CONVERGED");
            else if (towardMean > stopZ) ctx.close(t, "DIVERGED");
        }
        for (String[] ab : pairs) {
            String ref = ab[0] + "/" + ab[1];
            if (ctx.openTrades(ID).stream().anyMatch(t -> t.reference.equals(ref))) continue;
            Double z = zScore(m, ab[0], ab[1]);
            if (z == null || Math.abs(z) < entryZ || Math.abs(z) > stopZ) continue;
            double pa = m.price(ab[0]), pb = m.price(ab[1]);
            double perLeg = Math.min(ctx.risk().config().capital() * legPct / 100,
                    ctx.risk().config().riskPerTrade() / (stopLossPct / 100));
            int qa = (int) Math.floor(perLeg / pa), qb = (int) Math.floor(perLeg / pb);
            if (qa < 1 || qb < 1) continue;
            boolean aRich = z > 0;
            ExitRules rules = new ExitRules();
            rules.maxHoldDays = maxHoldDays;
            rules.maxLoss = perLeg * stopLossPct / 100;
            rules.exitsOnDailyClose = true;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("entryZ", Math.round(z * 100) / 100.0);
            meta.put("legNotional", Math.round(perLeg));
            ctx.open(new TradePlan(ID, ref, CostModel.Product.FUTURES,
                    List.of(Leg.equity(ab[0], aRich ? Side.SELL : Side.BUY, qa), Leg.equity(ab[1], aRich ? Side.BUY : Side.SELL, qb)),
                    rules, rules.maxLoss, String.format("Spread z %.2f: %s %s, %s %s", z, aRich ? "sell" : "buy", ab[0],
                    aRich ? "buy" : "sell", ab[1]), meta));
        }
    }

    /** z-score of today's log spread log(A) - beta*log(B) over the lookback; null without enough data. */
    Double zScore(MarketView m, String a, String b) {
        List<Bar> ba = DailyBars.withToday(m, a, betaDays + 5), bb = DailyBars.withToday(m, b, betaDays + 5);
        int n = Math.min(ba.size(), bb.size());
        if (n < Math.max(lookback, betaDays) || m.intradayBars(a).isEmpty() || m.intradayBars(b).isEmpty()) return null;
        double[] x = new double[betaDays], y = new double[betaDays];
        for (int i = 0; i < betaDays; i++) {
            y[i] = Math.log(ba.get(ba.size() - betaDays + i).close());
            x[i] = Math.log(bb.get(bb.size() - betaDays + i).close());
        }
        double mx = 0, my = 0;
        for (int i = 0; i < betaDays; i++) { mx += x[i]; my += y[i]; }
        mx /= betaDays;
        my /= betaDays;
        double sxy = 0, sxx = 0;
        for (int i = 0; i < betaDays; i++) { sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx) * (x[i] - mx); }
        if (sxx <= 0) return null;
        double beta = sxy / sxx;
        double[] s = new double[lookback];
        for (int i = 0; i < lookback; i++) s[i] = y[betaDays - lookback + i] - beta * x[betaDays - lookback + i];
        double mean = 0, var = 0;
        for (double v : s) mean += v;
        mean /= lookback;
        for (double v : s) var += (v - mean) * (v - mean);
        double sd = Math.sqrt(var / (lookback - 1));
        return sd <= 0 ? null : (s[lookback - 1] - mean) / sd;
    }
}
