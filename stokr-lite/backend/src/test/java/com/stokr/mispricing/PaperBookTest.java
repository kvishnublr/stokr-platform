package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PaperBookTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final LocalDate EXP = LocalDate.of(2026, 12, 29);
    static final PaperBook.Settings S = new PaperBook.Settings(500_000, 70_000, 65, 0.065, 1500, 15);

    /** A reversal at 26000 whose logged net is exactly what the recorder formula gives at these fills. */
    static PaperBook.Trade reversal(long id, LocalDateTime at, int strike, int lots, double fut, double call, double put, long age) {
        List<PaperBook.Leg> legs = List.of(
                new PaperBook.Leg("NIFTY26DECFUT", true, true, fut, fut, 100, age),
                new PaperBook.Leg("NIFTY26DEC" + strike + "CE", false, false, call, call, 100, age),
                new PaperBook.Leg("NIFTY26DEC" + strike + "PE", true, false, put, put, 100, age));
        String desc = "Reversal " + strike + " " + EXP;
        PaperBook.Trade probe = new PaperBook.Trade(id, "CONVERSION", desc, at.minusNanos(700_000_000), at, 700, lots, lots, 0, 0, "FILLED", legs);
        double net = PaperBook.conversionNet("REVERSAL", strike, EXP, probe, S, K)[0];
        return new PaperBook.Trade(id, "CONVERSION", desc, at.minusNanos(700_000_000), at, 700, lots, lots, net, net, "FILLED", legs);
    }

    /** A reversal at {@code strike} whose fills give {@code edge} points after discounting. */
    static PaperBook.Trade good(long id, LocalDateTime at, int strike, int lots, double edge) {
        double years = Duration.between(at, EXP.atTime(15, 30)).toMinutes() / (365.0 * 24 * 60);
        double df = Math.exp(-0.065 * years);
        double fut = 26200, put = 300;
        double call = put + df * fut - df * strike + edge;   // C - P = df(F-K) + edge
        return reversal(id, at, strike, lots, fut, call, put, 200);
    }

    static PaperBook.Trade good(long id, LocalDateTime at, int lots) {
        return good(id, at, 26000, lots, 6);
    }

    @Test
    void validTradeIsTakenAndRepricesToTheLoggedNet() {
        PaperBook.Result r = PaperBook.run(List.of(good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 2)), S, K);
        PaperBook.Booked b = r.trades().get(0);
        assertTrue(b.valid(), b.checks().toString());
        assertEquals(PaperBook.TAKEN, b.bookStatus());
        assertEquals(2, b.bookLots());
        assertEquals(6.0, b.edgePts(), 0.05);
        assertTrue(b.cashAtExpiry() > 0 && b.cashAtExpiry() < b.recomputedNet());
        // the per-leg charges and exercise STT add up to the total the page shows
        assertEquals(3, b.legCharges().size());
        assertEquals(b.charges(), b.legCharges().values().stream().mapToDouble(Double::doubleValue).sum() + b.exerciseStt(), 0.05);
        assertEquals(b.trade().realizedNet(), b.recomputedNet(), 1);
        assertEquals("REVERSAL", b.kind());
        assertEquals(26000, b.strike());
    }

    @Test
    void sameStrikeAndExpiryAgainIsARepeatNotNewProfit() {
        PaperBook.Result r = PaperBook.run(List.of(good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 2),
                good(2, LocalDateTime.of(2026, 12, 3, 11, 5), 2), good(3, LocalDateTime.of(2026, 12, 4, 10, 0), 2)), S, K);
        assertEquals(1, ((java.util.Map<?, ?>) r.summary().get("counts")).get(PaperBook.TAKEN));
        assertEquals(2, ((java.util.Map<?, ?>) r.summary().get("counts")).get(PaperBook.REPEAT));
        double raw = (double) r.summary().get("rawRealized"), feasible = (double) r.summary().get("feasibleNet");
        assertEquals(raw / 3, feasible, 1);
    }

    @Test
    void marginCapsLotsAndThenRefuses() {
        // ₹5L at ₹70k a lot = 7 lots. 10 lots -> 7 taken partially; a different strike next -> no margin left
        PaperBook.Trade big = good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 10);
        PaperBook.Trade other = new PaperBook.Trade(2, "CONVERSION", "Reversal 26100 " + EXP, big.detectedAt(), big.executedAt().plusMinutes(1),
                700, 2, 2, 1000, 1000, "FILLED", big.legs());
        PaperBook.Result r = PaperBook.run(List.of(big, other), S, K);
        PaperBook.Booked first = r.trades().stream().filter(b -> b.trade().id() == 1).findFirst().orElseThrow();
        assertEquals(PaperBook.TAKEN_PARTIAL, first.bookStatus());
        assertEquals(7, first.bookLots());
        assertEquals(first.trade().realizedNet() * 0.7, first.bookNet(), 1);
        assertEquals(490_000, (double) r.summary().get("peakMargin"), 1);
    }

    @Test
    void marginComesBackAfterExpiry() {
        PaperBook.Trade a = good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 7);
        PaperBook.Trade b = new PaperBook.Trade(2, "CONVERSION", a.description(), a.detectedAt(), LocalDateTime.of(2026, 12, 30, 10, 0),
                700, 7, 7, 500, 500, "FILLED", a.legs());
        PaperBook.Result r = PaperBook.run(List.of(a, b), new PaperBook.Settings(500_000, 70_000, 65, 0.065, 1500, 1e9), K);
        // b is after a's expiry; it is not a repeat and margin is free again (b fails "before expiry" so it is INVALID, not REPEAT/NO_MARGIN)
        PaperBook.Booked bb = r.trades().stream().filter(x -> x.trade().id() == 2).findFirst().orElseThrow();
        assertEquals(PaperBook.INVALID, bb.bookStatus());
    }

    @Test
    void staleQuotesAndBadArithmeticAreFlagged() {
        PaperBook.Trade t = good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 2);
        PaperBook.Trade stale = new PaperBook.Trade(1, t.detector(), t.description(), t.detectedAt(), t.executedAt(), 700, 2, 2,
                t.expectedNet(), t.realizedNet(), "FILLED", t.legs().stream()
                .map(l -> new PaperBook.Leg(l.symbol(), l.buy(), l.future(), l.seen(), l.filled(), l.ageSeenMs(), 5000)).toList());
        assertFalse(PaperBook.check(stale, S, K).valid());
        PaperBook.Trade wrong = new PaperBook.Trade(1, t.detector(), t.description(), t.detectedAt(), t.executedAt(), 700, 2, 2,
                t.expectedNet(), t.realizedNet() + 5000, "FILLED", t.legs());
        assertFalse(PaperBook.check(wrong, S, K).valid());
        PaperBook.Trade night = good(1, LocalDateTime.of(2026, 12, 3, 16, 0), 2);
        assertFalse(PaperBook.check(night, S, K).valid());
    }

    @Test
    void missedTradesAreNotBooked() {
        PaperBook.Trade t = good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 2);
        PaperBook.Trade missed = new PaperBook.Trade(1, t.detector(), t.description(), t.detectedAt(), t.executedAt(), 700, 2, 0, 900, 0, "MISSED", t.legs());
        PaperBook.Result r = PaperBook.run(List.of(missed), S, K);
        assertEquals(PaperBook.NOT_FILLED, r.trades().get(0).bookStatus());
        assertEquals(0.0, (double) r.summary().get("feasibleNet"));
    }

    @Test
    void aGapThatOnlyPaysThroughInterestOnPremiumFailsTheCashCheck() {
        // 3 pts discounted edge at F-K = 200 with 26 days left: ~1 pt of it is interest on the premium received
        PaperBook.Booked b = PaperBook.check(good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 26000, 2, 3), S, K);
        assertTrue(b.recomputedNet() > 0);
        assertTrue(b.cashAtExpiry() < 0);
        assertFalse(b.valid());
    }

    @Test
    void aTradeThatFillsBelowTheMinimumIsNotCountedAndACutMustStillClearIt() {
        PaperBook.Settings min = new PaperBook.Settings(500_000, 70_000, 65, 0.065, 1500, 15, java.util.Map.of("CONVERSION", 1000.0));
        PaperBook.Trade small = good(1, LocalDateTime.of(2026, 12, 3, 11, 0), 26000, 1, 6);   // ~₹1 lot of 6 pts: under ₹1,000
        assertTrue(small.realizedNet() < 1000);
        PaperBook.Result r = PaperBook.run(List.of(small), min, K);
        assertEquals(PaperBook.BELOW_MIN, r.trades().get(0).bookStatus());
        assertEquals(0.0, (double) r.summary().get("feasibleNet"));
        // 10 lots clear ₹1,000 but only 1 lot of margin is left: that 1 lot would not, so it is refused
        PaperBook.Settings tight = new PaperBook.Settings(70_000, 70_000, 65, 0.065, 1500, 15, java.util.Map.of("CONVERSION", 1000.0));
        PaperBook.Trade big = good(2, LocalDateTime.of(2026, 12, 3, 11, 0), 26000, 10, 6);
        assertTrue(big.realizedNet() >= 1000);
        assertEquals(PaperBook.NO_MARGIN, PaperBook.run(List.of(big), tight, K).trades().get(0).bookStatus());
    }
}
