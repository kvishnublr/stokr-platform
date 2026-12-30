package com.stokr.buyback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.marketdata.MarketCalendar;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Official NSE India Buyback auto-discovery (READ-ONLY feed; NEVER fabricates buyback prices).
 * <ul>
 *   <li><b>Corporate Actions:</b> last 90D to next 120D (~200 KB JSON) — catches every EQ Buy Back with exact record date.</li>
 *   <li><b>Corporate Announcements:</b> last 21D (~3-5 MB JSON) — catches brand-new Public Announcements with exact NSE PDF link.</li>
 * </ul>
 * New offers are inserted with `verified = false` and `buyback_price = 0` (`status = 'NEEDS_PRICE'`) until the admin verifies
 * the exact price from the linked NSE Letter of Offer PDF. Existing verified/edited offers are never overwritten.
 */
@Slf4j
@Service
public class BuybackNseSync {

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";
    private static final DateTimeFormatter Q_FMT = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final DateTimeFormatter NSE_DATE = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("dd-MMM-yyyy")
            .toFormatter(Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile Map<String, Object> lastSync;

    public BuybackNseSync(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> lastSync() {
        return lastSync;
    }

    public synchronized Map<String, Object> sync() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        int caAdded = 0, caUpdated = 0, annAdded = 0, annUpdated = 0;
        String err = null;
        try {
            HttpClient client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager())
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();

            // 1. Cookie warmup on NSE homepage
            client.send(HttpRequest.newBuilder(URI.create("https://www.nseindia.com/"))
                    .header("User-Agent", UA)
                    .header("Accept", "text/html,*/*")
                    .timeout(Duration.ofSeconds(15))
                    .GET().build(), HttpResponse.BodyHandlers.discarding());

            // 2. Corporate Actions (last 90D -> next 120D)
            String caUrl = "https://www.nseindia.com/api/corporates-corporateActions?index=equities"
                    + "&from_date=" + today.minusDays(90).format(Q_FMT)
                    + "&to_date=" + today.plusDays(120).format(Q_FMT);
            HttpResponse<String> caResp = client.send(HttpRequest.newBuilder(URI.create(caUrl))
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .header("Referer", "https://www.nseindia.com/companies-listing/corporate-filings-actions")
                    .timeout(Duration.ofSeconds(20))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (caResp.statusCode() == 200) {
                int[] counts = ingestCorporateActions(caResp.body());
                caAdded = counts[0];
                caUpdated = counts[1];
            } else {
                err = "NSE CA HTTP " + caResp.statusCode();
            }

            // 3. Corporate Announcements (last 21D — catches fresh Public Announcements with PDF!)
            String annUrl = "https://www.nseindia.com/api/corporate-announcements?index=equities"
                    + "&from_date=" + today.minusDays(21).format(Q_FMT)
                    + "&to_date=" + today.format(Q_FMT);
            HttpResponse<String> annResp = client.send(HttpRequest.newBuilder(URI.create(annUrl))
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .header("Referer", "https://www.nseindia.com/companies-listing/corporate-filings-announcements")
                    .timeout(Duration.ofSeconds(30))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (annResp.statusCode() == 200) {
                int[] counts = ingestAnnouncements(annResp.body());
                annAdded = counts[0];
                annUpdated = counts[1];
            } else {
                err = (err == null ? "" : err + "; ") + "NSE ANN HTTP " + annResp.statusCode();
            }
        } catch (Exception e) {
            err = e.getMessage();
            log.warn("Buyback NSE sync error: {}", e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("syncedAt", LocalDateTime.now(MarketCalendar.IST).withNano(0).toString());
        out.put("caAdded", caAdded);
        out.put("caUpdated", caUpdated);
        out.put("annAdded", annAdded);
        out.put("annUpdated", annUpdated);
        out.put("error", err);
        lastSync = out;
        log.info("Buyback NSE sync finished: ca+{} (upd {}), ann+{} (upd {}), err={}",
                caAdded, caUpdated, annAdded, annUpdated, err);
        return out;
    }

    int[] ingestCorporateActions(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        if (!root.isArray()) return new int[]{0, 0};
        int added = 0, updated = 0;
        for (JsonNode n : root) {
            String series = text(n, "series");
            if (!series.isEmpty() && !"EQ".equalsIgnoreCase(series)) continue;
            String subj = text(n, "subject");
            if (!isBuybackSubject(subj)) continue;
            String sym = text(n, "symbol").toUpperCase(Locale.ROOT);
            if (sym.isEmpty()) continue;
            String comp = text(n, "comp");
            LocalDate rec = parseNseDate(text(n, "recDate"));
            if (rec == null) rec = parseNseDate(text(n, "exDate"));
            if (rec == null) continue;

            List<Map<String, Object>> existing = jdbc.queryForList(
                    "SELECT id, record_date, source_url FROM buyback_offers WHERE symbol = ? "
                            + "AND (record_date = ? OR (record_date IS NULL AND announce_date BETWEEN ? AND ?)) ORDER BY id LIMIT 1",
                    sym, Date.valueOf(rec), Date.valueOf(rec.minusDays(60)), Date.valueOf(rec.plusDays(15)));
            if (!existing.isEmpty()) {
                long id = ((Number) existing.get(0).get("id")).longValue();
                if (existing.get(0).get("record_date") == null) {
                    jdbc.update("UPDATE buyback_offers SET record_date = ? WHERE id = ?", Date.valueOf(rec), id);
                    updated++;
                }
            } else {
                String notes = trunc("Auto-synced from NSE Corporate Actions (" + subj + "). Verify buyback price from NSE PDF.", 580);
                jdbc.update("INSERT INTO buyback_offers (symbol, company, exchange, buyback_price, record_date, reserved_pct, status, verified, notes) "
                                + "VALUES (?, ?, 'NSE', 0, ?, 15, 'NEEDS_PRICE', false, ?)",
                        sym, comp.isEmpty() ? sym : trunc(comp, 118), Date.valueOf(rec), notes);
                added++;
            }
        }
        return new int[]{added, updated};
    }

    int[] ingestAnnouncements(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        if (!root.isArray()) return new int[]{0, 0};
        int added = 0, updated = 0;
        for (JsonNode n : root) {
            String desc = text(n, "desc");
            String body = text(n, "attchmntText");
            if (!isBuybackAnnouncement(desc, body)) continue;
            String sym = text(n, "symbol").toUpperCase(Locale.ROOT);
            if (sym.isEmpty()) continue;
            String comp = text(n, "sm_name");
            String pdf = text(n, "attchmntFile");
            LocalDate anDate = parseNseDate(text(n, "an_dt"));
            if (anDate == null) anDate = LocalDate.now(MarketCalendar.IST);

            List<Map<String, Object>> existing = jdbc.queryForList(
                    "SELECT id, source_url, announce_date FROM buyback_offers WHERE symbol = ? "
                            + "AND (record_date IS NULL OR record_date >= ?) ORDER BY id DESC LIMIT 1",
                    sym, Date.valueOf(anDate.minusDays(20)));
            if (!existing.isEmpty()) {
                long id = ((Number) existing.get(0).get("id")).longValue();
                boolean needPdf = !pdf.isEmpty() && (existing.get(0).get("source_url") == null || String.valueOf(existing.get(0).get("source_url")).isBlank());
                boolean needAnn = existing.get(0).get("announce_date") == null;
                if (needPdf || needAnn) {
                    jdbc.update("UPDATE buyback_offers SET source_url = COALESCE(NULLIF(source_url, ''), ?), "
                                    + "announce_date = COALESCE(announce_date, ?) WHERE id = ?",
                            pdf.isEmpty() ? null : trunc(pdf, 395), Date.valueOf(anDate), id);
                    updated++;
                }
            } else {
                String notes = trunc("NSE " + desc + ": " + body, 580);
                jdbc.update("INSERT INTO buyback_offers (symbol, company, exchange, buyback_price, announce_date, reserved_pct, status, verified, source_url, notes) "
                                + "VALUES (?, ?, 'NSE', 0, ?, 15, 'NEEDS_PRICE', false, ?, ?)",
                        sym, comp.isEmpty() ? sym : trunc(comp, 118), Date.valueOf(anDate),
                        pdf.isEmpty() ? null : trunc(pdf, 395), notes);
                added++;
            }
        }
        return new int[]{added, updated};
    }

    static boolean isBuybackSubject(String subject) {
        if (subject == null) return false;
        String s = subject.toLowerCase(Locale.ROOT);
        return s.contains("buyback") || s.contains("buy back") || s.contains("buy-back");
    }

    static boolean isBuybackAnnouncement(String desc, String body) {
        String d = desc == null ? "" : desc.toLowerCase(Locale.ROOT);
        String b = body == null ? "" : body.toLowerCase(Locale.ROOT);
        // Skip closures, post-buyback notices, extinguishments, undertakings & corrigenda
        if (d.contains("closure") || d.contains("post buyback") || d.contains("post-buyback")
                || d.contains("extinguishment") || d.contains("corrigendum")) {
            return false;
        }
        if (b.contains("closure of buy") || b.contains("post buyback") || b.contains("undertaking to nse")) {
            return false;
        }
        return (d.contains("public announcement") && isBuybackSubject(d + " " + b))
                || (d.equals("buyback") && b.contains("buyback"));
    }

    static LocalDate parseNseDate(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw.trim())) return null;
        String part = raw.trim().split("\\s+")[0];
        try {
            return LocalDate.parse(part, NSE_DATE);
        } catch (Exception e) {
            try {
                return LocalDate.parse(part.substring(0, 10));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return (v == null || v.isNull()) ? "" : v.asText("").trim();
    }

    private static String trunc(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
