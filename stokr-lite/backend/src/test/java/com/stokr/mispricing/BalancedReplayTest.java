package com.stokr.mispricing;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BalancedReplayTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final LocalDate D = LocalDate.of(2026, 12, 8);

    static ExpiryStudy.Item item(int min, String desc, boolean buy, int strike, String type, double price, int lots) {
        return new ExpiryStudy.Item(D, D.atTime(15, min), desc, buy, strike, type, price, lots, 26000);
    }

    @Test
    void exposureFollowsMoneynessAtEntry() {
        ExpiryStudy.Item put = item(10, "Buy 26100 PE", true, 26100, "PE", 100, 1);
        assertEquals(-65, ExpiryStudy.exposurePerLot(put, 26000, 65), 1e-9);    // deep in the money put: loses as settlement rises
        ExpiryStudy.Item call = item(10, "Buy 26100 CE", true, 26100, "CE", 1, 1);
        assertEquals(0, ExpiryStudy.exposurePerLot(call, 26000, 65), 1e-9);     // far out of the money: no exposure
        assertEquals(32.5, ExpiryStudy.exposurePerLot(call, 26100, 65), 1e-9);  // at the money: half
    }

    @Test
    void puts_beyondTheCapAreCutAndAnOffsettingCallIsTaken() {
        List<ExpiryStudy.Item> items = List.of(
                item(10, "Buy 26100 PE", true, 26100, "PE", 100, 10),
                item(11, "Buy 26150 PE", true, 26150, "PE", 150, 10),
                item(12, "Buy 25900 CE", true, 25900, "CE", 100, 10));
        List<ExpiryStudy.Booked> plain = ExpiryStudy.replay(items, 5_00_000, 0.14, 65, LocalTime.of(15, 10), LocalTime.of(15, 20), true, K);
        List<ExpiryStudy.Booked> bal = ExpiryStudy.replayBalanced(items, 5_00_000, 0.14, 65, LocalTime.of(15, 10), LocalTime.of(15, 20),
                true, 650, it -> 26000, K);
        assertEquals(10, plain.get(0).lots());
        assertEquals(10, bal.get(0).lots());            // -650/pt: exactly at the cap
        assertEquals(0, bal.get(1).lots());             // more puts would lean further
        assertEquals("skipped (book already leans this way)", bal.get(1).note());
        assertEquals(10, bal.get(2).lots());            // the call brings it back to zero
        double expo = 0;
        for (ExpiryStudy.Booked b : bal) expo += b.lots() * ExpiryStudy.exposurePerLot(b.item(), 26000, 65);
        assertEquals(0, expo, 1e-9);
    }

    @Test
    void projectionUsesOnlyFinishedMinutes() {
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            double c = 26000 + i;   // 14:50 + i
            bars.add(new Bar(LocalDateTime.of(2026, 12, 8, 14, 50).plusMinutes(i), c, c, c, c, 0));
        }
        // at 15:10:30: minutes 15:00..15:09 closed (26010..26019), latest 26019 for the other 20
        double expected = ((26010 + 26019) * 5.0 + 20 * 26019) / 30;
        assertEquals(expected, MispricingController.projectedSettlement(bars, LocalTime.of(15, 10, 30), 0), 1e-9);
    }
}
