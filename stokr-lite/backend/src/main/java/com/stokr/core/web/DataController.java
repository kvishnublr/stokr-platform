package com.stokr.core.web;

import com.stokr.core.data.BhavcopyLoader;
import com.stokr.core.data.HistoryLoader;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.data.ModelCalibration;
import com.stokr.core.market.Universe;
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

    @GetMapping("/api/core/data/coverage")
    public List<Map<String, Object>> coverage() {
        return store.coverage();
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

    public record LoadRequest(LocalDate from, LocalDate to, Boolean indicesMinute, Boolean indicesDaily, Boolean stocksDaily) {}

    @PostMapping("/api/admin/core/data/load")
    public Map<String, Object> load(@RequestBody LoadRequest r) {
        // Minute bars are heavy (one request per 60 days); daily-only loads may go back further.
        validate(r.from(), r.to(), Boolean.FALSE.equals(r.indicesMinute()) ? 6 : 3);
        boolean started = history.start(r.from(), r.to(), !Boolean.FALSE.equals(r.indicesMinute()),
                !Boolean.FALSE.equals(r.indicesDaily()),
                Boolean.FALSE.equals(r.stocksDaily()) ? List.of() : Universe.NIFTY_50);
        return Map.of("started", started, "status", history.status());
    }

    public record RangeRequest(LocalDate from, LocalDate to) {}

    @PostMapping("/api/admin/core/data/bhavcopy")
    public Map<String, Object> loadBhavcopy(@RequestBody RangeRequest r) {
        validate(r.from(), r.to(), 6); // one file per day; days already stored are skipped
        return Map.of("started", bhavcopy.start(r.from(), r.to()), "status", bhavcopy.status());
    }

    private static void validate(LocalDate from, LocalDate to) {
        validate(from, to, 3);
    }

    private static void validate(LocalDate from, LocalDate to, int maxYears) {
        if (from == null || to == null || to.isBefore(from)) throw new IllegalArgumentException("Invalid date range");
        if (to.toEpochDay() - from.toEpochDay() > maxYears * 366L) {
            throw new IllegalArgumentException("Range is limited to " + maxYears + " years");
        }
    }
}
