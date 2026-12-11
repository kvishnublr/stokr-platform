package com.stokr.mispricing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class ReversalReturnTest {

    @Test
    void annualReturnOnBlockedMargin() {
        // 4 Dec 09:48 to 29 Dec 15:30 is about 25.2 days: ₹471 per lot on ₹75,000 is about 9% a year, below a 10% bar
        double r = PaperPositions.annualReturn(471, 75000, LocalDateTime.of(2026, 12, 4, 9, 48), LocalDate.of(2026, 12, 29));
        assertEquals(0.091, r, 0.002);
        assertTrue(r < 0.10);
        // same cash locked over 5 days is worth taking
        assertTrue(PaperPositions.annualReturn(471, 75000, LocalDateTime.of(2026, 12, 24, 9, 30), LocalDate.of(2026, 12, 29)) > 0.40);
    }
}
