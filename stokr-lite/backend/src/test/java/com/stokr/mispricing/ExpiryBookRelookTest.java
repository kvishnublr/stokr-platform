package com.stokr.mispricing;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryBookRelookTest {

    private static ExpiryBook.Candidate at(LocalDateTime t) {
        return new ExpiryBook.Candidate(null, t, "X", true, 26000, "CE", 50, 1, 65, 26010.0);
    }

    @Test
    void skippedOptionIsLookedAtAgainAfterTheWait() {
        ExpiryBook.DayState st = new ExpiryBook.DayState();
        LocalDateTime t = LocalDateTime.of(2026, 12, 22, 15, 10, 0);
        assertFalse(st.waiting(at(t), 60));
        st.skippedAt.put(ExpiryBook.key(at(t)), t);
        assertTrue(st.waiting(at(t.plusSeconds(30)), 60));
        assertFalse(st.waiting(at(t.plusSeconds(60)), 60));
        assertTrue(st.waiting(at(t.plusMinutes(5)), 0), "0 = first sighting only");
        st.seen.add(ExpiryBook.key(at(t)));
        assertTrue(st.waiting(at(t.plusMinutes(5)), 60), "bought options are never bought twice");
    }

    @Test
    void minuteVolMeasuresTheIndexPath() {
        List<Bar> bs = new ArrayList<>();
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 22, 14, 50);
        double px = 26000;
        for (int i = 0; i < 20; i++) {
            bs.add(new Bar(t0.plusMinutes(i), px, px, px, px, 0));
            px *= i % 2 == 0 ? 1.001 : 1 / 1.001;
        }
        assertEquals(0.001, ExpiryBook.minuteVol(bs, t0.plusMinutes(20)), 1e-5);
        assertTrue(Double.isNaN(ExpiryBook.minuteVol(bs, t0.plusMinutes(3))), "too few minutes");
    }
}
