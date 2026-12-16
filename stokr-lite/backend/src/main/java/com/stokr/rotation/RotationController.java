package com.stokr.rotation;

import com.stokr.core.data.MarketDataStore;
import com.stokr.core.market.Instruments;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Month-end NIFTYBEES rotation: paper book, upcoming windows and the backtest on stored daily bars. */
@RestController
@RequiredArgsConstructor
public class RotationController {

    private final RotationService rotation;
    private final MarketDataStore store;

    @GetMapping("/api/rotation/status")
    public Map<String, Object> status() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("capital", rotation.capital());
        m.put("book", rotation.book());
        m.put("upcoming", RotationWindows.upcoming(today));
        m.put("lastRun", rotation.lastRun());
        List<Bar> etf = store.dailyBars(RotationService.KEY, today.minusYears(10), today);
        List<Bar> vix = store.dailyBars(Instruments.VIX, today.minusYears(10), today);
        m.put("data", Map.of("bars", etf.size(),
                "from", etf.isEmpty() ? "" : etf.get(0).time().toLocalDate().toString(),
                "to", etf.isEmpty() ? "" : etf.get(etf.size() - 1).time().toLocalDate().toString()));
        m.put("regime", rotation.regimeStatus(today));
        m.put("backtest", RotationBacktest.run(etf, rotation.capital(), RotationService.LIQUID_YIELD_PCT,
                today.minusYears(10), today, rotation.smaPeriod(), vix, rotation.maxVix(), rotation.compound()));
        return m;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/rotation/data/load")
    public Map<String, Object> load(@RequestParam(defaultValue = "10") int years) throws Exception {
        return Map.of("bars", rotation.loadBars(Math.min(15, Math.max(1, years)) * 366));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/rotation/run")
    public Map<String, Object> run() {
        return rotation.runNow();
    }
}
