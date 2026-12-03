package com.stokr.zerodha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Zerodha (Kite Connect) session for market data. Kite access tokens expire every morning, so a
 * new one is obtained either through the browser login ({@link #loginUrl()} then the callback) or
 * automatically before the open with the stored user id, password and TOTP secret.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ZerodhaSession {

    static final String KITE_API = "https://api.kite.trade";
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final ZerodhaAccountRepository accounts;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    @Value("${broker.zerodha.api-key:}")
    private String apiKey;

    @Value("${broker.zerodha.api-secret:}")
    private String apiSecret;

    private volatile String cachedToken;
    private volatile Instant cachedExpiry = Instant.EPOCH;

    public String apiKey() {
        return apiKey;
    }

    /** Today's access token, or null when Zerodha is not connected. */
    public String accessToken() {
        if (cachedToken != null && Instant.now().isBefore(cachedExpiry)) return cachedToken;
        Optional<ZerodhaAccount> a = accounts.active().filter(ZerodhaAccount::tokenValid);
        a.ifPresent(x -> {
            cachedToken = x.getAccessToken();
            cachedExpiry = x.effectiveExpiry();
        });
        return a.map(ZerodhaAccount::getAccessToken).orElse(null);
    }

    /**
     * Kite refused this token (expired or revoked, e.g. after a login elsewhere): mark Zerodha disconnected so the
     * app asks for a new login instead of failing quietly. Ignored when a newer token has been stored meanwhile.
     */
    public synchronized void tokenRejected(String token) {
        if (token == null) return;
        if (token.equals(cachedToken)) {
            cachedToken = null;
            cachedExpiry = Instant.EPOCH;
        }
        accounts.active().filter(a -> token.equals(a.getAccessToken()) && a.tokenValid()).ifPresent(a -> {
            a.setTokenExpiry(Instant.now());
            accounts.save(a);
            log.warn("Kite rejected the stored access token; Zerodha marked disconnected, trying the auto-login");
        });
        reconnectIfNeeded("token rejected", false);
    }

    public boolean ready() {
        return apiKey != null && !apiKey.isBlank() && accessToken() != null;
    }

    public String loginUrl() {
        requireKeys();
        return "https://kite.zerodha.com/connect/login?v=3&api_key=" + enc(apiKey);
    }

    /** Exchanges a request token (from the Kite redirect) for today's access token and stores it. */
    public synchronized ZerodhaAccount completeLogin(String requestToken, Long fallbackUserId) {
        requireKeys();
        try {
            String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((apiKey + requestToken + apiSecret).getBytes(StandardCharsets.UTF_8)));
            String form = "api_key=" + enc(apiKey) + "&request_token=" + enc(requestToken) + "&checksum=" + checksum;
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(KITE_API + "/session/token"))
                    .header("X-Kite-Version", "3").header("Content-Type", "application/x-www-form-urlencoded")
                    .timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode root = json.readTree(res.body());
            if (!"success".equalsIgnoreCase(root.path("status").asText())) {
                throw new IllegalStateException("Zerodha refused the login: " + root.path("message").asText("HTTP " + res.statusCode()));
            }
            JsonNode d = root.path("data");
            ZerodhaAccount a = accounts.active().orElseGet(() -> {
                ZerodhaAccount n = new ZerodhaAccount();
                n.setUserId(fallbackUserId);
                return n;
            });
            if (a.getUserId() == null) a.setUserId(fallbackUserId);
            a.setAccessToken(d.path("access_token").asText());
            a.setClientId(d.path("user_id").asText(a.getClientId()));
            a.setTokenExpiry(nextExpiry());
            a.setStatus("ACTIVE");
            ZerodhaAccount saved = accounts.save(a);
            cachedToken = saved.getAccessToken();
            cachedExpiry = saved.getTokenExpiry();
            log.info("Zerodha connected for {} until {}", saved.getClientId(), saved.getTokenExpiry());
            return saved;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Zerodha login failed: " + e.getMessage(), e);
        }
    }

    private final java.util.concurrent.ExecutorService reconnector = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zerodha-reconnect");
        t.setDaemon(true);
        return t;
    });
    private final Object attemptLock = new Object();
    private volatile Instant lastAttempt = Instant.EPOCH;
    private volatile LocalDate stoppedFor;
    private volatile int failuresToday;
    private volatile LocalDate failureDay;
    private volatile String lastResult;

    /** What the last automatic login did (for the status page). */
    public String lastAutoLoginResult() {
        return lastResult;
    }

    /** 08:30 before the open: log in with the stored credentials if no valid token exists (tokens die around 06:00). */
    @Scheduled(cron = "0 30 8 * * MON-FRI", zone = "Asia/Kolkata")
    public void morningAutoLogin() {
        reconnectIfNeeded("morning", true);
    }

    /** Every 10 minutes on weekdays 07:00-23:59: reconnect if the token has expired or Kite rejected it. */
    @Scheduled(cron = "0 */10 7-23 * * MON-FRI", zone = "Asia/Kolkata")
    public void watchdog() {
        reconnectIfNeeded("watchdog", false);
    }

    /**
     * Runs the stored-credential login when there is no valid token. At most one attempt per 10 minutes and three
     * failures a day; a refused password stops it for the day at once so Zerodha does not lock the account.
     */
    public String reconnectIfNeeded(String why, boolean wait) {
        java.util.concurrent.Future<?> f;
        synchronized (attemptLock) { // not "this": autoLogin() locks this on the reconnect thread
            if (ready()) return "CONNECTED";
            Optional<ZerodhaAccount> a = accounts.active();
            if (a.isEmpty() || !a.get().autoLoginReady()) {
                if ("morning".equals(why)) log.warn("Zerodha auto-login skipped: auto-login is not set up (Zerodha page)");
                return "NOT_SET_UP";
            }
            LocalDate today = LocalDate.now(IST);
            if (today.equals(stoppedFor)) return "STOPPED_FOR_TODAY";
            if (Instant.now().isBefore(lastAttempt.plus(Duration.ofMinutes(10)))) return "TRIED_RECENTLY";
            lastAttempt = Instant.now();
            f = reconnector.submit(() -> {
                String r = autoLogin();
                lastResult = Instant.now() + " (" + why + "): " + r;
                if ("OK".equals(r)) {
                    log.info("Zerodha auto-login OK ({})", why);
                    return;
                }
                if (!today.equals(failureDay)) {
                    failureDay = today;
                    failuresToday = 0;
                }
                failuresToday++;
                boolean credentialsRefused = r.startsWith("FAILED: login:");
                if (credentialsRefused || failuresToday >= 3) {
                    stoppedFor = today;
                    log.error("Zerodha auto-login failed ({}), no more attempts today: {}", why, r);
                } else {
                    log.error("Zerodha auto-login failed ({}), will retry: {}", why, r);
                }
            });
        }
        if (wait) {
            try {
                f.get(2, java.util.concurrent.TimeUnit.MINUTES);
            } catch (Exception e) {
                log.warn("Zerodha auto-login did not finish: {}", e.getMessage());
            }
        }
        return "STARTED";
    }

    /** Runs the full Kite login (password, TOTP, connect) and stores the token. Returns "OK" or the failure. */
    public synchronized String autoLogin() {
        ZerodhaAccount a = accounts.active().orElse(null);
        if (a == null || !a.autoLoginReady()) return "FAILED: auto-login is not set up";
        try {
            HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(20)).build();
            JsonNode login = post(browser, "https://kite.zerodha.com/api/login",
                    "user_id=" + enc(a.getClientId()) + "&password=" + enc(a.getPassword()));
            if (!"success".equalsIgnoreCase(login.path("status").asText())) {
                return "FAILED: login: " + login.path("message").asText();
            }
            String requestId = login.path("data").path("request_id").asText();
            JsonNode twofa = post(browser, "https://kite.zerodha.com/api/twofa", "request_id=" + enc(requestId)
                    + "&twofa_value=" + Totp.generate(a.getTotpSecret()) + "&user_id=" + enc(a.getClientId()) + "&twofa_type=totp");
            if (!"success".equalsIgnoreCase(twofa.path("status").asText())) {
                return "FAILED: TOTP: " + twofa.path("message").asText();
            }
            String requestToken = followToRequestToken(browser, loginUrl());
            if (requestToken == null) return "FAILED: Zerodha did not return a request token";
            ZerodhaAccount saved = completeLogin(requestToken, a.getUserId());
            saved.setLastAutoLogin(Instant.now());
            accounts.save(saved);
            return "OK";
        } catch (Exception e) {
            return "FAILED: " + e.getMessage();
        }
    }

    private JsonNode post(HttpClient c, String url, String form) throws Exception {
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded")
                .header("User-Agent", "Mozilla/5.0").timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
        return json.readTree(r.body());
    }

    private static String followToRequestToken(HttpClient c, String start) throws Exception {
        String cur = start;
        for (int hop = 0; hop < 10 && cur != null; hop++) {
            String rt = queryParam(cur, "request_token");
            if (rt != null) return rt;
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(cur)).header("User-Agent", "Mozilla/5.0")
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 400) throw new IllegalStateException("connect HTTP " + r.statusCode());
            String loc = r.headers().firstValue("location").orElse(null);
            if (loc == null) return null;
            if (loc.startsWith("/")) {
                URI base = URI.create(cur);
                loc = base.getScheme() + "://" + base.getHost() + loc;
            }
            cur = loc;
        }
        return null;
    }

    static String queryParam(String url, String name) {
        int i = url.indexOf(name + "=");
        if (i < 0) return null;
        int s = i + name.length() + 1, e = url.indexOf('&', s);
        String v = e < 0 ? url.substring(s) : url.substring(s, e);
        return v.isBlank() ? null : v;
    }

    /** Kite tokens expire around 06:00 IST the next morning. */
    static Instant nextExpiry() {
        return LocalDate.now(IST).plusDays(1).atTime(6, 0).atZone(IST).toInstant();
    }

    private void requireKeys() {
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            throw new IllegalStateException("ZERODHA_API_KEY / ZERODHA_API_SECRET are not set on the server");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
