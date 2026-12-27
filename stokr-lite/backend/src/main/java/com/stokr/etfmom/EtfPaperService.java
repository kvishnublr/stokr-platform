package com.stokr.etfmom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PAPER only: the two ETF portfolios that came out of the momentum lab, run on real Kite closes from the first close after
 * deployment. After each trading day's close (15:45-19:45 IST, every 15 minutes until today's close is processed) it loads
 * daily closes and steps each book through any days it has not seen yet. Nothing places orders.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EtfPaperService {

    public static final List<EtfMomentumLab.Params> BOOKS = List.of(
            new EtfMomentumLab.Params("DUAL_TOP3", 3, "ABS", false, false),
            new EtfMomentumLab.Params("EQUAL_WEIGHT", 0, "NONE", true, false));

    private final EtfData etfData;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @Value("${stokr.etfmom.paper.enabled:true}")
    boolean enabled = true;

    private volatile String lastError;
    private volatile LocalDateTime lastRun;

    @Scheduled(cron = "0 */15 15-19 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduled() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(now.toLocalDate()) || now.toLocalTime().isBefore(LocalTime.of(15, 45))) return;
        List<EtfPaperBook> books = new ArrayList<>();
        for (EtfMomentumLab.Params p : BOOKS) books.add(load(p.name()));
        if (books.stream().allMatch(b -> b != null && now.toLocalDate().equals(b.lastDay))) return;
        try {
            run(now.toLocalDate());
        } catch (Exception e) {
            lastError = e.getMessage();
            log.warn("etf paper: {}", e.getMessage());
        }
    }

    /** Steps every book through the trading days after its last day, up to and including {@code today}. */
    public synchronized Map<String, Object> run(LocalDate today) throws Exception {
        EtfData.Loaded loaded = etfData.closes(today.minusDays(500), today);
        EtfMomentumLab.Data data = EtfMomentumLab.align(EtfData.SYMBOLS, loaded.series(), EtfData.EQUITY);
        int last = data.dates().size() - 1;
        Map<String, Object> out = new LinkedHashMap<>();
        if (last < 0 || !data.dates().get(last).equals(today)) {
            out.put("waiting", "today's close is not published yet");
            return out;
        }
        for (EtfMomentumLab.Params p : BOOKS) {
            EtfPaperBook b = load(p.name());
            int from;
            if (b == null) {
                b = new EtfPaperBook();
                b.name = p.name();
                from = last;   // a new book starts on today's close, never on history
            } else {
                from = last;
                while (from > 0 && data.dates().get(from - 1).isAfter(b.lastDay)) from--;
            }
            int rebalances = 0;
            for (int i = from; i <= last; i++) if (b.step(data, p, i)) rebalances++;
            save(b);
            out.put(p.name(), Map.of("days", last - from + 1, "rebalances", rebalances, "target", b.target));
            log.info("etf paper {}: stepped to {} ({} rebalances), value {}", p.name(), today, rebalances,
                    b.equity.isEmpty() ? null : b.equity.get(b.equity.size() - 1).value());
        }
        lastError = null;
        lastRun = LocalDateTime.now(MarketCalendar.IST);
        return out;
    }

    public Map<String, Object> view() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("enabled", enabled);
        m.put("lastRun", lastRun == null ? null : lastRun.toString());
        m.put("lastError", lastError);
        m.put("capitalEach", EtfMomentumLab.CAPITAL);
        m.put("rules", Map.of(
                "DUAL_TOP3", "each month: the 3 ETFs with the best average 3/6/12-month return, a third each; a slot whose score does not beat cash stays in cash",
                "EQUAL_WEIGHT", "all 5 ETFs, a fifth each, rebalanced monthly",
                "common", "rebalanced at the close of the first trading day of each month using closes up to the day before; close +/- 0.1%, "
                        + "delivery charges, estimated capital-gains tax paid at year end; cash earns 6.5%"));
        List<Map<String, Object>> books = new ArrayList<>();
        for (EtfMomentumLab.Params p : BOOKS) {
            EtfPaperBook b = load(p.name());
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("name", p.name());
            if (b == null || b.equity.isEmpty()) {
                x.put("started", false);
                books.add(x);
                continue;
            }
            EtfPaperBook.Point now = b.equity.get(b.equity.size() - 1);
            x.put("started", true);
            x.put("startedOn", b.startedOn.toString());
            x.put("lastDay", b.lastDay.toString());
            x.put("value", now.value());
            x.put("returnPct", EtfPaperBook.r2(100 * (now.value() / EtfMomentumLab.CAPITAL - 1)));
            x.put("valueAfterTaxIfSold", EtfPaperBook.r2(now.value() - now.taxIfSold()));
            x.put("niftyHoldReturnPct", b.startNifty > 0 ? EtfPaperBook.r2(100 * (now.nifty() / b.startNifty - 1)) : null);
            x.put("cash", EtfPaperBook.r2(b.cash));
            x.put("taxPaid", EtfPaperBook.r2(b.taxPaid));
            x.put("charges", EtfPaperBook.r2(b.charges));
            x.put("target", b.target);
            List<Map<String, Object>> holdings = new ArrayList<>();
            for (String s : EtfData.SYMBOLS) {
                double q = b.qty(s);
                if (q <= 0) continue;
                double cost = b.lots.stream().filter(l -> l.symbol.equals(s)).mapToDouble(l -> l.qty * l.cost).sum();
                double px = b.lastPrices.getOrDefault(s, 0.0);
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("symbol", s);
                h.put("qty", q);
                h.put("avgCost", EtfPaperBook.r2(cost / q));
                h.put("price", px);
                h.put("value", EtfPaperBook.r2(q * px));
                h.put("weightPct", EtfPaperBook.r2(100 * q * px / now.value()));
                h.put("unrealized", EtfPaperBook.r2(q * px - cost));
                holdings.add(h);
            }
            x.put("holdings", holdings);
            x.put("trades", b.trades.subList(Math.max(0, b.trades.size() - 60), b.trades.size()));
            x.put("equity", b.equity);
            books.add(x);
        }
        m.put("books", books);
        return m;
    }

    private EtfPaperBook load(String name) {
        try {
            List<String> r = jdbc.queryForList("SELECT book FROM paper_books WHERE name = ?", String.class, "etf_" + name);
            return r.isEmpty() ? null : json.readValue(r.get(0), EtfPaperBook.class);
        } catch (Exception e) {
            log.warn("etf paper: cannot read book {}: {}", name, e.getMessage());
            return null;
        }
    }

    private void save(EtfPaperBook b) throws Exception {
        jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE SET "
                        + "book = EXCLUDED.book, updated_at = EXCLUDED.updated_at", "etf_" + b.name, json.writeValueAsString(b),
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
    }
}
