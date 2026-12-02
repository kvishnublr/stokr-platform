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

    final ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek().getValue() <= 5);
    final LocalDate expiry = LocalDate.of(2026, 12, 8); // Tuesday
    final LocalDateTime dayBefore = LocalDateTime.of(2026, 12, 7, 11, 0);
    // Shaped like the measured NIFTY 1-day corrections: near strikes ~1x, far wings much richer than the model.
    final SyntheticOptionModel fixed = new SyntheticOptionModel().withCorrection(Map.of(
            "1 day | ATM (<=0.3%)", 0.97, "1 day | 0.3-1% OTM", 0.99, "1 day | 1-2% OTM", 1.39, "1 day | 2-4% OTM", 4.0));

    @Test
    void bucketsAreNamedByDaysToExpiryAndMoneyness() {
        Contract nearOtm = new Contract("NIFTY", expiry, 26150, OptionType.CE);
        assertEquals("1 day | 0.3-1% OTM", SyntheticOptionModel.bucket(nearOtm, 26000, cal.tradingDaysTo(dayBefore.toLocalDate(), expiry)));
        assertTrue(fixed.corrected());
    }

    @Test
    void priceDoesNotJumpWhenTheIndexMovesAFewPoints() {
        // The 23,500 put sits right at the 2% boundary; a 10-point move used to triple its price.
        Contract put = new Contract("NIFTY", expiry, 23500, OptionType.PE);
        double before = fixed.quote(put, 23985, 18, dayBefore, cal).mid();
        double after = fixed.quote(put, 23975, 18, dayBefore, cal).mid();
        assertTrue(after < before * 1.15, before + " -> " + after);
    }

    @Test
    void furtherOutOfTheMoneyIsNeverDearer() {
        for (double spot = 23900; spot <= 24100; spot += 5) {
            for (int k = 23000; k < 23900; k += 50) {
                double far = fixed.quote(new Contract("NIFTY", expiry, k, OptionType.PE), spot, 18, dayBefore, cal).mid();
                double near = fixed.quote(new Contract("NIFTY", expiry, k + 50, OptionType.PE), spot, 18, dayBefore, cal).mid();
                assertTrue(far <= near + 0.06, "put " + k + " (" + far + ") > put " + (k + 50) + " (" + near + ") at " + spot);
            }
        }
    }
}
