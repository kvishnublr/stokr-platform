package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TickFeedStatsTest {

    @Test
    void parsesVolumeOiAndVwapWithoutTouchingTheBook() {
        byte[] p = TickFeed.fullPacket(12345, 26010.5, 26010, 650, 26011, 975);
        ByteBuffer w = ByteBuffer.wrap(p);
        w.putInt(8, 65);            // last traded qty
        w.putInt(12, 2598765);      // avg traded price, paise
        w.putInt(16, 4_500_000);    // volume
        w.putInt(20, 300_000);      // total buy qty
        w.putInt(24, 280_000);      // total sell qty
        w.putInt(48, 12_000_000);   // OI
        ByteBuffer msg = TickFeed.message(List.of(p));
        Map<Long, TickFeed.Book> books = TickFeed.parse(msg.duplicate(), 1L);
        Map<Long, TickFeed.Stats> stats = TickFeed.parseStats(msg.duplicate(), 1L);
        assertEquals(26010.5, books.get(12345L).ltp(), 1e-9);
        assertEquals(26010, books.get(12345L).bid(), 1e-9);
        TickFeed.Stats s = stats.get(12345L);
        assertEquals(4_500_000, s.volume());
        assertEquals(12_000_000, s.oi());
        assertEquals(65, s.lastQty());
        assertEquals(25987.65, s.avgPrice(), 1e-9);
        assertEquals(300_000, s.totalBuyQty());
        assertEquals(280_000, s.totalSellQty());
        // short (index) packets carry no statistics
        ByteBuffer idx = ByteBuffer.allocate(32);
        idx.putInt(0, 256265);
        idx.putInt(4, 2600000);
        assertTrue(TickFeed.parseStats(TickFeed.message(List.of(idx.array())), 1L).isEmpty());
    }
}
