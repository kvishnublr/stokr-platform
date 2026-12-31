package com.stokr.movers;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Morning Movers & Positional Swing quant engine (PAPER ONLY — never places real orders).
 *
 * <ul>
 *   <li><b>Intraday (`D6_ORB_EOD_RIDE` · MIS):</b> 09:08 Pre-open radar, 09:20-09:45 ORB breakout confirmation
 *       with Delivery >= 1.20x &amp; Compression (no early 5m VWAP choke, no 2.5R cap), BE trail at +1.0R, ride to 15:10 IST.</li>
 *   <li><b>Positional Swing (`P10_DELIV1_SL28_BULL` · CNC):</b> 180-stock Institutional Delivery >= 1.00x + RS >= +2%
 *       vs NIFTY (A+ tier: Delivery >= 1.20x &amp; RS >= +6%); 5–15 trading day holding with 2.8 ATR stop, 3.22 ATR trail &amp; max 2/sector.</li>
 * </ul>
 */
@Slf4j
@Service
public class MoverService {

    static final String NIFTY_QUOTE = "NSE:NIFTY 50";
    static final String VIX_QUOTE = "NSE:INDIA VIX";

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteHistoricalClient history;
    private final MarketDataStore store;
    private final ZerodhaSession zerodha;
    private final RestTemplate http = new RestTemplate();

    @Value("${stokr.movers.enabled:true}")
    boolean enabled = true;
    @Value("${stokr.movers.paper-trades:true}")
    boolean paperTradesConfig = true;
    @Value("${stokr.movers.capital:1000000}")
    double capital = 1_000_000.0;
    @Value("${stokr.movers.risk-pct:0.005}")
    double riskPct = 0.005;
    @Value("${stokr.movers.max-notional:200000}")
    double maxNotional = 200_000.0;

    private volatile boolean gateEvaluated = false;
    private volatile boolean gatePassed = false;
    private volatile boolean swingGatePassed = false;
    private volatile Map<String, Object> labCache;
    private volatile long labCachedAt = 0;

    private volatile LocalDate tokenDate;
    private final Map<String, String> nseEqTokens = new ConcurrentHashMap<>();
    private volatile List<String> cachedUniverse = List.of();
    private volatile Map<String, String> cachedSectors = Map.of();
    private volatile long sectorsLoadedAt = 0;
    private volatile LocalDate openScanDoneDay;
    private volatile Double lastVix;
    private volatile Boolean lastNiftyBull;
    private volatile Boolean lastNiftyBull200;
    private volatile String lastProblem;
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    private final Map<String, VwapSnap> vwapCache = new ConcurrentHashMap<>();

    private record VwapSnap(long bucket5m, double vwap, double lastClose) {}

