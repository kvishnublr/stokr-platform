package com.stokr.core.web;

import com.stokr.config.SecurityUtils;
import com.stokr.core.backtest.BacktestService;
import com.stokr.core.strategy.StrategyRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/backtest")
@RequiredArgsConstructor
public class BacktestController {

    private final BacktestService backtests;

    /** Strategies with their description and default parameters, for the backtest form. */
    @GetMapping("/strategies")
    public List<Map<String, Object>> strategies() {
        return StrategyRegistry.all().stream().map(i -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.id());
            m.put("name", i.name());
            m.put("description", i.description());
            m.put("frequency", i.frequency());
            m.put("defaults", StrategyRegistry.create(i.id(), Map.of()).params());
            return m;
        }).toList();
    }

    @PostMapping("/runs")
    public Map<String, Object> submit(@RequestBody BacktestService.Request request) {
        long id = backtests.submit(request, SecurityUtils.currentUserId());
        return Map.of("id", id, "status", "QUEUED");
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "50") int limit) {
        return backtests.list(limit);
    }

    @GetMapping("/runs/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return backtests.get(id);
    }

    @DeleteMapping("/runs/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        backtests.delete(id);
        return ResponseEntity.noContent().build();
    }
}
