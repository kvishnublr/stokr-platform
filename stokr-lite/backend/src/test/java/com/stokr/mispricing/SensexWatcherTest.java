package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SensexWatcherTest {

    @Test
    void picksOnlySensexOptionsExpiringThatDay() {
        String csv = """
                instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange
                211111,825,SENSEX25DEC85000CE,"SENSEX",0,2026-12-10,85000,0.05,20,CE,BFO-OPT,BFO
                211112,826,SENSEX25DEC85000PE,"SENSEX",0,2026-12-10,85000,0.05,20,PE,BFO-OPT,BFO
                211113,827,SENSEX25DEC1785000CE,"SENSEX",0,2026-12-17,85000,0.05,20,CE,BFO-OPT,BFO
                211114,828,BANKEX25DEC60000CE,"BANKEX",0,2026-12-10,60000,0.05,30,CE,BFO-OPT,BFO
                211115,829,SENSEX25DECFUT,"SENSEX",0,2026-12-29,0,0.05,20,FUT,BFO-FUT,BFO
                """;
        List<SensexWatcher.Opt> o = SensexWatcher.parse(csv, LocalDate.of(2026, 12, 10));
        assertEquals(2, o.size());
        assertEquals(85000, o.get(0).strike());
        assertEquals("CE", o.get(0).type());
        assertEquals(20, o.get(0).lot());
        assertEquals(211112L, o.get(1).token());
    }
}
