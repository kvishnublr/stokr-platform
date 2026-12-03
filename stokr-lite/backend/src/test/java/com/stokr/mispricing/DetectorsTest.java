package com.stokr.mispricing;

import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class DetectorsTest {

    static final double R = 0.065;
    static final int LOT = 65;
    static final LocalDate EXP = LocalDate.of(2026, 12, 8);
    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 11, 0);

    /** A fair chain from Black-Scholes on a forward, quotes = model -/+ half spread, deep size. */
    static Chain.Expiry fairExpiry(double fwd, double vol, double years, double halfSpread, double from, double to) {
        TreeMap<Double, Chain.Strike> m = new TreeMap<>();
        double s0 = fwd * Math.exp(-R * years);
        for (double k = from; k <= to; k += 50) {
            double c = BlackScholes.price(s0, k, years, R, vol, OptionType.CE), p = BlackScholes.price(s0, k, years, R, vol, OptionType.PE);
            m.put(k, new Chain.Strike(k, leg("C" + (int) k, c, halfSpread), leg("P" + (int) k, p, halfSpread)));
        }
        return new Chain.Expiry(EXP, years, m);
    }

    static Chain.Leg leg(String sym, double mid, double half) {
        return new Chain.Leg(sym, Math.max(0.05, mid - half), mid + half, 10 * LOT, 10 * LOT);
    }

    static Chain chain(Chain.Expiry e, double spot, Chain.Leg fut) {
        return new Chain(NOW, spot, fut, EXP, List.of(e), LOT);
    }

    @Test
    void costsAreSensible() {
        OptionCosts k = OptionCosts.defaults();
        double sell = k.option(false, 100, LOT); // 6,500 premium: brokerage 20 + STT 9.75 + exchange 2.3 + GST ~4
        assertTrue(sell > 30 && sell < 40, "sell " + sell);
        assertTrue(k.option(true, 100, LOT) < sell);
        assertEquals(0.0015 * 50 * LOT, k.exercise(50, LOT), 1e-9);
        assertEquals(0, k.exercise(-10, LOT));
    }

    @Test
    void fairChainHasNoBoxOrConversion() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25500, 26500);
        double fwd = 26000;
        Chain c = chain(e, 25980, new Chain.Leg("FUT", fwd - 0.5, fwd + 0.5, 10 * LOT, 10 * LOT));
        assertTrue(Detectors.boxes(c, e, OptionCosts.defaults(), R, 1000, 10).isEmpty());
        assertTrue(Detectors.conversions(c, e, OptionCosts.defaults(), R, 10).isEmpty());
    }

    @Test
    void cheapCallMakesABuyBox() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25500, 26500);
        Chain.Strike s = e.strikes().get(25800.0);
        double c = s.call().mid();
        e.strikes().put(25800.0, new Chain.Strike(25800, leg(s.call().symbol(), c - 12, 0.5), s.put())); // call 12 points cheap
        Chain ch = chain(e, 25980, null);
        List<Detection> d = Detectors.boxes(ch, e, OptionCosts.defaults(), R, 1000, 10);
        assertFalse(d.isEmpty());
        Detection best = d.stream().max((a, b) -> Double.compare(a.netPerLot(), b.netPerLot())).orElseThrow();
        assertTrue(best.key().startsWith("BOX BUY"), best.key());
        assertTrue(best.description().contains("25800/"), best.description());
        assertTrue(best.edgePts() > 9 && best.edgePts() < 12, "edge " + best.edgePts());
        assertTrue(best.netPerLot() > 400, "net " + best.netPerLot());
    }

    @Test
    void richFutureMakesAConversion() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25800, 26200);
        // 15 points rich does not clear Rs 1,000 even at 10 lots: STT on the futures sale (0.05% of ~17 lakh a lot) eats most of it
        Chain c15 = chain(e, 25980, new Chain.Leg("FUT", 26015, 26016, 10 * LOT, 10 * LOT));
        assertTrue(Detectors.conversions(c15, e, OptionCosts.defaults(), R, 10).stream().allMatch(x -> x.netTotal() < 1000));
        Chain c = chain(e, 25980, new Chain.Leg("FUT", 26030, 26031, 10 * LOT, 10 * LOT)); // 30 points rich
        List<Detection> d = Detectors.conversions(c, e, OptionCosts.defaults(), R, 10);
        assertFalse(d.isEmpty());
        assertTrue(d.stream().allMatch(x -> x.key().startsWith("CONVERSION")));
        assertTrue(d.get(0).edgePts() > 27);
    }

    @Test
    void settlementMathAndGap() {
        Detectors.Settlement st = Detectors.settlement(26000, 2.0 / 3, 26060, 0.0004);
        assertEquals(26020, st.expected(), 1e-6);
        assertTrue(st.sd() > 0 && st.sd() < 10, "sd " + st.sd());
        assertEquals(20, Detectors.expectedPayoff(26020, 0, 26000, OptionType.CE), 1e-9);
        assertTrue(Detectors.expectedPayoff(26000, 10, 26000, OptionType.CE) > 3.9); // sd * pdf(0) = 3.99
        // live index 26060 but settlement heading to ~26020: a 26000 call quoted near 60 is rich
        TreeMap<Double, Chain.Strike> m = new TreeMap<>();
        m.put(26000.0, new Chain.Strike(26000, new Chain.Leg("C26000", 58, 59, 10 * LOT, 10 * LOT), new Chain.Leg("P26000", 0.05, 0.1, 10 * LOT, 10 * LOT)));
        Chain.Expiry e = new Chain.Expiry(EXP, 10 / (365.0 * 24 * 60), m);
        List<Detection> d = Detectors.settlementGaps(chain(e, 26060, null), e, st, OptionCosts.defaults(), 10);
        Detection sell = d.stream().filter(x -> x.key().startsWith("SETTLE SELL C26000")).findFirst().orElseThrow();
        assertTrue(sell.edgePts() > 30, "edge " + sell.edgePts());
    }

    @Test
    void ivOutlierFindsTheRichStrike() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 7 / 365.0, 0.3, 25300, 26700);
        Chain.Strike s = e.strikes().get(26400.0);
        double mid = s.call().mid();
        e.strikes().put(26400.0, new Chain.Strike(26400, leg(s.call().symbol(), mid + 25, 0.3), s.put())); // ~2.5 vol points above the smile
        List<Detection> d = Detectors.ivOutliers(chain(e, 25980, null), e, R, 1.5, OptionCosts.defaults(), 10);
        assertTrue(d.stream().anyMatch(x -> x.key().equals("IV RICH C26400")), d.toString());
        assertTrue(d.stream().noneMatch(x -> x.key().contains("C26300") || x.key().contains("C26500")), d.toString());
    }

    @Test
    void quadFitRecoversAParabola() {
        List<double[]> pts = new ArrayList<>();
        for (double x = -0.05; x <= 0.05; x += 0.01) pts.add(new double[]{x, 0.12 + 0.3 * x + 2 * x * x});
        double[] f = Detectors.quadFit(pts, null);
        assertEquals(0.12, f[0], 1e-9);
        assertEquals(0.3, f[1], 1e-9);
        assertEquals(2, f[2], 1e-9);
    }

    @Test
    void makerOrderFillsWhenTheMarketComesToIt() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25900, 26000);
        // widen the 25900 call: bid fair-6, ask fair+6, so a buy box needs a better price on that leg
        Chain.Strike s = e.strikes().get(25900.0);
        double c = s.call().mid();
        e.strikes().put(25900.0, new Chain.Strike(25900, new Chain.Leg(s.call().symbol(), c - 6, c + 6, 10 * LOT, 10 * LOT), s.put()));
        MakerSimulator ms = new MakerSimulator(150, Duration.ofSeconds(60), 10);
        assertTrue(ms.step(chain(e, 25980, null), e, OptionCosts.defaults(), R).isEmpty());
        assertTrue(ms.placed >= 1);
        // a sell box rests a sell limit on the wide 25900 call; next snapshot a buyer bids up to it -> filled
        Chain.Expiry e2 = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25900, 26000);
        e2.strikes().put(25900.0, new Chain.Strike(25900, new Chain.Leg(s.call().symbol(), c + 6, c + 8, 10 * LOT, 10 * LOT), s.put()));
        Chain c2 = new Chain(NOW.plusSeconds(4), 25980, null, EXP, List.of(e2), LOT);
        List<Detection> fills = ms.step(c2, e2, OptionCosts.defaults(), R);
        assertEquals(1, fills.size());
        assertEquals(Detection.MAKER_BOX, fills.get(0).detector());
        assertTrue(fills.get(0).netPerLot() > 100, "net " + fills.get(0).netPerLot());
    }

    @Test
    void trackerMeasuresDuration() {
        EventTracker t = new EventTracker();
        Detection d = new Detection("BOX", "k", "x", 1, 100, 1, java.util.Map.of());
        assertTrue(t.update(List.of(d), NOW).isEmpty());
        assertTrue(t.update(List.of(new Detection("BOX", "k", "x", 2, 150, 1, java.util.Map.of())), NOW.plusSeconds(2)).isEmpty());
        List<EventTracker.Event> ended = t.update(List.of(), NOW.plusSeconds(4));
        assertEquals(1, ended.size());
        assertEquals(2, ended.get(0).snapshots);
        assertEquals(2, ended.get(0).seconds());
        assertEquals(150, ended.get(0).best.netPerLot());
    }

    @Test
    void ticketIsSizedToTheBookAndRepricesConsistently() {
        Chain.Expiry e = fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25500, 26500);
        Chain.Strike s = e.strikes().get(25800.0);
        // cheap call but only 3 lots offered on it
        e.strikes().put(25800.0, new Chain.Strike(25800, new Chain.Leg(s.call().symbol(), s.call().mid() - 12.5, s.call().mid() - 11.5, 10 * LOT, 3 * LOT), s.put()));
        Chain ch = chain(e, 25980, null);
        Detection best = Detectors.boxes(ch, e, OptionCosts.defaults(), R, 1000, 10).stream()
                .max((a, b) -> Double.compare(a.netTotal(), b.netTotal())).orElseThrow();
        assertEquals(3, best.lots());
        assertEquals(4, best.legs().size());
        assertTrue(best.netTotal() > best.netPerLot() * 3, "brokerage is per order, so size spreads it");
        // re-pricing at the same prices gives the same net
        double again = Ticket.net(best.constant(), best.fixedPerLot(), best.legs(), Detection.LegSpec::price, LOT, 3, OptionCosts.defaults());
        assertEquals(best.netTotal(), again, 1.0);
        // max lots caps the size
        Detection capped = Detectors.boxes(ch, e, OptionCosts.defaults(), R, 1000, 2).stream()
                .filter(d -> d.key().equals(best.key())).findFirst().orElseThrow();
        assertEquals(2, capped.lots());
    }

    @Test
    void tickFeedParsesFullAndIndexPackets() {
        byte[] index = new byte[28];
        java.nio.ByteBuffer.wrap(index).putInt(0, 256265).putInt(4, 2598045);
        java.nio.ByteBuffer msg = TickFeed.message(List.of(TickFeed.fullPacket(12345, 101.5, 101.25, 650, 101.75, 1300), index));
        var books = TickFeed.parse(msg, 7);
        TickFeed.Book b = books.get(12345L);
        assertEquals(101.25, b.bid(), 1e-9);
        assertEquals(101.75, b.ask(), 1e-9);
        assertEquals(650, b.bidQty());
        assertEquals(1300, b.askQty());
        assertEquals(25980.45, books.get(256265L).ltp(), 1e-9);
        assertTrue(TickFeed.parse(java.nio.ByteBuffer.wrap(new byte[]{0}), 1).isEmpty()); // heartbeat
    }
}
