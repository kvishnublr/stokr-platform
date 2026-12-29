package com.stokr.zerodha;

import com.stokr.config.SecurityUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.view.RedirectView;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Connect Zerodha for market data. Admin only, except the redirect Kite sends back after login. */
@Slf4j
@RestController
@RequiredArgsConstructor
public class ZerodhaController {

    private final ZerodhaSession session;
    private final ZerodhaAccountRepository accounts;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @GetMapping("/api/zerodha/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("apiKeyConfigured", session.apiKey() != null && !session.apiKey().isBlank());
        m.put("connected", session.ready());
        // trading-day logic (buy days, rotation windows, schedules) needs the exchange holidays of this year and, from
        // December, of the next one
        java.time.LocalDate today = java.time.LocalDate.now(com.stokr.marketdata.MarketCalendar.IST);
        int need = today.getMonthValue() == 12 ? today.getYear() + 1 : today.getYear();
        if (!com.stokr.marketdata.MarketCalendar.holidaysKnownFor(need))
            m.put("calendarWarning", "NSE holiday list for " + need + " not loaded: trading-day logic will treat those holidays as open days");
        accounts.active().ifPresent(a -> {
            m.put("clientId", a.getClientId());
            m.put("tokenExpiry", a.effectiveExpiry() == null ? null : a.effectiveExpiry().toString());
            m.put("autoLogin", Boolean.TRUE.equals(a.getAutoLogin()));
            m.put("autoLoginReady", a.autoLoginReady());
            m.put("lastAutoLogin", a.getLastAutoLogin() == null ? null : a.getLastAutoLogin().toString());
            m.put("lastAutoLoginResult", session.lastAutoLoginResult());
        });
        return m;
    }

    @GetMapping("/api/zerodha/login-url")
    public Map<String, String> loginUrl() {
        return Map.of("url", session.loginUrl());
    }

    /** Kite redirects here after the browser login (all three paths, as registered in the Kite app). */
    @GetMapping({"/api/broker/zerodha/callback", "/api/brokers/zerodha/callback", "/zerodha/callback"})
    public RedirectView callback(@RequestParam(value = "request_token", required = false) String requestToken,
                                 @RequestParam(value = "status", required = false) String status,
                                 HttpServletRequest req) {
        if (requestToken == null || "error".equalsIgnoreCase(status)) return back("error", "Zerodha login was cancelled", req);
        try {
            session.completeLogin(requestToken, firstAdminId());
            return back("connected", null, req);
        } catch (Exception e) {
            log.warn("Zerodha callback failed: {}", e.getMessage());
            return back("error", e.getMessage(), req);
        }
    }

    public record AutoLogin(String clientId, String password, String totpSecret, Boolean enabled) {}

    /** Stores the details for the 08:30 auto-login. Blank fields keep their stored value. */
    @PutMapping("/api/zerodha/auto-login")
    public Map<String, Object> saveAutoLogin(@RequestBody AutoLogin r) {
        ZerodhaAccount a = accounts.active().orElseGet(() -> {
            ZerodhaAccount n = new ZerodhaAccount();
            n.setUserId(SecurityUtils.currentUserId());
            return n;
        });
        if (r.clientId() != null && !r.clientId().isBlank()) a.setClientId(r.clientId().trim().toUpperCase());
        if (r.password() != null && !r.password().isBlank()) a.setPassword(r.password());
        if (r.totpSecret() != null && !r.totpSecret().isBlank()) a.setTotpSecret(r.totpSecret().trim().toUpperCase().replace(" ", ""));
        if (r.enabled() != null) a.setAutoLogin(r.enabled());
        accounts.save(a);
        return status();
    }

    @PostMapping("/api/zerodha/auto-login/run")
    public Map<String, Object> runAutoLogin() {
        Map<String, Object> m = new LinkedHashMap<>(status());
        m.put("result", session.autoLogin());
        m.put("connected", session.ready());
        return m;
    }

    private Long firstAdminId() {
        return accounts.active().map(ZerodhaAccount::getUserId).orElseGet(() ->
                jdbc.queryForObject("SELECT min(id) FROM users WHERE role = 'ADMIN'", Long.class));
    }

    private static RedirectView back(String result, String message, HttpServletRequest req) {
        String host = req != null ? req.getServerName() : "";
        String prefix = "www.stokr.in".equalsIgnoreCase(host) ? "https://stokr.in" : "";
        String url = prefix + "/brokers?zerodha=" + result + (message == null ? "" : "&message=" + URLEncoder.encode(message, StandardCharsets.UTF_8));
        return new RedirectView(url);
    }
}
