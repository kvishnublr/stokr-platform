package com.stokr.arbitrage;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IndexInstrumentsTest {

    @Test
    void parsesIndexOptionsAndFuturesOnly() {
        String csv = "instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange\n"
                + "1,1,NIFTY26D0826000CE,\"NIFTY\",0,2026-12-08,26000,0.05,65,CE,NFO-OPT,NFO\n"
                + "2,2,NIFTY26D0826000PE,\"NIFTY\",0,2026-12-08,26000,0.05,65,PE,NFO-OPT,NFO\n"
                + "3,3,NIFTY26DECFUT,\"NIFTY\",0,2026-12-29,0,0.1,65,FUT,NFO-FUT,NFO\n"
                + "4,4,NIFTY26D0126000CE,\"NIFTY\",0,2026-12-01,26000,0.05,65,CE,NFO-OPT,NFO\n"   // expired
                + "5,5,RELIANCE26DECFUT,\"RELIANCE\",0,2026-12-29,0,0.1,500,FUT,NFO-FUT,NFO\n"; // a stock
        List<KiteInstruments.IndexDerivative> d = KiteInstruments.parseIndex(csv, LocalDate.of(2026, 12, 3));
        assertEquals(3, d.size());
        assertEquals("CE", d.get(0).type());
        assertEquals(26000, d.get(0).strike());
        assertEquals(65, d.get(0).lotSize());
        assertEquals(1, d.get(0).token());
        assertEquals("FUT", d.get(2).type());
        assertEquals("NIFTY", d.get(2).name());
    }
}
