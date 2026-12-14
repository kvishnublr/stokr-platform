package com.stokr.core.web;

import com.stokr.core.data.BhavcopyLoader;
import com.stokr.core.data.HistoryLoader;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.data.ModelCalibration;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** History for backtests. Reading is for any signed-in user; loading needs ADMIN (under /api/admin). */
@RestController
@RequiredArgsConstructor
public class DataController {

    private final MarketDataStore store;
    private final HistoryLoader history;
    private final BhavcopyLoader bhavcopy;
    private final ModelCalibration calibration;

    private volatile List<Map<String, Object>> coverageCache;
    private volatile long coverageAt;

    /** Per-series data coverage. Whole-table aggregates over growing tables: cached for 5 minutes. */
    @GetMapping("/api/core/data/coverage")
    public List<Map<String, Object>> coverage() {
        long now = System.currentTimeMillis();
        if (coverageCache == null || now - coverageAt > 5 * 60_000) {
            coverageCache = store.coverage();
            coverageAt = now;
        }
        return coverageCache;
    }

    @GetMapping("/api/core/data/status")
    public Map<String, Object> status() {
        return Map.of("history", history.status(), "bhavcopy", bhavcopy.status(), "zerodhaConnected", history.zerodhaReady(),
                "targetDays", HistoryLoader.TARGET_DAYS);
    }

    @GetMapping("/api/core/data/calibration")
    public Map<String, Object> calibration(@RequestParam(defaultValue = "NIFTY") String underlying,
                                           @RequestParam LocalDate from, @RequestParam LocalDate to) {
        return calibration.report(underlying, from, to);
    }

    public record RangeRequest(LocalDate from, LocalDate to) {}

    /** NIFTY 50 and India VIX minute + daily bars for the range. */
    @PostMapping("/api/admin/core/data/load")
    public Map<String, Object> load(@RequestBody RangeRequest r) {
        validate(r.from(), r.to(), 3);
        return Map.of("started", history.start(r.from(), r.to()), "status", history.status());
    }

    @PostMapping("/api/admin/core/data/bhavcopy")
    public Map<String, Object> loadBhavcopy(@RequestBody RangeRequest r) {
        validate(r.from(), r.to(), 6); // one file per day; days already stored are skipped
        return Map.of("started", bhavcopy.start(r.from(), r.to()), "status", bhavcopy.status());
    }

    private static void validate(LocalDate from, LocalDate to, int maxYears) {
        if (from == null || to == null || to.isBefore(from)) throw new IllegalArgumentException("Invalid date range");
        if (to.toEpochDay() - from.toEpochDay() > maxYears * 366L) {
            throw new IllegalArgumentException("Range is limited to " + maxYears + " years");
        }
    }
}
