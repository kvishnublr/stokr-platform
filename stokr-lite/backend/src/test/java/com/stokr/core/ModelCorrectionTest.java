package com.stokr.core;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Contract;
import com.stokr.core.model.OptionType;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelCorrectionTest {

    @Test
    void correctionScalesOnlyItsBucket() {
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek().getValue() <= 5);
        LocalDate expiry = LocalDate.of(2026, 12, 8); // Tuesday
        LocalDateTime dayBefore = LocalDateTime.of(2026, 12, 7, 11, 0);
        Contract nearOtm = new Contract("NIFTY", expiry, 26150, OptionType.CE); // ~0.6% OTM at 26000
        Contract farOtm = new Contract("NIFTY", expiry, 26700, OptionType.CE);  // ~2.7% OTM
        assertEquals("1 day | 0.3-1% OTM", SyntheticOptionModel.bucket(nearOtm, 26000, cal.tradingDaysTo(dayBefore.toLocalDate(), expiry)));

        SyntheticOptionModel raw = new SyntheticOptionModel();
        SyntheticOptionModel fixed = raw.withCorrection(Map.of("1 day | 0.3-1% OTM", 0.8));
        assertTrue(fixed.corrected());
        double a = raw.quote(nearOtm, 26000, 14, dayBefore, cal).mid(), b = fixed.quote(nearOtm, 26000, 14, dayBefore, cal).mid();
        assertEquals(a * 0.8, b, 0.06);
        assertEquals(raw.quote(farOtm, 26000, 14, dayBefore, cal).mid(), fixed.quote(farOtm, 26000, 14, dayBefore, cal).mid(), 1e-9);
    }
}
