package com.stokr.arbitrage;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Scanner results and paper positions of the cash-futures arbitrage. */
@RestController
@RequiredArgsConstructor
public class ArbitrageController {

    private final ArbitrageService arbitrage;

    @GetMapping("/api/arbitrage/status")
    public Map<String, Object> status() {
        return arbitrage.status();
    }

    @GetMapping("/api/arbitrage/history")
    public Map<String, Object> history(@org.springframework.web.bind.annotation.RequestParam(defaultValue = "30") int days) {
        return arbitrage.history(days);
    }
}
