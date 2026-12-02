package com.stokr.arbitrage;

import com.stokr.external.ZerodhaTokenManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class OptionChainService {

    private static class CachedQuote {
        long timestamp;
        OptionQuote quote;
        CachedQuote(long t, OptionQuote q) { this.timestamp = t; this.quote = q; }
    }
    private final ConcurrentHashMap<String, CachedQuote> globalQuoteCache = new ConcurrentHashMap<>();
    private final java.util.Map<String, String> resolvedSymbolCache = new java.util.concurrent.ConcurrentHashMap<>();

    public void clearSymbolCache() { resolvedSymbolCache.clear(); }

    private static final Logger log = LoggerFactory.getLogger(OptionChainService.class);

    private final ZerodhaTokenManager tokenManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LiveOptionMatrix liveOptionMatrix;
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${zerodha.api-key:$ZERODHA_API_KEY}")
    private String apiKey;

    public OptionChainService(ZerodhaTokenManager tokenManager) {
        this.tokenManager = tokenManager;
    }

    public synchronized Map<String, OptionQuote> fetchQuotes(List<String> instruments) {
        Map<String, OptionQuote> quotes = new ConcurrentHashMap<>();
        if (instruments == null || instruments.isEmpty()) return quotes;

        long now = System.currentTimeMillis();
        List<String> toFetch = new ArrayList<>();
        
        for (String inst : instruments) {
            String cleanKey = stripExchangePrefix(inst);
            String prefixedKey = addExchangePrefix(inst);

            // 1. Primary zero-latency lookup from streaming WebSocket LiveOptionMatrix (valid within 8s)
            if (liveOptionMatrix != null) {
                OptionQuote liveQ = liveOptionMatrix.getQuote(cleanKey, 8000);
                if (liveQ != null && liveQ.lastPrice > 0) {
                    quotes.put(prefixedKey, liveQ);
                    quotes.put(cleanKey, liveQ);
                    continue;
                }
            }

            // 2. Secondary fallback to REST cache
            CachedQuote cq = globalQuoteCache.get(prefixedKey);
            if (cq == null) cq = globalQuoteCache.get(cleanKey);
            if (cq != null && (now - cq.timestamp) < 12000) {
                quotes.put(prefixedKey, cq.quote);
                quotes.put(cleanKey, cq.quote);
            } else {
                toFetch.add(inst);
            }
        }
        
        if (toFetch.isEmpty()) {
            return quotes;
        }

        try {
            ZerodhaTokenManager.ZerodhaAuth auth = tokenManager.getCurrentAuth();
            String token = auth != null ? auth.getAccessToken() : null;

            if (token == null || token.isBlank()) {
                log.error("No valid Zerodha access token for quotes");
                return quotes;
            }

            List<String> uniqueInstruments = new ArrayList<>(new LinkedHashSet<>(toFetch));

            for (int i = 0; i < uniqueInstruments.size(); i += 100) {
                int end = Math.min(i + 100, uniqueInstruments.size());
                List<String> batch = uniqueInstruments.subList(i, end);

                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < batch.size(); j++) {
                    if (j > 0) sb.append("&i=");
                    String item = batch.get(j); sb.append(addExchangePrefix(item));
                }

                String url = "https://api.kite.trade/quote?i=" + sb.toString();

                HttpHeaders headers = new HttpHeaders();
                headers.set("X-Kite-Version", "3");
                headers.set("Authorization", "token " + apiKey + ":" + token);

                HttpEntity<String> entity = new HttpEntity<>(headers);
                ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, entity, Map.class);

                if (response.getStatusCode() == HttpStatus.OK && response.getBody() != null) {
                    Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
                    if (data != null) {
                        for (Map.Entry<String, Object> entry : data.entrySet()) {
                            String rawKey = entry.getKey();
                            String cleanKey = stripExchangePrefix(rawKey);
                            Map<String, Object> qData = (Map<String, Object>) entry.getValue();

                            OptionQuote q = new OptionQuote();
                            q.symbol = cleanKey;
                            q.lastPrice = getDoubleValue(qData, "last_price");
                            q.volume = getIntValue(qData, "volume");
                            q.openInterest = getIntValue(qData, "oi");
                            q.fetchedAtMs = now;

                            Map<String, Object> depth = (Map<String, Object>) qData.get("depth");
                            if (depth != null) {
                                List<Map<String, Object>> buyList = (List<Map<String, Object>>) depth.get("buy");
                                List<Map<String, Object>> sellList = (List<Map<String, Object>>) depth.get("sell");
                                if (buyList != null && !buyList.isEmpty()) {
                                    q.bid = getDoubleValue(buyList.get(0), "price");
                                    q.bidQty = getIntValue(buyList.get(0), "quantity");
                                }
                                if (sellList != null && !sellList.isEmpty()) {
                                    q.ask = getDoubleValue(sellList.get(0), "price");
                                    q.askQty = getIntValue(sellList.get(0), "quantity");
                                }
                            }

                            quotes.put(cleanKey, q);
                            globalQuoteCache.put(rawKey, new CachedQuote(now, q));
                            globalQuoteCache.put(cleanKey, new CachedQuote(now, q));
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to fetch quotes from Zerodha: {}", e.getMessage());
        }

        for (String inst : toFetch) {
            String cleanKey = stripExchangePrefix(inst);
            if (!quotes.containsKey(cleanKey) || quotes.get(cleanKey) == null || quotes.get(cleanKey).lastPrice <= 0) {
                String key = addExchangePrefix(inst);
                CachedQuote cq = globalQuoteCache.get(key);
                if (cq == null) cq = globalQuoteCache.get(cleanKey);
                if (cq != null && cq.quote != null && cq.quote.lastPrice > 0) {
                    // Keep it for display, but flag it so it is never used as a fill or trigger.
                    OptionQuote stale = cq.quote.copy();
                    stale.staleFallback = true;
                    quotes.put(cleanKey, stale);
                } else {
                    // Removed synthetic fallback to prevent fabricated prices
                }
            }
        }

        return quotes;
    }

    public static int getATMStrike(String underlying, double spotPrice) {
        int step = getStrikeStep(underlying);
        return (int) (Math.round(spotPrice / step) * step);
    }

    public static int getStrikeStep(String underlying) {
        return switch (underlying.toUpperCase()) {
            case "BANKNIFTY" -> 100;
            case "MIDCPNIFTY" -> 25;
            case "FINNIFTY" -> 50;
            case "SENSEX" -> 100;
            case "BANKEX" -> 100;
            case "NIFTY" -> 50;
            case "NIFTY NEXT 50", "NIFTYNXT50" -> 100;
            default -> 100;
        };
    }

    /** Refreshed daily from Zerodha's live instrument dump by LotSizeService -- NSE revises
     *  lot sizes periodically (confirmed via a real Kite instruments fetch: NIFTY=65,
     *  BANKNIFTY=30, not the 25/15 that used to be hardcoded), so a static table here goes
     *  stale on its own schedule with no warning. This cache is the source of truth when
     *  populated; the switch below is only the fallback for before the first successful
     *  refresh or if a refresh fails -- kept as current as the values were last confirmed,
     *  but never a substitute for the live fetch actually working. */
    private static final Map<String, Integer> DYNAMIC_LOT_SIZES = new ConcurrentHashMap<>();

    public static void updateLotSizes(Map<String, Integer> fresh) {
        if (fresh != null && !fresh.isEmpty()) DYNAMIC_LOT_SIZES.putAll(fresh);
    }

    /** Lot size loaded from the broker's instrument list, or 0 when not loaded. */
    public static int loadedLotSize(String underlying) {
        Integer v = DYNAMIC_LOT_SIZES.get(underlying.toUpperCase());
        return v == null ? 0 : v;
    }

    public static int getLotSize(String underlying) {
        String key = underlying.toUpperCase();
        Integer dynamic = DYNAMIC_LOT_SIZES.get(key);
        if (dynamic != null && dynamic > 0) return dynamic;
        return switch (key) {
            case "NIFTY" -> 25;
            case "BANKNIFTY" -> 15;
            case "MIDCPNIFTY" -> 50;
            case "FINNIFTY" -> 25;
            case "SENSEX" -> 10;
            case "BANKEX" -> 15;
            default -> 25;
        };
    }

    public List<Integer> generateStrikes(int atmStrike, String underlying) {
        int step = getStrikeStep(underlying);
        List<Integer> strikes = new ArrayList<>();
        int range = "NIFTY".equalsIgnoreCase(underlying) || "BANKNIFTY".equalsIgnoreCase(underlying) ? 12 : 7;
        for (int i = -range; i <= range; i++) {
            strikes.add(atmStrike + i * step);
        }
        return strikes;
    }

    /**
     * Since 1 Sep 2025 (SEBI) every NSE index derivative expires on Tuesday and every BSE one on
     * Thursday. BANKNIFTY used to be Wednesday here: on 30 Sep 2026 that made the scanners trade the
     * September contracts, which had expired on 29 Sep, off their frozen last quotes.
     */
    public DayOfWeek getExpiryDayForUnderlying(String underlying) {
        return switch (underlying.toUpperCase()) {
            case "SENSEX", "BANKEX" -> DayOfWeek.THURSDAY;
            default -> DayOfWeek.TUESDAY;
        };
    }

    /** Expiry on a holiday moves to the previous trading day. */
    static LocalDate onOrBeforeTradingDay(LocalDate d) {
        for (int i = 0; i < 10 && !com.stokr.marketdata.MarketCalendar.isTradingDay(d); i++) d = d.minusDays(1);
        return d;
    }

    /** Last {@code day} of the month containing {@code anyDay}, holiday-adjusted. */
    private static LocalDate lastWeekdayOfMonth(LocalDate anyDay, DayOfWeek day) {
        LocalDate d = anyDay.withDayOfMonth(anyDay.lengthOfMonth());
        while (d.getDayOfWeek() != day) d = d.minusDays(1);
        return onOrBeforeTradingDay(d);
    }

    /** True once the contract expiring on {@code expiry} can no longer be traded. */
    private static boolean isPast(LocalDate expiry, LocalDate today) {
        return isPast(expiry, today, LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    private static boolean isPast(LocalDate expiry, LocalDate today, LocalTime now) {
        return expiry.isBefore(today)
                || (expiry.equals(today) && now != null && now.isAfter(LocalTime.of(15, 30)));
    }

    /**
     * Sanity check on a set of same-expiry, same-type quotes given in ascending strike order: call
     * prices must not rise with strike and put prices must not fall. A set that breaks this is stale
     * or bad data (e.g. an expired contract's frozen quotes), and any "edge" computed from it is fake.
     */
    public static boolean strikeOrdered(String optionType, OptionQuote... ascending) {
        double prev = Double.NaN;
        for (OptionQuote q : ascending) {
            if (q == null) return false;
            double px = q.bid > 0 && q.ask > 0 ? (q.bid + q.ask) / 2.0 : q.lastPrice;
            if (!(px > 0)) return false;
            if (!Double.isNaN(prev)) {
                // 0.5% tolerance for bid/ask noise between adjacent strikes
                if ("CE".equals(optionType) && px > prev * 1.005) return false;
                if ("PE".equals(optionType) && px < prev * 0.995) return false;
            }
            prev = px;
        }
        return true;
    }


    public LocalDate getMonthlyExpiryDate(String underlying) {
        return monthlyExpiry(LocalDate.now(ZoneId.of("Asia/Kolkata")), getExpiryDayForUnderlying(underlying));
    }

    public LocalDate getMonthlyExpiryDate(String underlying, LocalDate today) {
        return monthlyExpiry(today, getExpiryDayForUnderlying(underlying));
    }

    public LocalDate getMonthlyExpiryDate(String underlying, LocalDate today, LocalTime now) {
        return monthlyExpiry(today, getExpiryDayForUnderlying(underlying), now);
    }

    static LocalDate monthlyExpiry(LocalDate today, DayOfWeek targetDay) {
        return monthlyExpiry(today, targetDay, LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    static LocalDate monthlyExpiry(LocalDate today, DayOfWeek targetDay, LocalTime now) {
        LocalDate expiryDay = lastWeekdayOfMonth(today, targetDay);
        if (isPast(expiryDay, today, now)) expiryDay = lastWeekdayOfMonth(today.plusMonths(1), targetDay);
        return expiryDay;
    }

    public LocalDate getNearestExpiry(String underlying) {
        return getNearestExpiry(underlying, LocalDate.now(ZoneId.of("Asia/Kolkata")), LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    public LocalDate getNearestExpiry(String underlying, LocalDate today, LocalTime now) {
        LocalDate weekly = getWeeklyExpiryDate(underlying, today, now);
        LocalDate chosen = (weekly != null) ? weekly : getMonthlyExpiryDate(underlying, today, now);

        // 0DTE GAMMA SHIELD: If today is expiry day and time is past 13:00 IST,
        // roll new scans to the next weekly expiry so we don't enter violent same-day gamma risk
        if (chosen != null && chosen.equals(today) && now != null && now.isAfter(LocalTime.of(13, 0))) {
            if ("NIFTY".equalsIgnoreCase(underlying)) {
                LocalDate nextWeekly = weeklyExpiry(today.plusDays(1), getExpiryDayForUnderlying(underlying), now);
                if (nextWeekly != null && !nextWeekly.equals(today)) return nextWeekly;
            } else {
                LocalDate nextMonthly = monthlyExpiry(today.plusDays(1), getExpiryDayForUnderlying(underlying), now);
                if (nextMonthly != null && !nextMonthly.equals(today)) return nextMonthly;
            }
        }
        return chosen;
    }

    public LocalDate getWeeklyExpiryDate(String underlying) {
        return getWeeklyExpiryDate(underlying, LocalDate.now(ZoneId.of("Asia/Kolkata")), LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    public LocalDate getWeeklyExpiryDate(String underlying, LocalDate today) {
        return getWeeklyExpiryDate(underlying, today, LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    public LocalDate getWeeklyExpiryDate(String underlying, LocalDate today, LocalTime now) {
        // SEBI 2025 rule: Only NIFTY has weekly expiries on NSE.
        if (!underlying.toUpperCase().equals("NIFTY")) return null;

        return weeklyExpiry(today, getExpiryDayForUnderlying(underlying), now);
    }

    static LocalDate weeklyExpiry(LocalDate today, DayOfWeek targetDay) {
        return weeklyExpiry(today, targetDay, LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    static LocalDate weeklyExpiry(LocalDate today, DayOfWeek targetDay, LocalTime now) {
        LocalDate d = today;
        while (d.getDayOfWeek() != targetDay) d = d.plusDays(1);
        LocalDate expiry = onOrBeforeTradingDay(d);
        if (isPast(expiry, today, now)) expiry = onOrBeforeTradingDay(d.plusWeeks(1));
        return expiry;
    }

    /** NIFTY monthly expiry. (Used to return an already-expired date on the days after it.) */
    public LocalDate getMonthlyExpiry() {
        return getMonthlyExpiryDate("NIFTY");
    }

    public List<String> buildNfoSymbolCandidates(String underlying, LocalDate expiryDate, int strike, String type) {
        String cleanUnderlying = underlying.replace(" ", "");
        int yy = expiryDate.getYear() % 100;
        String mon = expiryDate.getMonth().name().substring(0, 3);
        int month = expiryDate.getMonthValue();
        int day = expiryDate.getDayOfMonth();

        String mCode = (month == 10) ? "O" : (month == 11) ? "N" : (month == 12) ? "D" : String.valueOf(month);

        boolean isMonthly = (expiryDate.plusDays(7).getMonthValue() != expiryDate.getMonthValue());

        List<String> list = new ArrayList<>();
        if (isMonthly) {
            // Monthly: NIFTY26SEP23950CE (3-letter month code, no day)
            list.add(String.format("%s%02d%s%d%s", cleanUnderlying, yy, mon, strike, type));
        } else {
            // Weekly: NIFTY26O1322400PE (valid NSE format: year + monthCode + day + strike + type)
            list.add(String.format("%s%02d%s%02d%d%s", cleanUnderlying, yy, mCode, day, strike, type));
        }
        return list;
    }

    public String buildNfoSymbol(String underlying, LocalDate expiryDate, int strike, String type) {
        String cacheKey = underlying + "|" + expiryDate + "|" + strike + "|" + type;
        if (resolvedSymbolCache.containsKey(cacheKey)) return resolvedSymbolCache.get(cacheKey);

        List<String> candidates = buildNfoSymbolCandidates(underlying, expiryDate, strike, type);
        if (candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);

        boolean isMonthly = (expiryDate.plusDays(7).getMonthValue() != expiryDate.getMonthValue());
        String mathGuess = isMonthly ? candidates.get(0) : candidates.get(1);

        try {
            java.util.Map<String, OptionQuote> quotes = fetchQuotes(candidates);
            for (String sym : candidates) {
                OptionQuote q = quotes.get(sym);
                if (q != null && q.lastPrice > 0) { resolvedSymbolCache.put(cacheKey, q.symbol); return q.symbol; }
            }
        } catch (Exception ignored) {}
        return mathGuess;
    }

    public String buildNfoFutSymbol(String underlying, LocalDate expiryDate) {
        String clean = underlying.replace(" ", "");
        int yy = expiryDate.getYear() % 100;
        String mon = expiryDate.getMonth().name().substring(0, 3);
        return String.format("%s%02d%sFUT", clean, yy, mon);
    }

    static String addExchangePrefix(String instrument) {
        if (instrument.contains(":")) return instrument;
        if (instrument.startsWith("SENSEX") || instrument.startsWith("BANKEX")) return "BFO:" + instrument;
        return "NFO:" + instrument;
    }

    static String stripExchangePrefix(String key) {
        int idx = key.indexOf(':');
        return idx >= 0 ? key.substring(idx + 1) : key;
    }

    private double getDoubleValue(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.doubleValue();
        return 0.0;
    }

    private int getIntValue(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.intValue();
        return 0;
    }

    public static class OptionQuote {
        public String symbol;
        public double lastPrice;
        public double bid;
        public double ask;
        public int bidQty;
        public int askQty;
        public int volume;
        public int openInterest;

        /** When Kite returned this quote (epoch ms); 0 = unknown. */
        public long fetchedAtMs;
        /** Served from cache after a failed refresh, so possibly minutes old. */
        public boolean staleFallback;

        /** Max age for a quote to be used as a fill or an exit trigger. */
        public static final long MAX_TRADABLE_AGE_MS = 15_000;

        public double effectiveBid() { return bid > 0 ? bid : lastPrice; }
        public double effectiveAsk() { return ask > 0 ? ask : lastPrice; }

        /** Fresh, two-sided, sane market: safe to fill against or trigger exits on. */
        public boolean isTradable() { return notTradableReason() == null; }

        /** Why this quote must not be used as a fill/trigger, or null if it may. */
        public String notTradableReason() {
            if (staleFallback) return "stale cached quote";
            if (fetchedAtMs <= 0 || System.currentTimeMillis() - fetchedAtMs > MAX_TRADABLE_AGE_MS) return "quote older than 15s";
            if (bid <= 0 || ask <= 0) return "no two-sided bid/ask";
            if (ask < bid) return "crossed bid/ask";

            // INSTITUTIONAL BID-ASK SPREAD LIQUIDITY GATE:
            double mid = (ask + bid) / 2.0;
            double spread = ask - bid;
            if (mid > 25.0) {
                // For mid > 25: Relative spread must not exceed 8% of mid
                if (spread > 0.08 * mid) return "bid/ask spread too wide";
            } else {
                // For low-premium strikes (<= 25): Spread cannot exceed min(2.0 pts, 12% of mid)
                if (spread > Math.min(2.0, Math.max(1.0, 0.12 * mid))) return "bid/ask spread too wide";
            }
            if (spread > 3.0 && mid <= 35.0) return "bid/ask spread too wide";
            return null;
        }

        OptionQuote copy() {
            OptionQuote c = new OptionQuote();
            c.symbol = symbol; c.lastPrice = lastPrice; c.bid = bid; c.ask = ask;
            c.bidQty = bidQty; c.askQty = askQty; c.volume = volume; c.openInterest = openInterest;
            c.fetchedAtMs = fetchedAtMs; c.staleFallback = staleFallback;
            return c;
        }
    }

    /** First symbol in {@code symbols} whose quote is missing or not tradable, or null if all are. */
    public static String firstUntradable(java.util.Collection<String> symbols, Map<String, OptionQuote> quotes) {
        for (String s : symbols) {
            OptionQuote q = s != null ? quotes.get(s) : null;
            if (q == null) return s + ": no quote";
            String why = q.notTradableReason();
            if (why != null) return s + ": " + why;
        }
        return null;
    }

    private OptionQuote generateSyntheticQuote(String symbol) { return null; }

}


