package com.stokr.etfmom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtfPaperBookTest {

    static EtfMomentumLab.Data data() {
        Map<String, TreeMap<LocalDate, Double>> s = new LinkedHashMap<>();
        double[] drift = {1.0005, 1.0007, 0.9998, 1.0004, 1.0006};
        for (int j = 0; j < 5; j++) {
            final double dr = drift[j];
            s.put(EtfData.SYMBOLS.get(j), EtfMomentumLabTest.series(400, i -> 100 * Math.pow(dr, i)));
        }
        return EtfMomentumLab.align(EtfData.SYMBOLS, s, EtfData.EQUITY);
    }

    @Test
    void startsOnItsFirstDayAndRebalancesMonthly() {
        EtfMomentumLab.Data d = data();
        EtfPaperBook b = new EtfPaperBook();
        b.name = "DUAL_TOP3";
        EtfMomentumLab.Params p = EtfPaperService.BOOKS.get(0);
        assertTrue(b.step(d, p, 300));
        assertEquals(d.dates().get(300), b.startedOn);
        assertEquals(3, b.target.size(), b.target.toString());
        assertTrue(b.target.stream().noneMatch(t -> t.startsWith("BANKBEES")), "the faller is left out");
        int rebalances = 0;
        for (int i = 301; i < 400; i++) if (b.step(d, p, i)) {
            rebalances++;
            assertTrue(d.dates().get(i).getMonthValue() != d.dates().get(i - 1).getMonthValue(), "only on a new month");
        }
        assertTrue(rebalances >= 3 && rebalances <= 5, "rebalances " + rebalances);
        assertFalse(b.step(d, p, 350), "an old day is ignored");
        assertEquals(100, b.equity.size());
        assertTrue(b.equity.get(99).value() > EtfMomentumLab.CAPITAL);
    }

    @Test
    void equalWeightHoldsAllFiveAndSurvivesJson() throws Exception {
        EtfMomentumLab.Data d = data();
        EtfPaperBook b = new EtfPaperBook();
        b.name = "EQUAL_WEIGHT";
        b.step(d, EtfPaperService.BOOKS.get(1), 300);
        for (String s : EtfData.SYMBOLS) assertTrue(b.qty(s) > 0, s);
        assertTrue(b.cash < 0.01 * EtfMomentumLab.CAPITAL);
        ObjectMapper om = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        EtfPaperBook c = om.readValue(om.writeValueAsString(b), EtfPaperBook.class);
        assertEquals(b.lots.size(), c.lots.size());
        assertEquals(b.lastDay, c.lastDay);
        assertEquals(b.equity.get(0), c.equity.get(0));
        c.step(d, EtfPaperService.BOOKS.get(1), 301);
        assertEquals(2, c.equity.size());
        assertEquals(List.of(5), List.of(c.target.size()));
    }
}
