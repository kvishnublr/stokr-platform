package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryWatchersTest {

    static final String BFO = """
            instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange
            211111,825,SENSEX25DEC85000CE,"SENSEX",0,2026-12-10,85000,0.05,20,CE,BFO-OPT,BFO
            211112,826,SENSEX25DEC85000PE,"SENSEX",0,2026-12-10,85000,0.05,20,PE,BFO-OPT,BFO
            211113,827,SENSEX25DEC1785000CE,"SENSEX",0,2026-12-17,85000,0.05,20,CE,BFO-OPT,BFO
            211114,828,BANKEX25DEC60000CE,"BANKEX",0,2026-12-10,60000,0.05,30,CE,BFO-OPT,BFO
            211115,829,SENSEX25DECFUT,"SENSEX",0,2026-12-29,0,0.05,20,FUT,BFO-FUT,BFO
            """;

    @Test
    void picksOnlyThatIndexsOptionsExpiringThatDay() {
        List<ExpiryWatchers.Opt> o = ExpiryWatchers.parse(BFO, "SENSEX", "BFO", LocalDate.of(2026, 12, 10));
        assertEquals(2, o.size());
        assertEquals(85000, o.get(0).strike());
        assertEquals(20, o.get(0).lot());
        assertEquals(1, ExpiryWatchers.parse(BFO, "BANKEX", "BFO", LocalDate.of(2026, 12, 10)).size());
        assertEquals(0, ExpiryWatchers.parse(BFO, "SENSEX", "NFO", LocalDate.of(2026, 12, 10)).size());
    }

    @Test
    void findsTheIndexTokenInTheExchangeList() {
        String nse = """
                instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange
                260105,1016,NIFTY BANK,"NIFTY BANK",0,,0,0,0,EQ,INDICES,NSE
                256265,1001,NIFTY 50,"NIFTY 50",0,,0,0,0,EQ,INDICES,NSE
                """;
        assertEquals("260105", ExpiryWatchers.indexToken(nse, "NIFTY BANK"));
        assertNull(ExpiryWatchers.indexToken(nse, "NIFTY FIN SERVICE"));
    }
}
