package com.stokr.swing;

import com.stokr.core.model.Bar;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Replays the Triple Screen book (and the month-end rotation) over stored daily bars. */
public final class SwingBacktester {

    private SwingBacktester() {
    }

    /** One full run: metrics, yearly returns, equity curve and trades. */
    public static Map<String, Object> run(Map<String, List<Bar>> bars, SwingParams p, LocalDate from, LocalDate to, double capital) {
        Map<String, StockSeries> data = new LinkedHashMap<>();
        TreeSet<LocalDate> days = new TreeSet<>();
        for (var e : bars.entrySet()) {
            if (e.getValue().size() < 300) continue;
            StockSeries s = new StockSeries(e.getKey(), e.getValue(), p);
            data.put(e.getKey(), s);
            for (LocalDate d : s.date) if (!d.isBefore(from) && !d.isAfter(to)) days.add(d);
        }
        SwingBook book = new SwingBook(capital, null);
        SwingEngine engine = new SwingEngine(p);
        for (LocalDate d : days) engine.step(book, d, data, true);
        if (!days.isEmpty()) engine.liquidate(book, days.last());
        Map<String, Object> out = metrics(book, capital);
        out.put("stocks", data.size());
        out.put("from", days.isEmpty() ? null : days.first().toString());
        out.put("to", days.isEmpty() ? null : days.last().toString());
        return out;
    }

