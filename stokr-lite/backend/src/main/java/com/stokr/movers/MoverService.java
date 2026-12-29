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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Morning Movers quant scanner and paper execution engine (PAPER ONLY — never places real orders).
 *
 * <ol>
 *   <li><b>09:08–09:14 IST (`PREOPEN`):</b> scans Kite pre-open quotes across liquid F&amp;O equities, computing
 *       beta-adjusted ExcessGap, ATR-normalized Gap_Sigma, and prior-day Institutional Delivery Spike + Range Compression.</li>
 *   <li><b>09:20–09:26 IST (`OPEN_5M`):</b> confirms with the real 09:15–09:20 5-minute bar (`RVOL_5m`, close strength,
 *       VWAP alignment, bid/ask spread) and opens PAPER trades only if the rule set has passed the 2025 vs 2026
 *       out-of-sample gate ({@link MoverBacktest}).</li>
 *   <li><b>09:21–15:10 IST:</b> marks open paper trades live, trails stop to breakeven at +1.0R, enforces VWAP
 *       cross-back (after 09:45), hard stops/targets, and EOD exit at 15:10.</li>
 *   <li><b>16:15 &amp; 18:45 IST:</b> syncs closing 5-min/daily bars and NSE `sec_bhavdata_full` delivery percentages.</li>
 * </ol>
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

    private volatile boolean gateEvaluated = false;
    private volatile boolean gatePassed = false;
    private volatile Map<String, Object> labCache;
    private volatile long labCachedAt = 0;

    private volatile LocalDate tokenDate;
    private final Map<String, String> nseEqTokens = new ConcurrentHashMap<>();
    private volatile List<String> cachedUniverse = List.of();
    private volatile LocalDate openScanDoneDay;
    private volatile LocalDate preopenScanDay;
    private volatile Double lastVix;
    private volatile String lastProblem;
    private final AtomicBoolean scanning = new AtomicBoolean(false);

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
            } catch (Exception e) {
                log.warn("Morning Movers initial lab check deferred: {}", e.getMessage());
            }
        }, "movers-gate-init");
        t.setDaemon(true);
        t.start();
    }

    public synchronized Map<String, Object> labReport(boolean force) {
        long ageMs = System.currentTimeMillis() - labCachedAt;
        if (force || labCache == null || ageMs > 30 * 60_000L) {
            Map<String, Object> report = MoverBacktest.runFromDb(jdbc);
            labCache = report;
            labCachedAt = System.currentTimeMillis();
            gatePassed = Boolean.TRUE.equals(report.get("activePassed"));
            gateEvaluated = true;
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

    // ------------------------------------------------------------------ universe & tokens

    /** Top liquid equities stored in market_bars (5minute) or highest 20-day NSE delivery turnover. */
    public List<String> universe() {
        if (!cachedUniverse.isEmpty()) return cachedUniverse;
        List<String> from5m = jdbc.queryForList(
                "SELECT DISTINCT symbol FROM market_bars WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' ORDER BY symbol",
                String.class);
        if (!from5m.isEmpty()) {
            cachedUniverse = from5m;
            return cachedUniverse;
        }
        List<String> fromDeliv = jdbc.queryForList(
                "SELECT 'NSE:' || symbol FROM ("
                        + "SELECT symbol, avg(close_price * total_qty) AS turn "
                        + "FROM nse_delivery_data WHERE trade_date >= current_date - 45 "
                        + "GROUP BY symbol ORDER BY turn DESC LIMIT 45) t",
                String.class);
        cachedUniverse = fromDeliv;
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

    @Scheduled(cron = "8 20,22 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledOpen5m() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!enabled || !MarketCalendar.isTradingDay(today) || !zerodha.ready()) return;
        if (today.equals(openScanDoneDay)) return;
        runOpen5mScan(today, true);
    }

    @Scheduled(fixedDelay = 30_000)
    public void manageOpenTrades() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(today)) return;
        if (now.isBefore(LocalTime.of(9, 15)) || now.isAfter(LocalTime.of(15, 20))) return;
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
        } catch (Exception e) {
            log.warn("NSE delivery sync failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ scan implementations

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
            List<Bar> niftyDaily = store.dailyBars("NIFTY_50", day.minusDays(90), day.minusDays(1));
            double niftyPrev = niftyDaily.isEmpty() ? 0 : niftyDaily.get(niftyDaily.size() - 1).close();

            MoverBacktest.Rules r = MoverBacktest.activeRules();
            List<ScanRow> rows = new ArrayList<>();
            for (String sym : syms) {
                KiteQuoteClient.Raw q = qMap.get(sym);
                if (q == null || q.ltp() <= 0) continue;
                Double prevClose = prevCloseBefore(sym, day);
                List<Bar> prevDaily = store.dailyBars(sym, day.minusDays(90), day.minusDays(1));
                if (prevDaily.size() < 20) continue;
                double atr14 = MoverMath.atr(prevDaily, 14);
                if (Double.isNaN(atr14) || atr14 <= 0) continue;
                Bar prevBar = prevDaily.get(prevDaily.size() - 1);
                double pClose = prevClose != null && prevClose > 0 ? prevClose : prevBar.close();
                double px = q.ltp();
                double beta = MoverMath.beta(prevDaily, niftyDaily, 30);
                double gapSigma = MoverMath.gapSigma(px, pClose, atr14);
                double excessGap = (niftyPrev > 0 && niftyPrice > 0)
                        ? MoverMath.excessGapPct(px, pClose, beta, niftyPrice, niftyPrev)
                        : ((px - pClose) / pClose * 100.0);
                double delivRatio = priorDeliveryRatio(sym, prevDaily);
                double compression = (prevBar.high() - prevBar.low()) / atr14;
                double spreadPct = (q.bid() > 0 && q.ask() > q.bid()) ? (q.ask() - q.bid()) / px * 100.0 : 0.0;
                double turnCr = MoverMath.medianTurnoverCr(prevDaily, 20);
                double score = MoverMath.score(Math.abs(gapSigma), Math.abs(excessGap), 0, delivRatio, compression, 0.7);
                String dir = gapSigma >= 0 ? "LONG" : "SHORT";
                String reason = skipReason(r, Math.abs(gapSigma), Math.abs(excessGap), 99.0, delivRatio, compression, 1.0, spreadPct, vix, true);
                String status = reason == null ? "CANDIDATE" : "SKIPPED";
                rows.add(new ScanRow(day, "PREOPEN", sym, dir, MoverMath.round(px), MoverMath.round(pClose),
                        MoverMath.round(px), MoverMath.round(gapSigma), MoverMath.round(excessGap),
                        0.0, MoverMath.round(delivRatio), MoverMath.round(compression),
                        0.5, MoverMath.round(spreadPct), MoverMath.round(turnCr), score, status,
                        reason == null ? "Pre-open setup aligned — waiting 09:20 RVOL confirmation" : reason));
            }
            upsertScans(rows);
            preopenScanDay = day;
            log.info("Morning Movers PREOPEN scan {} completed: {} rows", day, rows.size());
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
            List<Bar> niftyDaily = store.dailyBars("NIFTY_50", day.minusDays(90), day.minusDays(1));
            double niftyPrev = niftyDaily.isEmpty() ? 0 : niftyDaily.get(niftyDaily.size() - 1).close();

            // Fetch NIFTY 09:15 5-min close if available
            try {
                List<Bar> n5m = history.fetchToken("256265", "5minute", day, day);
                if (!n5m.isEmpty()) niftyNow = n5m.get(0).close();
            } catch (Exception ignored) {}

            MoverBacktest.Rules r = MoverBacktest.activeRules();
            List<ScanCandidate> eligible = new ArrayList<>();
            List<ScanRow> allRows = new ArrayList<>();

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
                double beta = MoverMath.beta(prevDaily, niftyDaily, 30);
                double gapSigma = MoverMath.gapSigma(b0.close(), prevClose, atr14);
                double excessGap = (niftyPrev > 0 && niftyNow > 0)
                        ? MoverMath.excessGapPct(b0.close(), prevClose, beta, niftyNow, niftyPrev)
                        : ((b0.close() - prevClose) / prevClose * 100.0);
                double delivRatio = priorDeliveryRatio(sym, prevDaily);
                double compression = (prevBar.high() - prevBar.low()) / atr14;
                double cs = MoverMath.closeStrength(b0);
                double vwap = MoverMath.vwap(todayBars);
                KiteQuoteClient.Raw q = qMap.get(sym);
                double livePx = (q != null && q.ltp() > 0) ? q.ltp() : b0.close();
                double spreadPct = (q != null && q.bid() > 0 && q.ask() > q.bid()) ? (q.ask() - q.bid()) / livePx * 100.0 : 0.0;
                double turnCr = MoverMath.medianTurnoverCr(prevDaily, 20);

                int dir = (gapSigma > 0 && excessGap > 0) ? 1 : ((gapSigma < 0 && excessGap < 0) ? -1 : 0);
                double closeAligned = dir >= 0 ? cs : (1.0 - cs);
                double score = MoverMath.score(Math.abs(gapSigma), Math.abs(excessGap), rvol, delivRatio, compression, closeAligned);
                String dirStr = dir >= 0 ? "LONG" : "SHORT";
                String reason = dir == 0
                        ? "Gap & ExcessGap disagree"
                        : skipReason(r, Math.abs(gapSigma), Math.abs(excessGap), rvol, delivRatio, compression, closeAligned, spreadPct, vix, false);

                ScanRow row = new ScanRow(day, "OPEN_5M", sym, dirStr, MoverMath.round(livePx), MoverMath.round(prevClose),
                        MoverMath.round(vwap), MoverMath.round(gapSigma), MoverMath.round(excessGap),
                        MoverMath.round(rvol), MoverMath.round(delivRatio), MoverMath.round(compression),
                        MoverMath.round(cs), MoverMath.round(spreadPct), MoverMath.round(turnCr), score,
                        reason == null ? "SIGNAL" : "SKIPPED",
                        reason == null ? "Passed all rules" : reason);
                if (reason == null) {
                    eligible.add(new ScanCandidate(row, q, atr14, dir));
                } else {
                    allRows.add(row);
                }
            }

            eligible.sort((a, b) -> Double.compare(b.row().score(), a.row().score()));
            boolean canTrade = allowPaperEntry && paperLive()
                    && LocalTime.now(MarketCalendar.IST).isBefore(LocalTime.of(9, 45));
            int taken = 0;
            for (ScanCandidate c : eligible) {
                ScanRow row = c.row();
                if (taken < r.maxPositions() && !hasTradeToday(day, row.symbol())) {
                    if (canTrade) {
                        openPaperTrade(day, c, r);
                        row = row.withStatus("TAKEN", "Paper trade opened (" + MoverBacktest.ACTIVE_VARIANT + ")");
                        taken++;
                    } else {
                        row = row.withStatus("SIGNAL", paperLive()
                                ? "Setup valid (after 09:45 window — signal logged)"
                                : "Record-only mode (out-of-sample gate inactive)");
                    }
                } else if (taken >= r.maxPositions()) {
                    row = row.withStatus("SKIPPED", "Max " + r.maxPositions() + " morning positions reached");
                }
                allRows.add(row);
            }

            upsertScans(allRows);
            openScanDoneDay = day;
            log.info("Morning Movers OPEN_5M scan {} finished: {} scanned, {} eligible, {} paper opened",
                    day, allRows.size(), eligible.size(), taken);
            return allRows.size();
        } catch (Exception e) {
            lastProblem = e.getMessage();
            log.warn("OPEN_5M scan failed: {}", e.getMessage());
            return 0;
        } finally {
            scanning.set(false);
        }
    }

    private void openPaperTrade(LocalDate day, ScanCandidate c, MoverBacktest.Rules r) {
        ScanRow row = c.row();
        double rawPx = row.ltp();
        if (c.quote() != null) {
            if (c.dir() > 0 && c.quote().ask() > 0) rawPx = c.quote().ask();
            else if (c.dir() < 0 && c.quote().bid() > 0) rawPx = c.quote().bid();
        }
        int qty = Math.max(1, (int) (r.notional() / rawPx));
        double risk = Math.max(0.005 * rawPx, Math.min(0.025 * rawPx, r.atrStopMult() * c.atr14()));
        double stop = MoverMath.round(c.dir() > 0 ? rawPx - risk : rawPx + risk);
        double target = MoverMath.round(c.dir() > 0 ? rawPx + r.targetR() * risk : rawPx - r.targetR() * risk);
        String info = String.format("score=%.1f gap=%.2fσ ex=%.2f%% rvol=%.2fx deliv=%.2fx comp=%.2f",
                row.score(), row.gapSigma(), row.excessGapPct(), row.rvol5m(), row.delivRatio(), row.rangeCompression());
        jdbc.update("INSERT INTO mover_trades (day, symbol, side, qty, entry_at, entry, initial_stop, stop, target, score, info, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                Date.valueOf(day), row.symbol(), c.dir(), qty,
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)),
                MoverMath.round(rawPx), stop, stop, target, row.score(), info);
    }

    private void tickOpenTrades(LocalDate day, LocalTime now) {
        List<Map<String, Object>> open = jdbc.queryForList(
                "SELECT id, symbol, side, qty, entry, initial_stop, stop, target FROM mover_trades WHERE status = 'OPEN' ORDER BY entry_at");
        if (open.isEmpty()) return;

        List<String> syms = new ArrayList<>();
        for (Map<String, Object> o : open) syms.add((String) o.get("symbol"));
        Map<String, KiteQuoteClient.Raw> qMap = quotes.quotes(syms);
        Map<String, String> tokens = ensureNseTokens();
        MoverBacktest.Rules r = MoverBacktest.activeRules();

        for (Map<String, Object> o : open) {
            long id = ((Number) o.get("id")).longValue();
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
            double risk = Math.abs(entry - initStop);
            boolean beDone = Math.abs(stop - entry) < 1e-6;

            String exitReason = null;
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
                String tok = tokens.get(sym);
                if (tok != null) {
                    try {
                        List<Bar> b = history.fetchToken(tok, "5minute", day, day);
                        if (!b.isEmpty()) {
                            double vw = MoverMath.vwap(b);
                            double lastC = b.get(b.size() - 1).close();
                            if ((side > 0 && lastC < vw) || (side < 0 && lastC > vw)) {
                                exitReason = "VWAP";
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }

            if (exitReason == null && !now.isBefore(LocalTime.of(15, 10))) {
                exitReason = "EOD";
            }

            if (exitReason != null) {
                double exitPx = MoverMath.round(markPx);
                double charges = MoverMath.misOrderCost(side > 0, entry, qty)
                        + MoverMath.misOrderCost(side < 0, exitPx, qty);
                double net = (exitPx - entry) * qty * side - charges;
                jdbc.update("UPDATE mover_trades SET exit_at = ?, exit = ?, exit_reason = ?, charges = ?, net = ?, status = 'CLOSED' WHERE id = ?",
                        Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)),
                        exitPx, exitReason, MoverMath.round(charges), MoverMath.round(net), id);
                log.info("Morning Movers CLOSED {} {} @ {} ({}): net={}", sym, side > 0 ? "LONG" : "SHORT",
                        exitPx, exitReason, Math.round(net));
            }
        }
    }

    // ------------------------------------------------------------------ sync helpers

    public Map<String, Object> syncAllRecent() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        int delivRows = syncNseDelivery(today.minusDays(7), today);
        int barRows = syncStockBars(today.minusDays(5), today);
        labCache = null;
        return Map.of("deliveryRows", delivRows, "barsSaved", barRows);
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

    // ------------------------------------------------------------------ query API helpers

    public Map<String, Object> status() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        boolean open = MarketCalendar.isTradingDay(today)
                && !now.isBefore(LocalTime.of(9, 0)) && !now.isAfter(LocalTime.of(15, 30));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("paperTrades", paperLive());
        m.put("backtestGatePassed", gatePassed);
        m.put("activeVariant", MoverBacktest.ACTIVE_VARIANT);
        m.put("marketOpen", open);
        m.put("phase", !open ? "CLOSED" : (now.isBefore(LocalTime.of(9, 15)) ? "PREOPEN" : "OPEN_5M"));
        m.put("vix", lastVix);
        m.put("problem", lastProblem);
        m.put("universeSize", universe().size());
        m.put("rules", MoverBacktest.activeRules().describe());
        m.put("summary", summary());

        // Attach live M2M for open positions
        List<Map<String, Object>> openTrades = jdbc.queryForList(
                "SELECT id, to_char(day, 'YYYY-MM-DD') AS day, symbol, side, qty, "
                        + "to_char(entry_at, 'YYYY-MM-DD HH24:MI:SS') AS entry_at, "
                        + "entry::float8 AS entry, initial_stop::float8 AS initial_stop, "
                        + "stop::float8 AS stop, target::float8 AS target, score, info "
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
                        double mark = side > 0 ? (q.bid() > 0 ? q.bid() : q.ltp()) : (q.ask() > 0 ? q.ask() : q.ltp());
                        double chargesEst = MoverMath.misOrderCost(side > 0, entry, qty) + MoverMath.misOrderCost(side < 0, mark, qty);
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

        LocalDate latestDay = latestScanDay();
        m.put("scanDay", latestDay != null ? latestDay.toString() : today.toString());
        m.put("scans", scans(latestDay != null ? latestDay : today, null));
        return m;
    }

    public List<Map<String, Object>> scans(LocalDate day, String phase) {
        if (phase != null && !phase.isBlank()) {
            return jdbc.queryForList(
                    "SELECT to_char(day, 'YYYY-MM-DD') AS day, phase, symbol, direction, ltp, prev_close, vwap, "
                            + "gap_sigma, excess_gap_pct, rvol_5m, deliv_ratio, range_compression, close_strength, "
                            + "spread_pct, avg_turnover_cr, score, status, reason, "
                            + "to_char(updated_at, 'YYYY-MM-DD HH24:MI:SS') AS updated_at "
                            + "FROM mover_scans WHERE day = ? AND phase = ? ORDER BY score DESC",
                    Date.valueOf(day), phase);
        }
        return jdbc.queryForList(
                "SELECT to_char(day, 'YYYY-MM-DD') AS day, phase, symbol, direction, ltp, prev_close, vwap, "
                        + "gap_sigma, excess_gap_pct, rvol_5m, deliv_ratio, range_compression, close_strength, "
                        + "spread_pct, avg_turnover_cr, score, status, reason, "
                        + "to_char(updated_at, 'YYYY-MM-DD HH24:MI:SS') AS updated_at "
                        + "FROM mover_scans WHERE day = ? ORDER BY phase DESC, score DESC LIMIT 60",
                Date.valueOf(day));
    }

    public List<Map<String, Object>> trades(int days) {
        LocalDate from = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1));
        return jdbc.queryForList(
                "SELECT id, to_char(day, 'YYYY-MM-DD') AS day, symbol, side, qty, "
                        + "to_char(entry_at, 'YYYY-MM-DD HH24:MI:SS') AS entry_at, entry::float8 AS entry, "
                        + "initial_stop::float8 AS initial_stop, stop::float8 AS stop, target::float8 AS target, "
                        + "score, info, to_char(exit_at, 'YYYY-MM-DD HH24:MI:SS') AS exit_at, "
                        + "exit::float8 AS exit, exit_reason, charges::float8 AS charges, net::float8 AS net, status "
                        + "FROM mover_trades WHERE day >= ? ORDER BY entry_at DESC LIMIT 300",
                Date.valueOf(from));
    }

    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT count(*) AS trades, count(*) FILTER (WHERE net > 0) AS wins, "
                        + "coalesce(sum(net), 0)::float8 AS net, to_char(min(day), 'YYYY-MM-DD') AS since "
                        + "FROM mover_trades WHERE status = 'CLOSED'"));
        m.put("open", jdbc.queryForObject("SELECT count(*) FROM mover_trades WHERE status = 'OPEN'", Long.class));
        return m;
    }

    // ------------------------------------------------------------------ private helpers

    private LocalDate latestScanDay() {
        return jdbc.query("SELECT max(day) FROM mover_scans", rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null);
    }

    private boolean hasTradeToday(LocalDate day, String symbol) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM mover_trades WHERE day = ? AND symbol = ?",
                Integer.class, Date.valueOf(day), symbol);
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
            args.add(new Object[]{Date.valueOf(s.day()), s.phase(), s.symbol(), s.direction(),
                    s.ltp(), s.prevClose(), s.vwap(), s.gapSigma(), s.excessGapPct(),
                    s.rvol5m(), s.delivRatio(), s.rangeCompression(), s.closeStrength(),
                    s.spreadPct(), s.avgTurnoverCr(), s.score(), s.status(), s.reason(), now});
        }
        jdbc.batchUpdate("INSERT INTO mover_scans "
                + "(day, phase, symbol, direction, ltp, prev_close, vwap, gap_sigma, excess_gap_pct, "
                + "rvol_5m, deliv_ratio, range_compression, close_strength, spread_pct, avg_turnover_cr, "
                + "score, status, reason, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (day, phase, symbol) DO UPDATE SET "
                + "direction=EXCLUDED.direction, ltp=EXCLUDED.ltp, prev_close=EXCLUDED.prev_close, vwap=EXCLUDED.vwap, "
                + "gap_sigma=EXCLUDED.gap_sigma, excess_gap_pct=EXCLUDED.excess_gap_pct, rvol_5m=EXCLUDED.rvol_5m, "
                + "deliv_ratio=EXCLUDED.deliv_ratio, range_compression=EXCLUDED.range_compression, "
                + "close_strength=EXCLUDED.close_strength, spread_pct=EXCLUDED.spread_pct, "
                + "avg_turnover_cr=EXCLUDED.avg_turnover_cr, score=EXCLUDED.score, status=EXCLUDED.status, "
                + "reason=EXCLUDED.reason, updated_at=EXCLUDED.updated_at", args);
    }

    private record ScanCandidate(ScanRow row, KiteQuoteClient.Raw quote, double atr14, int dir) {}

    private record ScanRow(
            LocalDate day, String phase, String symbol, String direction, double ltp, double prevClose, double vwap,
            double gapSigma, double excessGapPct, double rvol5m, double delivRatio, double rangeCompression,
            double closeStrength, double spreadPct, double avgTurnoverCr, double score, String status, String reason
    ) {
        ScanRow withStatus(String newStatus, String newReason) {
            return new ScanRow(day, phase, symbol, direction, ltp, prevClose, vwap, gapSigma, excessGapPct, rvol5m,
                    delivRatio, rangeCompression, closeStrength, spreadPct, avgTurnoverCr, score, newStatus, newReason);
        }
    }
}
