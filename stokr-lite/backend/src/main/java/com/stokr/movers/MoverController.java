package com.stokr.movers;

import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/** Morning Movers quant stock scanner, out-of-sample backtest lab, and paper book (PAPER ONLY). */
@RestController
@RequiredArgsConstructor
public class MoverController {

    private final MoverService service;

    @GetMapping("/api/movers/status")
    public Map<String, Object> status() {
        return service.status();
    }

    @GetMapping("/api/movers/scans")
    public List<Map<String, Object>> scans(
            @RequestParam(required = false) String day,
            @RequestParam(required = false) String phase) {
        LocalDate d = (day == null || day.isBlank()) ? LocalDate.now(MarketCalendar.IST) : LocalDate.parse(day);
        return service.scans(d, phase);
    }

    @GetMapping("/api/movers/trades")
    public List<Map<String, Object>> trades(@RequestParam(defaultValue = "60") int days) {
        return service.trades(Math.max(1, Math.min(365, days)));
    }

    @GetMapping("/api/movers/backtest")
    public Map<String, Object> backtest(@RequestParam(defaultValue = "false") boolean refresh) {
        return service.labReport(refresh);
    }

    @PostMapping("/api/movers/scan-now")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> scanNow(@RequestParam(defaultValue = "AUTO") String phase) {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        String target = "AUTO".equalsIgnoreCase(phase)
                ? (now.isBefore(LocalTime.of(9, 15)) ? "PREOPEN" : "OPEN_5M")
                : phase.toUpperCase();
        int rows = "PREOPEN".equals(target)
                ? service.runPreopenScan(today)
                : service.runOpen5mScan(today, false);
        return Map.of("phase", target, "rows", rows, "status", service.status());
    }

    @PostMapping("/api/movers/sync")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> sync() {
        return service.syncAllRecent();
    }
}
