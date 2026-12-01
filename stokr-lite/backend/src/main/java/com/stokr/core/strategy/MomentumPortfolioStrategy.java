package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.MarketView;
import com.stokr.core.market.Universe;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Monthly momentum portfolio (cash delivery). On the first trading day of each month, ranks the
 * universe by its return over ~6 months, skipping the last month (risk-adjusted by volatility), and
 * holds the top N in equal weights. A holding is only sold when it falls out of the top
 * {@code holdRank} (to keep turnover low). When NIFTY is below its 200-day average the portfolio
 * goes to cash. A wide catastrophic stop protects each holding between rebalances.
 *
 * <p>Positions are marked {@code portfolio}: sized by allocation and limited by total exposure
 * instead of the per-trade risk and daily-loss rules meant for trading strategies.
 */
public final class MomentumPortfolioStrategy implements Strategy {

    public static final String ID = "MOMENTUM_PORTFOLIO";

    private final List<String> universe;
    private final int topN, holdRank, lookback, skip, regimeSma;
    private final double allocationPct, stopPct;
    private final boolean volAdjust;
    private final Map<String, Object> params;

    public MomentumPortfolioStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        universe = r.list("universe", Universe.NIFTY_50);
        topN = r.integer("topN", 6);
        holdRank = r.integer("holdRank", 12);
        lookback = r.integer("lookback", 126);
        skip = r.integer("skip", 21);
        regimeSma = r.integer("regimeSma", 200);
        allocationPct = r.num("allocationPct", 95);
        stopPct = r.num("stopPct", 20);
        volAdjust = r.bool("volAdjust", true);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("universe", universe.equals(Universe.NIFTY_50) ? "NIFTY_50" : universe);
        p.put("topN", topN);
        p.put("holdRank", holdRank);
        p.put("lookback", lookback);
        p.put("skip", skip);
        p.put("regimeSma", regimeSma);
        p.put("allocationPct", allocationPct);
        p.put("stopPct", stopPct);
        p.put("volAdjust", volAdjust);
        params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.DAILY; }

    @Override public List<String> instruments() { return universe; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        List<Bar> idx = m.dailyBars("NIFTY", 1);
        boolean newMonth = idx.isEmpty() || idx.get(0).time().getMonthValue() != m.today().getMonthValue();
        if (!newMonth) return;

        List<OpenTrade> held = ctx.openTrades(ID);
        List<Bar> nifty = withToday(m, "NIFTY", regimeSma + 5);
        boolean riskOn = nifty.size() >= regimeSma
                && nifty.get(nifty.size() - 1).close() > Indicators.smaClose(nifty, regimeSma);
        if (!riskOn) {
            for (OpenTrade t : held) ctx.close(t, "REGIME_OFF");
            ctx.note(ID, "NIFTY below its " + regimeSma + "-day average: portfolio in cash");
            return;
        }

        record Score(String symbol, double score, double price) {}
        List<Score> scores = new ArrayList<>();
        for (String s : universe) {
            if (m.intradayBars(s).isEmpty()) continue;
            List<Bar> b = withToday(m, s, lookback + skip + 5);
            if (b.size() < lookback + skip + 1) continue;
            int end = b.size() - 1 - skip, start = end - lookback;
            double ret = b.get(end).close() / b.get(start).close() - 1;
            if (ret <= 0) continue;
            double score = ret;
            if (volAdjust) {
                double vol = realizedVolPct(b.subList(start, end + 1), lookback);
                if (!(vol > 0)) continue;
                score = ret / vol;
            }
            scores.add(new Score(s, score, b.get(b.size() - 1).close()));
        }
        scores.sort(Comparator.comparingDouble(Score::score).reversed());
        Set<String> keep = new HashSet<>();
        for (int i = 0; i < Math.min(holdRank, scores.size()); i++) keep.add(scores.get(i).symbol());

        int holding = 0;
        Set<String> owned = new HashSet<>();
        for (OpenTrade t : held) {
            if (keep.contains(t.reference)) {
                holding++;
                owned.add(t.reference);
            } else {
                ctx.close(t, "DROPPED_FROM_RANKS");
            }
        }
        double perPosition = ctx.risk().config().capital() * allocationPct / 100 / topN;
        for (int i = 0; i < scores.size() && holding < topN && i < topN + holdRank; i++) {
            Score s = scores.get(i);
            if (owned.contains(s.symbol())) continue;
            int qty = (int) Math.floor(perPosition / s.price());
            if (qty < 1) continue;
            ExitRules rules = new ExitRules();
            rules.priceStopBelow = s.price() * (1 - stopPct / 100);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("portfolio", true);
            meta.put("notional", Math.round(qty * s.price()));
            meta.put("rank", i + 1);
            meta.put("score", Math.round(s.score() * 1000) / 1000.0);
            TradePlan plan = new TradePlan(ID, s.symbol(), CostModel.Product.EQUITY_DELIVERY,
                    List.of(Leg.equity(s.symbol(), Side.BUY, qty)), rules, qty * s.price() * stopPct / 100,
                    "Momentum rank " + (i + 1) + " of " + scores.size(), meta);
            if (ctx.open(plan).isPresent()) holding++;
        }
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
