package com.stokr.core.data;

import com.stokr.core.model.Bar;

import java.util.List;
import java.util.Map;

/** Exposes package-private parsers to tests in other packages. */
public final class TestAccess {

    private TestAccess() {}

    public static List<Bar> parseCandles(String json) {
        return new KiteHistoricalClient(null).parse(json);
    }

    public static Map<String, KiteQuoteClient.Raw> parseQuotes(String json) {
        return new KiteQuoteClient(null).parse(json);
    }

    public static List<MarketDataStore.BhavRow> parseBhavcopy(byte[] zip) throws Exception {
        return BhavcopyLoader.parse(zip);
    }
}
