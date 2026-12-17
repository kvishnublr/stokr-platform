package com.stokr.research;

import com.stokr.research.PostDropMath.Bar;
import com.stokr.research.PostDropMath.Row;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PostDropMathTest {

    static final LocalDate D0 = LocalDate.of(2026, 11, 2);

    static List<LocalDate> days(int n) {
        List<LocalDate> d = new ArrayList<>();
        for (LocalDate x = D0; d.size() < n; x = x.plusDays(1)) if (x.getDayOfWeek().getValue() <= 5) d.add(x);
        return d;
    }

    static NavigableMap<LocalDate, Bar> flat(List<LocalDate> days, double px, long vol) {
        NavigableMap<LocalDate, Bar> m = new TreeMap<>();
        for (LocalDate d : days) m.put(d, new Bar(d, px, px, px, px, vol));
        return m;
    }

    @Test
    void variantsByVolume() {
        assertEquals("QUIET", PostDropMath.variant(1.5));
        assertEquals("MID", PostDropMath.variant(2.0));
        assertEquals("LOUD", PostDropMath.variant(4.0));
    }

    @Test
    void deliveryCharges() {
        // Rs 40k in, Rs 40k out: STT 80, stamp 6, exchange 2.376, SEBI 0.08, GST 18% of those two, DP 15.93
        double exch = 0.0000297 * 80_000, sebi = 0.000001 * 80_000;
        assertEquals(80 + 6 + exch + sebi + 0.18 * (exch + sebi) + 15.93, PostDropMath.charges(40_000, 40_000), 1e-9);
    }

    /** A stock that falls 6% on 3x volume on day 25, then rises; entry next open, exit 3rd day close. */
    @Test
    void midSignalEntersNextOpenAndExitsOnThirdDayClose() {
        List<LocalDate> ds = days(32);
        NavigableMap<LocalDate, Bar> mkt = flat(ds, 300, 1);
        NavigableMap<LocalDate, Bar> s = flat(ds, 100, 1000);
        LocalDate sig = ds.get(25);
        s.put(sig, new Bar(sig, 100, 100, 94, 94, 3000));
        s.put(ds.get(26), new Bar(ds.get(26), 93, 95, 92, 95, 1000));
        s.put(ds.get(27), new Bar(ds.get(27), 95, 97, 95, 96, 1000));
        s.put(ds.get(28), new Bar(ds.get(28), 96, 98, 96, 97, 1000));
        for (int i = 29; i < 32; i++) s.put(ds.get(i), new Bar(ds.get(i), 97, 97, 97, 97, 1000));
        Map<LocalDate, Set<String>> u = new TreeMap<>();
        for (LocalDate d : ds) u.put(d, Set.of("ABC"));
        List<Row> rows = PostDropMath.replay(Map.of("ABC", s), u, mkt, ds, ds.get(20));
        assertEquals(1, rows.size());
        Row r = rows.get(0);
        assertEquals("MID", r.variant());
        assertTrue(r.inPortfolio());
        assertEquals("CLOSED", r.status());
        assertEquals(ds.get(26), r.entryDay());
        assertEquals(93 * 1.0005, r.entryPrice(), 1e-9);
        assertEquals(ds.get(28), r.exitDay());
        assertEquals(97 * 0.9995, r.exitPrice(), 1e-9);
        assertEquals("TIME", r.exitReason());
        assertEquals((int) Math.floor(40_000 / (93 * 1.0005)), r.qty());
        assertEquals(r.gross() - r.charges(), r.net(), 1e-9);
    }

    @Test
    void catastropheStopExitsNextOpen() {
        List<LocalDate> ds = days(32);
        NavigableMap<LocalDate, Bar> mkt = flat(ds, 300, 1);
        NavigableMap<LocalDate, Bar> s = flat(ds, 100, 1000);
        LocalDate sig = ds.get(25);
        s.put(sig, new Bar(sig, 100, 100, 94, 94, 3000));
        s.put(ds.get(26), new Bar(ds.get(26), 94, 94, 75, 78, 1000));   // closes 17% below entry
        s.put(ds.get(27), new Bar(ds.get(27), 76, 80, 70, 79, 1000));
        Map<LocalDate, Set<String>> u = new TreeMap<>();
        for (LocalDate d : ds) u.put(d, Set.of("ABC"));
        Row r = PostDropMath.replay(Map.of("ABC", s), u, mkt, ds, ds.get(20)).get(0);
        assertEquals("STOP", r.exitReason());
        assertEquals(ds.get(27), r.exitDay());
        assertEquals(76 * 0.9995, r.exitPrice(), 1e-9);
        assertTrue(r.net() < -7000);
    }

    @Test
    void marketWideFallIsNotASignalAndCapacityIsRespected() {
        List<LocalDate> ds = days(32);
        LocalDate sig = ds.get(25);
        NavigableMap<LocalDate, Bar> mkt = flat(ds, 300, 1);
        mkt.put(sig, new Bar(sig, 300, 300, 279, 279, 1));                // market -7%
        Map<String, NavigableMap<LocalDate, Bar>> bars = new HashMap<>();
        Map<LocalDate, Set<String>> u = new TreeMap<>();
        Set<String> names = new HashSet<>();
        for (int k = 0; k < 6; k++) {
            NavigableMap<LocalDate, Bar> s = flat(ds, 100, 1000);
            s.put(sig, new Bar(sig, 100, 100, 92, 92, 3000));              // -8%: only -1% vs the market
            bars.put("S" + k, s);
            names.add("S" + k);
        }
        for (LocalDate d : ds) u.put(d, names);
        assertTrue(PostDropMath.replay(bars, u, mkt, ds, ds.get(20)).isEmpty());

        mkt.put(sig, new Bar(sig, 300, 300, 300, 300, 1));                // flat market: all six signal
        List<Row> rows = PostDropMath.replay(bars, u, mkt, ds, ds.get(20));
        assertEquals(6, rows.size());
        assertEquals(PostDropMath.MAX_OPEN, rows.stream().filter(Row::inPortfolio).count());
    }

    @Test
    void ineligibleStocksAreIgnored() {
        List<LocalDate> ds = days(32);
        NavigableMap<LocalDate, Bar> s = flat(ds, 100, 1000);
        s.put(ds.get(25), new Bar(ds.get(25), 100, 100, 90, 90, 3000));
        Map<LocalDate, Set<String>> u = new TreeMap<>();
        for (LocalDate d : ds) u.put(d, Set.of("OTHER"));
        assertTrue(PostDropMath.replay(Map.of("ABC", s), u, flat(ds, 300, 1), ds, ds.get(20)).isEmpty());
    }

    @Test
    void verdictCollectsFirst() {
        assertTrue(PostDropMath.verdict(List.of()).get("verdict").toString().startsWith("COLLECTING"));
    }
}
