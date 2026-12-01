package com.stokr.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.stokr.core.cost.CostModel;
import com.stokr.core.data.TestAccess;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.live.TradeState;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.NfoSymbols;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Side;
import com.stokr.marketdata.MarketCalendar;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class DataParsingTest {

    private final ExpiryCalendar cal = new ExpiryCalendar(d ->
            d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d));

    @Test
    void kiteCandlesAreReadInIst() {
        List<Bar> bars = TestAccess.parseCandles("{\"status\":\"success\",\"data\":{\"candles\":["
                + "[\"2026-11-12T09:15:00+0530\",25100.5,25120,25090,25110.25,0],"
                + "[\"2026-11-12T09:16:00+0530\",25110.25,25130,25105,25125,1200]]}}");
        assertEquals(2, bars.size());
        assertEquals(LocalDateTime.of(2026, 11, 12, 9, 15), bars.get(0).time());
        assertEquals(25125, bars.get(1).close(), 1e-9);
        assertEquals(1200, bars.get(1).volume());
    }

    @Test
    void kiteQuoteDepthBecomesBidAsk() {
        var q = TestAccess.parseQuotes("{\"data\":{\"NFO:NIFTY26N1725500CE\":{\"last_price\":101.5,\"volume\":5000,\"oi\":120000,"
                + "\"ohlc\":{\"open\":90,\"high\":110,\"low\":88,\"close\":95},"
                + "\"depth\":{\"buy\":[{\"price\":101.2,\"quantity\":650}],\"sell\":[{\"price\":101.8,\"quantity\":325}]}}}}");
        var r = q.get("NFO:NIFTY26N1725500CE");
        assertEquals(101.2, r.bid(), 1e-9);
        assertEquals(101.8, r.ask(), 1e-9);
        assertEquals(110, r.high(), 1e-9);
    }

    @Test
    void nseSymbolsUseTheCalendarNotTheLastWeekRule() {
        assertEquals("NIFTY26N1725500CE",
                NfoSymbols.of(new Contract("NIFTY", LocalDate.of(2026, 11, 17), 25500, OptionType.CE), cal));
        // Holiday-shifted monthly expiry (24 Nov is a holiday): still the monthly symbol.
        assertEquals("BANKNIFTY26NOV61000PE",
                NfoSymbols.of(new Contract("BANKNIFTY", LocalDate.of(2026, 11, 23), 61000, OptionType.PE), cal));
        assertEquals("NFO:NIFTY26DEC26000CE",
                NfoSymbols.instrument(new Contract("NIFTY", LocalDate.of(2026, 12, 29), 26000, OptionType.CE), cal));
    }

    @Test
    void bhavcopyKeepsOnlyIndexOptionsWeTrade() throws Exception {
        String csv = "TradDt,BizDt,Sgmt,Src,FinInstrmTp,FinInstrmId,ISIN,TckrSymb,SctySrs,XpryDt,FininstrmActlXpryDt,StrkPric,OptnTp,"
                + "FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,LastPric,PrvsClsgPric,UndrlygPric,SttlmPric,OpnIntrst,ChngInOpnIntrst,"
                + "TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd,SsnId,NewBrdLotQty,Rmks,Rsvd1,Rsvd2,Rsvd3,Rsvd4\n"
                + "2026-11-12,2026-11-12,FO,NSE,IDO,1,,NIFTY,,2026-11-17,2026-11-17,25500.00,CE,X,100,120,90,110,110,95,25400,110,500000,0,"
                + "1000000,0,0,F1,65,,,,,\n"
                + "2026-11-12,2026-11-12,FO,NSE,STO,2,,RELIANCE,,2026-11-27,2026-11-27,1500.00,CE,X,10,12,9,11,11,9,1490,11,5,0,10,0,0,F1,500,,,,,\n";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            z.putNextEntry(new ZipEntry("x.csv"));
            z.write(csv.getBytes(StandardCharsets.UTF_8));
        }
        var rows = TestAccess.parseBhavcopy(bytes.toByteArray());
        assertEquals(1, rows.size());
        assertEquals("NIFTY", rows.get(0).symbol());
        assertEquals(110, rows.get(0).close(), 1e-9);
        assertEquals(1_000_000, rows.get(0).volume());
    }

    @Test
    void legacyBhavcopyIsReadAndUntradedOrFarStrikesDropped() throws Exception {
        String csv = "INSTRUMENT,SYMBOL,EXPIRY_DT,STRIKE_PR,OPTION_TYP,OPEN,HIGH,LOW,CLOSE,SETTLE_PR,CONTRACTS,VAL_INLAKH,OPEN_INT,CHG_IN_OI,TIMESTAMP,\n"
                + "OPTIDX,NIFTY,27-Jul-2023,19500,CE,120,130,100,110.5,110.5,2500,1000,30000,100,05-JUL-2023,\n"
                + "OPTIDX,NIFTY,27-Jul-2023,22000,CE,0,0,0,0.05,0.05,0,0,0,0,05-JUL-2023,\n"
                + "OPTIDX,NIFTY,28-Dec-2023,19500,PE,300,310,290,300,300,10,1,50,0,05-JUL-2023,\n"
                + "FUTIDX,NIFTY,27-Jul-2023,0,XX,19400,19500,19300,19450,19450,1000,1,1,1,05-JUL-2023,\n";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            z.putNextEntry(new ZipEntry("fo05JUL2023bhav.csv"));
            z.write(csv.getBytes(StandardCharsets.UTF_8));
        }
        var rows = TestAccess.parseBhavcopy(bytes.toByteArray());
        assertEquals(1, rows.size(), rows.toString());
        assertEquals(LocalDate.of(2023, 7, 5), rows.get(0).date());
        assertEquals(LocalDate.of(2023, 7, 27), rows.get(0).expiry());
        assertEquals("CE", rows.get(0).type());
        assertEquals(110.5, rows.get(0).close(), 1e-9);
    }

    @Test
    void openTradeSurvivesARestart() throws Exception {
        ObjectMapper om = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        ExitRules r = new ExitRules();
        r.priceStopBelow = 25000.0;
        r.exitsOnDailyClose = true;
        r.hardMaxLoss = 9000.0;
        r.timeExit = LocalTime.of(15, 10);
        r.maxLoss = 2500.0;
        Contract c = new Contract("NIFTY", LocalDate.of(2026, 11, 17), 25500, OptionType.CE);
        OpenTrade t = new OpenTrade("LV-1", new TradePlan("TREND_DEBIT_SPREAD", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(c, Side.BUY, 130), Leg.option(new Contract("NIFTY", c.expiry(), 25650, OptionType.CE), Side.SELL, 130)),
                r, 2500, "test", Map.of("lots", 2)), new double[]{120, 60}, LocalDateTime.of(2026, 11, 12, 10, 5), 55, false);
        t.peakPnl = 900;

        OpenTrade back = om.readValue(om.writeValueAsString(TradeState.of(t)), TradeState.class).toOpenTrade();
        assertEquals("LV-1", back.id);
        assertEquals(2, back.legs.size());
        assertEquals(Side.SELL, back.legs.get(1).side());
        assertEquals(25000.0, back.rules.priceStopBelow);
        assertEquals(LocalTime.of(15, 10), back.rules.timeExit);
        assertTrue(back.rules.exitsOnDailyClose);
        assertEquals(9000.0, back.rules.hardMaxLoss);
        assertEquals(900, back.peakPnl, 1e-9);
        assertEquals(t.entryTime, back.entryTime);
        assertEquals(t.netEntryPremium(), back.netEntryPremium(), 1e-9);
    }
}
