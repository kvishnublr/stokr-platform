package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SequentialFillTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final int LOT = 65;

    /** Reversal 26000, 4 lots seen: buy future 26200, sell call 520, buy put 300 (20 pts before discounting). */
    static Detection rev(int lots) {
        List<Detection.LegSpec> legs = List.of(new Detection.LegSpec("FUT", true, true, 1, 26200, 99999),
                new Detection.LegSpec("C26000", false, false, 1, 520, 99999), new Detection.LegSpec("P26000", true, false, 1, 300, 99999));
        return new Detection(Detection.CONVERSION, "REVERSAL x 26000", "Reversal 26000", 20, 0, lots, Map.of(), legs, 26000, 0, 0);
    }

    static Chain.Leg q(String s, double bid, double ask, long qty) {
        return new Chain.Leg(s, bid, ask, qty, qty);
    }

    @Test
    void optionsArePlacedBeforeTheFuture() {
        assertEquals(List.of("C26000", "P26000", "FUT"), SequentialFill.order(rev(4).legs()).stream().map(Detection.LegSpec::symbol).toList());
    }

    @Test
    void unchangedPricesGiveTheSameResultAsASimultaneousFill() {
        Detection d = rev(4);
        SequentialFill f = new SequentialFill(d, LOT);
        f.fillNext(q("C26000", 520, 521, 9999), 700);
        f.fillNext(q("P26000", 299, 300, 9999), 950);
        f.fillNext(q("FUT", 26199, 26200, 9999), 1200);
        SequentialFill.Result r = f.finish(Map.of(), K);
        double sim = Ticket.net(d.constant(), d.fixedPerLot(), d.legs(), Detection.LegSpec::price, LOT, 4, K);
        assertEquals("FILLED", r.status());
        assertEquals(4, r.lots());
        assertEquals(sim, r.net(), 0.01);
        assertEquals(0, r.leggingLoss(), 0.001);
    }

    @Test
    void aLaterLegWithLessSizeLeavesExtraLotsThatAreClosedAtALoss() {
        SequentialFill f = new SequentialFill(rev(4), LOT);
        f.fillNext(q("C26000", 520, 521, 9999), 700);              // sold 4 lots of call at 520
        f.fillNext(q("P26000", 299, 300, 2 * LOT), 950);           // put book only has 2 lots
        f.fillNext(q("FUT", 26199, 26200, 9999), 1200);
        // the 2 extra calls are bought back at the ask 523 -> 3 pts x 130 units lost, plus charges both ways
        SequentialFill.Result r = f.finish(Map.of("C26000", q("C26000", 522, 523, 9999)), K);
        assertEquals("PARTIAL", r.status());
        assertEquals(2, r.lots());
        double expectedLoss = 3 * 130 + K.option(false, 520, 130) + K.option(true, 523, 130);
        assertEquals(expectedLoss, r.leggingLoss(), 0.01);
        assertEquals(r.tradeNet() - expectedLoss, r.net(), 0.01);
        assertEquals(2, r.legs().get(0).unwound());
        assertEquals(523.0, r.legs().get(0).unwindPrice());
    }

    @Test
    void aMissingLegCancelsTheTradeAndEverythingAlreadyTradedIsClosed() {
        SequentialFill f = new SequentialFill(rev(3), LOT);
        f.fillNext(q("C26000", 520, 521, 9999), 700);
        f.fillNext(null, 950);                                       // put quote vanished
        assertTrue(f.done());
        SequentialFill.Result r = f.finish(Map.of("C26000", q("C26000", 519, 520, 9999)), K);
        assertEquals("MISSED", r.status());
        assertEquals(0, r.lots());
        assertEquals(0, r.tradeNet());
        assertTrue(r.net() < 0, "closing the call costs at least the charges: " + r.net());
    }

    @Test
    void aPriceThatMovesBetweenLegsCostsTheDifference() {
        Detection d = rev(2);
        SequentialFill f = new SequentialFill(d, LOT);
        f.fillNext(q("C26000", 520, 521, 9999), 700);
        f.fillNext(q("P26000", 299, 300, 9999), 950);
        f.fillNext(q("FUT", 26204, 26205, 9999), 1200);              // future moved 5 pts up before its order
        SequentialFill.Result r = f.finish(Map.of(), K);
        double sim = Ticket.net(d.constant(), d.fixedPerLot(), d.legs(), Detection.LegSpec::price, LOT, 2, K);
        assertEquals(sim - 5 * 130, r.net(), 1.0);                   // 5 pts x 130 units (+ a few rupees more futures charges)
    }
}
