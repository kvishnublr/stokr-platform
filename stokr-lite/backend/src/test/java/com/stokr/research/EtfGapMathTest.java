package com.stokr.research;

import com.stokr.research.EtfGapMath.Book;
import com.stokr.research.EtfGapMath.Event;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtfGapMathTest {

    static final LocalDateTime D = LocalDateTime.of(2026, 12, 18, 0, 0);

    /** A fresh book at hh:mm with 5 levels of `qty` each, one tick (0.01) apart. */
    static Book book(int hh, int mm, double bid, double ask, long qty) {
        LocalDateTime m = D.withHour(hh).withMinute(mm);
        double[] bp = new double[5], ap = new double[5];
        long[] bq = new long[5], aq = new long[5];
        for (int i = 0; i < 5; i++) {
            bp[i] = bid - 0.01 * i;
            ap[i] = ask + 0.01 * i;
            bq[i] = qty;
            aq[i] = qty;
        }
        return new Book(m, m.plusSeconds(37), m.plusSeconds(36), m.plusSeconds(30), bp, bq, ap, aq);
    }

    @Test
    void staleAndAsynchronousQuotesAreRejected() {
        Book ok = book(10, 0, 100, 100.02, 10_000);
        assertNull(EtfGapMath.stale(ok));
        Book old = new Book(ok.minute(), ok.fetched(), ok.fetched().minusSeconds(30), ok.lastTrade(), ok.bidPx(), ok.bidQty(), ok.askPx(), ok.askQty());
        assertTrue(EtfGapMath.stale(old).contains("older"));
        Book noTrade = new Book(ok.minute(), ok.fetched(), ok.exch(), ok.fetched().minusMinutes(5), ok.bidPx(), ok.bidQty(), ok.askPx(), ok.askQty());
        assertTrue(EtfGapMath.stale(noTrade).contains("no trade"));
        Book other = new Book(ok.minute(), ok.fetched(), ok.exch().minusSeconds(6), ok.lastTrade(), ok.bidPx(), ok.bidQty(), ok.askPx(), ok.askQty());
        assertNull(EtfGapMath.stale(other));
        assertEquals("asynchronous quotes", EtfGapMath.stale(ok, other));
        assertEquals("spread too wide", EtfGapMath.stale(book(10, 0, 100, 101, 10)));
    }

    @Test
    void depthWalkAndPartialFill() {
        Book b = book(10, 0, 100, 100.02, 100);
        EtfGapMath.Fill f = EtfGapMath.walk(b.askPx(), b.askQty(), 250);
        assertTrue(f.complete());
        assertEquals((100 * 100.02 + 100 * 100.03 + 50 * 100.04) / 250, f.avg(), 1e-9);
        EtfGapMath.Fill p = EtfGapMath.walk(b.askPx(), b.askQty(), 600);
        assertFalse(p.complete());
        assertEquals(500, p.qty());
    }

    @Test
    void chargesFollowZerodhaIntradaySchedule() {
        // Rs 1L sell of an equity ETF: brokerage 20, STT 25, exchange 2.97, SEBI 0.1, GST 0.18*(23.07)
        assertEquals(20 + 25 + 2.97 + 0.1 + 0.18 * (20 + 2.97 + 0.1), EtfGapMath.charges(100_000, false, true), 1e-6);
        // gold ETF: no STT; buy adds stamp 3
        assertEquals(20 + 3 + 2.97 + 0.1 + 0.18 * (20 + 2.97 + 0.1), EtfGapMath.charges(100_000, true, false), 1e-6);
        assertTrue(EtfGapMath.roundTripBps(true) > EtfGapMath.roundTripBps(false));
    }

    /** A day where B dips 0.6% below its usual ratio at 10:00 and recovers at 10:05. */
    static List<Book[]> dipDay(long depth) {
        List<Book[]> day = new ArrayList<>();
        for (int m = 0; m < 60; m++) {
            int hh = 9 + (20 + m) / 60, mm = (20 + m) % 60;
            double b = (hh == 9 && mm >= 40 && mm <= 44) ? 99.4 : 100;
            day.add(new Book[]{book(hh, mm, 100, 100.01, depth), book(hh, mm, b, b + 0.01, depth)});
        }
        return day;
    }

    @Test
    void tradesAtNextMinuteAndExitsWhenRatioReverts() {
        List<Event> ev = EtfGapMath.day(dipDay(5_000), 1.0, false);
        Event e = ev.stream().filter(x -> x.status().equals("TRADED")).findFirst().orElseThrow();
        assertEquals("LONG_B", e.side());
        assertEquals(D.withHour(9).withMinute(40), e.signal());
        assertEquals(D.withHour(9).withMinute(41), e.entry());      // filled one minute after the signal
        assertEquals("REVERTED", e.exitReason());
        assertTrue(e.exit().isAfter(D.withHour(9).withMinute(44)));
        assertTrue(e.gross() > 0);
        assertTrue(e.net() < e.gross());
        assertEquals(e.gross() - e.charges(), e.net(), 1e-9);
    }

    @Test
    void thinBookIsNotFillable() {
        List<Event> ev = EtfGapMath.day(dipDay(50), 1.0, false);
        assertTrue(ev.stream().anyMatch(x -> x.status().equals("NOT_FILLABLE")));
        assertTrue(ev.stream().noneMatch(x -> x.status().equals("TRADED")));
    }

    @Test
    void noBaselineNoSignals() {
        assertTrue(EtfGapMath.day(dipDay(5_000), Double.NaN, false).isEmpty());
        assertTrue(Double.isNaN(EtfGapMath.baseline(dipDay(5_000))));   // fewer than 200 minutes
    }

    @Test
    void verdictCollectsUntilEnoughDays() {
        assertTrue(EtfGapMath.verdict(List.of(), List.of(), 0, 0, 0, 3).get("verdict").toString().startsWith("COLLECTING"));
    }

    @Test
    void amfiNavLinesAreParsed() {
        String body = "Scheme Code;ISIN Div Payout/ ISIN Growth;ISIN Div Reinvestment;Scheme Name;Net Asset Value;Date\r\n\r\n"
                + "Open Ended Schemes(Other Scheme - Index Funds)\r\n\r\nSome Mutual Fund\r\n\r\n"
                + "100001;INF000A01AB1;-;Example ETF Nifty 50 BeES;296.1234;17-Dec-2026\r\n"
                + "100002;INF000A01AB2;-;Example Flexi Cap Fund - Growth;55.5;17-Dec-2026\r\n"
                + "100003;INF000A01AB3;-;Example Gold Exchange Traded Fund;N.A.;17-Dec-2026\r\n";
        List<Object[]> rows = EtfGapRecorder.parseNav(body);
        assertEquals(1, rows.size());
        assertEquals("100001", rows.get(0)[1]);
        assertEquals(296.1234, (double) rows.get(0)[4], 1e-9);
    }

    @Test
    void amfiNavLayoutWithPlanAndOption() {
        String body = "Scheme Code;ISIN Div Payout/ ISIN Growth;ISIN Div Reinvestment;Scheme Name;Plan;Option;Net Asset Value;Date\r\n"
                + "Open Ended Schemes(Other Scheme - Index Funds)\r\n"
                + "100001;INF000A01AB1;-;Example ETF Nifty 50 BeES;-;-;296.1234;16-Dec-2026\r\n"
                + "100002;INF000A01AB2;-;Example Fund;Direct Plan;Growth Option;31.7;16-Dec-2026\r\n";
        List<Object[]> rows = EtfGapRecorder.parseNav(body);
        assertEquals(1, rows.size());
        assertEquals("Example ETF Nifty 50 BeES", rows.get(0)[3]);
        assertEquals(296.1234, (double) rows.get(0)[4], 1e-9);
    }
}
