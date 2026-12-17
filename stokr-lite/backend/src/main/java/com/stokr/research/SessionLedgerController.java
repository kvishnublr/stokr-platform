package com.stokr.research;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Session-asymmetry experiment: read the ledger; recompute days (admin). Record only - nothing here trades. */
@RestController
@RequiredArgsConstructor
public class SessionLedgerController {

    private final SessionLedger ledger;

    @GetMapping("/api/research/session-ledger")
    public Map<String, Object> report() {
        return ledger.report();
    }

    @PostMapping("/api/admin/research/session-ledger/evaluate")
    public List<Map<String, Object>> evaluate(@RequestParam String from, @RequestParam(required = false) String to) {
        return ledger.evaluateRange(LocalDate.parse(from), to == null ? LocalDate.now() : LocalDate.parse(to));
    }
}
