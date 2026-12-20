package com.stokr.mispricing;

import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/** Expiry-day call + put pair paper record: report, read-only status, and an admin re-settle. Nothing here trades. */
@RestController
@RequiredArgsConstructor
public class ExpiryPairController {

    private final ExpiryPairBook book;

    @GetMapping("/api/research/expiry-pairs")
    public Map<String, Object> report() {
        return book.report();
    }

    @GetMapping("/api/research/expiry-pairs/status")
    public Map<String, Object> status() {
        return book.status();
    }

    @PostMapping("/api/admin/research/expiry-pairs/dry-run")
    public Map<String, Object> dryRun(@RequestParam String index) {
        return book.dryRun(index);
    }

    @PostMapping("/api/admin/research/expiry-pairs/settle")
    public Map<String, Object> settle(@RequestParam(required = false) String day) {
        return book.settle(day == null ? LocalDate.now(MarketCalendar.IST) : LocalDate.parse(day));
    }
}
