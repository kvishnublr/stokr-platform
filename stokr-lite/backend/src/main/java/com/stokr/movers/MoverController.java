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

/** Morning Movers (Intraday MIS), Positional Swing (5-15D CNC) & 10Y Core Ensemble scanner, OOS lab & paper book. */
@RestController
@RequiredArgsConstructor
public class MoverController {

    private final MoverService service;
    private final CoreEnsembleService coreService;
    private final MonthlyFnoService fnoService;

    @GetMapping("/api/movers/status")
    public Map<String, Object> status() {
        return service.status();
    }

    @GetMapping("/api/movers/scans")
    public List<Map<String, Object>> scans(
            @RequestParam(required = false) String day,
            @RequestParam(required = false) String phase,
            @RequestParam(required = false) String horizon) {
        LocalDate d = (day == null || day.isBlank()) ? LocalDate.now(MarketCalendar.IST) : LocalDate.parse(day);
        return service.scans(d, phase, horizon);
    }

    @GetMapping("/api/movers/trades")
    public List<Map<String, Object>> trades(@RequestParam(defaultValue = "90") int days) {
        return service.trades(Math.max(1, Math.min(365, days)));
    }

    @GetMapping("/api/movers/backtest")
    public Map<String, Object> backtest(@RequestParam(defaultValue = "false") boolean refresh) {
        return service.labReport(refresh);
    }

    @GetMapping("/api/movers/core")
    public Map<String, Object> core(@RequestParam(defaultValue = "false") boolean refresh) {
        return coreService.report(refresh);
    }

    @GetMapping("/api/movers/core/paper")
    public Map<String, Object> corePaper() {
        return coreService.paperBook();
    }

    @GetMapping("/api/movers/fno-monthly")
    public Map<String, Object> fnoMonthly(@RequestParam(defaultValue = "false") boolean refresh) {
        return fnoService.report(refresh);
    }

    @GetMapping("/api/movers/fno-monthly/paper")
    public Map<String, Object> fnoMonthlyPaper() {
        return fnoService.paperBook();
    }

    @PostMapping("/api/movers/fno-monthly/paper-enter")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> fnoMonthlyPaperEnter(@RequestParam(defaultValue = "1") int lots) {
        return fnoService.enterM4Paper(lots, false);
    }

    @PostMapping("/api/movers/core/paper-rebalance")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> corePaperRebalance(
            @RequestParam(defaultValue = "1000000") double capital,
            @RequestParam(defaultValue = "CAP_8") String profile) {
        return coreService.rebalancePaper(capital, profile);
    }

    @PostMapping("/api/movers/scan-now")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> scanNow(@RequestParam(defaultValue = "ALL") String phase) {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        String target = phase.toUpperCase();
        int intradayRows = 0;
        int swingRows = 0;
        if ("ALL".equals(target) || "INTRADAY".equals(target) || "AUTO".equals(target) || "PREOPEN".equals(target) || "OPEN_5M".equals(target)) {
            boolean pre = "PREOPEN".equals(target) || (("ALL".equals(target) || "AUTO".equals(target)) && now.isBefore(LocalTime.of(9, 15)));
            intradayRows = pre ? service.runPreopenScan(today) : service.runOpen5mScan(today, false);
        }
        if ("ALL".equals(target) || "SWING".equals(target) || "POSITIONAL".equals(target)) {
            swingRows = service.runSwingScan(true);
        }
        return Map.of("phase", target, "intradayRows", intradayRows, "swingRows", swingRows, "status", service.status());
    }

    @PostMapping("/api/movers/sync")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> sync() {
        return service.syncAllRecent();
    }
}
