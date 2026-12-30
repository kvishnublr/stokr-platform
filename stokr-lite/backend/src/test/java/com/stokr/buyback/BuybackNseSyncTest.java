package com.stokr.buyback;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class BuybackNseSyncTest {

    @Test
    void detectsBuybackSubjectsAndSkipsClosures() {
        assertTrue(BuybackNseSync.isBuybackSubject("Buy Back"));
        assertTrue(BuybackNseSync.isBuybackSubject("Buyback of Equity Shares"));
        assertFalse(BuybackNseSync.isBuybackSubject("Interim Dividend - Rs 5 Per Share"));

        assertTrue(BuybackNseSync.isBuybackAnnouncement("Public Announcement - Buyback of Shares",
                "Sudarshan Chemical Industries Limited has informed the Exchange about public Announcement - Buyback of Shares"));
        assertFalse(BuybackNseSync.isBuybackAnnouncement("Closure of Buy Back",
                "Atul Limited has informed the Exchange regarding Closure of Buy Back"));
        assertFalse(BuybackNseSync.isBuybackAnnouncement("Post Buyback Public Announcement",
                "Man Infraconstruction Limited post buyback announcement"));
        assertFalse(BuybackNseSync.isBuybackAnnouncement("Buyback",
                "Dhampur Bio Organics Limited Undertaking to NSE regarding Buy Back"));
    }

    @Test
    void parsesNseDateFormats() {
        assertEquals(LocalDate.of(2026, 12, 29), BuybackNseSync.parseNseDate("29-Dec-2026 15:09:40"));
        assertEquals(LocalDate.of(2027, 1, 5), BuybackNseSync.parseNseDate("05-Jan-2027"));
        assertNull(BuybackNseSync.parseNseDate("-"));
        assertNull(BuybackNseSync.parseNseDate(""));
    }
}
