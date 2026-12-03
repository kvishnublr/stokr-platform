package com.stokr.zerodha;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ZerodhaAccountTest {

    @Test
    void ownExpiryAtSixIstIsKept() {
        ZerodhaAccount a = new ZerodhaAccount();
        a.setTokenExpiry(Instant.parse("2026-12-04T00:30:00Z")); // 06:00 IST
        assertEquals(Instant.parse("2026-12-04T00:30:00Z"), a.effectiveExpiry());
    }

    @Test
    void legacyPlus24hExpiryIsCappedAtNextSixIst() {
        ZerodhaAccount a = new ZerodhaAccount();
        a.setTokenExpiry(Instant.parse("2026-12-04T04:00:06Z")); // login 03 Dec 09:30 IST + 24h
        assertEquals(Instant.parse("2026-12-04T00:30:00Z"), a.effectiveExpiry()); // dies 04 Dec 06:00 IST
    }

    @Test
    void legacyLoginBeforeSixDiesSameMorning() {
        ZerodhaAccount a = new ZerodhaAccount();
        a.setTokenExpiry(Instant.parse("2026-12-04T23:00:00Z")); // 05 Dec 04:30 IST = login 04 Dec 04:30 IST + 24h
        assertEquals(Instant.parse("2026-12-04T00:30:00Z"), a.effectiveExpiry()); // 04 Dec 06:00 IST, the first 06:00 after the login
    }
}
