package com.stokr.mispricing;

import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live state and recorded statistics of the paper mispricing monitor. */
@RestController
@RequiredArgsConstructor
public class MispricingController {

    /** Snapshots an event must last to count as catchable by a 2-second loop (about 4+ seconds). */
    static final int CATCHABLE_SNAPSHOTS = 3;

    private final MispricingMonitor monitor;
    private final JdbcTemplate jdbc;

    @GetMapping("/api/mispricing/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("live", monitor.live());
        m.put("charges", monitor.costs());
        m.put("summary", summary(7));
        return m;
    }

    @GetMapping("/api/mispricing/summary")
    public Map<String, Object> summary(@RequestParam(defaultValue = "7") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("catchableSnapshots", CATCHABLE_SNAPSHOTS);
        m.put("days", jdbc.queryForList("SELECT day, snapshots, errors, last_error FROM mispricing_days WHERE day >= ? ORDER BY day DESC", from));
        m.put("detectors", jdbc.queryForList("""
                SELECT detector, count(*) AS events,
                       count(*) FILTER (WHERE snapshots >= ?) AS catchable,
                       round(coalesce(sum(best_net) FILTER (WHERE snapshots >= ?), 0)::numeric) AS catchable_net,
                       round(coalesce(sum(best_net) FILTER (WHERE best_net > 0), 0)::numeric) AS positive_net,
                       count(*) FILTER (WHERE best_net > 0) AS positive,
                       round(avg(best_net)::numeric, 1) AS avg_net,
                       round(max(best_net)::numeric, 1) AS best_net,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM last_at - first_at)))::numeric, 1) AS median_seconds,
                       round(max(extract(epoch FROM last_at - first_at))::numeric) AS max_seconds
                FROM mispricing_events WHERE day >= ? GROUP BY detector ORDER BY detector""", CATCHABLE_SNAPSHOTS, CATCHABLE_SNAPSHOTS, from));
        m.put("byDay", jdbc.queryForList("""
                SELECT day, detector, count(*) AS events, count(*) FILTER (WHERE snapshots >= ?) AS catchable,
                       round(coalesce(sum(best_net) FILTER (WHERE snapshots >= ?), 0)::numeric) AS catchable_net
                FROM mispricing_events WHERE day >= ? GROUP BY day, detector ORDER BY day DESC, detector""", CATCHABLE_SNAPSHOTS, CATCHABLE_SNAPSHOTS, from));
        return m;
    }

    @GetMapping("/api/mispricing/events")
    public List<Map<String, Object>> events(@RequestParam(defaultValue = "1") int days, @RequestParam(required = false) String detector,
                                            @RequestParam(defaultValue = "false") boolean catchableOnly) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        return jdbc.queryForList("""
                SELECT id, day, detector, description, first_at, last_at, snapshots, best_net, last_net, best_edge_pts, lots, details,
                       extract(epoch FROM last_at - first_at) AS seconds
                FROM mispricing_events WHERE day >= ? AND (CAST(? AS VARCHAR) IS NULL OR detector = CAST(? AS VARCHAR)) AND snapshots >= ?
                ORDER BY best_net DESC LIMIT 200""", from, detector, detector, catchableOnly ? CATCHABLE_SNAPSHOTS : 1);
    }
}
