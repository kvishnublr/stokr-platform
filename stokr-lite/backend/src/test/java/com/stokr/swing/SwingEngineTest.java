package com.stokr.swing;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SwingEngineTest {

    /** Weekdays from 2020-01-01, one bar per day, built from a close path. */
    static List<Bar> bars(double[] closes) {
        List<Bar> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2020, 1, 1);
        double prev = closes[0];
        for (double c : closes) {
            while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) d = d.plusDays(1);
            double o = prev;
            out.add(new Bar(d.atStartOfDay(), o, Math.max(o, c) * 1.002, Math.min(o, c) * 0.998, c, 1000));
            prev = c;
            d = d.plusDays(1);
        }
        return out;
    }

    /** A long uptrend with a sharp 3-week pullback near the end, then a rebound. */
    static double[] trendWithPullback() {
        int n = 420;
        double[] c = new double[n];
        double p = 100;
        for (int i = 0; i < n; i++) {
            if (i < 380) p *= 1.003;
            else if (i < 393) p *= 0.985;
            else p *= 1.01;
            c[i] = p;
        }
        return c;
    }

    @Test
    void uptrendPullbackProducesBuyStopAndTradeWithStop() {
        SwingParams p = SwingParams.defaults();
        StockSeries s = new StockSeries("ABC", bars(trendWithPullback()), p);
        int firstSignal = -1;
        for (int i = 0; i < s.size(); i++) if (s.signal(i, p) != null) { firstSignal = i; break; }
        assertTrue(firstSignal > 380, "signal only after the pullback, got " + firstSignal);
        StockSeries.Order o = s.signal(firstSignal, p);
        assertTrue(o.entry() > s.high[firstSignal] && o.stop() < s.low[firstSignal]);

        SwingBook book = new SwingBook(500000, null);
        SwingEngine e = new SwingEngine(p);
        for (LocalDate d : s.date) e.step(book, d, Map.of("ABC", s), true);
        assertFalse(book.positions.isEmpty() && book.closed.isEmpty(), "a trade was opened");
        SwingBook.Position pos = book.positions.isEmpty() ? null : book.positions.get(0);
        if (pos != null) {
            double risk = (pos.entry - pos.initialStop) * pos.qty;
            assertTrue(risk <= 500000 * 1.15 * 0.01, "risk per trade capped at 1% of equity: " + risk);
            assertTrue(pos.qty * pos.entry <= 500000 * 1.15 * 0.20, "position capped at 20% of equity");
            assertTrue(pos.stop >= pos.initialStop, "stop only moves up");
        }
    }

    @Test
    void noSignalsInADowntrend() {
        double[] c = new double[400];
        double p = 100;
        for (int i = 0; i < c.length; i++) { p *= i % 20 < 15 ? 0.997 : 1.004; c[i] = p; }
        SwingParams sp = SwingParams.defaults();
        StockSeries s = new StockSeries("DN", bars(c), sp);
        for (int i = 0; i < s.size(); i++) assertNull(s.signal(i, sp));
    }

    @Test
    void stopExitBooksLossNearOneR() {
        SwingParams p = SwingParams.defaults();
        double[] c = trendWithPullback();
        // after the rebound, crash well below the stop
        double[] longer = java.util.Arrays.copyOf(c, c.length + 20);
        for (int i = c.length; i < longer.length; i++) longer[i] = longer[i - 1] * 0.95;
        StockSeries s = new StockSeries("ABC", bars(longer), p);
        SwingBook book = new SwingBook(500000, null);
        SwingEngine e = new SwingEngine(p);
        for (LocalDate d : s.date) e.step(book, d, Map.of("ABC", s), true);
        assertFalse(book.closed.isEmpty());
        for (SwingBook.Trade t : book.closed) assertTrue(t.rMultiple() > -2.5, "losses stay near 1R (gaps aside): " + t);
    }

    @Test
    void splitIsAdjusted() {
        double[] c = new double[320];
        for (int i = 0; i < c.length; i++) c[i] = i < 300 ? 1000 + i : (1000 + i) / 2.0;
        List<Bar> b = new ArrayList<>();
        for (Bar x : bars(c)) b.add(new Bar(x.time(), x.close(), x.close() * 1.01, x.close() * 0.99, x.close(), 1)); // opens at the new price
        StockSeries s = new StockSeries("SPL", b, SwingParams.defaults());
        assertEquals(s.close[299] / s.close[301], 1.0, 0.02, "prices before the split are halved");
    }

    @Test
    void deliveryChargesAreAboutPointTwoPercentRoundTrip() {
        double v = 100000;
        double rt = DeliveryCosts.buy(v) + DeliveryCosts.sell(v);
        assertEquals(240, rt, 20); // 0.1% STT each side + stamp + small fees + DP
        assertTrue(DeliveryCosts.etfBuy(v) + DeliveryCosts.etfSell(v) < 50);
    }

    @Test
    void rotationWindowsAreFifthLastAndThirdDay() {
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2026, 1, 1); d.isBefore(LocalDate.of(2026, 3, 31)); d = d.plusDays(1))
            if (d.getDayOfWeek().getValue() <= 5) days.add(d);
        List<RotationWindows.Window> w = RotationWindows.of(days);
        assertEquals(LocalDate.of(2026, 1, 26), w.get(0).buy()); // Jan 2026: last weekdays 26..30
        assertEquals(LocalDate.of(2026, 2, 4), w.get(0).sell()); // Feb: 2, 3, 4
    }

    @Test
    void paramsOverride() {
        SwingParams p = SwingParams.defaults().with(Map.of("stochPeriod", 8, "trailAtr", "2.5"));
        assertEquals(8, p.stochPeriod());
        assertEquals(2.5, p.trailAtr());
        assertEquals(12, p.maxPositions());
    }
}