    public MoverService(JdbcTemplate jdbc, KiteQuoteClient quotes, KiteHistoricalClient history,
                        MarketDataStore store, ZerodhaSession zerodha) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.history = history;
        this.store = store;
        this.zerodha = zerodha;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) return;
        Thread t = new Thread(() -> {
            try {
                refreshGate();
                runSwingScan(false);
                LocalDate today = LocalDate.now(MarketCalendar.IST);
                LocalTime now = LocalTime.now(MarketCalendar.IST);
                if (MarketCalendar.isTradingDay(today) && zerodha.ready()) {
                    Integer cnt = jdbc.queryForObject(
                            "SELECT count(*) FROM mover_scans WHERE day = ? AND phase = 'OPEN_5M'",
                            Integer.class, Date.valueOf(today));
                    if ((cnt == null || cnt == 0) && !now.isBefore(LocalTime.of(9, 20)) && now.isBefore(LocalTime.of(15, 28))) {
                        log.info("Morning Movers auto-catchup scan for {}", today);
                        runOpen5mScan(today, false);
                    }
                }
            } catch (Exception e) {
                log.warn("Morning Movers startup init warning: {}", e.getMessage());
            }
        }, "movers-gate-init");
        t.setDaemon(true);
        t.start();
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> labReport(boolean force) {
        long ageMs = System.currentTimeMillis() - labCachedAt;
        if (force || labCache == null || ageMs > 30 * 60_000L) {
            Map<String, Object> report = MoverBacktest.runFromDb(jdbc);
            labCache = report;
            labCachedAt = System.currentTimeMillis();
            gatePassed = Boolean.TRUE.equals(report.get("activePassed"));
            Object sw = report.get("swingLab");
            swingGatePassed = sw instanceof Map<?, ?> sm && Boolean.TRUE.equals(sm.get("activePassed"));
            gateEvaluated = true;
            log.info("Morning Movers OOS lab ready: intradayPass={}, swingPass={}", gatePassed, swingGatePassed);
        }
        return labCache;
    }

    public boolean refreshGate() {
        labReport(false);
        return gatePassed;
    }

    public boolean paperLive() {
        if (!gateEvaluated) refreshGate();
        return enabled && paperTradesConfig && gatePassed;
    }

    public boolean swingLive() {
        if (!gateEvaluated) refreshGate();
        return enabled && paperTradesConfig && swingGatePassed;
    }

    // ------------------------------------------------------------------ universe & tokens

    public List<String> universe() {
        if (!cachedUniverse.isEmpty()) return cachedUniverse;
        List<String> from5m = jdbc.queryForList(
                "SELECT DISTINCT symbol FROM market_bars WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' ORDER BY symbol",
                String.class);
        if (!from5m.isEmpty()) {
            cachedUniverse = from5m;
            return cachedUniverse;
        }
        cachedUniverse = jdbc.queryForList(
                "SELECT 'NSE:' || symbol FROM ("
                        + "SELECT symbol, avg(close_price * total_qty) AS turn "
                        + "FROM nse_delivery_data WHERE trade_date >= current_date - 45 "
                        + "GROUP BY symbol ORDER BY turn DESC LIMIT 45) t",
                String.class);
        return cachedUniverse;
    }

    synchronized Map<String, String> ensureNseTokens() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (today.equals(tokenDate) && !nseEqTokens.isEmpty()) return nseEqTokens;
        if (!zerodha.ready()) return nseEqTokens;
        try {
            HttpHeaders h = new HttpHeaders();
            h.set("X-Kite-Version", "3");
            h.set("Authorization", "token " + zerodha.apiKey() + ":" + zerodha.accessToken());
            String csv = http.exchange(URI.create("https://api.kite.trade/instruments/NSE"),
                    HttpMethod.GET, new HttpEntity<>(h), String.class).getBody();
            if (csv != null) {
                Map<String, String> parsed = parseNseEqCsv(csv);
                if (!parsed.isEmpty()) {
                    nseEqTokens.clear();
                    nseEqTokens.putAll(parsed);
                    tokenDate = today;
                }
            }
        } catch (Exception e) {
            log.warn("Failed refreshing Kite NSE instrument tokens: {}", e.getMessage());
        }
        return nseEqTokens;
    }

    static Map<String, String> parseNseEqCsv(String csv) {
        Map<String, String> out = new HashMap<>();
        String[] lines = csv.split("\\r?\\n");
        if (lines.length < 2) return out;
        String[] hdr = lines[0].split(",", -1);
        int iTok = -1, iSym = -1, iType = -1, iSeg = -1;
        for (int i = 0; i < hdr.length; i++) {
            String k = hdr[i].trim().replace("\"", "");
            if ("instrument_token".equals(k)) iTok = i;
            else if ("tradingsymbol".equals(k)) iSym = i;
            else if ("instrument_type".equals(k)) iType = i;
            else if ("segment".equals(k)) iSeg = i;
        }
        if (iTok < 0 || iSym < 0 || iType < 0 || iSeg < 0) return out;
        for (int i = 1; i < lines.length; i++) {
            String[] p = lines[i].split(",", -1);
            if (p.length <= Math.max(Math.max(iTok, iSym), Math.max(iType, iSeg))) continue;
            if ("NSE".equals(p[iSeg].trim()) && "EQ".equals(p[iType].trim())) {
                String sym = p[iSym].trim().replace("\"", "");
                String tok = p[iTok].trim().replace("\"", "");
                if (!sym.isEmpty() && !tok.isEmpty()) out.put("NSE:" + sym, tok);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ schedules

    @Scheduled(cron = "10 8,10,12 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledPreopen() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today) || !zerodha.ready()) return;
        runPreopenScan(today);
    }

    @Scheduled(cron = "8 20-44/2 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledOpen5m() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today) || !zerodha.ready()) return;
        if (today.equals(openScanDoneDay)) return;
        runOpen5mScan(today, true);
    }

    /** At 09:23 IST, execute any top queued POSITIONAL Swing setups when NIFTY > EMA50 and VIX <= 21. */
    @Scheduled(cron = "30 23 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledSwingEntry() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today) || !zerodha.ready()) return;
        if (swingLive()) openSwingPositions(today);
    }

    @Scheduled(fixedDelay = 30_000)
    public void manageOpenTrades() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(today)) return;
        if (now.isBefore(LocalTime.of(9, 15)) || now.isAfter(LocalTime.of(15, 25))) return;
        if (!zerodha.ready()) {
            lastProblem = "Zerodha disconnected";
            return;
        }
        lastProblem = null;
        try {
            tickOpenTrades(today, now);
        } catch (Exception e) {
            log.warn("Morning Movers tickOpenTrades error: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 15 16 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledEodBarsSync() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today) || !zerodha.ready()) return;
        try {
            syncStockBars(today.minusDays(2), today);
        } catch (Exception e) {
            log.warn("EOD 5m sync failed: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 45 18 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledNseDeliverySync() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today)) return;
        try {
            syncNseDelivery(today.minusDays(4), today);
            syncDailyBarsFromDelivery(today.minusDays(14));
            runSwingScan(false);
        } catch (Exception e) {
            log.warn("NSE delivery sync / swing scan failed: {}", e.getMessage());
        }
    }

    /** Backfills all tracked NSE:* daily market_bars directly from official NSE bhavcopy so 10Y Core Ensemble never goes stale. */
    public int syncDailyBarsFromDelivery(LocalDate from) {
        try {
            int n = jdbc.update(
                    "INSERT INTO market_bars (symbol, timeframe, ts, open, high, low, close, volume) "
                            + "SELECT 'NSE:' || n.symbol, 'day', n.trade_date::timestamp, "
                            + "n.open_price, n.high_price, n.low_price, n.close_price, n.total_qty "
                            + "FROM nse_delivery_data n "
                            + "WHERE n.trade_date >= ? "
                            + "AND ('NSE:' || n.symbol) IN (SELECT DISTINCT symbol FROM market_bars WHERE timeframe='day' AND symbol LIKE 'NSE:%') "
                            + "ON CONFLICT (symbol, timeframe, ts) DO UPDATE SET "
                            + "open=EXCLUDED.open, high=EXCLUDED.high, low=EXCLUDED.low, close=EXCLUDED.close, volume=EXCLUDED.volume",
                    Date.valueOf(from));
            if (n > 0) log.info("Synced {} daily NSE:* bars from nse_delivery_data (since {})", n, from);
            return n;
        } catch (Exception e) {
            log.warn("syncDailyBarsFromDelivery warning: {}", e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ INTRADAY scans

    public int runPreopenScan(LocalDate day) {
        if (!scanning.compareAndSet(false, true)) return 0;
        try {
            if (!zerodha.ready()) {
                lastProblem = "Zerodha disconnected";
                return 0;
            }
            List<String> syms = universe();
            if (syms.isEmpty()) return 0;
            List<String> req = new ArrayList<>(syms.size() + 2);
            req.add(NIFTY_QUOTE);
            req.add(VIX_QUOTE);
            req.addAll(syms);
            Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(req);
            lastProblem = null;

            double vix = quotePrice(qMap.get(VIX_QUOTE), 15.0);
            if (qMap.containsKey(VIX_QUOTE)) lastVix = vix;
            double niftyPrice = quotePrice(qMap.get(NIFTY_QUOTE), 0);
            Map<LocalDate, Bar> niftyMap = indexDailyMap("NIFTY_50", day.minusDays(90), day.minusDays(1));
            List<Bar> niftyDaily = new ArrayList<>(niftyMap.values());
            double niftyPrev = niftyDaily.isEmpty() ? 0 : niftyDaily.get(niftyDaily.size() - 1).close();

            MoverBacktest.Rules r = MoverBacktest.activeRules();
            List<ScanRow> rows = new ArrayList<>();
            for (String sym : syms) {
                KiteQuoteClient.Raw q = qMap.get(sym);
                if (q == null || q.ltp() <= 0) continue;
                List<Bar> prevDaily = store.dailyBars(sym, day.minusDays(90), day.minusDays(1));
                if (prevDaily.size() < 20) continue;
                double atr14 = MoverMath.atr(prevDaily, 14);
                if (Double.isNaN(atr14) || atr14 <= 0) continue;
                Bar prevBar = prevDaily.get(prevDaily.size() - 1);
                Double pc = prevCloseBefore(sym, day);
                double pClose = pc != null && pc > 0 ? pc : prevBar.close();
                double px = q.ltp();
                double beta = MoverMath.beta(prevDaily, niftyMap, 30);
                double gapSigma = MoverMath.gapSigma(px, pClose, atr14);
                double excessGap = (niftyPrev > 0 && niftyPrice > 0)
                        ? MoverMath.excessGapPct(px, pClose, beta, niftyPrice, niftyPrev)
                        : ((px - pClose) / pClose * 100.0);
                double delivRatio = priorDeliveryRatio(sym, prevDaily);
                double compression = (prevBar.high() - prevBar.low()) / atr14;
                double spreadPct = (q.bid() > 0 && q.ask() > q.bid()) ? (q.ask() - q.bid()) / px * 100.0 : 0.0;
                double turnCr = MoverMath.medianTurnoverCr(prevDaily, 20);
                double score = MoverMath.score(Math.abs(gapSigma), Math.abs(excessGap), 0, delivRatio, compression, 0.7);
                int dirInt = gapSigma >= 0 ? 1 : -1;
                double risk = Math.max(0.005 * px, Math.min(0.025 * px, r.atrStopMult() * atr14));
                double sl = MoverMath.round(dirInt > 0 ? px - risk : px + risk);
                double t1 = MoverMath.round(dirInt > 0 ? px + 1.5 * risk : px - 1.5 * risk);
                double t2 = MoverMath.round(dirInt > 0
                        ? px + (r.targetR() >= 50 ? 3.0 : r.targetR()) * risk
                        : px - (r.targetR() >= 50 ? 3.0 : r.targetR()) * risk);
                double ema20 = MoverMath.round(MoverMath.ema(prevDaily, 20));
                double ema50 = MoverMath.round(MoverMath.ema(prevDaily, 50));
                double rs20 = computeRs20(prevDaily, niftyDaily);

                String reason = skipReason(r, Math.abs(gapSigma), Math.abs(excessGap), 99.0, delivRatio, compression, 1.0, spreadPct, vix, true);
                rows.add(new ScanRow(day, "PREOPEN", "INTRADAY", sym, dirInt > 0 ? "LONG" : "SHORT",
                        MoverMath.round(px), MoverMath.round(pClose), MoverMath.round(px),
                        MoverMath.round(gapSigma), MoverMath.round(excessGap), 0.0,
                        MoverMath.round(delivRatio), MoverMath.round(compression), 0.5,
                        MoverMath.round(spreadPct), MoverMath.round(turnCr), score,
                        MoverMath.round(px), sl, t1, t2, MoverMath.round(rs20), ema20, ema50,
                        reason == null ? "CANDIDATE" : "SKIPPED",
                        reason == null ? "Pre-open setup aligned — waiting 09:20 RVOL confirmation" : reason));
            }
            upsertScans(rows);
            return rows.size();
        } catch (Exception e) {
            lastProblem = e.getMessage();
            log.warn("Preopen scan error: {}", e.getMessage());
            return 0;
        } finally {
            scanning.set(false);
        }
    }

    public int runOpen5mScan(LocalDate day, boolean allowPaperEntry) {
        if (!scanning.compareAndSet(false, true)) return 0;
        try {
            if (!zerodha.ready()) {
                lastProblem = "Zerodha disconnected";
                return 0;
            }
            Map<String, String> tokens = ensureNseTokens();
            List<String> syms = universe();
            if (syms.isEmpty()) return 0;

            List<String> req = new ArrayList<>(syms.size() + 2);
            req.add(NIFTY_QUOTE);
            req.add(VIX_QUOTE);
            req.addAll(syms);
            Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(req);
            lastProblem = null;

            double vix = quotePrice(qMap.get(VIX_QUOTE), 15.0);
            if (qMap.containsKey(VIX_QUOTE)) lastVix = vix;
            double niftyNow = quotePrice(qMap.get(NIFTY_QUOTE), 0);
            Map<LocalDate, Bar> niftyMap = indexDailyMap("NIFTY_50", day.minusDays(90), day.minusDays(1));
            List<Bar> niftyDaily = new ArrayList<>(niftyMap.values());
            double niftyPrev = niftyDaily.isEmpty() ? 0 : niftyDaily.get(niftyDaily.size() - 1).close();
            try {
                List<Bar> n5m = history.fetchToken("256265", "5minute", day, day);
                if (!n5m.isEmpty()) niftyNow = n5m.get(0).close();
            } catch (Exception ignored) {}

            MoverBacktest.Rules r = MoverBacktest.activeRules();
            List<ScanCandidate> eligible = new ArrayList<>();
            List<ScanRow> allRows = new ArrayList<>();
            int waitingOrb = 0;

            for (String sym : syms) {
                String tok = tokens.get(sym);
                if (tok == null) continue;
                List<Bar> todayBars;
                try {
                    todayBars = history.fetchToken(tok, "5minute", day, day);
                    if (!todayBars.isEmpty()) store.saveBars(sym, "5minute", todayBars);
                } catch (Exception e) {
                    continue;
                }
                if (todayBars.isEmpty()) continue;
                Bar b0 = todayBars.get(0);
                List<Bar> prevDaily = store.dailyBars(sym, day.minusDays(90), day.minusDays(1));
                if (prevDaily.size() < 20) continue;
                double atr14 = MoverMath.atr(prevDaily, 14);
                if (Double.isNaN(atr14) || atr14 <= 0) continue;
                Bar prevBar = prevDaily.get(prevDaily.size() - 1);
                double prevClose = prevBar.close();
                if (prevClose <= 0) continue;

                double medVol5m = medianFirst5mVolume(sym, day);
                double rvol = medVol5m > 0 ? b0.volume() / medVol5m : 1.0;
                double beta = MoverMath.beta(prevDaily, niftyMap, 30);
                double gapSigma = MoverMath.gapSigma(b0.close(), prevClose, atr14);
                double excessGap = (niftyPrev > 0 && niftyNow > 0)
                        ? MoverMath.excessGapPct(b0.close(), prevClose, beta, niftyNow, niftyPrev)
                        : ((b0.close() - prevClose) / prevClose * 100.0);
                double delivRatio = priorDeliveryRatio(sym, prevDaily);
                double compression = (prevBar.high() - prevBar.low()) / atr14;
                double cs = MoverMath.closeStrength(b0);
                double vwap = MoverMath.vwap(todayBars);
                KiteQuoteClient.Raw q = qMap.get(sym);
                double livePx = (q != null && q.ltp() > 0) ? q.ltp() : todayBars.get(todayBars.size() - 1).close();
                double spreadPct = (q != null && q.bid() > 0 && q.ask() > q.bid()) ? (q.ask() - q.bid()) / livePx * 100.0 : 0.0;
                double turnCr = MoverMath.medianTurnoverCr(prevDaily, 20);
                double ema20 = MoverMath.round(MoverMath.ema(prevDaily, 20));
                double ema50 = MoverMath.round(MoverMath.ema(prevDaily, 50));
                double rs20 = computeRs20(prevDaily, niftyDaily);

                int dir = (gapSigma > 0 && excessGap > 0) ? 1 : ((gapSigma < 0 && excessGap < 0) ? -1 : 0);
                double closeAligned = dir >= 0 ? cs : (1.0 - cs);
                double score = MoverMath.score(Math.abs(gapSigma), Math.abs(excessGap), rvol, delivRatio, compression, closeAligned);

                double orbLevel = dir >= 0 ? b0.high() : b0.low();
                boolean orbBroken = dir >= 0 ? livePx >= orbLevel : livePx <= orbLevel;
                double entryBase = orbBroken ? livePx : orbLevel;
                double risk = Math.max(0.005 * entryBase, Math.min(0.025 * entryBase, r.atrStopMult() * atr14));
                double sl = MoverMath.round(dir >= 0 ? entryBase - risk : entryBase + risk);
                double t1 = MoverMath.round(dir >= 0 ? entryBase + 1.5 * risk : entryBase - 1.5 * risk);
                double refT2Mult = r.targetR() >= 50 ? 3.0 : r.targetR();
                double t2 = MoverMath.round(dir >= 0 ? entryBase + refT2Mult * risk : entryBase - refT2Mult * risk);

                boolean rsAligned = dir > 0 ? rs20 >= 0.0 : (dir < 0 && rs20 <= 0.0);
                String reason = dir == 0
                        ? "Gap & ExcessGap disagree"
                        : skipReason(r, Math.abs(gapSigma), Math.abs(excessGap), rvol, delivRatio, compression, closeAligned, spreadPct, vix, false);

                String status;
                String displayReason;
                if (reason == null) {
                    if (!r.waitOrb() || orbBroken) {
                        status = "SIGNAL";
                        displayReason = rsAligned
                                ? String.format("[CONFIRMED · A+] ORB active · RS20 %+.1f%% aligned · No early VWAP exit", rs20)
                                : String.format("[CONFIRMED] ORB active · RS20 %+.1f%% · No early VWAP exit", rs20);
                    } else {
                        status = "CANDIDATE";
                        waitingOrb++;
                        displayReason = String.format("[WAIT ORB] Needs %s ₹%.2f before 09:45%s",
                                dir > 0 ? "break above" : "break below", orbLevel, rsAligned ? " · RS20 A+" : "");
                    }
                } else if (dir != 0 && score >= 35.0 && (rvol >= 1.4 || Math.abs(gapSigma) >= 0.30)) {
                    status = "CANDIDATE";
                    displayReason = "[WATCH] " + reason;
                } else {
                    status = "SKIPPED";
                    displayReason = reason;
                }

                ScanRow row = new ScanRow(day, "OPEN_5M", "INTRADAY", sym, dir >= 0 ? "LONG" : "SHORT",
                        MoverMath.round(livePx), MoverMath.round(prevClose), MoverMath.round(vwap),
                        MoverMath.round(gapSigma), MoverMath.round(excessGap), MoverMath.round(rvol),
                        MoverMath.round(delivRatio), MoverMath.round(compression), MoverMath.round(cs),
                        MoverMath.round(spreadPct), MoverMath.round(turnCr), score,
                        MoverMath.round(entryBase), sl, t1, t2, MoverMath.round(rs20), ema20, ema50,
                        status, displayReason);
                if (reason == null && (!r.waitOrb() || orbBroken)) eligible.add(new ScanCandidate(row, q, atr14, dir));
                else allRows.add(row);
            }

            eligible.sort((a, b) -> {
                boolean aPlus = a.row().reason().startsWith("[CONFIRMED · A+]");
                boolean bPlus = b.row().reason().startsWith("[CONFIRMED · A+]");
                if (aPlus != bPlus) return aPlus ? -1 : 1;
                return Double.compare(b.row().score(), a.row().score());
            });
            LocalTime nowIst = LocalTime.now(MarketCalendar.IST);
            boolean canTrade = allowPaperEntry && paperLive()
                    && nowIst.isBefore(LocalTime.of(9, 45));
            Integer existingIntraday = jdbc.queryForObject(
                    "SELECT count(*) FROM mover_trades WHERE day = ? AND horizon = 'INTRADAY'",
                    Integer.class, Date.valueOf(day));
            int alreadyTaken = existingIntraday == null ? 0 : existingIntraday;
            int taken = 0;
            for (ScanCandidate c : eligible) {
                ScanRow row = c.row();
                if (alreadyTaken + taken < r.maxPositions() && !hasTradeToday(day, row.symbol(), "INTRADAY")) {
                    if (canTrade) {
                        openPaperTrade(day, c, r);
                        row = row.withStatus("TAKEN", "[CONFIRMED] Paper trade opened (" + MoverBacktest.ACTIVE_VARIANT + ")");
                        taken++;
                    } else {
                        String prefix = row.reason().startsWith("[CONFIRMED · A+]") ? "[CONFIRMED · A+]" : "[CONFIRMED]";
                        row = row.withStatus("SIGNAL", paperLive()
                                ? prefix + " Ready (09:20-09:45 ORB window)"
                                : prefix + " Record-only (OOS gate inactive)");
                    }
                } else if (alreadyTaken + taken >= r.maxPositions()) {
                    row = row.withStatus("SKIPPED", "Max " + r.maxPositions() + " morning positions reached");
                }
                allRows.add(row);
            }

            upsertScans(allRows);
            boolean doneForDay = (alreadyTaken + taken >= r.maxPositions())
                    || waitingOrb == 0
                    || !nowIst.isBefore(LocalTime.of(9, 44));
            if (doneForDay) openScanDoneDay = day;
            log.info("Morning Movers OPEN_5M scan {} finished: {} scanned, {} eligible, {} waiting ORB, {} paper opened (done={})",
                    day, allRows.size(), eligible.size(), waitingOrb, taken, doneForDay);
            return allRows.size();
        } catch (Exception e) {
            lastProblem = e.getMessage();
            log.warn("OPEN_5M scan failed: {}", e.getMessage());
            return 0;
        } finally {
            scanning.set(false);
        }
    }

    // ------------------------------------------------------------------ POSITIONAL SWING scanner

    /**
     * Scans top 180 liquid NSE equities from `nse_delivery_data` (>= 50 Cr/day) to generate Positional Swing (5-15D)
     * setups backed by P10_DELIV1_SL28_BULL (`Close > 20D High`, `EMA20 > EMA50`, non-extended <= 2.2 ATR, `RS >= +2%`,
     * `DelivRatio >= 1.00x`, `SL = 2.8 ATR`, `trail = 3.22 ATR`). Highlights A+ setups (`Deliv >= 1.20x` &amp; `RS >= +6%`).
     */
    public int runSwingScan(boolean refreshQuotes) {
        LocalDate latestDelivDay = jdbc.query(
                "SELECT max(trade_date) FROM nse_delivery_data",
                rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null);
        if (latestDelivDay == null) return 0;

        List<String> syms = jdbc.queryForList(
                "SELECT symbol FROM ("
                        + "SELECT symbol, count(*) AS cnt, avg(close_price * total_qty)/1e7 AS cr "
                        + "FROM nse_delivery_data WHERE trade_date >= ? AND close_price > 20 "
                        + "AND symbol NOT LIKE '%BEES' AND symbol NOT LIKE '%ETF' AND symbol NOT LIKE 'LIQUID%' AND symbol NOT LIKE 'GILT%' "
                        + "GROUP BY symbol HAVING count(*) >= 75 AND avg(close_price * total_qty)/1e7 >= 50.0 "
                        + "ORDER BY cr DESC LIMIT 180) t", String.class, Date.valueOf(latestDelivDay.minusDays(200)));
        if (syms.isEmpty()) return 0;

        Map<LocalDate, Bar> niftyDaily = indexDailyMap("NIFTY_50", latestDelivDay.minusDays(420), latestDelivDay);
        Map<LocalDate, Bar> vixDaily = indexDailyMap("INDIA_VIX", latestDelivDay.minusDays(30), latestDelivDay);
        boolean niftyBull = computeNiftyBull(niftyDaily);
        boolean niftyBull200 = computeNiftyBull200(niftyDaily);
        lastNiftyBull = niftyBull;
        lastNiftyBull200 = niftyBull200;
        double vix = vixDaily.isEmpty() ? 15.0 : new ArrayList<>(vixDaily.values()).get(vixDaily.size() - 1).close();
        lastVix = vix;

        Map<String, List<MoverBacktest.SwingBar>> map = new HashMap<>();
        jdbc.query("SELECT symbol, trade_date, open_price::float8 AS op, high_price::float8 AS hi, "
                        + "low_price::float8 AS lo, close_price::float8 AS cl, total_qty::bigint AS v, "
                        + "COALESCE(deliv_pct, 0)::float8 AS dp "
                        + "FROM nse_delivery_data WHERE symbol = ANY(?) AND trade_date >= ? "
                        + "ORDER BY trade_date, symbol",
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("varchar", syms.toArray()));
                    ps.setDate(2, Date.valueOf(latestDelivDay.minusDays(180)));
                },
                rs -> {
                    map.computeIfAbsent(rs.getString("symbol"), k -> new ArrayList<>())
                            .add(new MoverBacktest.SwingBar(rs.getDate("trade_date").toLocalDate(),
                                    rs.getDouble("op"), rs.getDouble("hi"), rs.getDouble("lo"),
                                    rs.getDouble("cl"), rs.getLong("v"), rs.getDouble("dp")));
                });

        // Optional live quote overlay if market open
        Map<String, KiteQuoteClient.Raw> qMap = Map.of();
        if (refreshQuotes && zerodha.ready()) {
            try {
                List<String> qSyms = syms.stream().map(s -> "NSE:" + s).toList();
                qMap = quotes.quotes(qSyms);
            } catch (Exception ignored) {}
        }

        MoverBacktest.SwingRules sr = MoverBacktest.activeSwingRules();
        List<ScanRow> rows = new ArrayList<>();
        for (String sym : syms) {
            List<MoverBacktest.SwingBar> bars = map.get(sym);
            if (bars == null || bars.size() < 65) continue;
            double ema20 = bars.get(0).close(), ema50 = ema20;
            for (int i = 1; i < bars.size(); i++) {
                double c = bars.get(i).close();
                ema20 = c * (2.0 / 21.0) + ema20 * (1.0 - 2.0 / 21.0);
                ema50 = c * (2.0 / 51.0) + ema50 * (1.0 - 2.0 / 51.0);
            }
            int i = bars.size() - 1;
            MoverBacktest.SwingBar b = bars.get(i);
            MoverBacktest.SwingBar pb = bars.get(i - 1);
            double trSum = 0;
            for (int j = i - 13; j <= i; j++) {
                MoverBacktest.SwingBar bj = bars.get(j);
                double pc = bars.get(j - 1).close();
                trSum += Math.max(bj.high() - bj.low(), Math.max(Math.abs(bj.high() - pc), Math.abs(bj.low() - pc)));
            }
            double atr14 = trSum / 14.0;
            if (atr14 <= 0 || b.close() <= 0 || atr14 / b.close() < 0.007) continue;

            double prev20Hi = Double.NEGATIVE_INFINITY;
            double prev50Hi = Double.NEGATIVE_INFINITY;
            double prev20VolSum = 0;
            List<Double> dHist = new ArrayList<>(20);
            List<Double> turnHist = new ArrayList<>(20);
            List<Long> volHist = new ArrayList<>(20);
            for (int j = Math.max(0, i - 50); j < i; j++) {
                prev50Hi = Math.max(prev50Hi, bars.get(j).high());
            }
            for (int j = i - 20; j < i; j++) {
                MoverBacktest.SwingBar bj = bars.get(j);
                prev20Hi = Math.max(prev20Hi, bj.high());
                if (bj.delivPct() > 0) dHist.add(bj.delivPct());
                volHist.add(bj.volume());
                turnHist.add(bj.close() * bj.volume() / 10_000_000.0);
                prev20VolSum += bj.volume();
            }
            double medVol = MoverMath.medianLong(volHist);
            double rvol = medVol > 0 ? b.volume() / medVol : 1.0;
            double medDp = dHist.size() >= 10 ? MoverMath.median(dHist) : 0;
            double delivRatio = (b.delivPct() > 0 && medDp > 0) ? (b.delivPct() / medDp) : 1.0;
            double turnCr = MoverMath.median(turnHist);

            LocalDate d20 = bars.get(i - 20).day();
            Bar nNow = niftyDaily.get(b.day());
            Bar nOld = niftyDaily.get(d20);
            double rs20 = (nNow != null && nOld != null && nOld.close() > 0 && bars.get(i - 20).close() > 0)
                    ? ((b.close() - bars.get(i - 20).close()) / bars.get(i - 20).close()
                    - (nNow.close() - nOld.close()) / nOld.close()) * 100.0
                    : 0.0;

            double extAtr = (b.close() - ema20) / atr14;
            double comp = (pb.high() - pb.low()) / atr14;
            double rng = b.high() - b.low();
            double cs = rng > 0 ? (b.close() - b.low()) / rng : 0.5;
            double score = MoverMath.swingScore(delivRatio, rvol, rs20, extAtr, cs);

            KiteQuoteClient.Raw lq = qMap.get("NSE:" + sym);
            double ltp = (lq != null && lq.ltp() > 0) ? lq.ltp() : b.close();
            double chgPct = pb.close() > 0 ? (ltp - pb.close()) / pb.close() * 100.0 : 0;
            double trig = MoverMath.round(Math.max(prev20Hi, ltp));
            double sl = MoverMath.round(trig - sr.atrStopMult() * atr14);
            double risk = Math.max(1.0, trig - sl);
            double t1 = MoverMath.round(trig + 2.0 * risk);
            double t2 = MoverMath.round(trig + 3.5 * risk);

            String reason = null;
            if (!niftyBull) reason = "NIFTY <= EMA50 (regime caution)";
            else if (vix > sr.maxVix()) reason = String.format("VIX %.1f > %.0f", vix, sr.maxVix());
            else if (ema20 <= ema50) reason = "Downtrend (EMA20 <= EMA50)";
            else if (b.close() <= prev20Hi) reason = String.format("Below 20D High (%.2f)", prev20Hi);
            else if (extAtr > sr.maxEma20ExtAtr()) reason = String.format("Extended %.2f ATR > %.1f", extAtr, sr.maxEma20ExtAtr());
            else if (rs20 < sr.minRs20Pct()) reason = String.format("RS 20D +%.1f%% < +%.1f%%", rs20, sr.minRs20Pct());
            else if (delivRatio < sr.minDelivRatio()) reason = String.format("Deliv %.2fx < %.2fx", delivRatio, sr.minDelivRatio());

            String status;
            String displayReason;
            if (reason == null) {
                boolean isAPlus = delivRatio >= 1.20 && rs20 >= 6.0;
                StringBuilder tags = new StringBuilder();
                if (b.close() > prev50Hi) tags.append(" · 50D-HI");
                if (niftyBull200) tags.append(" · NIFTY>EMA200");
                status = "SIGNAL";
                displayReason = isAPlus
                        ? "[CONFIRMED · A+] Deliv>=1.2x + RS>=+6% (5-15D Swing)" + tags
                        : "[CONFIRMED] Breakout + RS + Deliv>=1.0x (5-15D Swing)" + tags;
            } else if (b.close() > ema20 && ema20 > ema50 && delivRatio >= 0.90 && rs20 >= 1.5) {
                status = "CANDIDATE";
                displayReason = "[WATCH] " + reason;
            } else {
                status = "SKIPPED";
                displayReason = reason;
            }
            rows.add(new ScanRow(latestDelivDay, "SWING_EOD", "POSITIONAL", "NSE:" + sym, "LONG",
                    MoverMath.round(ltp), MoverMath.round(pb.close()), MoverMath.round(ema20),
                    MoverMath.round(extAtr), MoverMath.round(chgPct), MoverMath.round(rvol),
                    MoverMath.round(delivRatio), MoverMath.round(comp), MoverMath.round(cs),
                    0.0, MoverMath.round(turnCr), score, trig, sl, t1, t2,
                    MoverMath.round(rs20), MoverMath.round(ema20), MoverMath.round(ema50),
                    status, displayReason));
        }

        // Keep top 45 by score per day in mover_scans so table stays fast & focused
        rows.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<ScanRow> top = rows.subList(0, Math.min(45, rows.size()));
        jdbc.update("DELETE FROM mover_scans WHERE day = ? AND phase = 'SWING_EOD'", Date.valueOf(latestDelivDay));
        upsertScans(top);
        log.info("Positional Swing scan {} completed: {} scanned, {} stored", latestDelivDay, rows.size(), top.size());
        return top.size();
    }

    private void openSwingPositions(LocalDate today) {
        List<Map<String, Object>> openSwing = jdbc.queryForList(
                "SELECT symbol FROM mover_trades WHERE status = 'OPEN' AND horizon = 'POSITIONAL'");
        MoverBacktest.SwingRules sr = MoverBacktest.activeSwingRules();
        if (openSwing.size() >= sr.maxPositions()) return;
        List<String> held = openSwing.stream().map(x -> (String) x.get("symbol")).toList();

        LocalDate latestSwingDay = jdbc.query("SELECT max(day) FROM mover_scans WHERE phase = 'SWING_EOD'",
                rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null);
        if (latestSwingDay == null) return;
        List<Map<String, Object>> picks = jdbc.queryForList(
                "SELECT symbol, ltp, stop_loss, target_1, score, deliv_ratio, rs_20d_pct "
                        + "FROM mover_scans WHERE day = ? AND phase = 'SWING_EOD' AND status = 'SIGNAL' "
                        + "ORDER BY (CASE WHEN reason LIKE '[CONFIRMED · A+]%' THEN 0 ELSE 1 END), score DESC LIMIT 8",
                Date.valueOf(latestSwingDay));
        if (picks.isEmpty() || !zerodha.ready()) return;

        List<String> syms = picks.stream().map(p -> (String) p.get("symbol")).toList();
        Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(syms);
        Map<String, String> sectorMap = sectorMap();
        Map<String, Integer> openBySector = new HashMap<>();
        for (String h : held) {
            String sec = sectorMap.getOrDefault(h, "OTHER");
            if (!"OTHER".equals(sec)) openBySector.merge(sec, 1, Integer::sum);
        }
        int maxPerSector = 2;
        int slotsLeft = sr.maxPositions() - openSwing.size();
        for (Map<String, Object> p : picks) {
            if (slotsLeft <= 0) break;
            String sym = (String) p.get("symbol");
            if (held.contains(sym) || hasTradeToday(today, sym, "POSITIONAL")) continue;
            String sec = sectorMap.getOrDefault(sym, "OTHER");
            if (!"OTHER".equals(sec) && openBySector.getOrDefault(sec, 0) >= maxPerSector) {
                log.info("Skipping {} — sector cap ({}/{}) reached for {}", sym, openBySector.get(sec), maxPerSector, sec);
                continue;
            }
            KiteQuoteClient.Raw q = qMap.get(sym);
            double prevClose = ((Number) p.get("ltp")).doubleValue();
            double entry = (q != null && q.ask() > 0) ? q.ask() : (q != null && q.ltp() > 0 ? q.ltp() : 0);
            if (entry <= 0 || entry > prevClose * 1.04) continue;
            double oldSl = ((Number) p.get("stop_loss")).doubleValue();
            double atrDist = Math.max(0.01 * entry, prevClose - oldSl);
            double stop = MoverMath.round(entry - atrDist);
            double target = MoverMath.round(entry + 3.5 * (entry - stop));
            int qty = sizedQty(entry, entry - stop, maxNotional);
            double sc = ((Number) p.get("score")).doubleValue();
            String info = String.format("SWING [%s] score=%.1f deliv=%.2fx rs20=%.1f%%",
                    sec, sc, ((Number) p.get("deliv_ratio")).doubleValue(), ((Number) p.get("rs_20d_pct")).doubleValue());
            jdbc.update("INSERT INTO mover_trades (day, horizon, symbol, side, qty, entry_at, entry, initial_stop, stop, target, score, info, max_hold_day, high_water, status) "
                            + "VALUES (?, 'POSITIONAL', ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                    Date.valueOf(today), sym, qty, Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)),
                    MoverMath.round(entry), stop, stop, target, sc, info,
                    Date.valueOf(addTradingDays(today, sr.holdDays())), MoverMath.round(entry));
            if (!"OTHER".equals(sec)) openBySector.merge(sec, 1, Integer::sum);
            slotsLeft--;
        }
    }

    private void openPaperTrade(LocalDate day, ScanCandidate c, MoverBacktest.Rules r) {
        ScanRow row = c.row();
        double rawPx = row.ltp();
        if (c.quote() != null) {
            if (c.dir() > 0 && c.quote().ask() > 0) rawPx = c.quote().ask();
            else if (c.dir() < 0 && c.quote().bid() > 0) rawPx = c.quote().bid();
        }
        double risk = Math.max(0.005 * rawPx, Math.min(0.025 * rawPx, r.atrStopMult() * c.atr14()));
        int qty = sizedQty(rawPx, risk, maxNotional);
        double stop = MoverMath.round(c.dir() > 0 ? rawPx - risk : rawPx + risk);
        double target = MoverMath.round(c.dir() > 0 ? rawPx + r.targetR() * risk : rawPx - r.targetR() * risk);
        String info = String.format("score=%.1f gap=%.2fσ ex=%.2f%% rvol=%.2fx deliv=%.2fx comp=%.2f",
                row.score(), row.gapSigma(), row.excessGapPct(), row.rvol5m(), row.delivRatio(), row.rangeCompression());
        jdbc.update("INSERT INTO mover_trades (day, horizon, symbol, side, qty, entry_at, entry, initial_stop, stop, target, score, info, status) "
                        + "VALUES (?, 'INTRADAY', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                Date.valueOf(day), row.symbol(), c.dir(), qty,
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)),
                MoverMath.round(rawPx), stop, stop, target, row.score(), info);
    }

    private void tickOpenTrades(LocalDate day, LocalTime now) {
        List<Map<String, Object>> open = jdbc.queryForList(
                "SELECT id, horizon, symbol, side, qty, entry::float8 AS entry, initial_stop::float8 AS initial_stop, "
                        + "stop::float8 AS stop, target::float8 AS target, max_hold_day, high_water::float8 AS high_water "
                        + "FROM mover_trades WHERE status = 'OPEN' ORDER BY entry_at");
        if (open.isEmpty()) return;

        List<String> syms = open.stream().map(o -> (String) o.get("symbol")).distinct().toList();
        Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(syms);
        Map<String, String> tokens = ensureNseTokens();
        MoverBacktest.Rules r = MoverBacktest.activeRules();
        MoverBacktest.SwingRules sr = MoverBacktest.activeSwingRules();
        long curBucket = (now.getHour() * 60L + now.getMinute()) / 5;

        for (Map<String, Object> o : open) {
            long id = ((Number) o.get("id")).longValue();
            String horizon = (String) o.get("horizon");
            String sym = (String) o.get("symbol");
            int side = ((Number) o.get("side")).intValue();
            int qty = ((Number) o.get("qty")).intValue();
            double entry = ((Number) o.get("entry")).doubleValue();
            double initStop = ((Number) o.get("initial_stop")).doubleValue();
            double stop = ((Number) o.get("stop")).doubleValue();
            double target = ((Number) o.get("target")).doubleValue();
            KiteQuoteClient.Raw q = qMap.get(sym);
            if (q == null || q.ltp() <= 0) continue;

            double markPx = side > 0 ? (q.bid() > 0 ? q.bid() : q.ltp()) : (q.ask() > 0 ? q.ask() : q.ltp());
            String exitReason = null;

            if ("CORE_ENS".equals(horizon)) {
                continue; // Managed solely by CoreEnsembleService rebalance (never auto-flattened at 15:10)
            } else if ("POSITIONAL".equals(horizon)) {
                double hw = o.get("high_water") != null ? Math.max(((Number) o.get("high_water")).doubleValue(), markPx) : markPx;
                double riskUnit = Math.max(1.0, (entry - initStop) / sr.atrStopMult());
                double trailed = MoverMath.round(Math.max(stop, hw - sr.atrStopMult() * sr.trailMult() * riskUnit));
                if (markPx <= stop) exitReason = "STOP";
                else if (markPx >= target) exitReason = "TARGET";
                else if (o.get("max_hold_day") != null && !day.isBefore(((java.sql.Date) o.get("max_hold_day")).toLocalDate())
                        && !now.isBefore(LocalTime.of(15, 10))) {
                    exitReason = "TIME";
                } else if (trailed > stop || hw > (o.get("high_water") != null ? ((Number) o.get("high_water")).doubleValue() : 0)) {
                    jdbc.update("UPDATE mover_trades SET stop = ?, high_water = ? WHERE id = ?", trailed, MoverMath.round(hw), id);
                }
            } else {
                double risk = Math.abs(entry - initStop);
                boolean beDone = Math.abs(stop - entry) < 1e-6;
                if (side > 0) {
                    if (markPx <= stop) exitReason = beDone ? "BE" : "STOP";
                    else if (markPx >= target) exitReason = "TARGET";
                    else if (!beDone && markPx >= entry + r.trailBeR() * risk) {
                        jdbc.update("UPDATE mover_trades SET stop = ? WHERE id = ?", MoverMath.round(entry), id);
                    }
                } else {
                    if (markPx >= stop) exitReason = beDone ? "BE" : "STOP";
                    else if (markPx <= target) exitReason = "TARGET";
                    else if (!beDone && markPx <= entry - r.trailBeR() * risk) {
                        jdbc.update("UPDATE mover_trades SET stop = ? WHERE id = ?", MoverMath.round(entry), id);
                    }
                }
                if (exitReason == null && r.vwapExit() && !now.isBefore(LocalTime.of(9, 45))) {
                    VwapSnap snap = vwapCache.get(sym);
                    if (snap == null || snap.bucket5m() != curBucket) {
                        String tok = tokens.get(sym);
                        if (tok != null) {
                            try {
                                List<Bar> b = history.fetchToken(tok, "5minute", day, day);
                                if (!b.isEmpty()) {
                                    snap = new VwapSnap(curBucket, MoverMath.vwap(b), b.get(b.size() - 1).close());
                                    vwapCache.put(sym, snap);
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                    if (snap != null && ((side > 0 && snap.lastClose() < snap.vwap()) || (side < 0 && snap.lastClose() > snap.vwap()))) {
                        exitReason = "VWAP";
                    }
                }
                if (exitReason == null && !now.isBefore(LocalTime.of(15, 10))) exitReason = "EOD";
            }

            if (exitReason != null) {
                double exitPx = MoverMath.round(markPx);
                double charges = "POSITIONAL".equals(horizon)
                        ? MoverMath.cncOrderCost(true, entry, qty) + MoverMath.cncOrderCost(false, exitPx, qty)
                        : MoverMath.misOrderCost(side > 0, entry, qty) + MoverMath.misOrderCost(side < 0, exitPx, qty);
                double net = (exitPx - entry) * qty * side - charges;
                jdbc.update("UPDATE mover_trades SET exit_at = ?, exit = ?, exit_reason = ?, charges = ?, net = ?, status = 'CLOSED' WHERE id = ?",
                        Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)),
                        exitPx, exitReason, MoverMath.round(charges), MoverMath.round(net), id);
            }
        }
    }

    // ------------------------------------------------------------------ sync helpers

    public Map<String, Object> syncAllRecent() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        int delivRows = syncNseDelivery(today.minusDays(7), today);
        int filledDaily = syncDailyBarsFromDelivery(today.minusDays(14));
        int barRows = syncStockBars(today.minusDays(5), today) + filledDaily;
        labCache = null;
        int swingRows = runSwingScan(true);
        return Map.of("deliveryRows", delivRows, "barsSaved", barRows, "swingRows", swingRows);
    }

    public int syncStockBars(LocalDate from, LocalDate to) {
        if (!zerodha.ready()) return 0;
        Map<String, String> tokens = ensureNseTokens();
        int total = 0;
        for (String sym : universe()) {
            String tok = tokens.get(sym);
            if (tok == null) continue;
            try {
                List<Bar> b5 = history.fetchToken(tok, "5minute", from, to);
                total += store.saveBars(sym, "5minute", b5);
                List<Bar> bd = history.fetchToken(tok, "day", from, to);
                total += store.saveBars(sym, "day", bd);
            } catch (Exception e) {
                log.debug("Bar sync skip {}: {}", sym, e.getMessage());
            }
        }
        return total;
    }

    public int syncNseDelivery(LocalDate from, LocalDate to) {
        int inserted = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!MarketCalendar.isTradingDay(d)) continue;
            String url = String.format("https://nsearchives.nseindia.com/products/content/sec_bhavdata_full_%02d%02d%04d.csv",
                    d.getDayOfMonth(), d.getMonthValue(), d.getYear());
            try {
                HttpHeaders h = new HttpHeaders();
                h.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                h.set("Accept", "text/csv,*/*");
                String body = http.exchange(URI.create(url), HttpMethod.GET, new HttpEntity<>(h), String.class).getBody();
                if (body == null || body.length() < 200) continue;
                String[] lines = body.split("\\r?\\n");
                if (lines.length < 50) continue;
                String[] hdr = lines[0].split(",");
                Map<String, Integer> idx = new HashMap<>();
                for (int i = 0; i < hdr.length; i++) idx.put(hdr[i].trim(), i);
                if (!idx.containsKey("SYMBOL") || !idx.containsKey("DELIV_PER")) continue;

                List<Object[]> batch = new ArrayList<>();
                for (int i = 1; i < lines.length; i++) {
                    String[] p = lines[i].split(",", -1);
                    if (p.length < hdr.length) continue;
                    if (!"EQ".equals(p[idx.get("SERIES")].trim())) continue;
                    try {
                        String sym = p[idx.get("SYMBOL")].trim();
                        double op = Double.parseDouble(p[idx.get("OPEN_PRICE")].trim());
                        double hi = Double.parseDouble(p[idx.get("HIGH_PRICE")].trim());
                        double lo = Double.parseDouble(p[idx.get("LOW_PRICE")].trim());
                        double cl = Double.parseDouble(p[idx.get("CLOSE_PRICE")].trim());
                        double pc = Double.parseDouble(p[idx.get("PREV_CLOSE")].trim());
                        long tq = (long) Double.parseDouble(p[idx.get("TTL_TRD_QNTY")].trim());
                        String dqS = p[idx.get("DELIV_QTY")].trim();
                        String dpS = p[idx.get("DELIV_PER")].trim();
                        long dq = ("-".equals(dqS) || dqS.isEmpty()) ? 0L : (long) Double.parseDouble(dqS);
                        double dp = ("-".equals(dpS) || dpS.isEmpty()) ? 0.0 : Double.parseDouble(dpS);
                        batch.add(new Object[]{Date.valueOf(d), sym, op, hi, lo, cl, pc, tq, dq, dp});
                    } catch (Exception ignored) {}
                }
                if (!batch.isEmpty()) {
                    if (isDuplicateOfPriorDeliveryDay(d, batch)) {
                        continue;
                    }
                    jdbc.batchUpdate("INSERT INTO nse_delivery_data "
                            + "(trade_date, symbol, open_price, high_price, low_price, close_price, prev_close, total_qty, deliv_qty, deliv_pct) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT (trade_date, symbol) DO UPDATE SET "
                            + "open_price=EXCLUDED.open_price, high_price=EXCLUDED.high_price, low_price=EXCLUDED.low_price, "
                            + "close_price=EXCLUDED.close_price, prev_close=EXCLUDED.prev_close, total_qty=EXCLUDED.total_qty, "
                            + "deliv_qty=EXCLUDED.deliv_qty, deliv_pct=EXCLUDED.deliv_pct", batch);
                    inserted += batch.size();
                }
            } catch (Exception ignored) {}
        }
        return inserted;
    }

    /** Detects NSE holiday responses where NSE serves the previous trading day's bhavcopy file verbatim. */
    private boolean isDuplicateOfPriorDeliveryDay(LocalDate d, List<Object[]> batch) {
        try {
            LocalDate prior = jdbc.query(
                    "SELECT max(trade_date) FROM nse_delivery_data WHERE trade_date < ?",
                    rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null,
                    Date.valueOf(d));
            if (prior == null) return false;
            Map<String, String> priorSig = new HashMap<>();
            jdbc.query("SELECT symbol, close_price::float8 AS cl, total_qty::bigint AS tq, deliv_qty::bigint AS dq "
                            + "FROM nse_delivery_data WHERE trade_date = ?",
                    rs -> {
                        priorSig.put(rs.getString("symbol"),
                                rs.getDouble("cl") + "|" + rs.getLong("tq") + "|" + rs.getLong("dq"));
                    }, Date.valueOf(prior));
            if (priorSig.isEmpty()) return false;
            int compared = 0, matched = 0;
            for (Object[] row : batch) {
                String sym = (String) row[1];
                String prev = priorSig.get(sym);
                if (prev == null) continue;
                compared++;
                String cur = ((Number) row[5]).doubleValue() + "|" + ((Number) row[7]).longValue() + "|" + ((Number) row[8]).longValue();
                if (prev.equals(cur)) matched++;
            }
            if (compared >= 50 && (double) matched / compared >= 0.85) {
                log.warn("Skipping NSE holiday/duplicate delivery file for {}: {}/{} rows match prior day {}",
                        d, matched, compared, prior);
                return true;
            }
        } catch (Exception e) {
            log.debug("Holiday duplicate check skipped for {}: {}", d, e.getMessage());
        }
        return false;
    }

    // ------------------------------------------------------------------ query API

    public Map<String, Object> status() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        boolean open = MarketCalendar.isTradingDay(today)
                && !now.isBefore(LocalTime.of(9, 0)) && !now.isAfter(LocalTime.of(15, 30));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("paperTrades", paperLive());
        m.put("swingTrades", swingLive());
        m.put("backtestGatePassed", gatePassed);
        m.put("swingGatePassed", swingGatePassed);
        m.put("activeVariant", MoverBacktest.ACTIVE_VARIANT);
        m.put("activeSwingVariant", MoverBacktest.ACTIVE_SWING_VARIANT);
        m.put("marketOpen", open);
        m.put("phase", !open ? "CLOSED" : (now.isBefore(LocalTime.of(9, 15)) ? "PREOPEN" : "OPEN_5M"));
        m.put("vix", lastVix);
        m.put("niftyBull", lastNiftyBull);
        m.put("niftyBull200", lastNiftyBull200);
        m.put("capital", capital);
        m.put("riskPct", riskPct);
        m.put("problem", lastProblem);
        m.put("universeSize", universe().size());
        m.put("rules", MoverBacktest.activeRules().describe());
        m.put("swingRules", MoverBacktest.activeSwingRules().describe());
        m.put("sectorMap", sectorMap());
        m.put("maxPerSector", 2);
        m.put("summary", summary("INTRADAY"));
        m.put("swingSummary", summary("POSITIONAL"));

        List<Map<String, Object>> openTrades = jdbc.queryForList(
                "SELECT id, to_char(day, 'YYYY-MM-DD') AS day, horizon, symbol, side, qty, "
                        + "to_char(entry_at, 'YYYY-MM-DD HH24:MI:SS') AS entry_at, "
                        + "entry::float8 AS entry, initial_stop::float8 AS initial_stop, "
                        + "stop::float8 AS stop, target::float8 AS target, score, info, "
                        + "to_char(max_hold_day, 'YYYY-MM-DD') AS max_hold_day "
                        + "FROM mover_trades WHERE status = 'OPEN' ORDER BY entry_at DESC");
        double totalUnrealized = 0;
        if (!openTrades.isEmpty() && zerodha.ready()) {
            try {
                List<String> syms = openTrades.stream().map(x -> (String) x.get("symbol")).distinct().toList();
                Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(syms);
                for (Map<String, Object> t : openTrades) {
                    KiteQuoteClient.Raw q = qMap.get(t.get("symbol"));
                    if (q != null && q.ltp() > 0) {
                        int side = ((Number) t.get("side")).intValue();
                        int qty = ((Number) t.get("qty")).intValue();
                        double entry = ((Number) t.get("entry")).doubleValue();
                        double mark = safeMarkPrice(q, side);
                        double chargesEst = ("POSITIONAL".equals(t.get("horizon")) || "CORE_ENS".equals(t.get("horizon")))
                                ? MoverMath.cncOrderCost(true, entry, qty) + MoverMath.cncOrderCost(false, mark, qty)
                                : MoverMath.misOrderCost(side > 0, entry, qty) + MoverMath.misOrderCost(side < 0, mark, qty);
                        double unrl = (mark - entry) * qty * side - chargesEst;
                        t.put("ltp", MoverMath.round(mark));
                        t.put("unrealized", MoverMath.round(unrl));
                        totalUnrealized += unrl;
                    }
                }
            } catch (Exception ignored) {}
        }
        m.put("openTrades", openTrades);
        m.put("openUnrealized", MoverMath.round(totalUnrealized));

        LocalDate latestIntradayDay = latestDayForPhase("OPEN_5M", "PREOPEN");
        String intradayPhase = null;
        if (latestIntradayDay != null) {
            Integer openCnt = jdbc.queryForObject(
                    "SELECT count(*) FROM mover_scans WHERE day = ? AND phase = 'OPEN_5M'",
                    Integer.class, Date.valueOf(latestIntradayDay));
            intradayPhase = (openCnt != null && openCnt > 0) ? "OPEN_5M" : "PREOPEN";
        }
        m.put("scanDay", latestIntradayDay != null ? latestIntradayDay.toString() : today.toString());
        m.put("scans", latestIntradayDay != null ? scans(latestIntradayDay, intradayPhase, "INTRADAY") : List.of());

        LocalDate latestSwingDay = latestDayForPhase("SWING_EOD", "SWING_EOD");
        m.put("swingDay", latestSwingDay != null ? latestSwingDay.toString() : today.toString());
        m.put("swingScans", latestSwingDay != null ? scans(latestSwingDay, "SWING_EOD", "POSITIONAL") : List.of());
        return m;
    }

    public List<Map<String, Object>> scans(LocalDate day, String phase, String horizon) {
        String sqlBase = "SELECT to_char(day, 'YYYY-MM-DD') AS day, phase, horizon, symbol, direction, "
                + "ltp, prev_close, vwap, gap_sigma, excess_gap_pct, rvol_5m, deliv_ratio, range_compression, "
                + "close_strength, spread_pct, avg_turnover_cr, score, trigger_price, stop_loss, target_1, target_2, "
                + "rs_20d_pct, ema_20, ema_50, status, reason, to_char(updated_at, 'YYYY-MM-DD HH24:MI:SS') AS updated_at "
                + "FROM mover_scans WHERE day = ? ";
        if (phase != null && !phase.isBlank()) {
            return jdbc.queryForList(sqlBase + "AND phase = ? ORDER BY score DESC LIMIT 200", Date.valueOf(day), phase);
        }
        if (horizon != null && !horizon.isBlank()) {
            return jdbc.queryForList(sqlBase + "AND horizon = ? ORDER BY phase DESC, score DESC LIMIT 200", Date.valueOf(day), horizon);
        }
        return jdbc.queryForList(sqlBase + "ORDER BY phase DESC, score DESC LIMIT 250", Date.valueOf(day));
    }

    public List<Map<String, Object>> trades(int days) {
        LocalDate from = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1));
        return jdbc.queryForList(
                "SELECT id, to_char(day, 'YYYY-MM-DD') AS day, horizon, symbol, side, qty, "
                        + "to_char(entry_at, 'YYYY-MM-DD HH24:MI:SS') AS entry_at, entry::float8 AS entry, "
                        + "initial_stop::float8 AS initial_stop, stop::float8 AS stop, target::float8 AS target, "
                        + "score, info, to_char(exit_at, 'YYYY-MM-DD HH24:MI:SS') AS exit_at, "
                        + "exit::float8 AS exit, exit_reason, charges::float8 AS charges, net::float8 AS net, status, "
                        + "to_char(max_hold_day, 'YYYY-MM-DD') AS max_hold_day "
                        + "FROM mover_trades WHERE day >= ? ORDER BY entry_at DESC LIMIT 300",
                Date.valueOf(from));
    }

    public Map<String, Object> summary(String horizon) {
        Map<String, Object> m = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT count(*) AS trades, count(*) FILTER (WHERE net > 0) AS wins, "
                        + "coalesce(sum(net), 0)::float8 AS net, to_char(min(day), 'YYYY-MM-DD') AS since "
                        + "FROM mover_trades WHERE status = 'CLOSED' AND horizon = ?", horizon));
        m.put("open", jdbc.queryForObject("SELECT count(*) FROM mover_trades WHERE status = 'OPEN' AND horizon = ?", Long.class, horizon));
        return m;
    }

    // ------------------------------------------------------------------ private helpers

    synchronized Map<String, String> sectorMap() {
        if (!cachedSectors.isEmpty() && System.currentTimeMillis() - sectorsLoadedAt < 6 * 3600_000L) {
            return cachedSectors;
        }
        Map<String, String> map = new HashMap<>();
        try {
            // Load real NSE sector indices from universe_groups / universe_symbols (BANKNIFTY -> BANK, etc.)
            Map<String, String> grpLabels = new LinkedHashMap<>();
            grpLabels.put("BANKNIFTY", "BANK");
            grpLabels.put("FINNIFTY", "FIN");
            grpLabels.put("AUTO_NIFTY", "AUTO");
            grpLabels.put("IT_NIFTY", "IT");
            grpLabels.put("PHARMA_NIFTY", "PHARMA");
            jdbc.query("SELECT g.group_key, s.symbol FROM universe_symbols s "
                            + "JOIN universe_groups g ON g.id = s.group_id "
                            + "WHERE g.group_key IN ('BANKNIFTY','FINNIFTY','AUTO_NIFTY','IT_NIFTY','PHARMA_NIFTY') AND s.enabled = true",
                    rs -> {
                        String lbl = grpLabels.getOrDefault(rs.getString("group_key"), "OTHER");
                        String sym = "NSE:" + rs.getString("symbol").trim().toUpperCase();
                        map.putIfAbsent(sym, lbl);
                    });
        } catch (Exception e) {
            log.debug("sectorMap load warning: {}", e.getMessage());
        }
        cachedSectors = Map.copyOf(map);
        sectorsLoadedAt = System.currentTimeMillis();
        return cachedSectors;
    }

    private LocalDate latestDayForPhase(String p1, String p2) {
        return jdbc.query("SELECT max(day) FROM mover_scans WHERE phase IN (?, ?)",
                (org.springframework.jdbc.core.PreparedStatementSetter) ps -> { ps.setString(1, p1); ps.setString(2, p2); },
                (org.springframework.jdbc.core.ResultSetExtractor<LocalDate>) rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null);
    }

    private Map<LocalDate, Bar> indexDailyMap(String sym, LocalDate from, LocalDate to) {
        Map<LocalDate, Bar> m = new TreeMap<>();
        for (Bar b : store.dailyBars(sym, from, to)) m.put(b.time().toLocalDate(), b);
        return m;
    }

    private static boolean computeNiftyBull(Map<LocalDate, Bar> niftyDaily) {
        if (niftyDaily.isEmpty()) return true;
        double e50 = 0;
        boolean init = false;
        double last = 0;
        for (Bar b : niftyDaily.values()) {
            last = b.close();
            e50 = init ? (last * (2.0 / 51.0) + e50 * (1.0 - 2.0 / 51.0)) : last;
            init = true;
        }
        return last > e50;
    }

    private static boolean computeNiftyBull200(Map<LocalDate, Bar> niftyDaily) {
        if (niftyDaily.isEmpty()) return true;
        double e50 = 0, e200 = 0;
        boolean init = false;
        double last = 0;
        for (Bar b : niftyDaily.values()) {
            last = b.close();
            e50 = init ? (last * (2.0 / 51.0) + e50 * (1.0 - 2.0 / 51.0)) : last;
            e200 = init ? (last * (2.0 / 201.0) + e200 * (1.0 - 2.0 / 201.0)) : last;
            init = true;
        }
        return last > e50 && last > e200;
    }

    int sizedQty(double entry, double riskPerShare, double notionalCap) {
        if (entry <= 0) return 1;
        int byNotional = Math.max(1, (int) (notionalCap / entry));
        double riskBudget = capital * riskPct;
        if (riskPerShare <= 0 || riskBudget <= 0) return byNotional;
        int byRisk = Math.max(1, (int) (riskBudget / riskPerShare));
        return Math.max(1, Math.min(byNotional, byRisk));
    }

    private static double computeRs20(List<Bar> stockDaily, List<Bar> niftyDaily) {
        if (stockDaily.size() < 21 || niftyDaily.size() < 21) return 0;
        double s1 = stockDaily.get(stockDaily.size() - 1).close();
        double s0 = stockDaily.get(stockDaily.size() - 21).close();
        double n1 = niftyDaily.get(niftyDaily.size() - 1).close();
        double n0 = niftyDaily.get(niftyDaily.size() - 21).close();
        if (s0 <= 0 || n0 <= 0) return 0;
        return ((s1 - s0) / s0 - (n1 - n0) / n0) * 100.0;
    }

    private static LocalDate addTradingDays(LocalDate start, int tradingDays) {
        LocalDate d = start;
        int added = 0;
        while (added < tradingDays) {
            d = d.plusDays(1);
            if (MarketCalendar.isTradingDay(d)) added++;
        }
        return d;
    }

    private boolean hasTradeToday(LocalDate day, String symbol, String horizon) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM mover_trades WHERE day = ? AND symbol = ? AND horizon = ?",
                Integer.class, Date.valueOf(day), symbol, horizon);
        return n != null && n > 0;
    }

    private Double prevCloseBefore(String sym, LocalDate day) {
        List<Double> xs = jdbc.queryForList(
                "SELECT close FROM market_bars WHERE symbol = ? AND timeframe = 'day' AND ts < ? ORDER BY ts DESC LIMIT 1",
                Double.class, sym, Timestamp.valueOf(day.atStartOfDay()));
        return xs.isEmpty() ? null : xs.get(0);
    }

    private double medianFirst5mVolume(String sym, LocalDate day) {
        List<Long> vols = jdbc.queryForList(
                "SELECT volume FROM market_bars WHERE symbol = ? AND timeframe = '5minute' "
                        + "AND ts >= ? AND ts < ? AND ts::time = '09:15:00' ORDER BY ts DESC LIMIT 20",
                Long.class, sym, Timestamp.valueOf(day.minusDays(45).atStartOfDay()), Timestamp.valueOf(day.atStartOfDay()));
        return vols.size() >= 5 ? MoverMath.medianLong(vols) : 0;
    }

    private double priorDeliveryRatio(String sym, List<Bar> prevDaily) {
        if (prevDaily.isEmpty()) return 1.0;
        String bare = sym.startsWith("NSE:") ? sym.substring(4) : sym;
        LocalDate prevDate = prevDaily.get(prevDaily.size() - 1).time().toLocalDate();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT trade_date, COALESCE(deliv_pct, 0)::float8 AS dp FROM nse_delivery_data "
                        + "WHERE symbol = ? AND trade_date <= ? ORDER BY trade_date DESC LIMIT 22",
                bare, Date.valueOf(prevDate));
        if (rows.size() < 10) return 1.0;
        double latest = ((Number) rows.get(0).get("dp")).doubleValue();
        List<Double> hist = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            double v = ((Number) rows.get(i).get("dp")).doubleValue();
            if (v > 0) hist.add(v);
        }
        double med = MoverMath.median(hist);
        return (latest > 0 && med > 0) ? (latest / med) : 1.0;
    }

    private static double quotePrice(KiteQuoteClient.Raw q, double fallback) {
        return (q != null && q.ltp() > 0) ? q.ltp() : fallback;
    }

    /** Guard against crossed/wide pre-open order books (e.g. +10% bids before 09:15 IST). */
    private static double safeMarkPrice(KiteQuoteClient.Raw q, int side) {
        double ltp = q.ltp();
        boolean bookOk = q.bid() > 0 && q.ask() > q.bid() && ltp > 0 && (q.ask() - q.bid()) / ltp <= 0.02;
        if (!bookOk) return ltp;
        return side > 0 ? q.bid() : q.ask();
    }

    private static String skipReason(MoverBacktest.Rules r, double absGapSigma, double absExcess, double rvol,
                                     double delivRatio, double comp, double closeAligned, double spreadPct,
                                     double vix, boolean preopen) {
        if (vix > r.maxVix()) return String.format("VIX %.1f > %.0f", vix, r.maxVix());
        if (delivRatio < r.minDelivRatio()) return String.format("DelivRatio %.2fx < %.2fx", delivRatio, r.minDelivRatio());
        if (comp > r.maxCompression()) return String.format("Prev range %.2f ATR > %.2f", comp, r.maxCompression());
        if (absGapSigma < r.minGapSigma() || absGapSigma > r.maxGapSigma())
            return String.format("GapSigma %.2f outside [%.2f, %.2f]", absGapSigma, r.minGapSigma(), r.maxGapSigma());
        if (absExcess < r.minExcessGapPct()) return String.format("ExcessGap %.2f%% < %.2f%%", absExcess, r.minExcessGapPct());
        if (!preopen && rvol < r.minRvol()) return String.format("RVOL %.2fx < %.2fx", rvol, r.minRvol());
        if (!preopen && closeAligned < r.minCloseAligned())
            return String.format("CloseStrength %.2f < %.2f", closeAligned, r.minCloseAligned());
        if (spreadPct > 0.20) return String.format("Spread %.2f%% > 0.20%%", spreadPct);
        return null;
    }

    private void upsertScans(List<ScanRow> rows) {
        if (rows.isEmpty()) return;
        Timestamp now = Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST));
        List<Object[]> args = new ArrayList<>(rows.size());
        for (ScanRow s : rows) {
            args.add(new Object[]{Date.valueOf(s.day()), s.phase(), s.horizon(), s.symbol(), s.direction(),
                    s.ltp(), s.prevClose(), s.vwap(), s.gapSigma(), s.excessGapPct(),
                    s.rvol5m(), s.delivRatio(), s.rangeCompression(), s.closeStrength(),
                    s.spreadPct(), s.avgTurnoverCr(), s.score(),
                    s.triggerPrice(), s.stopLoss(), s.target1(), s.target2(),
                    s.rs20dPct(), s.ema20(), s.ema50(), s.status(), s.reason(), now});
        }
        jdbc.batchUpdate("INSERT INTO mover_scans "
                + "(day, phase, horizon, symbol, direction, ltp, prev_close, vwap, gap_sigma, excess_gap_pct, "
                + "rvol_5m, deliv_ratio, range_compression, close_strength, spread_pct, avg_turnover_cr, score, "
                + "trigger_price, stop_loss, target_1, target_2, rs_20d_pct, ema_20, ema_50, status, reason, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (day, phase, symbol) DO UPDATE SET "
                + "horizon=EXCLUDED.horizon, direction=EXCLUDED.direction, ltp=EXCLUDED.ltp, prev_close=EXCLUDED.prev_close, "
                + "vwap=EXCLUDED.vwap, gap_sigma=EXCLUDED.gap_sigma, excess_gap_pct=EXCLUDED.excess_gap_pct, "
                + "rvol_5m=EXCLUDED.rvol_5m, deliv_ratio=EXCLUDED.deliv_ratio, range_compression=EXCLUDED.range_compression, "
                + "close_strength=EXCLUDED.close_strength, spread_pct=EXCLUDED.spread_pct, "
                + "avg_turnover_cr=EXCLUDED.avg_turnover_cr, score=EXCLUDED.score, trigger_price=EXCLUDED.trigger_price, "
                + "stop_loss=EXCLUDED.stop_loss, target_1=EXCLUDED.target_1, target_2=EXCLUDED.target_2, "
                + "rs_20d_pct=EXCLUDED.rs_20d_pct, ema_20=EXCLUDED.ema_20, ema_50=EXCLUDED.ema_50, "
                + "status=EXCLUDED.status, reason=EXCLUDED.reason, updated_at=EXCLUDED.updated_at", args);
    }

    private record ScanCandidate(ScanRow row, KiteQuoteClient.Raw quote, double atr14, int dir) {}

    private record ScanRow(
            LocalDate day, String phase, String horizon, String symbol, String direction,
            double ltp, double prevClose, double vwap, double gapSigma, double excessGapPct,
            double rvol5m, double delivRatio, double rangeCompression, double closeStrength,
            double spreadPct, double avgTurnoverCr, double score,
            double triggerPrice, double stopLoss, double target1, double target2,
            double rs20dPct, double ema20, double ema50, String status, String reason
    ) {
        ScanRow withStatus(String newStatus, String newReason) {
            return new ScanRow(day, phase, horizon, symbol, direction, ltp, prevClose, vwap, gapSigma, excessGapPct,
                    rvol5m, delivRatio, rangeCompression, closeStrength, spreadPct, avgTurnoverCr, score,
                    triggerPrice, stopLoss, target1, target2, rs20dPct, ema20, ema50, newStatus, newReason);
        }
    }
}
