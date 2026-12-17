package com.stokr.research;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** ETF price-gap and post-drop experiments: reports, and admin re-runs. Record/paper only - nothing here trades. */
@RestController
@RequiredArgsConstructor
public class EdgeResearchController {

    private final EtfGapRecorder etf;
    private final PostDropLedger postDrop;

    @GetMapping("/api/research/etf-gaps")
    public Map<String, Object> etfReport() {
        return etf.report();
    }

    @PostMapping("/api/admin/research/etf-gaps/evaluate")
    public List<Map<String, Object>> etfEvaluate(@RequestParam String from, @RequestParam(required = false) String to) {
        return etf.evaluateRange(LocalDate.parse(from), to == null ? LocalDate.now() : LocalDate.parse(to));
    }

    @PostMapping("/api/admin/research/etf-gaps/check-permissions")
    public List<Map<String, Object>> etfPermissions() {
        return etf.checkPermissions();
    }

    @PostMapping("/api/admin/research/etf-gaps/fetch-nav")
    public Map<String, Object> etfNav() {
        return etf.fetchNav();
    }

    @GetMapping("/api/research/post-drop")
    public Map<String, Object> postDropReport() {
        return postDrop.report();
    }

    @PostMapping("/api/admin/research/post-drop/run")
    public Map<String, Object> postDropRun(@RequestParam(required = false) String day) {
        return postDrop.run(day == null ? LocalDate.now(com.stokr.marketdata.MarketCalendar.IST) : LocalDate.parse(day));
    }
}