    static Map<String, Object> metrics(SwingBook book, double capital) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<SwingBook.Trade> t = book.closed;
        List<SwingBook.EquityPoint> eq = book.equity;
        double finalEq = book.cash;
        m.put("startCapital", capital);
        m.put("finalEquity", Math.round(finalEq));
        m.put("netPnl", Math.round(finalEq - capital));
        double years = eq.size() < 2 ? 1 : ChronoUnit.DAYS.between(eq.get(0).day(), eq.get(eq.size() - 1).day()) / 365.25;
        m.put("cagrPct", round1((Math.pow(finalEq / capital, 1 / Math.max(years, 0.1)) - 1) * 100));
        double peak = capital, dd = 0;
        LocalDate ddDay = null;
        for (SwingBook.EquityPoint e : eq) {
            peak = Math.max(peak, e.equity());
            if (e.equity() / peak - 1 < dd) {
                dd = e.equity() / peak - 1;
                ddDay = e.day();
            }
        }
        m.put("maxDrawdownPct", round1(dd * 100));
        m.put("maxDrawdownDay", ddDay == null ? null : ddDay.toString());
        int wins = 0, streak = 0, worstStreak = 0;
        double won = 0, lost = 0, rWin = 0, rLoss = 0, holdDays = 0;
        for (SwingBook.Trade x : t) {
            holdDays += x.days();
            if (x.netPnl() > 0) {
                wins++;
                won += x.netPnl();
                rWin += x.rMultiple();
                streak = 0;
            } else {
                lost -= x.netPnl();
                rLoss += x.rMultiple();
                worstStreak = Math.max(worstStreak, ++streak);
            }
        }
        int n = t.size();
        m.put("trades", n);
        m.put("winRatePct", n == 0 ? 0 : round1(wins * 100.0 / n));
        m.put("avgWinR", wins == 0 ? 0 : round2(rWin / wins));
        m.put("avgLossR", n - wins == 0 ? 0 : round2(rLoss / (n - wins)));
        m.put("expectancyR", n == 0 ? 0 : round2(t.stream().mapToDouble(SwingBook.Trade::rMultiple).sum() / n));
        m.put("profitFactor", lost == 0 ? null : round2(won / lost));
        m.put("longestLosingStreak", worstStreak);
        m.put("avgHoldDays", n == 0 ? 0 : round1(holdDays / n));
        m.put("tradesPerYear", round1(n / Math.max(years, 0.1)));
        List<SwingBook.Trade> sorted = new ArrayList<>(t);
        sorted.sort(Comparator.comparingDouble(SwingBook.Trade::netPnl).reversed());
        double top = sorted.stream().limit(Math.max(1, n / 10)).mapToDouble(SwingBook.Trade::netPnl).sum();
        double total = finalEq - capital;
        m.put("top10PctTradesShareOfProfit", total > 0 ? round1(top / total * 100) : null);
        m.put("bestTrades", sorted.stream().limit(5).toList());
        m.put("worstTrades", sorted.reversed().stream().limit(5).toList());
        m.put("avgPositions", eq.isEmpty() ? 0 : round1(eq.stream().mapToInt(SwingBook.EquityPoint::positions).average().orElse(0)));
        // yearly returns and a weekly equity curve
        Map<Integer, double[]> years1 = new TreeMap<>();
        double prev = capital;
        for (SwingBook.EquityPoint e : eq) {
            double[] y = years1.computeIfAbsent(e.day().getYear(), k -> new double[]{0, 0, 0});
            if (y[0] == 0) y[0] = prev;
            y[1] = e.equity();
            prev = e.equity();
        }
        Map<Integer, Integer> tradesByYear = new TreeMap<>();
        for (SwingBook.Trade x : t) tradesByYear.merge(x.exitDate().getYear(), 1, Integer::sum);
        List<Map<String, Object>> yearly = new ArrayList<>();
        years1.forEach((y, v) -> yearly.add(Map.of("year", y, "returnPct", round1((v[1] / v[0] - 1) * 100),
                "trades", tradesByYear.getOrDefault(y, 0))));
        m.put("yearly", yearly);
        List<Map<String, Object>> curve = new ArrayList<>();
        for (int i = 0; i < eq.size(); i += 5) curve.add(Map.of("d", eq.get(i).day().toString(), "e", Math.round(eq.get(i).equity())));
        if (!eq.isEmpty()) curve.add(Map.of("d", eq.get(eq.size() - 1).day().toString(), "e", Math.round(finalEq)));
        m.put("equity", curve);
        m.put("trades_", t);
        return m;
    }

    /** Month-end rotation on an ETF's daily bars: rotation money in the ETF inside each window, liquid yield otherwise. */
    public static Map<String, Object> rotation(List<Bar> etf, double capital, double liquidYieldPct, LocalDate from, LocalDate to) {
        List<LocalDate> days = new ArrayList<>();
        Map<LocalDate, Double> close = new LinkedHashMap<>();
        for (Bar b : etf) {
            LocalDate d = b.time().toLocalDate();
            if (d.isBefore(from) || d.isAfter(to)) continue;
            days.add(d);
            close.put(d, b.close());
        }
        List<Map<String, Object>> windows = new ArrayList<>();
        Map<Integer, double[]> byYear = new TreeMap<>();
        double total = 0;
        int wins = 0;
        for (RotationWindows.Window w : RotationWindows.of(days)) {
            Double a = close.get(w.buy()), b = close.get(w.sell());
            if (a == null || b == null) continue;
            double qty = Math.floor(capital / a);
            double net = (b - a) * qty - DeliveryCosts.etfBuy(qty * a) - DeliveryCosts.etfSell(qty * b);
            int heldDays = (int) days.stream().filter(d -> d.isAfter(w.buy()) && !d.isAfter(w.sell())).count();
            double liquid = capital * liquidYieldPct / 100 / 252 * heldDays; // what the money would have earned in the liquid ETF
            total += net;
            if (net > liquid) wins++;
            double[] y = byYear.computeIfAbsent(w.sell().getYear(), k -> new double[3]);
            y[0] += net;
            y[1] += liquid;
            y[2]++;
            windows.add(Map.of("buy", w.buy().toString(), "sell", w.sell().toString(), "buyPrice", a, "sellPrice", b,
                    "net", Math.round(net), "liquidAlternative", Math.round(liquid)));
        }
        List<Map<String, Object>> yearly = new ArrayList<>();
        byYear.forEach((y, v) -> yearly.add(Map.of("year", y, "windows", (int) v[2], "net", Math.round(v[0]),
                "liquidAlternative", Math.round(v[1]), "extraOverLiquid", Math.round(v[0] - v[1]))));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capital", capital);
        m.put("windows", windows.size());
        m.put("beatLiquid", wins);
        m.put("totalNet", Math.round(total));
        m.put("yearly", yearly);
        m.put("recent", windows.subList(Math.max(0, windows.size() - 24), windows.size()));
        double worst = windows.stream().mapToDouble(w -> ((Number) w.get("net")).doubleValue()).min().orElse(0);
        m.put("worstWindow", Math.round(worst));
        return m;
    }

    static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
