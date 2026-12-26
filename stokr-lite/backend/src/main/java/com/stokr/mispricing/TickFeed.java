package com.stokr.mispricing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kite streaming quotes (WebSocket, "full" mode): every change of best bid/ask with 5 levels of depth, pushed by Zerodha
 * as it happens. Keeps the latest book per instrument token in memory. The caller keeps it connected with
 * {@link #ensure(Set)}; it reconnects after drops and after a new Zerodha login.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TickFeed {

    /** Latest top of book; prices in rupees, quantities in units. {@code at} = epoch millis when received. */
    public record Book(double ltp, double bid, double ask, long bidQty, long askQty, long at) {
    }

    /**
     * Trade statistics from the same full packet (F&O / equity): the day's traded volume, open interest, last trade
     * size, the exchange's average traded price (the day's VWAP) and the total quantity resting on each side.
     * {@code at} = epoch millis when received. Used by the order-flow recorder; read-only for everyone else.
     */
    public record Stats(long volume, long oi, long lastQty, double avgPrice, long totalBuyQty, long totalSellQty, long at) {
    }

    private final ZerodhaSession zerodha;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private final Map<Long, Book> books = new ConcurrentHashMap<>();
    private final Map<Long, Stats> tradeStats = new ConcurrentHashMap<>();
    private final Set<Long> subscribed = ConcurrentHashMap.newKeySet();
    private final AtomicLong ticks = new AtomicLong();
    private final Map<Long, Long> updates = new ConcurrentHashMap<>();   // per token: packets since connect
    private volatile WebSocket ws;
    private volatile String connectedToken;
    private volatile boolean connecting;
    private volatile long lastMessageAt, connectedAt, lastAttemptAt;
    private volatile String lastProblem;
    private long rateMark, rateTicks;
    private volatile double ticksPerSecond;

    public Book book(long token) {
        return books.get(token);
    }

    /** Volume / OI / VWAP of the latest full packet for {@code token}, or null (index tokens and quote-only packets have none). */
    public Stats tradeStats(long token) {
        return tradeStats.get(token);
    }

    public boolean live() {
        return ws != null && System.currentTimeMillis() - lastMessageAt < 5000;
    }

    public Map<String, Object> stats() {
        long now = System.currentTimeMillis();
        if (now - rateMark >= 2000) {
            long t = ticks.get();
            ticksPerSecond = rateMark == 0 ? 0 : (t - rateTicks) * 1000.0 / (now - rateMark);
            rateMark = now;
            rateTicks = t;
        }
        return Map.of("connected", ws != null, "live", live(), "subscribed", subscribed.size(), "updateIntervalMs", updateIntervals(now),
                "ticksPerSecond", Math.round(ticksPerSecond * 10) / 10.0,
                "lastMessageAgeMs", lastMessageAt == 0 ? -1 : now - lastMessageAt,
                "connectedSinceMs", connectedAt == 0 ? -1 : now - connectedAt,
                "problem", lastProblem == null ? "" : lastProblem);
    }

    /** Median / 90th-percentile / best time between quote updates per contract since connecting (how stale a quote can be). */
    Map<String, Long> updateIntervals(long now) {
        long up = now - connectedAt;
        if (connectedAt == 0 || up < 10_000 || updates.isEmpty()) return Map.of();
        long[] iv = updates.entrySet().stream().filter(e -> subscribed.contains(e.getKey()))
                .mapToLong(e -> up / Math.max(1, e.getValue())).sorted().toArray();
        if (iv.length == 0) return Map.of();
        return Map.of("median", iv[iv.length / 2], "p90", iv[(int) (iv.length * 0.9)], "fastest", iv[0]);
    }

    /** Connects (or reconnects) and subscribes these tokens in full mode. Cheap to call often. */
    public synchronized void ensure(Set<Long> tokens) {
        String token = zerodha.accessToken();
        if (token == null) return;
        if (ws != null && !token.equals(connectedToken)) close("new Zerodha login");
        if (ws != null && System.currentTimeMillis() - lastMessageAt > 15000) close("no data for 15s");
        if (ws == null) {
            if (connecting || System.currentTimeMillis() - lastAttemptAt < 5000) return;
            connect(token);
            return;
        }
        Set<Long> add = new HashSet<>(tokens);
        add.removeAll(subscribed);
        Set<Long> drop = new HashSet<>(subscribed);
        drop.removeAll(tokens);
        if (!add.isEmpty()) send(Map.of("a", "subscribe", "v", add), Map.of("a", "mode", "v", List.of("full", add)));
        if (!drop.isEmpty()) send(Map.of("a", "unsubscribe", "v", drop));
        subscribed.addAll(add);
        subscribed.removeAll(drop);
        drop.forEach(books::remove);
        drop.forEach(tradeStats::remove);
    }

    public synchronized void close(String why) {
        WebSocket w = ws;
        ws = null;
        subscribed.clear();
        if (w != null) {
            log.info("tick feed closed: {}", why);
            try {
                w.sendClose(WebSocket.NORMAL_CLOSURE, why).orTimeout(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                w.abort();
            }
        }
    }

    private void connect(String token) {
        connecting = true;
        lastAttemptAt = System.currentTimeMillis();
        String url = "wss://ws.kite.trade?api_key=" + URLEncoder.encode(zerodha.apiKey(), StandardCharsets.UTF_8)
                + "&access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15)).buildAsync(URI.create(url), new Listener())
                .whenComplete((w, err) -> {
                    connecting = false;
                    if (err != null) {
                        lastProblem = "connect failed: " + err.getMessage();
                        log.warn("tick feed connect failed: {}", err.getMessage());
                        return;
                    }
                    synchronized (this) {
                        updates.clear();
                        ws = w;
                        connectedToken = token;
                        connectedAt = lastMessageAt = System.currentTimeMillis();
                        lastProblem = null;
                    }
                    log.info("tick feed connected");
                });
    }

    private void send(Object... msgs) {
        WebSocket w = ws;
        if (w == null) return;
        try {
            for (Object m : msgs) w.sendText(json.writeValueAsString(m), true).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            lastProblem = "send failed: " + e.getMessage();
        }
    }

    private final class Listener implements WebSocket.Listener {
        private ByteBuffer partial;
        private final StringBuilder text = new StringBuilder();

        @Override
        public CompletionStage<?> onBinary(WebSocket w, ByteBuffer data, boolean last) {
            lastMessageAt = System.currentTimeMillis();
            if (!last || partial != null) {
                ByteBuffer grown = ByteBuffer.allocate((partial == null ? 0 : partial.remaining()) + data.remaining());
                if (partial != null) grown.put(partial);
                grown.put(data).flip();
                partial = grown;
                if (!last) {
                    w.request(1);
                    return null;
                }
                data = partial;
                partial = null;
            }
            ByteBuffer copy = data.duplicate();
            try {
                Map<Long, Book> parsed = parse(data, lastMessageAt);
                books.putAll(parsed);
                for (Long t : parsed.keySet()) updates.merge(t, 1L, Long::sum);
                ticks.addAndGet(parsed.size());
            } catch (Exception ex) {
                lastProblem = "bad packet: " + ex.getMessage();
            }
            try {
                tradeStats.putAll(parseStats(copy, lastMessageAt));
            } catch (Exception ignored) {
                // statistics are optional extras: never let them disturb the books above
            }
            w.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            lastMessageAt = System.currentTimeMillis();
            text.append(data);
            if (last) {
                String t = text.toString();
                text.setLength(0);
                if (t.contains("\"error\"")) lastProblem = t.length() > 200 ? t.substring(0, 200) : t;
            }
            w.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
            lastProblem = "closed " + code + " " + reason;
            synchronized (TickFeed.this) {
                if (ws == w) {
                    ws = null;
                    subscribed.clear();
                }
            }
            return null;
        }

        @Override
        public void onError(WebSocket w, Throwable error) {
            lastProblem = "error: " + error.getMessage();
            synchronized (TickFeed.this) {
                if (ws == w) {
                    ws = null;
                    subscribed.clear();
                }
            }
        }
    }

    /**
     * Kite binary message: [int16 packet count] then per packet [int16 length][packet]. Full packets for F&O / equity are
     * 184 bytes (top-of-book from the depth at byte 64: 5 bids then 5 asks, 12 bytes each = qty int32, price int32,
     * orders int16, padding); index packets are 28/32 bytes with the last price at byte 4. Prices are in paise.
     * A 1-byte message is a heartbeat.
     */
    static Map<Long, Book> parse(ByteBuffer b, long at) {
        Map<Long, Book> out = new java.util.HashMap<>();
        if (b.remaining() < 2) return out;
        int n = b.getShort() & 0xffff;
        for (int i = 0; i < n && b.remaining() >= 2; i++) {
            int len = b.getShort() & 0xffff;
            if (b.remaining() < len) break;
            int start = b.position();
            long token = b.getInt(start) & 0xffffffffL;
            double ltp = b.getInt(start + 4) / 100.0;
            if (len >= 184) {
                long bidQty = b.getInt(start + 64) & 0xffffffffL;
                double bid = b.getInt(start + 68) / 100.0;
                long askQty = b.getInt(start + 64 + 60) & 0xffffffffL;
                double ask = b.getInt(start + 64 + 64) / 100.0;
                out.put(token, new Book(ltp, bid, ask, bidQty, askQty, at));
            } else if (len >= 8) {
                out.put(token, new Book(ltp, 0, 0, 0, 0, at)); // index or ltp-only packet
            }
            b.position(start + len);
        }
        return out;
    }

    /**
     * Trade statistics of full packets (184 bytes): last traded qty at byte 8, average traded price 12, volume 16, total
     * buy qty 20, total sell qty 24, open interest 48. Prices in paise. Shorter packets carry none and are skipped.
     */
    static Map<Long, Stats> parseStats(ByteBuffer b, long at) {
        Map<Long, Stats> out = new java.util.HashMap<>();
        if (b.remaining() < 2) return out;
        int n = b.getShort() & 0xffff;
        for (int i = 0; i < n && b.remaining() >= 2; i++) {
            int len = b.getShort() & 0xffff;
            if (b.remaining() < len) break;
            int start = b.position();
            if (len >= 184) {
                long token = b.getInt(start) & 0xffffffffL;
                out.put(token, new Stats(b.getInt(start + 16) & 0xffffffffL, b.getInt(start + 48) & 0xffffffffL,
                        b.getInt(start + 8) & 0xffffffffL, b.getInt(start + 12) / 100.0,
                        b.getInt(start + 20) & 0xffffffffL, b.getInt(start + 24) & 0xffffffffL, at));
            }
            b.position(start + len);
        }
        return out;
    }

    /** For tests: builds a full packet. */
    static byte[] fullPacket(long token, double ltp, double bid, long bidQty, double ask, long askQty) {
        ByteBuffer p = ByteBuffer.allocate(184);
        p.putInt(0, (int) token);
        p.putInt(4, (int) Math.round(ltp * 100));
        p.putInt(64, (int) bidQty);
        p.putInt(68, (int) Math.round(bid * 100));
        p.putInt(124, (int) askQty);
        p.putInt(128, (int) Math.round(ask * 100));
        return p.array();
    }

    static ByteBuffer message(List<byte[]> packets) {
        int size = 2;
        for (byte[] p : packets) size += 2 + p.length;
        ByteBuffer m = ByteBuffer.allocate(size);
        m.putShort((short) packets.size());
        for (byte[] p : packets) {
            m.putShort((short) p.length);
            m.put(p);
        }
        return m.flip();
    }

    List<Long> subscribedTokens() {
        return new ArrayList<>(subscribed);
    }
}
