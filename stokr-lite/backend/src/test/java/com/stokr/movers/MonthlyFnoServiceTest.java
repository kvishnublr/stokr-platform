package com.stokr.movers;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MonthlyFnoServiceTest {

    @Test
    void selectsTargetMonthlyExpiryInSweetSpotWindow() {
        List<LocalDate> exps = List.of(
                LocalDate.of(2026, 12, 29),
                LocalDate.of(2027, 1, 25),
                LocalDate.of(2027, 2, 23)
        );
        LocalDate picked = MonthlyFnoService.pickTargetMonthlyExpiry(exps, LocalDate.of(2026, 12, 28));
        assertEquals(LocalDate.of(2027, 1, 25), picked);
    }

    @Test
    void intrinsicPayoffCorrectForCallAndPut() {
        assertEquals(150.0, MonthlyFnoService.intrinsic(25150.0, 25000.0, "CE"), 1e-6);
        assertEquals(0.0, MonthlyFnoService.intrinsic(24800.0, 25000.0, "CE"), 1e-6);
        assertEquals(200.0, MonthlyFnoService.intrinsic(24800.0, 25000.0, "PE"), 1e-6);
        assertEquals(0.0, MonthlyFnoService.intrinsic(25200.0, 25000.0, "PE"), 1e-6);
    }
}
