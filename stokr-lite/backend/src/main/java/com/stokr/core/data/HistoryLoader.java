package com.stokr.core.data;

import com.stokr.core.model.Bar;
import com.stokr.core.strategy.CashMomentumSwingStrategy;
import com.stokr.marketdata.MarketCalendar;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loads history from Zerodha into market_bars: index and India VIX minute + daily bars for the
 * option strategies, daily bars for the cash universe. One job at a time; a small top-up runs
 * automatically after every close so backtests and the live cash strategy stay current.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HistoryLoader {

    public static final List<String> INDEX_SYMBOLS = List.of("NIFTY_50", "NIFTY_BANK", "INDIA_VIX");

    private final KiteHistoricalClient kite;
    private final MarketDataStore store;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "history-loader");
        t.setDaemon(true);
        return t;
    });

    private volatile Map<String, Object> status = Map.of("state", "IDLE");

    public Map<String, Object> status() {
        return status;
    }

    /** True when Zerodha history can be fetched (API key configured and a valid access token). */
    public boolean zerodhaReady() {
        try {
            return kite.ready();
        } catch (Exception e) {
            return false;
        }
    }

    /** Starts a load; false when one is already running. */
    public synchronized boolean start(LocalDate from, LocalDate to, boolean indicesMinute, boolean indicesDaily,
                                      List<String> stocksDaily) {
        if ("RUNNING".equals(status.get("state"))) return false;
        List<String[]> jobs = new ArrayList<>();
        for (String s : INDEX_SYMBOLS) {
            if (indicesDaily) jobs.add(new String[]{s, MarketDataStore.DAY});
            if (indicesMinute) jobs.add(new String[]{s, MarketDataStore.MINUTE});
        }
        for (String s : stocksDaily) jobs.add(new String[]{s, MarketDataStore.DAY});
        setStatus("RUNNING", jobs.size(), 0, 0, null, from, to);
        worker.submit(() -> run(jobs, from, to));
        return true;
    }

    private void run(List<String[]> jobs, LocalDate from, LocalDate to) {
        int done = 0;
        long bars = 0;
        List<String> errors = new ArrayList<>();
        for (String[] j : jobs) {
            try {
                List<Bar> b = kite.fetch(j[0], j[1], from, to);
                bars += store.saveBars(j[0], j[1], b);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.add("interrupted");
                break;
            } catch (Exception e) {
                errors.add(j[0] + " " + j[1] + ": " + e.getMessage());
                log.warn("history load failed for {} {}: {}", j[0], j[1], e.getMessage());
            }
            done++;
            setStatus("RUNNING", jobs.size(), done, bars, errors, from, to);
        }
        setStatus(errors.isEmpty() ? "DONE" : "DONE_WITH_ERRORS", jobs.size(), done, bars, errors, from, to);
        log.info("history load finished: {} jobs, {} bars, {} errors", done, bars, errors.size());
    }

    private void setStatus(String state, int total, int done, long bars, List<String> errors, LocalDate from, LocalDate to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", state);
        m.put("from", from.toString());
        m.put("to", to.toString());
        m.put("jobs", total);
        m.put("done", done);
        m.put("bars", bars);
        m.put("errors", errors == null ? List.of() : List.copyOf(errors.size() > 50 ? errors.subList(0, 50) : errors));
        m.put("updatedAt", LocalDateTime.now(MarketCalendar.IST).toString());
        status = m;
    }

    /** How much history backtests need; the auto-backfill fills up to this. */
    public static final int TARGET_DAYS = 365;
    /** Daily bars (indices, VIX, NIFTY 50 stocks) are cheap; keep ~5 years so positional strategies can be validated. */
    public static final int DAILY_TARGET_DAYS = 5 * 365 + 30;
    private static final java.time.Duration RETRY_AFTER = java.time.Duration.ofHours(6);
    private volatile java.time.Instant lastAutoAttempt = java.time.Instant.EPOCH;

    /**
     * Every 10 minutes: if Zerodha is connected and less than a year of NIFTY minute history is
     * stored, load the missing year in the background (no button needed). Retries at most every 6 hours.
     */
    @Scheduled(fixedDelay = 600_000, initialDelay = 120_000)
    public void autoBackfill() {
        if ("RUNNING".equals(status.get("state")) || !kite.ready()) return;
        if (java.time.Instant.now().isBefore(lastAutoAttempt.plus(RETRY_AFTER))) return;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalDate earliest = store.earliestBar("NIFTY_50", MarketDataStore.MINUTE);
        if (earliest != null && !earliest.isAfter(today.minusDays(TARGET_DAYS - 10))) {
            // Minute history is complete; daily strategies need several years of daily bars to be judged.
            LocalDate earliestDaily = store.earliestBar("NIFTY_50", MarketDataStore.DAY);
            if (earliestDaily != null && !earliestDaily.isAfter(today.minusDays(DAILY_TARGET_DAYS - 10))) return;
            lastAutoAttempt = java.time.Instant.now();
            log.info("history auto-backfill: daily history starts {}, loading {} days of daily bars", earliestDaily, DAILY_TARGET_DAYS);
            start(today.minusDays(DAILY_TARGET_DAYS), today, false, true, CashMomentumSwingStrategy.NIFTY_50);
            return;
        }
        lastAutoAttempt = java.time.Instant.now();
        log.info("history auto-backfill: stored minute history starts {}, loading the last {} days", earliest, TARGET_DAYS);
        start(today.minusDays(TARGET_DAYS), today, true, true, CashMomentumSwingStrategy.NIFTY_50);
    }

    /** After each close: top up the last week so data never goes stale. */
    @Scheduled(cron = "0 45 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void dailyTopUp() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(today)) return;
        if (!kite.ready()) {
            log.warn("history top-up skipped: Zerodha not connected");
            return;
        }
        start(today.minusDays(7), today, true, true, CashMomentumSwingStrategy.NIFTY_50);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
