package com.stokr.swing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.risk.KillSwitchService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * PAPER runners after each close: the Triple Screen book (fills, stops, new buy-stops for tomorrow,
 * from the day's real candles) and the month-end NIFTYBEES rotation. No broker orders are placed.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SwingPaperService {

    private final SwingData data;
    private final MarketDataStore store;
    private final ZerodhaSession zerodha;
    private final KillSwitchService killSwitch;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @Value("${stokr.swing.capital:500000}")
    double swingCapital;
    @Value("${stokr.rotation.capital:300000}")
    double rotationCapital;

    private volatile Map<String, Object> lastRun = Map.of("state", "NOT_RUN_YET");

    public Map<String, Object> lastRun() {
        return lastRun;
    }

    @Scheduled(cron = "0 5 16 * * MON-FRI", zone = "Asia/Kolkata")
    public void afterClose() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(today)) return;
        runNow();
    }

    /** Tops up the last weeks of daily bars, then runs both paper books up to today. */
    public synchronized Map<String, Object> runNow() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        try {
            if (!zerodha.ready()) {
                lastRun = Map.of("state", "WAITING", "at", now.toString(), "problem", "Zerodha is not connected");
                return lastRun;
            }
            data.startAndGet(20).get(20, TimeUnit.MINUTES);
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("state", "DONE");
            s.put("at", now.toString());
            s.put("swing", runSwing(now.toLocalDate()));
            s.put("rotation", runRotation(now.toLocalDate()));
            lastRun = s;
        } catch (Exception e) {
            log.warn("swing paper run failed: {}", e.getMessage());
            lastRun = Map.of("state", "ERROR", "at", now.toString(), "problem", String.valueOf(e.getMessage()));
        }
        return lastRun;
    }

    Map<String, Object> runSwing(LocalDate today) throws Exception {
        SwingParams p = SwingParams.defaults();
        SwingBook book = load("swing", SwingBook.class);
        if (book == null) book = new SwingBook(swingCapital, today.minusDays(1)); // starts fresh: first orders are for tomorrow
        Map<String, List<Bar>> bars = data.bars(today.minusDays(800), today, true);
        Map<String, StockSeries> series = new LinkedHashMap<>();
        TreeSet<LocalDate> days = new TreeSet<>();
        for (var e : bars.entrySet()) {
            if (e.getValue().size() < 300) continue;
            StockSeries s = new StockSeries(e.getKey(), e.getValue(), p);
            series.put(e.getKey(), s);
            for (LocalDate d : s.date) if (d.isAfter(book.lastDay) && !d.isAfter(today)) days.add(d);
        }
        SwingEngine engine = new SwingEngine(p);
        for (LocalDate d : days) engine.step(book, d, series, !killSwitch.isActive());
        save("swing", book);
        return Map.of("daysProcessed", days.size(), "stocks", series.size(), "positions", book.positions.size(),
                "ordersForNextSession", book.orders.size());
    }

    Map<String, Object> runRotation(LocalDate today) throws Exception {
        RotationBook book = load("rotation", RotationBook.class);
        if (book == null) {
            book = new RotationBook();
            book.capital = rotationCapital;
        }
        List<Bar> etf = store.dailyBars(SwingData.key(SwingData.ETF), today.minusDays(10), today);
        Bar last = etf.isEmpty() ? null : etf.get(etf.size() - 1);
        if (last == null || !last.time().toLocalDate().equals(today)) return Map.of("state", "NO_ETF_PRICE_TODAY");
        double px = last.close();
        String action = "NONE";
        if (book.qty > 0 && !today.isBefore(book.sellDate)) {
            double charges = DeliveryCosts.etfBuy(book.qty * book.buyPrice) + DeliveryCosts.etfSell(book.qty * px);
            double net = (px - book.buyPrice) * book.qty - charges;
            int held = MarketCalendar.getTradingDaysElapsed(book.buyDate, today);
            double liquid = book.capital * 0.065 / 252 * Math.max(1, held);
            book.trades.add(new RotationBook.Trade(book.buyDate, book.buyPrice, today, px, book.qty, round(charges), round(net), round(liquid)));
            book.qty = 0;
            action = "SOLD";
        } else if (book.qty == 0) {
            for (RotationWindows.Window w : RotationWindows.upcoming(today)) {
                if (w.buy().equals(today)) {
                    book.qty = Math.floor(book.capital / px);
                    book.buyPrice = px;
                    book.buyDate = today;
                    book.sellDate = w.sell();
                    action = "BOUGHT";
                }
            }
        }
        book.lastDay = today;
        save("rotation", book);
        return Map.of("action", action, "price", px);
    }

    public SwingBook swingBook() {
        try {
            return load("swing", SwingBook.class);
        } catch (Exception e) {
            return null;
        }
    }

    public RotationBook rotationBook() {
        try {
            return load("rotation", RotationBook.class);
        } catch (Exception e) {
            return null;
        }
    }

    private <T> T load(String name, Class<T> type) throws Exception {
        List<String> r = jdbc.queryForList("SELECT book FROM paper_books WHERE name = ?", String.class, name);
        return r.isEmpty() ? null : json.readValue(r.get(0), type);
    }

    private void save(String name, Object book) throws Exception {
        jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE SET "
                + "book = EXCLUDED.book, updated_at = EXCLUDED.updated_at", name, json.writeValueAsString(book),
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
