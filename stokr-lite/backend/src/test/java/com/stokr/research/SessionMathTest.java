package com.stokr.research;

import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;
import com.stokr.mispricing.OptionCosts;
import com.stokr.research.SessionMath.*;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SessionMathTest {

    static final LocalDate EXP = LocalDate.of(2026, 12, 22);
    static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 18, 9, 20);
    static final OptionCosts K = OptionCosts.defaults();
    static final int LOT = 65;

    /** A market at spot S with every strike priced by Black-Scholes at 12% vol, spread 0.5% (at least 0.1). */
    static Mark mark(LocalDateTime t, double s) {
        Map<String, Q> legs = new HashMap<>();
        double y = SessionMath.years(t, EXP);
        for (int k = 24000; k <= 28000; k += 50)
            for (OptionType ty : OptionType.values()) {
                double p = Math.max(0.1, BlackScholes.price(s, k, y, SessionMath.RATE, 0.12, ty));
                double half = Math.max(0.05, p * 0.0025);
                legs.put(SessionMath.key(k, ty), new Q(p - half, p + half));
            }
        return new Mark(t, s, new Q(s + 40, s + 41), legs);
    }

    static List<Mark> path(double... spots) {
        List<Mark> m = new ArrayList<>();
        for (int i = 0; i < spots.length; i++) m.add(mark(T0.plusMinutes(15L * i), spots[i]));
        return m;
    }

    @Test
    void flatMarketLosesOnlyTheSpreadDecayAside() {
        // same minute twice: no time passes, so the only result is crossing the spread and charges
        Mark a = mark(T0, 26000);
        Result r = SessionMath.run(List.of(a, new Mark(T0.plusSeconds(1), 26000, a.fut(), a.legs())),
                SessionLedger.legs(26000, 0), EXP, LOT, K, Hedge.NONE, 15);
        assertTrue(r.ok());
        double spread = 0;
        for (OptionType ty : OptionType.values()) {
            Q q = a.legs().get(SessionMath.key(26000, ty));
            spread += q.ask() - q.bid();
        }
        assertEquals(-spread * LOT - r.charges(), r.pnl(), 1e-6);
        assertEquals(0, r.pnlMid(), 1e-6);
    }

    @Test
    void ironFlyLossIsCappedByItsWings() {
        int w = 300;
        Result r = SessionMath.run(path(26000, 26400, 26900, 27500), SessionLedger.legs(26000, w), EXP, LOT, K, Hedge.NONE, 15);
        assertTrue(r.ok());
        double design = (w - r.credit()) * LOT + r.charges();
        assertTrue(r.pnl() < 0);
        // closed before expiry, the deep in-the-money legs are bought/sold across their spread: a few points beyond the cap
        assertTrue(r.pnl() >= -design - 10 * LOT, r.pnl() + " vs design " + design);
        assertTrue(r.maxAdverse() <= r.pnl() + 1e-9);
    }

    @Test
    void futuresHedgeBuysAfterARallyAndCutsTheLoss() {
        List<Mark> p = path(26000, 26300, 26600, 26900, 27100);
        Result none = SessionMath.run(p, SessionLedger.legs(26000, 0), EXP, LOT, K, Hedge.NONE, 15);
        Result fut = SessionMath.run(p, SessionLedger.legs(26000, 0), EXP, LOT, K, Hedge.FUTLOT, 15);
        assertTrue(fut.maxFutLots() >= 1, "a short straddle deep in a rally should hold at least one long futures lot");
        assertTrue(fut.hedgePnl() > 0);
        assertTrue(fut.pnl() > none.pnl());
    }

    @Test
    void idealHedgeIsFreeAndFractional() {
        List<Mark> p = path(26000, 26100, 26050, 26200);
        Result r = SessionMath.run(p, SessionLedger.legs(26000, 300), EXP, LOT, K, Hedge.IDEAL, 15);
        assertTrue(r.ok());
        assertEquals(0, r.hedgeTrades());
        assertNotEquals(0, r.hedgePnl());
    }

    @Test
    void missingLegIsReportedNotGuessed() {
        Mark a = mark(T0, 26000);
        Map<String, Q> legs = new HashMap<>(a.legs());
        legs.remove(SessionMath.key(26300, OptionType.CE));
        Result r = SessionMath.run(List.of(new Mark(T0, 26000, a.fut(), legs), mark(T0.plusMinutes(5), 26000)),
                SessionLedger.legs(26000, 300), EXP, LOT, K, Hedge.NONE, 15);
        assertFalse(r.ok());
        assertTrue(r.reason().contains("entry"));
    }

    @Test
    void wingsRoundUpToAStrike() {
        assertEquals(0, SessionLedger.wing("STRADDLE", 230));
        assertEquals(250, SessionLedger.wing("FLY1", 230));
        assertEquals(500, SessionLedger.wing("FLY2", 230));
        assertEquals(100, SessionLedger.wing("FLY1", 20));
    }
}
