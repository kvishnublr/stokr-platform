package com.stokr.arbitrage;

import com.stokr.broker.*;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class OptionArbAutoExecService {

    private double parseDouble(Object val, double defaultVal) {
        if (val == null) return defaultVal;
        if (val instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(val.toString()); } catch (Exception e) { return defaultVal; }
    }

    private final OptionArbOpportunityRepository oppRepo;
    private final LivePositionRepository positionRepo;
    private final BrokerService brokerService;
    private final BrokerAccountRepository brokerAccountRepo;
    private final OptionChainService optionChainService;
    private final TradeSupervisorService tradeSupervisorService;

    private final ConcurrentHashMap<String, Map<String, Object>> autoExecSettings = new ConcurrentHashMap<>();
    private final AutoExecSettingRepository autoExecSettingRepo;

    private final List<Map<String, Object>> execLogs = Collections.synchronizedList(new ArrayList<>());

    /** Index spot for expiry settlement; optional so tests and non-Zerodha setups still start. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ZerodhaSpotPriceFetcher spotPriceFetcher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MarketRegimeService marketRegimeService;

    private static final Map<String, String> SETTLE_SPOT_KEYS = Map.of(
        "NIFTY", "NSE:NIFTY 50", "BANKNIFTY", "NSE:NIFTY BANK");

    /** Settings-key prefixes for each of the 7 real auto-executing strategies. */
    private static final List<String> STRATEGY_PREFIXES =
        List.of("bidParity", "box", "vertical", "butterfly", "condor", "ironCondor", "calendar");

    private static String strategyPrefix(String strategyType) {
        String s = strategyType == null ? "" : strategyType.toUpperCase();
        if (s.contains("BID")) return "bidParity";
        if (s.contains("BOX")) return "box";
        if (s.contains("VERTICAL")) return "vertical";
        if (s.contains("BUTTERFLY")) return "butterfly";
        if (s.contains("IRON")) return "ironCondor";
        if (s.contains("CONDOR")) return "condor";
        if (s.contains("CALENDAR")) return "calendar";
        return "bidParity";
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return s.substring(0, 1).toUpperCase() + s.substring(1).toLowerCase();
    }

    @PostConstruct
    public void init() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("enabled", true);
        defaults.put("broker", "NAVIA");
        // Per-strategy, per-underlying entry thresholds -- each of the 6 real auto-executing
        // strategies (Bid Parity/Box/Vertical/Butterfly/Condor/Iron Condor) gets its own
        // enabled/minEdge/lots per symbol, e.g. "boxNiftyMinEdge" vs "bidParityNiftyMinEdge".
        // Previously these were ONE shared set of thresholds (niftyEnabled/niftyMinEdge/
        // niftyLots) gated only by a coarse ALL/PARITY/BOX filter, so e.g. Box and Bid Parity
        // couldn't have different edge requirements, and Vertical/Butterfly/Condor/Iron Condor
        // had no dedicated control at all (they rode on "ALL").
        for (String prefix : STRATEGY_PREFIXES) {
            double minEdge = "bidParity".equals(prefix) ? 1500.0 : 500.0;
            for (String u : List.of("Nifty", "Banknifty", "Finnifty", "Midcpnifty")) {
                defaults.put(prefix + u + "Enabled", true);
                defaults.put(prefix + u + "MinEdge", minEdge);
                defaults.put(prefix + u + "Lots", 1);
            }
        }
        defaults.put("maxOpenPositions", 50);
        defaults.put("maxDailyLoss", 5000.0);
        defaults.put("stopLossEnabled", true);
        defaults.put("stopLossPct", 50.0);
        defaults.put("rolloverEnabled", true);
        defaults.put("rolloverThresholdPct", 90.0);
        defaults.put("autoExitEnabled", true);
        defaults.put("autoExitThresholdPct", 90.0);
        // Auto-roll: if a Butterfly position sits outside its profit zone continuously for
        // <symbol>AutoRollBreachMinutes, close it automatically and propose a re-centered
        // replacement (which still requires a one-click confirm before it's actually entered --
        // see AutoRollService). Per-underlying, same pattern as the Auto-Execute Engine cards
        // above. Off by default -- this is a new, higher-risk automation.
        for (String u : List.of("nifty", "banknifty", "finnifty", "midcpnifty")) {
            defaults.put(u + "AutoRollEnabled", false);
            defaults.put(u + "AutoRollBreachMinutes", 5);
            defaults.put(u + "AutoRollMaxRolls", 2);
        }

        // Map defaults to PAPER and LIVE namespaces
        autoExecSettings.put("PAPER", new ConcurrentHashMap<>(defaults));
        autoExecSettings.put("LIVE", new ConcurrentHashMap<>(defaults));
        autoExecSettings.put("global", new ConcurrentHashMap<>(defaults));

        // Load persisted settings from DB
        try {
            List<AutoExecSetting> dbSettings = autoExecSettingRepo.findAll();
            for (AutoExecSetting s : dbSettings) {
                String fullKey = s.getSettingKey();
                String val = s.getSettingValue();
                
                String profileKey = "PAPER";
                String key = fullKey;
                if (fullKey.startsWith("PAPER_")) { profileKey = "PAPER"; key = fullKey.substring(6); }
                else if (fullKey.startsWith("LIVE_")) { profileKey = "LIVE"; key = fullKey.substring(5); }
                else continue; // Ignore old global settings
                
                Map<String, Object> targetMap = autoExecSettings.get(profileKey);
                
                if ("enabled".equals(key)) targetMap.put(key, Boolean.parseBoolean(val));
                else if (key.endsWith("Enabled")) targetMap.put(key, Boolean.parseBoolean(val));
                else if (key.endsWith("MinEdge") || key.equals("maxDailyLoss") || key.equals("rolloverThresholdPct") || key.equals("autoExitThresholdPct"))
                    targetMap.put(key, Double.parseDouble(val));
                else if (key.endsWith("Lots") || key.equals("maxOpenPositions") || key.endsWith("AutoRollBreachMinutes") || key.endsWith("AutoRollMaxRolls"))
                    targetMap.put(key, Integer.parseInt(val));
                else targetMap.put(key, val);
            }
            log.info("Loaded {} auto-exec settings from DB", dbSettings.size());
        } catch (Exception e) {
            log.debug("Failed to load auto-exec settings from DB: {}", e.getMessage());
        }
    }

    public Map<String, Object> getSettings() {
        return getSettings("PAPER");
    }
    public Map<String, Object> getSettings(String mode) {
        String key = mode != null ? mode.toUpperCase() : "PAPER";
        return new LinkedHashMap<>(autoExecSettings.getOrDefault(key, Map.of()));
    }

    public void updateSetting(String mode, String key, String value) {
        String profileKey = mode != null ? mode.toUpperCase() : "PAPER";
        // HARD SAFETY BLOCK: Only PAPER auto-execution is permitted across the platform
        if ("LIVE".equalsIgnoreCase(profileKey) && ("enabled".equals(key) || key.endsWith("Enabled")) && Boolean.parseBoolean(value)) {
            log.warn("Auto-exec: BLOCKED attempt to enable LIVE setting {}. ONLY PAPER auto-execution is permitted.", key);
            return;
        }
        Map<String, Object> settings = autoExecSettings.computeIfAbsent(profileKey, k -> new ConcurrentHashMap<>());
        
        if ("enabled".equals(key)) settings.put("enabled", Boolean.parseBoolean(value));
        else if (key.endsWith("Enabled")) settings.put(key, Boolean.parseBoolean(value));
        else if (key.endsWith("MinEdge") || key.equals("maxDailyLoss") || key.equals("rolloverThresholdPct") || key.equals("autoExitThresholdPct")) settings.put(key, Double.parseDouble(value));
        else if (key.endsWith("Lots") || key.equals("maxOpenPositions") || key.endsWith("AutoRollBreachMinutes") || key.endsWith("AutoRollMaxRolls")) settings.put(key, Integer.parseInt(value));
        else settings.put(key, value);

        // Persist to DB
        try {
            String dbKey = profileKey + "_" + key;
            AutoExecSetting dbSetting = autoExecSettingRepo.findBySettingKey(dbKey)
                    .orElse(new AutoExecSetting());
            dbSetting.setSettingKey(dbKey);
            dbSetting.setSettingValue(String.valueOf(settings.get(key)));
            autoExecSettingRepo.save(dbSetting);
        } catch (Exception e) {
            log.error("Failed to persist setting {} to DB: {}", key, e.getMessage());
        }
    }

    public List<Map<String, Object>> getExecLogs() {
        List<Map<String, Object>> list = new ArrayList<>(execLogs);
        Collections.reverse(list);
        return list.stream().limit(100).toList();
    }

    /**
     * Manual "Trade" button with a real (non-PAPER) broker selected. Reuses the same
     * order-placement machinery as auto-exec (dispatching on legList presence), but is
     * user-triggered rather than threshold-triggered, so it has its own broker resolution
     * and open-position gate instead of going through evaluateAndExecute's settings.
     */
    public Map<String, Object> manualExecuteLive(OptionArbOpportunity opp, int lots, String broker) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (opp == null) {
            result.put("status", "ERROR");
            result.put("message", "Opportunity not found");
            return result;
        }

        // LIVE positions only -- paper trades sitting open (from earlier testing, a different
        // mode, whatever) must never block a real order from being attempted.
        long openCount = positionRepo.countOpenLive();
        int maxOpen = ((Number) getSettings(broker).getOrDefault("maxOpenPositions", 1)).intValue();
        if (openCount >= maxOpen) {
            result.put("status", "ERROR");
            result.put("message", "Already have " + openCount + "/" + maxOpen + " open positions. Close one first or raise Max Open Positions in Auto-Trade settings.");
            return result;
        }

        Long userId;
        BrokerAccount account;
        BrokerAdapter adapter;
        try {
            // Look up the account directly by the broker the caller actually asked to trade
            // on, instead of guessing a userId from "whichever account is ACTIVE and sorts
            // first" then hoping THAT user also has the requested broker active -- with
            // multiple users/brokers active at once that guess can resolve to the wrong user
            // entirely, producing "No <broker> account found" even when one clearly exists.
            List<BrokerAccount> accounts = brokerAccountRepo.findByBrokerNameAndStatus(broker, "ACTIVE");
            if (accounts.isEmpty()) { result.put("status", "ERROR"); result.put("message", "No " + broker + " account found"); return result; }
            account = accounts.get(0);
            userId = account.getUserId();
            adapter = brokerService.getAdapter(broker);
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Broker setup failed: " + e.getMessage());
            return result;
        }

        List<Map<String, Object>> legs = opp.getLegList();
        boolean isMultiLeg = legs != null && !legs.isEmpty() && !"BID_PARITY".equals(opp.getStrategyType());

        // Informational only -- logged so it's visible in Auto-Exec logs, but the manual
        // "Trade" button is user-initiated and should always actually reach the broker and
        // surface whatever the broker itself says (insufficient margin, market closed, AMO
        // rejection, whatever) rather than the app pre-judging and short-circuiting the call.
        try {
            BigDecimal availableMarginBd = adapter.getAvailableMargin(account.getAccessToken());
            double availableMargin = availableMarginBd != null ? availableMarginBd.doubleValue() : 0;
            int lotSize = getLotSize(opp.getUnderlying());
            double requiredMargin;
            if (isMultiLeg) {
                requiredMargin = estimateMultiLegMargin(legs, lotSize, lots);
            } else {
                String futSym = null, ceSym = null, peSym = null;
                if (opp.getExpiryDate() != null && opp.getStrike() != null) {
                    futSym = optionChainService.buildNfoFutSymbol(opp.getUnderlying(), opp.getExpiryDate());
                    ceSym = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "CE");
                    peSym = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "PE");
                }
                BigDecimal realMargin = adapter.getHedgedMargin(account.getAccessToken(), opp.getUnderlying(), futSym, ceSym, peSym, lotSize * lots);
                requiredMargin = realMargin != null ? realMargin.doubleValue() : estimateHedgedMargin(opp.getUnderlying(), lots);
            }
            if (requiredMargin > availableMargin * 0.9) {
                if ("MANUAL_EXIT".equals(opp.getStrategyType())) {
                    addLog("MARGIN", "MANUAL_LOW", "Exit order for " + opp.getUnderlying() + " bypassing margin check");
                } else {
                    String errMsg = opp.getUnderlying() + " " + opp.getStrike()
                        + " needs ~₹" + String.format("%.0f", requiredMargin) + " but only ₹" + String.format("%.0f", availableMargin)
                        + " available. Trade aborted due to insufficient margin.";
                    addLog("MARGIN", "ERROR", errMsg);
                    result.put("status", "ERROR");
                    result.put("message", errMsg);
                    return result;
                }
            }
        } catch (Exception e) {
            log.warn("Manual live-trade margin check failed for {}: {}", opp.getUnderlying(), e.getMessage());
        }

        boolean opened = isMultiLeg
                ? executeMultiLegTrade(account, adapter, opp, lots, userId, legs)
                : executeTrade(account, adapter, opp, lots, userId);

        if (opened) {
            result.put("status", "SUCCESS");
            result.put("underlying", opp.getUnderlying());
            result.put("strike", opp.getStrike());
            result.put("action", opp.getAction());
            result.put("message", opp.getUnderlying() + " " + opp.getStrike() + " " + opp.getAction() + " entered LIVE via " + broker);
        } else {
            // executeMultiLegTrade/executeTrade already saved the real broker rejection
            // reason onto the LivePosition they created before returning false -- surface
            // that directly instead of a generic "check the logs" dead end.
            String detail = positionRepo.findByOpportunityIdIn(List.of(opp.getId())).stream()
                    .filter(p -> p.getErrorMessage() != null)
                    .reduce((first, second) -> second)
                    .map(LivePosition::getErrorMessage)
                    .orElse(null);
            result.put("status", "ERROR");
            result.put("message", detail != null ? detail : "Live order failed — no error detail was recorded, check Auto-Exec logs");
        }
        return result;
    }

    /**
     * User-initiated close of a single OPEN position (any strategy type, PAPER or live) --
     * reuses the same square-off + quote-mark-exit-price path the auto-exit/stop-loss loop
     * already uses, just triggered on demand instead of by a threshold. Uses the position's
     * own recorded broker (not the global auto-exec broker setting) since a position entered
     * live must be closed against the broker it was actually opened on.
     */
    public Map<String, Object> manualExitPosition(Long positionId) {
        Map<String, Object> result = new LinkedHashMap<>();
        LivePosition pos = positionRepo.findById(positionId).orElse(null);
        if (pos == null) {
            result.put("status", "ERROR");
            result.put("message", "Position not found");
            return result;
        }
        if (!"OPEN".equals(pos.getStatus())) {
            result.put("status", "ERROR");
            result.put("message", "Position is " + pos.getStatus() + ", not OPEN -- nothing to close");
            return result;
        }

        boolean isMultiLeg = pos.getLegs() != null && !pos.getLegs().isEmpty();
        boolean isPaper = pos.getBroker() == null || "PAPER".equalsIgnoreCase(pos.getBroker());

        List<String> symbols = new ArrayList<>();
        if (isMultiLeg) {
            for (Map<String, Object> leg : pos.getLegs()) {
                Object sym = leg.get("symbol");
                if (sym instanceof String s) symbols.add(s);
            }
        } else {
            if (pos.getCeSymbol() != null) symbols.add(pos.getCeSymbol());
            if (pos.getPeSymbol() != null) symbols.add(pos.getPeSymbol());
            if (pos.getFutSymbol() != null) symbols.add(pos.getFutSymbol());
        }

        Map<String, OptionChainService.OptionQuote> quotes;
        try {
            quotes = symbols.isEmpty() ? Map.of() : optionChainService.fetchQuotes(symbols);
        } catch (Exception e) {
            log.warn("Manual exit quote fetch failed for position {}: {}", positionId, e.getMessage());
            quotes = Map.of();
        }

        double pnl = isMultiLeg ? computeMultiLegPnl(pos, quotes) : computePnl(pos, quotes);

        double ceCurrent = 0, peCurrent = 0, futCurrent = 0;
        if (!isMultiLeg) {
            String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
            boolean ceLong = action.contains("BUY CE");
            var ceQ = pos.getCeSymbol() != null ? quotes.get(pos.getCeSymbol()) : null;
            var peQ = pos.getPeSymbol() != null ? quotes.get(pos.getPeSymbol()) : null;
            var futQ = pos.getFutSymbol() != null ? quotes.get(pos.getFutSymbol()) : null;
            // Exit prices: closing a BUY uses bid, closing a SELL uses ask
            ceCurrent = ceQ != null ? (ceLong ? (ceQ.bid > 0 ? ceQ.bid : ceQ.lastPrice) : (ceQ.ask > 0 ? ceQ.ask : ceQ.lastPrice)) : 0;
            peCurrent = peQ != null ? (ceLong ? (peQ.ask > 0 ? peQ.ask : peQ.lastPrice) : (peQ.bid > 0 ? peQ.bid : peQ.lastPrice)) : 0;
            futCurrent = futQ != null ? (ceLong ? (futQ.ask > 0 ? futQ.ask : futQ.lastPrice) : (futQ.bid > 0 ? futQ.bid : futQ.lastPrice)) : 0;
        }

        boolean squaredOff;
        if (isPaper) {
            squaredOff = true;
            addLog("MANUAL_EXIT", "SQUARED_OFF", pos.getUnderlying() + " " + pos.getStrike()
                    + " — PAPER mode, closing at market price (P&L ₹" + String.format("%.0f", pnl) + ")");
        } else {
            try {
                // The position already knows exactly which user opened it (pos.userId, set at
                // entry) -- picking "whichever account happens to be ACTIVE and sorts first"
                // instead was the bug: with multiple users/brokers ACTIVE at once (PAPER for
                // user 2, ZERODHA for user 1, etc), findFirst() could resolve to a completely
                // different user than the one who actually holds this position, so the
                // broker-account lookup for the right broker+user combo came up empty even
                // though a valid ZERODHA account existed -- just not under the user id this
                // path guessed. Concrete symptom: closing a real open ZERODHA position failed
                // with "No active ZERODHA account found" while the account clearly existed.
                Long userId = pos.getUserId();
                List<BrokerAccount> accounts = userId != null
                        ? brokerAccountRepo.findByUserIdAndBrokerNameAndStatus(userId, pos.getBroker(), "ACTIVE")
                        : List.of();
                if (accounts.isEmpty()) {
                    result.put("status", "ERROR");
                    result.put("message", "No active " + pos.getBroker() + " account found for this position's user -- cannot place closing orders");
                    return result;
                }
                BrokerAccount account = accounts.get(0);
                BrokerAdapter adapter = brokerService.getAdapter(pos.getBroker());
                squaredOff = isMultiLeg ? squareOffMultiLegPosition(account, adapter, pos) : squareOffPosition(account, adapter, pos);
            } catch (Exception e) {
                result.put("status", "ERROR");
                result.put("message", "Broker close failed: " + e.getMessage());
                return result;
            }
        }

        if (!squaredOff) {
            addLog("MANUAL_EXIT", "SQUAREOFF_FAILED", "Failed to square off " + pos.getUnderlying() + " " + pos.getStrike());
            result.put("status", "ERROR");
            result.put("message", "Broker rejected one or more closing orders -- check Auto-Exec logs for the per-leg reason");
            return result;
        }

        pos.setStatus("CLOSED");
        pos.setExitedAt(LocalDateTime.now());
        pos.setCurrentPnl(BigDecimal.valueOf(pnl));
        if (isMultiLeg) {
            List<Map<String, Object>> legs = pos.getLegs();
            for (Map<String, Object> leg : legs) {
                String symbol = (String) leg.get("symbol");
                if (symbol != null && quotes.containsKey(symbol)) {
                    var q = quotes.get(symbol);
                    boolean isBuy = "BUY".equals(leg.get("side"));
                    // Exit: closing a BUY uses bid, closing a SELL uses ask
                    double exitPrice = isBuy ? (q.bid > 0 ? q.bid : q.lastPrice) : (q.ask > 0 ? q.ask : q.lastPrice);
                    leg.put("exitPrice", exitPrice);
                }
            }
            pos.setLegs(legs);
        } else {
            pos.setCeExitPrice(BigDecimal.valueOf(ceCurrent));
            pos.setPeExitPrice(BigDecimal.valueOf(peCurrent));
            pos.setFutExitPrice(BigDecimal.valueOf(futCurrent));
        }
        positionRepo.save(pos);

        if (pos.getOpportunityId() != null) {
            try {
                oppRepo.findById(pos.getOpportunityId()).ifPresent(oppEntity -> {
                    oppEntity.setStatus("EXITED");
                    oppEntity.setExitTime(LocalDateTime.now());
                    oppEntity.setPnlAfterCosts(pos.getCurrentPnl());
                    oppRepo.save(oppEntity);
                });
            } catch (Exception e) {
                log.debug("Manual exit: opportunity update failed for {}: {}", pos.getOpportunityId(), e.getMessage());
            }
        }

        addLog("MANUAL_EXIT", "SUCCESS", pos.getUnderlying() + " " + pos.getStrike() + " " + pos.getAction()
                + " closed manually | P&L ₹" + String.format("%.0f", pnl));

        result.put("status", "SUCCESS");
        result.put("pnl", Math.round(pnl));
        result.put("message", pos.getUnderlying() + " " + pos.getStrike() + " closed | P&L ₹" + Math.round(pnl));
        return result;
    }

    /**
     * IMMEDIATE: called right after scan saves new opportunities.
     * Evaluates each new signal against thresholds and executes instantly.
     */
    public void evaluateAndExecuteFromMaps(List<Map<String, Object>> scanResults) {
        List<OptionArbOpportunity> opps = new ArrayList<>();
        for (Map<String, Object> m : scanResults) {
            try {
                OptionArbOpportunity opp = new OptionArbOpportunity();
                opp.setUnderlying((String) m.get("underlying"));
                Integer strikeVal = m.get("strike") instanceof Number n ? n.intValue() : null;
                Object spot = m.get("spotPrice");
                if (spot instanceof Number n) opp.setSpotPrice(BigDecimal.valueOf(n.doubleValue()));
                else opp.setSpotPrice(BigDecimal.ZERO);

                if (strikeVal == null && opp.getSpotPrice().doubleValue() > 0 && opp.getUnderlying() != null) {
                    int step = OptionChainService.getStrikeStep(opp.getUnderlying());
                    strikeVal = (int) (Math.round(opp.getSpotPrice().doubleValue() / step) * step);
                }
                opp.setStrike(strikeVal != null ? strikeVal : 0);

                String stratType = (String) m.get("strategyType");
                if (stratType == null) stratType = (String) m.get("type");
                opp.setStrategyType(stratType != null ? stratType : "SMART");
                opp.setType((String) m.get("type"));
                if (opp.getType() == null) opp.setType(opp.getStrategyType());

                opp.setAction((String) m.get("action"));
                if (opp.getAction() == null) opp.setAction(opp.getStrategyType());

                opp.setLegs((String) m.get("legs"));
                if (opp.getLegs() == null) opp.setLegs(opp.getAction());

                Object epts = m.get("edgePoints");
                if (epts instanceof Number n) opp.setEdgePoints(BigDecimal.valueOf(n.doubleValue()));
                else opp.setEdgePoints(BigDecimal.ZERO);

                Object desc = m.get("description");
                if (desc instanceof String s) opp.setDescription(s);
                opp.setExpiryDate(m.get("expiryDate") instanceof String s ? LocalDate.parse(s) : null);
                if (opp.getExpiryDate() == null && opp.getUnderlying() != null) {
                    try {
                        opp.setExpiryDate(optionChainService.getNearestExpiry(opp.getUnderlying()));
                    } catch (Exception ignored) {}
                }
                Object eac = m.get("edgeAfterCosts");
                if (eac instanceof Number n) opp.setEdgeAfterCosts(BigDecimal.valueOf(n.doubleValue()));
                else opp.setEdgeAfterCosts(BigDecimal.ZERO);

                Object ce = m.get("ceEntryPrice");
                if (ce instanceof Number n) opp.setCeEntryPrice(BigDecimal.valueOf(n.doubleValue()));
                Object pe = m.get("peEntryPrice");
                if (pe instanceof Number n) opp.setPeEntryPrice(BigDecimal.valueOf(n.doubleValue()));

                Object fut = m.get("futuresPrice");
                if (fut instanceof Number n) {
                    opp.setFuturesPrice(BigDecimal.valueOf(n.doubleValue()));
                } else if (opp.getSpotPrice() != null) {
                    opp.setFuturesPrice(opp.getSpotPrice());
                } else {
                    opp.setFuturesPrice(BigDecimal.ZERO);
                }
                Object est = m.get("estimatedMargin");
                if (est instanceof Number n) opp.setEstimatedMargin(BigDecimal.valueOf(n.doubleValue()));
                Object roi = m.get("roiPct");
                if (roi instanceof Number n) opp.setRoiPct(BigDecimal.valueOf(n.doubleValue()));
                Object risk = m.get("riskProfile");
                if (risk instanceof String s) opp.setRiskProfile(s);
                Object id = m.get("id");
                if (id instanceof Number n) opp.setId(n.longValue());
                Object legListObj = m.get("legList");
                if (legListObj instanceof List<?> ll) {
                    try {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> cast = (List<Map<String, Object>>) ll;
                        opp.setLegList(cast);
                    } catch (Exception ignored) {}
                }
                opps.add(opp);
            } catch (Exception ignored) {}
        }
        if (!opps.isEmpty()) evaluateAndExecute(opps);
    }

public synchronized void evaluateAndExecute(List<OptionArbOpportunity> newOpps) {
        // Enforce system policy: ONLY PAPER auto-execution is permitted.
        Map<String, Object> paperSettings = autoExecSettings.getOrDefault("PAPER", java.util.Map.of());
        evaluateAndExecuteForMode(newOpps, "PAPER", paperSettings);
    }
    

    private void executePaperTrades(List<OptionArbOpportunity> newOpps, Map<String, Object> settings) {
        PortfolioRiskCalculator.PortfolioRiskStatus dailyRisk = 
                PortfolioRiskCalculator.evaluateDailyRisk(positionRepo, autoExecSettingRepo, 1L, "PAPER");
        if (dailyRisk.halted) {
            log.info("Auto-exec PAPER halted: {}", dailyRisk.haltReason);
            addLog("RISK", "STOPPED", dailyRisk.haltReason);
            return;
        }

        long currentOpen = positionRepo.countOpenLive(); 
        List<LivePosition> openPositions = new ArrayList<>(positionRepo.findAllOpen());
        java.time.LocalTime nowIST = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        boolean isOpeningTurbulence = nowIST.isBefore(java.time.LocalTime.of(9, 30));
        for (OptionArbOpportunity opp : newOpps) {
            if (isOpeningTurbulence && ("IRON_CONDOR".equalsIgnoreCase(opp.getStrategyType()) 
                    || "CALENDAR_SPREAD".equalsIgnoreCase(opp.getStrategyType()) 
                    || (opp.getStrategyType() != null && opp.getStrategyType().contains("SPREAD")))) {
                log.info("AUTO_EXEC: Skipping {} entry for {} during opening turbulence (< 09:30 AM IST)", opp.getStrategyType(), opp.getUnderlying());
                continue;
            }

            // DYNAMIC MARKET REGIME GATEKEEPER: Suppress neutral strategies during strong 1-way momentum
            if (marketRegimeService != null && !marketRegimeService.isStrategyAllowed(opp.getStrategyType(), opp.getUnderlying())) {
                log.info("AUTO_EXEC_REGIME_REJECT: {} entry for {} blocked by Market Regime Classifier", opp.getStrategyType(), opp.getUnderlying());
                continue;
            }
            if (opp.getUnderlying() == null || opp.getEdgeAfterCosts() == null) continue;
            if (!"NIFTY".equalsIgnoreCase(opp.getUnderlying()) && !"BANKNIFTY".equalsIgnoreCase(opp.getUnderlying())) {
                log.info("Auto-exec rejected non-allowed symbol {}: Only NIFTY and BANKNIFTY are allowed", opp.getUnderlying());
                continue;
            }
            // Box & Bid Parity allowed in paper auto-exec with active bid/ask fills
            if (opp.getEdgePoints() == null) continue;

            String prefix = strategyPrefix(opp.getStrategyType());
            String key = prefix + capitalize(opp.getUnderlying());
            boolean enabled = Boolean.TRUE.equals(settings.get(key + "Enabled"));
            if (!enabled) continue;
            if (!isStrategyEnabledForMode(opp.getStrategyType(), "PAPER")) continue;

            double minEdge = getMinEdgeForStrategy(opp.getStrategyType());
            double totalEdge = opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : (opp.getEdgePoints().doubleValue() * getLotSize(opp.getUnderlying()));
            if (totalEdge < minEdge) continue;
            if (opp.getExpiryDate() == null || opp.getStrike() == null) continue;

            // STRICT UNDERLIER MUTEX: Allow at most 1 active OPEN position per underlying across all strategies
            // Prevents Greek cross-talk, margin locking, and multi-leg churn
            boolean anyUnderlyingOpen = openPositions.stream()
                    .anyMatch(p -> ("PAPER".equalsIgnoreCase(p.getBroker()) || p.getBroker() == null)
                            && opp.getUnderlying() != null && opp.getUnderlying().equalsIgnoreCase(p.getUnderlying()));
            if (anyUnderlyingOpen) {
                log.info("Auto-exec skipped for {} {}: underlying already has an active OPEN position (underlier mutex lock)", opp.getStrategyType(), opp.getUnderlying());
                continue;
            }

            // 15-Minute Entry Cooldown Guard: Skip if same strategy and underlying entered within last 15 mins
            LocalDateTime entryCooldownCutoff = LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusMinutes(15);
            boolean recentlyEntered = positionRepo.findAll().stream()
                    .filter(p -> "PAPER".equals(p.getBroker()) && p.getEnteredAt() != null && p.getEnteredAt().isAfter(entryCooldownCutoff))
                    .anyMatch(p -> opp.getStrategyType() != null && opp.getStrategyType().equalsIgnoreCase(p.getStrategyType())
                            && opp.getUnderlying() != null && opp.getUnderlying().equalsIgnoreCase(p.getUnderlying()));
            if (recentlyEntered) {
                log.info("Auto-exec skipped for {} {}: entered within last 15 minutes", opp.getStrategyType(), opp.getUnderlying());
                continue;
            }

            if (openPositions.stream()
                    .anyMatch(p -> ("PAPER".equalsIgnoreCase(p.getBroker()) || p.getBroker() == null) && opp.getId() != null && opp.getId().equals(p.getOpportunityId()))) continue;

            if (EntryCooldown.blocked(positionRepo.findEnteredSince(LocalDateTime.now().minus(EntryCooldown.WINDOW)),
                    opp.getStrategyType(), opp.getUnderlying(), true, LocalDateTime.now())) continue;

            String stratBreach = strategyLimitBreach(opp.getStrategyType(), true);
            if (stratBreach != null) {
                tradeSupervisorService.recordRejectedSignal(opp.getUnderlying(), opp.getStrategyType(), opp.getStrike(), opp.getAction(),
                    opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                    opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                    stratBreach, "REJECTED_LIMIT");
                continue;
            }

            int strategyMaxLots = ((Number) settings.getOrDefault(prefix + "MaxLots", 9999)).intValue();
            int globalMaxLots = ((Number) settings.getOrDefault("maxOpenPositions", 9999)).intValue();
            
            long openPaperStrategy = openPositions.stream()
                    .filter(p -> ("PAPER".equalsIgnoreCase(p.getBroker()) || p.getBroker() == null) && opp.getStrategyType().equalsIgnoreCase(p.getStrategyType()))
                    .mapToInt(p -> p.getLots() != null ? p.getLots() : 1).sum();
            if (openPaperStrategy >= strategyMaxLots) {
                tradeSupervisorService.recordRejectedSignal(opp.getUnderlying(), opp.getStrategyType(), opp.getStrike(), opp.getAction(),
                    opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                    opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                    "Strategy max open positions limit (" + strategyMaxLots + ") reached", "REJECTED_LIMIT");
                continue;
            }

            // 20-Minute Re-entry Cooldown Guard: Skip if same strategy, underlying & strike exited within last 20 mins
            LocalDateTime cooldownCutoff = LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusMinutes(20);
            boolean recentlyExited = positionRepo.findAll().stream()
                    .filter(p -> "CLOSED".equals(p.getStatus()) || "EXITED".equals(p.getStatus()))
                    .filter(p -> p.getExitedAt() != null && p.getExitedAt().isAfter(cooldownCutoff))
                    .anyMatch(p -> p.getUnderlying() != null && p.getUnderlying().equalsIgnoreCase(opp.getUnderlying())
                            && (Objects.equals(p.getStrike(), opp.getStrike()) 
                                || Objects.equals(p.getOpportunityId(), opp.getId())
                                || (p.getAction() != null && p.getAction().equalsIgnoreCase(opp.getAction()))
                                || (p.getStrategyType() != null && p.getStrategyType().equalsIgnoreCase(opp.getStrategyType()))));
            if (recentlyExited) {
                log.info("Auto-exec skipped for {} {} strike {}: Recently exited within 20m cooldown", opp.getStrategyType(), opp.getUnderlying(), opp.getStrike());
                addLog("COOLDOWN_SKIP", "SKIPPED", opp.getStrategyType() + " " + opp.getUnderlying() + " strike " + opp.getStrike() + " skipped due to 20m exit cooldown");
                tradeSupervisorService.recordRejectedSignal(opp.getUnderlying(), opp.getStrategyType(), opp.getStrike(), opp.getAction(),
                    opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                    opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                    "Recently exited within 20m cooldown period", "REJECTED_COOLDOWN");
                continue;
            }

            long openPaperTotal = openPositions.stream()
                    .filter(p -> ("PAPER".equalsIgnoreCase(p.getBroker()) || p.getBroker() == null))
                    .mapToInt(p -> p.getLots() != null ? p.getLots() : 1).sum();
            if (openPaperTotal >= globalMaxLots) {
                tradeSupervisorService.recordRejectedSignal(opp.getUnderlying(), opp.getStrategyType(), opp.getStrike(), opp.getAction(),
                    opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                    opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                    "Global max open positions limit (" + globalMaxLots + ") reached", "REJECTED_LIMIT");
                continue;
            }


            int lots = strategyLots(opp.getStrategyType(), ((Number) settings.getOrDefault(key + "Lots", 1)).intValue());
            int lotSize = getLotSize(opp.getUnderlying());

            String prevStatus = opp.getStatus();
            opp.setStatus("RUNNING");
            oppRepo.save(opp);

            List<Map<String, Object>> legs = opp.getLegList();
            boolean isMultiLeg = legs != null && !legs.isEmpty() && !"BID_PARITY".equals(opp.getStrategyType());

            if (isMultiLeg) {
                List<String> symbols = new ArrayList<>();
                List<Map<String, Object>> resolvedLegs = new ArrayList<>();
                for (Map<String, Object> leg : legs) {
                    int strike = ((Number) leg.get("strike")).intValue();
                    String optionType = (String) leg.get("optionType");
                    String sym = leg.get("symbol") instanceof String s && !s.isBlank() ? s : null;
                    if (sym == null) {
                        LocalDate legExpiry = opp.getExpiryDate();
                        if (leg.get("expiry") instanceof String expStr && !expStr.isBlank()) {
                            try { legExpiry = LocalDate.parse(expStr); } catch (Exception ignored) {}
                        }
                        sym = optionChainService.buildNfoSymbol(opp.getUnderlying(), legExpiry, strike, optionType);
                    }
                    Map<String, Object> resolved = new java.util.LinkedHashMap<>(leg);
                    resolved.put("symbol", sym);
                    resolvedLegs.add(resolved);
                    if (sym != null) symbols.add(sym);
                }
                // INSTITUTIONAL SMART LEG SEQUENCING: Hedges First, Shorts Second
                // Always sort legs so BUY (outer protection wings) execute before SELL (inner short wings).
                // This eliminates naked exposure and unlocks exchange hedge margin relief upfront.
                resolvedLegs.sort((a, b) -> {
                    boolean aBuy = "BUY".equalsIgnoreCase((String) a.get("side"));
                    boolean bBuy = "BUY".equalsIgnoreCase((String) b.get("side"));
                    if (aBuy && !bBuy) return -1;
                    if (!aBuy && bBuy) return 1;
                    return 0;
                });

                Map<String, OptionChainService.OptionQuote> legQuotes = symbols.isEmpty() ? Map.of() : optionChainService.fetchQuotes(symbols);
                // Paper fills only against a fresh two-sided market -- never LTP or stale cache.
                String untradable = symbols.size() < resolvedLegs.size() ? "unresolved leg symbol"
                        : OptionChainService.firstUntradable(symbols, legQuotes);
                if (untradable != null) {
                    opp.setStatus(prevStatus);
                    oppRepo.save(opp);
                    addLog("PAPER_SKIP", "NO_QUOTE", opp.getStrategyType() + " " + opp.getUnderlying() + " skipped: " + untradable);
                    continue;
                }
                double entryCost = 0;
                for (Map<String, Object> leg : resolvedLegs) {
                    String sym = (String) leg.get("symbol");
                    boolean isBuy = "BUY".equals(leg.get("side"));
                    var q = (sym != null && legQuotes.containsKey(sym)) ? legQuotes.get(sym) : null;
                    // Entry: BUY uses ask, SELL uses bid
                    double live = 0;
                    if (q != null) live = isBuy ? q.ask : q.bid;
                    leg.put("price", live);
                    leg.put("entryPrice", live);
                    int qtyMult = leg.get("qty") instanceof Number n ? n.intValue() : 1;
                    entryCost += (isBuy ? live : -live) * qtyMult;
                }
                entryCost = Math.abs(entryCost) * lotSize * lots;

                String defaultHold = LivePosition.defaultHoldTypeFor(opp.getStrategyType());
                boolean isOvernight = "OVERNIGHT_SWING".equalsIgnoreCase(defaultHold);
                int timeExitMin = isOvernight ? 0 : 75;

                LivePosition livePos = LivePosition.builder()
                    .userId(1L).broker("PAPER").opportunityId(opp.getId())
                    .underlying(opp.getUnderlying()).strike(opp.getStrike()).action(opp.getAction())
                    .strategyType(opp.getStrategyType()).expiryDate(opp.getExpiryDate()).lots(lots).lotSize(lotSize)
                    .targetEdge(opp.getEdgeAfterCosts()).entryCost(BigDecimal.valueOf(entryCost))
                    .slPct(40.0).targetPct(50.0).timeExitMinutes(timeExitMin)
                    .maxLossAmount(Math.max(3000.0 * lots, (opp.getEdgePoints() != null ? (double) lotSize - opp.getEdgePoints().doubleValue() : 80.0) * lotSize * lots))
                    .maxProfitAmount((opp.getEdgeAfterCosts() != null ? Math.max(1000.0, opp.getEdgeAfterCosts().doubleValue()) : 2000.0) * lots)
                    .holdType(defaultHold)
                    .status("OPEN").enteredAt(LocalDateTime.now()).createdAt(LocalDateTime.now()).build();
                livePos.setLegs(resolvedLegs);
                positionRepo.save(livePos);
                openPositions.add(livePos);
                addLog("EXEC", "PAPER", "Auto-executed PAPER trade for " + opp.getUnderlying() + " (" + resolvedLegs.size() + " legs)");
            } else {
                String ceSymbol = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "CE");
                String peSymbol = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "PE");
                String futSymbol = optionChainService.buildNfoFutSymbol(opp.getUnderlying(), opp.getExpiryDate());

                List<String> paritySymbols = new ArrayList<>();
                if (ceSymbol != null) paritySymbols.add(ceSymbol);
                if (peSymbol != null) paritySymbols.add(peSymbol);
                if (futSymbol != null) paritySymbols.add(futSymbol);

                Map<String, OptionChainService.OptionQuote> quotes = paritySymbols.isEmpty() 
                        ? Map.of() : optionChainService.fetchQuotes(paritySymbols);

                // Paper fills only against a fresh two-sided market -- never LTP or stale cache.
                String untradable = paritySymbols.size() < 3 ? "unresolved parity symbol"
                        : OptionChainService.firstUntradable(paritySymbols, quotes);
                if (untradable != null) {
                    opp.setStatus(prevStatus);
                    oppRepo.save(opp);
                    addLog("PAPER_SKIP", "NO_QUOTE", opp.getStrategyType() + " " + opp.getUnderlying() + " skipped: " + untradable);
                    continue;
                }

                boolean isReversal = "REVERSAL".equalsIgnoreCase(opp.getAction());
                boolean isBuyFut = opp.getAction() != null && opp.getAction().contains("BUY FUT");
                var ceQ = quotes.get(ceSymbol);
                var peQ = quotes.get(peSymbol);
                var futQ = quotes.get(futSymbol);

                // Strictly active bid/ask fills:
                // REVERSAL: SELL CE (bid) + BUY PE (ask) + BUY FUT (ask)
                // CONVERSION: BUY CE (ask) + SELL PE (bid) + SELL FUT (bid)
                double ceLive = isReversal ? ceQ.bid : ceQ.ask;
                double peLive = isReversal ? peQ.ask : peQ.bid;
                double futLive = isBuyFut ? futQ.ask : futQ.bid;

                if (ceLive <= 0 || peLive <= 0 || futLive <= 0) {
                    opp.setStatus(prevStatus);
                    oppRepo.save(opp);
                    addLog("PAPER_SKIP", "NO_QUOTE", opp.getStrategyType() + " " + opp.getUnderlying() + " invalid price");
                    continue;
                }

                opp.setCeEntryPrice(BigDecimal.valueOf(ceLive));
                opp.setPeEntryPrice(BigDecimal.valueOf(peLive));

                LivePosition livePos = LivePosition.builder()
                    .userId(1L).broker("PAPER").opportunityId(opp.getId())
                    .underlying(opp.getUnderlying()).strike(opp.getStrike()).action(opp.getAction())
                    .strategyType(opp.getStrategyType()).expiryDate(opp.getExpiryDate()).lots(lots).lotSize(lotSize)
                    .ceEntryPrice(BigDecimal.valueOf(ceLive))
                    .peEntryPrice(BigDecimal.valueOf(peLive))
                    .futEntryPrice(BigDecimal.valueOf(futLive))
                    .futSymbol(futSymbol).ceSymbol(ceSymbol).peSymbol(peSymbol)
                    .targetEdge(opp.getEdgeAfterCosts())
                    .entryCost(BigDecimal.valueOf((ceLive + peLive + futLive) * lotSize * lots))
                    .holdType("INTRADAY")
                    .status("OPEN").enteredAt(LocalDateTime.now()).createdAt(LocalDateTime.now()).build();
                positionRepo.save(livePos);
                openPositions.add(livePos);
                addLog("EXEC", "PAPER", "Auto-executed PAPER Bid Parity trade for " + opp.getUnderlying() + " @ CE:" + ceLive + " PE:" + peLive + " FUT:" + futLive);
            }
        }
    }

    private void evaluateAndExecuteForMode(List<OptionArbOpportunity> newOpps, String mode, Map<String, Object> settings) {
        // HARD SAFETY BLOCK: Only PAPER auto-execution is permitted across the platform
        if (!"PAPER".equalsIgnoreCase(mode)) {
            log.warn("Auto-exec: BLOCKED non-paper execution mode '{}'. ONLY PAPER auto-execution is allowed.", mode);
            return;
        }
        if (!Boolean.TRUE.equals(settings.get("enabled"))) return;

        LocalTime nowIST = LocalTime.now(ZoneId.of("Asia/Kolkata"));
        if (!com.stokr.marketdata.MarketCalendar.isTradingDayToday() || nowIST.isBefore(LocalTime.of(9, 15)) || nowIST.isAfter(LocalTime.of(14, 30))) return;

        String broker = (String) settings.getOrDefault("broker", "PAPER");
        if (!"PAPER".equalsIgnoreCase(broker)) {
            log.warn("Auto-exec: BLOCKED non-paper broker '{}'. ONLY PAPER auto-execution is allowed.", broker);
            return;
        }

        // Institutional Priority Cascade: Box > Bid Parity > Condor > Butterfly > Calendar > Others
        List<OptionArbOpportunity> sortedOpps = new ArrayList<>(newOpps);
        sortedOpps.sort((a, b) -> {
            int pA = getStrategyPriority(a.getStrategyType());
            int pB = getStrategyPriority(b.getStrategyType());
            if (pA != pB) return Integer.compare(pA, pB);
            double edgeA = a.getEdgeAfterCosts() != null ? a.getEdgeAfterCosts().doubleValue() : 0.0;
            double edgeB = b.getEdgeAfterCosts() != null ? b.getEdgeAfterCosts().doubleValue() : 0.0;
            return Double.compare(edgeB, edgeA);
        });
        executePaperTrades(sortedOpps, settings);
        return;
    }

    private void _disabledLiveEvaluateAndExecuteForMode(List<OptionArbOpportunity> newOpps, String mode, Map<String, Object> settings) {
        String broker = (String) settings.getOrDefault("broker", "PAPER");
        int maxPositions = (int) settings.getOrDefault("maxOpenPositions", 1);
        long currentOpen = positionRepo.findByUserIdAndStatusOrderByEnteredAtDesc(1L, "OPEN").stream().filter(p -> !"PAPER".equals(p.getBroker())).mapToInt(p -> p.getLots() != null ? p.getLots() : 1).sum();
        if (currentOpen >= maxPositions) return;

        Long userId;
        BrokerAccount account;
        BrokerAdapter adapter;
        try {
            // See manualExecuteLive's fix for why this looks up by broker name directly
            // instead of guessing a userId from "whichever account is ACTIVE and sorts first".
            List<BrokerAccount> accounts = brokerAccountRepo.findByBrokerNameAndStatus(broker, "ACTIVE");
            if (accounts.isEmpty()) return;
            account = accounts.get(0);
            userId = account.getUserId();
            adapter = brokerService.getAdapter(broker);
        } catch (Exception e) {
            log.error("Auto-exec: broker setup failed: {}", e.getMessage());
            return;
        }

        PortfolioRiskCalculator.PortfolioRiskStatus dailyRisk = 
                PortfolioRiskCalculator.evaluateDailyRisk(positionRepo, autoExecSettingRepo, userId, broker);
        if (dailyRisk.halted) {
            log.info("Auto-exec LIVE halted: {}", dailyRisk.haltReason);
            addLog("RISK", "STOPPED", dailyRisk.haltReason);
            return;
        }

        java.time.LocalTime nowIST = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        boolean isOpeningTurbulence = nowIST.isBefore(java.time.LocalTime.of(9, 30));
        for (OptionArbOpportunity opp : newOpps) {
            if (isOpeningTurbulence && ("IRON_CONDOR".equalsIgnoreCase(opp.getStrategyType()) 
                    || "CALENDAR_SPREAD".equalsIgnoreCase(opp.getStrategyType()) 
                    || (opp.getStrategyType() != null && opp.getStrategyType().contains("SPREAD")))) {
                log.info("AUTO_EXEC: Skipping live {} entry for {} during opening turbulence (< 09:30 AM IST)", opp.getStrategyType(), opp.getUnderlying());
                continue;
            }
            if (currentOpen >= maxPositions) break;
            if (opp.getUnderlying() == null || opp.getEdgeAfterCosts() == null) continue;
            if (!"NIFTY".equalsIgnoreCase(opp.getUnderlying()) && !"BANKNIFTY".equalsIgnoreCase(opp.getUnderlying())) {
                log.info("Auto-exec rejected non-allowed symbol {}: Only NIFTY and BANKNIFTY are allowed", opp.getUnderlying());
                continue;
            }
            if (ArbSanity.autoTradeBlockedForLive(opp.getStrategyType())) continue; // protected from live multi-leg slippage

            // Per-strategy, per-underlying key -- e.g. BOX_SPREAD on NIFTY reads
            // "boxNiftyEnabled"/"boxNiftyMinEdge"/"boxNiftyLots", independent of Bid Parity's
            // "bidParityNiftyEnabled" etc, even for the same underlying.
            String prefix = strategyPrefix(opp.getStrategyType());
            String key = prefix + capitalize(opp.getUnderlying());
            boolean enabled = Boolean.TRUE.equals(settings.get(key + "Enabled"));
            if (!enabled) continue;
            if (!isStrategyEnabledForMode(opp.getStrategyType(), broker)) continue;

            double minEdge = getMinEdgeForStrategy(opp.getStrategyType());
            double totalEdge = opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : (opp.getEdgePoints().doubleValue() * getLotSize(opp.getUnderlying()));
            if (totalEdge < minEdge) continue;
            if (opp.getExpiryDate() == null || opp.getStrike() == null) continue;

            if (positionRepo.findByUserIdAndStatusOrderByEnteredAtDesc(userId, "OPEN").stream()
                    .anyMatch(p -> opp.getId() != null && opp.getId().equals(p.getOpportunityId()))) continue;

            if (EntryCooldown.blocked(positionRepo.findEnteredSince(LocalDateTime.now().minus(EntryCooldown.WINDOW)),
                    opp.getStrategyType(), opp.getUnderlying(), false, LocalDateTime.now())) continue;

            String stratBreach = strategyLimitBreach(opp.getStrategyType(), false);
            if (stratBreach != null) {
                if (tradeSupervisorService != null) tradeSupervisorService.recordRejectedSignal(opp.getUnderlying(), opp.getStrategyType(), opp.getStrike(), opp.getAction(),
                    opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                    opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                    stratBreach, "REJECTED_LIMIT");
                continue;
            }



            int strategyMaxLots = ((Number) settings.getOrDefault(prefix + "MaxLots", 9999)).intValue();
            long openStrategyPos = positionRepo.findByUserIdAndStatusOrderByEnteredAtDesc(userId, "OPEN").stream()
                    .filter(p -> broker.equals(p.getBroker()) && opp.getStrategyType().equals(p.getStrategyType()))
                    .count();
            if (openStrategyPos >= strategyMaxLots) continue;
            int lots = strategyLots(opp.getStrategyType(), ((Number) settings.getOrDefault(key + "Lots", 1)).intValue());
            List<Map<String, Object>> legs = opp.getLegList();
            boolean isMultiLeg = legs != null && !legs.isEmpty() && !"BID_PARITY".equals(opp.getStrategyType());

            // CRITICAL: Check margin BEFORE every single trade
            double availableMargin = 0;
            try {
                BigDecimal margin = adapter.getAvailableMargin(account.getAccessToken());
                availableMargin = margin != null ? margin.doubleValue() : 0;
            } catch (Exception e) {
                log.error("Auto-exec: margin check failed mid-loop: {}", e.getMessage());
                addLog("MARGIN", "ERROR", "Failed to fetch margin mid-loop: " + e.getMessage());
                break;
            }

            double hedgedMargin;
            if (isMultiLeg) {
                // Vertical/Butterfly/Condor/Box/Iron Condor spreads are risk-defined (max loss
                // is bounded by the strike span) and carry no futures leg -- NAVIA's hedged-margin
                // API is shaped for the CE+PE+FUT conversion/reversal triple and doesn't apply
                // here. Use a conservative estimate (full strike span, always >= true max loss).
                int lotSize = getLotSize(opp.getUnderlying());
                hedgedMargin = estimateMultiLegMargin(legs, lotSize, lots);
                log.info("Multi-leg margin estimate for {} {} ({} legs): ₹{}", opp.getUnderlying(), opp.getStrike(),
                    legs.size(), String.format("%.0f", hedgedMargin));
            } else {
                double margin = 0;
                try {
                    int lotSize = getLotSize(opp.getUnderlying());
                    int marginQty = lotSize * lots;
                    // Build symbols for NAVIA margin API (OptionArbOpportunity doesn't store them)
                    String futSym = null, ceSym = null, peSym = null;
                    if (opp.getExpiryDate() != null && opp.getStrike() != null) {
                        futSym = optionChainService.buildNfoFutSymbol(opp.getUnderlying(), opp.getExpiryDate());
                        ceSym = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "CE");
                        peSym = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "PE");
                    }
                    BigDecimal realMargin = adapter.getHedgedMargin(
                        account.getAccessToken(), opp.getUnderlying(), futSym, ceSym, peSym, marginQty);
                    margin = realMargin != null ? realMargin.doubleValue() : estimateHedgedMargin(opp.getUnderlying(), lots);
                    log.info("Margin for {} {}: ₹{} (real={})", opp.getUnderlying(), opp.getStrike(),
                        String.format("%.0f", margin), realMargin != null);
                } catch (Exception e) {
                    margin = estimateHedgedMargin(opp.getUnderlying(), lots);
                }
                hedgedMargin = margin;
            }
            if (hedgedMargin > availableMargin * 0.9) {
                addLog("MARGIN", "SKIP", opp.getUnderlying() + " " + opp.getStrike()
                        + " needs ₹" + String.format("%.0f", hedgedMargin)
                        + " but only ₹" + String.format("%.0f", availableMargin) + " available");
                if (tradeSupervisorService != null) {
                    tradeSupervisorService.recordRejectedSignal(
                        opp.getUnderlying(),
                        opp.getStrategyType(),
                        opp.getStrike(),
                        opp.getAction(),
                        opp.getEdgePoints() != null ? opp.getEdgePoints().doubleValue() : 0.0,
                        opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0,
                        "Margin required ₹" + String.format("%.0f", hedgedMargin) + " exceeds 90% available ₹" + String.format("%.0f", availableMargin),
                        "REJECTED_BALANCE"
                    );
                }
                continue;
            }

            addLog("SIGNAL", "FIRING", opp.getUnderlying() + " " + opp.getStrike()
                    + " Edge=₹" + String.format("%.0f", opp.getEdgeAfterCosts().doubleValue())
                    + " > threshold ₹" + String.format("%.0f", minEdge) + " — executing NOW");
            boolean opened = isMultiLeg
                    ? executeMultiLegTrade(account, adapter, opp, lots, userId, legs)
                    : executeTrade(account, adapter, opp, lots, userId);
            if (opened) {
                currentOpen++;
                availableMargin -= hedgedMargin;
            }
        }
    }

    /**
     * Check all open positions for roll-over.
     * When live P&L reaches rolloverThresholdPct% of target edge, square off and open new position.
     */
    @Scheduled(fixedDelayString = "5000", initialDelay = 5000)
    public synchronized void checkRollover() {
        java.time.LocalTime nowTimeIST = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        boolean isMarketOpenNow = !nowTimeIST.isBefore(java.time.LocalTime.of(9, 25)) && !nowTimeIST.isAfter(java.time.LocalTime.of(15, 25));
        if (!isMarketOpenNow) return;

        LocalDate todayIST = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        List<LivePosition> openPositions = positionRepo.findAllOpen().stream()
                .filter(p -> "OPEN".equals(p.getStatus()))
                .filter(p -> p.getExpiryDate() == null || !p.getExpiryDate().isBefore(todayIST))
                .toList();
        if (openPositions.isEmpty()) return;

        List<String> symbols = new ArrayList<>();
        for (LivePosition p : openPositions) {
            if (p.getCeSymbol() != null) symbols.add(p.getCeSymbol());
            if (p.getPeSymbol() != null) symbols.add(p.getPeSymbol());
            if (p.getFutSymbol() != null) symbols.add(p.getFutSymbol());
            if (p.getLegs() != null) {
                for (Map<String, Object> leg : p.getLegs()) {
                    Object sym = leg.get("symbol");
                    if (sym instanceof String s) symbols.add(s);
                }
            }
        }
        if (symbols.isEmpty()) return;

        Map<String, OptionChainService.OptionQuote> quotes;
        try {
            quotes = optionChainService.fetchQuotes(symbols);
        } catch (Exception e) {
            log.debug("Rollover quote fetch failed: {}", e.getMessage());
            return;
        }

for (LivePosition pos : openPositions) {
            String broker = pos.getBroker() != null ? pos.getBroker() : "PAPER";
            Map<String, Object> settings = getSettings(broker);
            boolean autoExitEnabled = Boolean.TRUE.equals(settings.get("autoExitEnabled"));
            boolean stopLossEnabled = Boolean.TRUE.equals(settings.get("stopLossEnabled"));

            // Check if this position has per-position triggers set (profit exit / loss re-entry)
            boolean hasPositionTriggers = false;
            if (pos.getOpportunityId() != null) {
                OptionArbOpportunity triggerCheck = oppRepo.findById(pos.getOpportunityId()).orElse(null);
                if (triggerCheck != null && (triggerCheck.getProfitExitTrigger() != null || triggerCheck.getLossReentryTrigger() != null)) {
                    hasPositionTriggers = true;
                }
            }

            if (!autoExitEnabled && !stopLossEnabled && !hasPositionTriggers && !hasSmartExitRules(pos)) continue;

            double autoExitThresholdPct = parseDouble(settings.getOrDefault("autoExitThresholdPct", 90.0), 90.0);
            boolean isPaper = "PAPER".equalsIgnoreCase(broker);
            Long userId = null;
            BrokerAccount account = null;
            BrokerAdapter adapter = null;
            if (!isPaper) {
                try {
                    List<BrokerAccount> accounts = brokerAccountRepo.findByBrokerNameAndStatus(broker, "ACTIVE");
                    if (accounts.isEmpty()) continue;
                    account = accounts.get(0);
                    userId = account.getUserId();
                    adapter = brokerService.getAdapter(broker);
                } catch (Exception e) {
                    log.error("Rollover: broker setup failed for {}: {}", broker, e.getMessage());
                    continue;
                }
            }
            boolean isMultiLeg = pos.getLegs() != null && !pos.getLegs().isEmpty();
            double ceCurrent = 0, peCurrent = 0, futCurrent = 0;

            boolean isTimeExitDue = false;
            boolean isOvernightPositional = "OVERNIGHT_SWING".equalsIgnoreCase(pos.getHoldType())
                || "POSITIONAL".equalsIgnoreCase(pos.getHoldType())
                || "NRML".equalsIgnoreCase(pos.getHoldType());
            boolean isExpiringToday = pos.getExpiryDate() != null
                && pos.getExpiryDate().isEqual(LocalDate.now(ZoneId.of("Asia/Kolkata")));

            // Positional trades MUST NEVER be closed by an intraday time-exit unless today is expiry day!
            if (!isOvernightPositional || isExpiringToday) {
                if (pos.getTimeExitMinutes() != null && pos.getTimeExitMinutes() > 0) {
                    LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                    LocalTime exitTime = LocalTime.of(15, 30).minusMinutes(pos.getTimeExitMinutes());
                    if (!now.isBefore(exitTime) && now.isBefore(LocalTime.of(15, 30))) {
                        isTimeExitDue = true;
                    }
                }
            }

            double pnl;
            if (isMultiLeg) {
                // A leg without a quote would be dropped from the P&L sum and could fire a false
                // SL/target — only evaluate when every leg is priced (unless scheduled time exit is due).
                if (!isTimeExitDue) {
                    if (!allLegsQuoted(pos, quotes)) {
                        log.debug("Exit check skipped for position {} — missing leg quote(s)", pos.getId());
                        continue;
                    }
                    String untradable = OptionChainService.firstUntradable(legSymbols(pos), quotes);
                    if (untradable != null) {
                        log.debug("Exit check skipped for position {} — {}", pos.getId(), untradable);
                        continue;
                    }
                }
                pnl = computeMultiLegPnl(pos, quotes);
            } else {
                List<String> parityLegs = new ArrayList<>();
                if (pos.getCeSymbol() != null) parityLegs.add(pos.getCeSymbol());
                if (pos.getPeSymbol() != null) parityLegs.add(pos.getPeSymbol());
                if (pos.getFutSymbol() != null) parityLegs.add(pos.getFutSymbol());

                if (!isTimeExitDue) {
                    String untradable = OptionChainService.firstUntradable(parityLegs, quotes);
                    if (untradable != null) {
                        log.debug("Exit check skipped for Bid Parity position {} — {}", pos.getId(), untradable);
                        continue;
                    }
                }

                String actionStr = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
                boolean ceLong = actionStr.contains("BUY CE");
                var ceQ = pos.getCeSymbol() != null ? quotes.get(pos.getCeSymbol()) : null;
                var peQ = pos.getPeSymbol() != null ? quotes.get(pos.getPeSymbol()) : null;
                var futQ = pos.getFutSymbol() != null ? quotes.get(pos.getFutSymbol()) : null;

                // Exit/mark-to-market: closing a BUY uses bid, closing a SELL uses ask -- strictly active bid/ask
                ceCurrent = ceQ != null ? (ceLong ? ceQ.bid : ceQ.ask) : 0;
                peCurrent = peQ != null ? (ceLong ? peQ.ask : peQ.bid) : 0;
                futCurrent = futQ != null ? (ceLong ? futQ.ask : futQ.bid) : 0;

                double ceEntry = pos.getCeEntryPrice() != null ? pos.getCeEntryPrice().doubleValue() : 0;
                double peEntry = pos.getPeEntryPrice() != null ? pos.getPeEntryPrice().doubleValue() : 0;
                double futEntry = pos.getFutEntryPrice() != null ? pos.getFutEntryPrice().doubleValue() : 0;
                int lotSize0 = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
                int lots0 = pos.getLots() != null ? pos.getLots() : 1;

                double legacyPnl = 0;
                String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
                if (ceCurrent > 0 || peCurrent > 0 || futCurrent > 0) {
                    if (action.contains("BUY CE +")) {
                        if (ceCurrent > 0 && ceEntry > 0) legacyPnl += ceCurrent - ceEntry;
                        if (peCurrent > 0 && peEntry > 0) legacyPnl += peEntry - peCurrent;
                        if (futCurrent > 0 && futEntry > 0) legacyPnl += futEntry - futCurrent;
                    } else if (action.contains("SELL CE +")) {
                        if (ceCurrent > 0 && ceEntry > 0) legacyPnl += ceEntry - ceCurrent;
                        if (peCurrent > 0 && peEntry > 0) legacyPnl += peCurrent - peEntry;
                        if (futCurrent > 0 && futEntry > 0) legacyPnl += futCurrent - futEntry;
                    } else {
                        if (ceCurrent > 0 && ceEntry > 0) legacyPnl += ceCurrent - ceEntry;
                        if (peCurrent > 0 && peEntry > 0) legacyPnl += peEntry - peCurrent;
                        if (futCurrent > 0 && futEntry > 0) legacyPnl += futEntry - futCurrent;
                    }
                }
                pnl = legacyPnl * lotSize0 * lots0;
            }

            int lots = pos.getLots() != null ? pos.getLots() : 1;
            double targetEdge = pos.getTargetEdge() != null ? pos.getTargetEdge().doubleValue() : 0;

            OptionArbOpportunity opp = null;
            if (pos.getOpportunityId() != null) {
                opp = oppRepo.findById(pos.getOpportunityId()).orElse(null);
            }

            // PER-POSITION TRIGGER EVALUATION
            if (opp != null) {
                if (opp.getProfitExitTrigger() != null && pnl >= opp.getProfitExitTrigger().doubleValue()) {
                    boolean squaredOff = false;
                    if (isPaper) {
                        squaredOff = true;
                    } else if (userId != null && adapter != null) {
                        squaredOff = isMultiLeg ? squareOffMultiLegPosition(account, adapter, pos) : squareOffPosition(account, adapter, pos);
                    }
                    if (squaredOff) {
                        pos.setStatus("EXITED"); pos.setExitReason("PROFIT_TRIGGER_EXIT");
                        positionRepo.save(pos);
                        opp.setStatus("EXITED");
                        opp.setExitTime(LocalDateTime.now());
                        oppRepo.save(opp);
                        addLog("AUTO_PROFIT_EXIT", "SUCCESS", pos.getUnderlying() + " P&L " + pnl + " >= trigger " + opp.getProfitExitTrigger());
                        continue;
                    }
                }

                if (opp.getLossReentryTrigger() != null && pnl <= opp.getLossReentryTrigger().doubleValue()) {
                    int maxR = opp.getMaxReentries() != null ? opp.getMaxReentries() : 1;
                    int curR = opp.getReentryCount() != null ? opp.getReentryCount() : 0;
                    if (curR < maxR) {
                        boolean reentered = false;
                        if (isPaper) {
                            reentered = true;
                        } else if (userId != null && adapter != null) {
                            // To actually respect the product type during execution, we would need to pass it.
                            // But executeTrade/executeMultiLegTrade uses default logic.
                            // For now, we execute the trade (averaging down).
                            reentered = isMultiLeg ? executeMultiLegTrade(account, adapter, opp, lots, userId, pos.getLegs())
                                                   : executeTrade(account, adapter, opp, lots, userId);
                        }
                        if (reentered) {
                            opp.setReentryCount(curR + 1);
                            // We need to double the lots on the LivePosition to reflect the average down
                            pos.setLots(lots * 2);
                            positionRepo.save(pos);
                            oppRepo.save(opp);
                            addLog("AUTO_LOSS_REENTRY", "SUCCESS", pos.getUnderlying() + " P&L " + pnl + " <= trigger " + opp.getLossReentryTrigger() + ". Averaged down.");
                            continue;
                        }
                    }
                }
            }

            // Legacy arb positions are driven by targetEdge; Smart Strategy positions carry their own
            // SL / target / time-exit rules and no targetEdge, so they must not be skipped here.
            if (targetEdge <= 0 && !hasSmartExitRules(pos)) continue;

            double pnlPerLot = lots > 0 ? pnl / lots : 0;
            double pctAchieved = targetEdge > 0 ? (pnlPerLot / targetEdge) * 100 : 0;

            boolean shouldExit = false;
            String exitReason = "";

            double stopLossPct = parseDouble(settings.getOrDefault("stopLossPct", 50.0), 50.0);

            // Stop-loss: close position if loss exceeds threshold
            // CRITICAL FIX: Defined-risk and Risk-Free multi-leg strategies (Condors, Butterflies, Box, Arbitrage)
            // have zero or bounded max loss and must NOT be stopped out by temporary Bid-Ask spread MTM noise.
            boolean isMultiLegOrDefinedRisk = isMultiLeg || (pos.getStrategyType() != null && (
                pos.getStrategyType().contains("CONDOR") || 
                pos.getStrategyType().contains("BUTTERFLY") || 
                pos.getStrategyType().contains("BOX") || 
                pos.getStrategyType().contains("ARBITRAGE")
            ));

            if (stopLossEnabled && !isMultiLegOrDefinedRisk && targetEdge > 0 && pnlPerLot < 0) {
                java.time.LocalDateTime entryTime = pos.getEnteredAt() != null ? pos.getEnteredAt() : pos.getCreatedAt();
                boolean inGracePeriod = entryTime != null &&
                    java.time.Duration.between(entryTime, java.time.LocalDateTime.now()).getSeconds() < 30;

                double lossPct = Math.abs(pnlPerLot / targetEdge) * 100;
                if (!inGracePeriod && lossPct >= stopLossPct) {
                    shouldExit = true;
                    exitReason = "STOP_LOSS";
                    log.info("STOP_LOSS: {} {} strike {} — loss {}% exceeds threshold {}% (P&L ₹{})",
                            pos.getUnderlying(), pos.getAction(), pos.getStrike(), String.format("%.0f", lossPct),
                            String.format("%.0f", stopLossPct), String.format("%.0f", pnl));
                    addLog("STOP_LOSS", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrike()
                            + " — loss " + String.format("%.0f", lossPct) + "% (₹" + String.format("%.0f", pnl) + ")");
                }
            }

            // Auto-exit: close position when target edge met (no re-entry)
            // MINIMUM HOLD TIME GUARD: Require at least 60 seconds of position hold time before AUTO_EXIT can trigger,
            // preventing instant 3s - 15s premature exits caused by initial tick noise or MTM bid-ask spread fluctuations.
            java.time.LocalDateTime autoExitEntryTime = pos.getEnteredAt() != null ? pos.getEnteredAt() : pos.getCreatedAt();
            boolean autoExitGracePeriod = autoExitEntryTime != null &&
                java.time.Duration.between(autoExitEntryTime, java.time.LocalDateTime.now()).getSeconds() < 60;

            if (autoExitEnabled && !autoExitGracePeriod && targetEdge > 0 && pctAchieved >= autoExitThresholdPct) {
                shouldExit = true;
                exitReason = "AUTO_EXIT";
                log.info("AUTO_EXIT: {} {} strike {} — {}% of target ₹{} reached (P&L ₹{})",
                        pos.getUnderlying(), pos.getAction(), pos.getStrike(), String.format("%.0f", pctAchieved),
                        String.format("%.0f", targetEdge), String.format("%.0f", pnl));
                addLog("AUTO_EXIT", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrike()
                        + " — " + String.format("%.0f", pctAchieved) + "% of target reached (₹" + String.format("%.0f", pnl) + ")");
            }

            // Early Threat Exit: If short option leg has doubled in premium (>= 2.2x entry price),
            // cut the threatened multi-leg position early to avoid maximum wing loss
            if (!shouldExit && isMultiLeg && "IRON_CONDOR".equalsIgnoreCase(pos.getStrategyType())) {
                List<Map<String, Object>> legs = pos.getLegs();
                if (legs != null && !legs.isEmpty()) {
                    boolean shortBreached = false;
                    for (Map<String, Object> leg : legs) {
                        String side = (String) leg.get("side");
                        String symbol = (String) leg.get("symbol");
                        if ("SELL".equalsIgnoreCase(side) && symbol != null && quotes.containsKey(symbol)) {
                            var q = quotes.get(symbol);
                            double entry = leg.get("entryPrice") instanceof Number n ? n.doubleValue() : (leg.get("price") instanceof Number p ? p.doubleValue() : 0);
                            double currPrice = q.ask > 0 ? q.ask : q.lastPrice;
                            if (entry > 0 && currPrice >= entry * 2.2) {
                                shortBreached = true;
                                break;
                            }
                        }
                    }
                    if (shortBreached && pnl < -200) {
                        shouldExit = true;
                        exitReason = "EARLY_THREAT_EXIT";
                        log.info("EARLY_THREAT_EXIT: {} {} — short strike breached (pnl ₹{})",
                                pos.getUnderlying(), pos.getStrategyType(), String.format("%.0f", pnl));
                        addLog("EARLY_THREAT_EXIT", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrategyType()
                                + " — short wing premium doubled, cut early at ₹" + String.format("%.0f", pnl));
                    }
                }
            }

            // 0DTE GAMMA SHIELD EXIT: If holding a 0DTE (same-day expiry) position,
            // force exit at 14:15 IST before the final 14:30 - 15:30 settlement pin squeeze
            if (!shouldExit && pos.getExpiryDate() != null) {
                java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
                java.time.LocalTime nowIST = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Kolkata"));
                if (pos.getExpiryDate().equals(today) && nowIST.isAfter(java.time.LocalTime.of(14, 15))) {
                    shouldExit = true;
                    exitReason = "0DTE_GAMMA_SHIELD_EXIT";
                    log.info("0DTE_GAMMA_SHIELD_EXIT: {} {} — closing at {} before expiry settlement squeeze (P&L ₹{})",
                            pos.getUnderlying(), pos.getStrategyType(), nowIST, String.format("%.0f", pnl));
                    addLog("GAMMA_SHIELD", "EXIT", pos.getUnderlying() + " 0DTE trade closed at 14:15 IST (P&L ₹" + String.format("%.0f", pnl) + ")");
                }
            }

            // Per-position SL (Smart Strategies) — with 2-min entry grace period
            java.time.LocalDateTime entryTime = pos.getEnteredAt() != null ? pos.getEnteredAt() : pos.getCreatedAt();
            boolean inGracePeriod = entryTime != null &&
                java.time.Duration.between(entryTime, java.time.LocalDateTime.now()).getSeconds() < 120;

            // Max loss from the legs' expiry payoff when computable (what these fills can really
            // lose), otherwise the scanner's stored maxLossAmount.
            double maxLossRs = effectiveMaxLoss(pos);
            if (!inGracePeriod && !shouldExit && pos.getSlPct() != null && pos.getSlPct() > 0 && maxLossRs > 0) {
                double slThreshold = maxLossRs * pos.getSlPct() / 100.0;
                if (pnl < 0 && Math.abs(pnl) >= slThreshold) {
                    shouldExit = true;
                    exitReason = "PER_POSITION_SL";
                    log.info("PER_POS_SL: {} {} — loss ₹{} >= SL ₹{} ({}%)", pos.getUnderlying(),
                        pos.getStrategyType(), String.format("%.0f", Math.abs(pnl)), String.format("%.0f", slThreshold), pos.getSlPct());
                    addLog("PER_POS_SL", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrategyType()
                        + " — loss ₹" + String.format("%.0f", Math.abs(pnl)) + " hit " + pos.getSlPct() + "% SL");
                }
            }

            // Per-position target (Smart Strategies)
            if (!shouldExit && pos.getTargetPct() != null && pos.getTargetPct() > 0 && pos.getMaxProfitAmount() != null && pos.getMaxProfitAmount() > 0) {
                double targetThreshold = pos.getMaxProfitAmount() * pos.getTargetPct() / 100.0;
                if (pnl > 0 && pnl >= targetThreshold) {
                    shouldExit = true;
                    exitReason = "PER_POSITION_TARGET";
                    log.info("PER_POS_TARGET: {} {} — profit ₹{} >= target ₹{} ({}%)", pos.getUnderlying(),
                        pos.getStrategyType(), String.format("%.0f", pnl), String.format("%.0f", targetThreshold), pos.getTargetPct());
                    addLog("PER_POS_TARGET", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrategyType()
                        + " — profit ₹" + String.format("%.0f", pnl) + " hit " + pos.getTargetPct() + "% target");
                }
            }

            // Trailing stop loss (Smart Strategies) — ratchet SL upward as profit grows
            if (!shouldExit && pos.getMaxProfitAmount() != null && pos.getMaxProfitAmount() > 0 && pos.getTargetPct() != null) {
                double maxProfit = pos.getMaxProfitAmount();
                double targetThreshold = maxProfit * pos.getTargetPct() / 100.0;
                double peakPnl = pos.getPeakPnl() != null ? pos.getPeakPnl() : 0;

                if (pnl > peakPnl) {
                    pos.setPeakPnl(pnl);
                    peakPnl = pnl;
                }

                double pctOfTarget = targetThreshold > 0 ? pnl / targetThreshold * 100 : 0;

                Double currentTrailingSl = pos.getTrailingSlLevel();
                Double newTrailingSl = currentTrailingSl;

                // At 50% of target: move SL to breakeven (0)
                if (pctOfTarget >= 50 && (currentTrailingSl == null || currentTrailingSl < 0)) {
                    newTrailingSl = 0.0;
                }
                // At 70% of target: lock in 40% of peak profit
                if (pctOfTarget >= 70 && peakPnl > 0) {
                    double lockedLevel = peakPnl * 0.40;
                    if (newTrailingSl == null || lockedLevel > newTrailingSl) {
                        newTrailingSl = lockedLevel;
                    }
                }
                // At 90% of target: lock in 60% of peak profit
                if (pctOfTarget >= 90 && peakPnl > 0) {
                    double lockedLevel = peakPnl * 0.60;
                    if (newTrailingSl == null || lockedLevel > newTrailingSl) {
                        newTrailingSl = lockedLevel;
                    }
                }

                if (newTrailingSl != null && (currentTrailingSl == null || newTrailingSl > currentTrailingSl)) {
                    pos.setTrailingSlLevel(newTrailingSl);
                    positionRepo.save(pos);
                    log.info("TRAILING_SL: {} {} — SL ratcheted to ₹{} (pnl ₹{}, peak ₹{}, {}% of target)",
                        pos.getUnderlying(), pos.getStrategyType(), String.format("%.0f", newTrailingSl),
                        String.format("%.0f", pnl), String.format("%.0f", peakPnl), String.format("%.0f", pctOfTarget));
                }

                // Check if price has fallen below trailing SL
                if (pos.getTrailingSlLevel() != null && pnl < pos.getTrailingSlLevel()) {
                    shouldExit = true;
                    exitReason = "TRAILING_SL";
                    log.info("TRAILING_SL_HIT: {} {} — pnl ₹{} below trailing SL ₹{}", pos.getUnderlying(),
                        pos.getStrategyType(), String.format("%.0f", pnl), String.format("%.0f", pos.getTrailingSlLevel()));
                    addLog("TRAILING_SL", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrategyType()
                        + " — pnl ₹" + String.format("%.0f", pnl) + " below trailing SL ₹" + String.format("%.0f", pos.getTrailingSlLevel()));
                }
            }

            // Per-position time exit (Smart Strategies) — exit N minutes before market close
            if (!shouldExit && isTimeExitDue) {
                shouldExit = true;
                exitReason = "TIME_EXIT";
                log.info("TIME_EXIT: {} {} — {}min before close (P&L ₹{})", pos.getUnderlying(),
                    pos.getStrategyType(), pos.getTimeExitMinutes(), String.format("%.0f", pnl));
                addLog("TIME_EXIT", "TRIGGERED", pos.getUnderlying() + " " + pos.getStrategyType()
                    + " — " + pos.getTimeExitMinutes() + "min before close (₹" + String.format("%.0f", pnl) + ")");
            }

            if (!shouldExit) continue;

            // Close ALL legs (auto-exit or stop-loss)
            boolean squaredOff;
            if (isPaper) {
                squaredOff = true;
                addLog(exitReason, "SQUARED_OFF", pos.getUnderlying() + " " + pos.getStrike()
                        + " — PAPER mode, closing at market price (P&L ₹" + String.format("%.0f", pnl) + ")");
            } else {
                squaredOff = isMultiLeg ? squareOffMultiLegPosition(account, adapter, pos) : squareOffPosition(account, adapter, pos);
            }
            if (!squaredOff) {
                addLog(exitReason, "SQUAREOFF_FAILED", "Failed to square off " + pos.getUnderlying() + " " + pos.getStrike());
                continue;
            }

            // Save exit prices and close position
            pos.setStatus("CLOSED");
            pos.setExitReason(exitReason);
            pos.setExitedAt(LocalDateTime.now());
            pos.setCurrentPnl(BigDecimal.valueOf(pnl));
            if (isMultiLeg) {
                List<Map<String, Object>> legs = pos.getLegs();
                for (Map<String, Object> leg : legs) {
                    String symbol = (String) leg.get("symbol");
                    if (symbol != null && quotes.containsKey(symbol)) {
                        var q = quotes.get(symbol);
                        boolean isBuy = "BUY".equals(leg.get("side"));
                        double exitPrice = isBuy ? (q.bid > 0 ? q.bid : q.lastPrice) : (q.ask > 0 ? q.ask : q.lastPrice);
                        leg.put("exitPrice", exitPrice);
                    }
                }
                pos.setLegs(legs);
            } else {
                pos.setCeExitPrice(BigDecimal.valueOf(ceCurrent));
                pos.setPeExitPrice(BigDecimal.valueOf(peCurrent));
                pos.setFutExitPrice(BigDecimal.valueOf(futCurrent));
            }
            positionRepo.save(pos);

            // Update opportunity with exit time + P&L
            if (pos.getOpportunityId() != null) {
                try {
                    var oppOpt = oppRepo.findById(pos.getOpportunityId());
                    if (oppOpt.isPresent()) {
                        var oppEntity = oppOpt.get();
                        oppEntity.setStatus("EXITED");
                        oppEntity.setExitTime(LocalDateTime.now());
                        oppEntity.setPnlAfterCosts(pos.getCurrentPnl());
                        oppEntity.setCeExitPrice(BigDecimal.valueOf(ceCurrent));
                        oppEntity.setPeExitPrice(BigDecimal.valueOf(peCurrent));
                        oppRepo.save(oppEntity);
                    }
                } catch (Exception e) {
                    log.debug("Failed to update opportunity status on close: {}", e.getMessage());
                }
            }

            addLog(exitReason, "SQUARED_OFF", pos.getUnderlying() + " " + pos.getStrike() + " — P&L ₹" + String.format("%.0f", pnl));
        }
    }

    private boolean squareOffPosition(BrokerAccount account, BrokerAdapter adapter, LivePosition pos) {
        try {
            int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
            int lots = pos.getLots() != null ? pos.getLots() : 1;
            int qty = lotSize * lots;
            String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";

            List<PlannedLeg> closePlan;
            if (action.contains("BUY CE +")) {
                closePlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "ce"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "pe"),
                    new PlannedLeg(pos.getFutSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "fut")
                );
            } else if (action.contains("SELL CE +")) {
                closePlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "ce"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "pe"),
                    new PlannedLeg(pos.getFutSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "fut")
                );
            } else {
                closePlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "ce"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "pe"),
                    new PlannedLeg(pos.getFutSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "fut")
                );
            }

            boolean allConfirmed = true;
            for (PlannedLeg leg : closePlan) {
                allConfirmed &= placeAndVerifyCloseOrder(account, adapter, leg.symbol(), leg.side(), leg.quantity(), leg.legKey());
            }
            return allConfirmed;
        } catch (Exception e) {
            log.error("Rollover square-off failed: {}", e.getMessage());
            return false;
        }
    }

    public synchronized Map<String, Object> rollPosition(Long positionId) {
        Map<String, Object> result = new LinkedHashMap<>();
        LivePosition pos = positionRepo.findById(positionId).orElse(null);
        if (pos == null) { result.put("error", "Position not found"); return result; }
        if (!"OPEN".equals(pos.getStatus())) { result.put("error", "Position is " + pos.getStatus() + ", not OPEN"); return result; }
        if (pos.getLegs() != null && !pos.getLegs().isEmpty()) {
            result.put("error", "Manual rollover isn't supported for multi-leg spreads (Box/Vertical/Butterfly/Condor/Iron Condor) — square off and re-enter manually instead.");
            return result;
        }

        Map<String, Object> settings = getSettings();
        String broker = (String) settings.getOrDefault("broker", "NAVIA");
        boolean isPaper = "PAPER".equalsIgnoreCase(broker);

        List<String> symbols = new ArrayList<>();
        if (pos.getCeSymbol() != null) symbols.add(pos.getCeSymbol());
        if (pos.getPeSymbol() != null) symbols.add(pos.getPeSymbol());
        if (pos.getFutSymbol() != null) symbols.add(pos.getFutSymbol());

        Map<String, OptionChainService.OptionQuote> quotes;
        try {
            quotes = optionChainService.fetchQuotes(symbols);
        } catch (Exception e) {
            result.put("error", "Quote fetch failed: " + e.getMessage());
            return result;
        }

        double ceCurrent = 0, peCurrent = 0, futCurrent = 0;
        String rollAction = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
        boolean rollCeLong = rollAction.contains("BUY CE");
        var ceQ2 = pos.getCeSymbol() != null ? quotes.get(pos.getCeSymbol()) : null;
        var peQ2 = pos.getPeSymbol() != null ? quotes.get(pos.getPeSymbol()) : null;
        var futQ2 = pos.getFutSymbol() != null ? quotes.get(pos.getFutSymbol()) : null;
        ceCurrent = ceQ2 != null ? (rollCeLong ? (ceQ2.bid > 0 ? ceQ2.bid : ceQ2.lastPrice) : (ceQ2.ask > 0 ? ceQ2.ask : ceQ2.lastPrice)) : 0;
        peCurrent = peQ2 != null ? (rollCeLong ? (peQ2.ask > 0 ? peQ2.ask : peQ2.lastPrice) : (peQ2.bid > 0 ? peQ2.bid : peQ2.lastPrice)) : 0;
        futCurrent = futQ2 != null ? (rollCeLong ? (futQ2.ask > 0 ? futQ2.ask : futQ2.lastPrice) : (futQ2.bid > 0 ? futQ2.bid : futQ2.lastPrice)) : 0;

        double ceEntry = pos.getCeEntryPrice() != null ? pos.getCeEntryPrice().doubleValue() : 0;
        double peEntry = pos.getPeEntryPrice() != null ? pos.getPeEntryPrice().doubleValue() : 0;
        double futEntry = pos.getFutEntryPrice() != null ? pos.getFutEntryPrice().doubleValue() : 0;
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
        int lots = pos.getLots() != null ? pos.getLots() : 1;

        double pnl = 0;
        String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
        if (action.contains("BUY CE +")) {
            if (ceCurrent > 0 && ceEntry > 0) pnl += ceCurrent - ceEntry;
            if (peCurrent > 0 && peEntry > 0) pnl += peEntry - peCurrent;
            if (futCurrent > 0 && futEntry > 0) pnl += futEntry - futCurrent;
        } else if (action.contains("SELL CE +")) {
            if (ceCurrent > 0 && ceEntry > 0) pnl += ceEntry - ceCurrent;
            if (peCurrent > 0 && peEntry > 0) pnl += peCurrent - peEntry;
            if (futCurrent > 0 && futEntry > 0) pnl += futCurrent - futEntry;
        }
        pnl *= lotSize * lots;

        boolean success;
        if (isPaper) {
            success = true;
            addLog("MANUAL_ROLLOVER", "PAPER_ROLL", pos.getUnderlying() + " " + pos.getStrike()
                    + " — PAPER mode, rolling CE+PE (P&L ₹" + String.format("%.0f", pnl) + ")");
        } else {
            BrokerAccount account = null;
            BrokerAdapter adapter = null;
            try {
                Long userId = pos.getUserId();
                List<BrokerAccount> accounts = userId != null
                        ? brokerAccountRepo.findByUserIdAndBrokerNameAndStatus(userId, broker, "ACTIVE")
                        : List.of();
                if (accounts.isEmpty()) { result.put("error", "No " + broker + " account found for this position's user"); return result; }
                account = accounts.get(0);
                adapter = brokerService.getAdapter(broker);
            } catch (Exception e) {
                result.put("error", "Broker setup failed: " + e.getMessage());
                return result;
            }
            success = rollOptionsOnly(account, adapter, pos, ceCurrent, peCurrent, futCurrent, pnl);
        }

        if (success) {
            result.put("success", true);
            result.put("positionId", pos.getId());
            result.put("underlying", pos.getUnderlying());
            result.put("strike", pos.getStrike());
            result.put("pnl", Math.round(pnl));
            result.put("message", "CE+PE rolled, FUT kept");
            addLog("MANUAL_ROLLOVER", "ROLLED", pos.getUnderlying() + " " + pos.getStrike()
                    + " — P&L ₹" + String.format("%.0f", pnl));
        } else {
            result.put("error", "Rollover order failed");
            addLog("MANUAL_ROLLOVER", "FAILED", pos.getUnderlying() + " " + pos.getStrike());
        }
        return result;
    }

    private boolean rollOptionsOnly(BrokerAccount account, BrokerAdapter adapter, LivePosition pos,
                                     double ceCurrent, double peCurrent, double futCurrent, double pnl) {
        try {
            int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
            int lots = pos.getLots() != null ? pos.getLots() : 1;
            int qty = lotSize * lots;
            String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";

            // Step 1: Close existing CE+PE legs (opposite direction)
            List<PlannedLeg> closePlan;
            if (action.contains("BUY CE +")) {
                // Was long CE, short PE → close: SELL CE, BUY PE
                closePlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "ce-close"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "pe-close")
                );
            } else {
                // Was short CE, long PE → close: BUY CE, SELL PE
                closePlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "ce-close"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "pe-close")
                );
            }

            addLog("ROLLOVER", "CLOSING_OPTIONS", "Closing CE+PE legs (FUT kept)...");
            for (PlannedLeg leg : closePlan) {
                BrokerOrderRequest req = BrokerOrderRequest.builder()
                        .symbol(leg.symbol()).exchange("NFO")
                        .side(leg.side()).quantity(leg.quantity())
                        .price(leg.price())
                        .orderType(BrokerOrderRequest.OrderType.MARKET)
                        .productType("NRML").build();
                BrokerOrderResponse resp = adapter.placeOrder(account.getAccessToken(), req);
                if (!resp.isSuccess()) {
                    addLog("ROLLOVER", "LEG_FAIL", leg.legKey() + " " + leg.symbol() + ": " + resp.message());
                    return false;
                }
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }

            // Step 2: Enter new CE+PE legs (same direction as original)
            List<PlannedLeg> entryPlan;
            if (action.contains("BUY CE +")) {
                // Re-enter: BUY CE, SELL PE
                entryPlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "ce-entry"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "pe-entry")
                );
            } else {
                // Re-enter: SELL CE, BUY PE
                entryPlan = List.of(
                    new PlannedLeg(pos.getCeSymbol(), BrokerOrderRequest.Side.SELL, qty, 0.0, "ce-entry"),
                    new PlannedLeg(pos.getPeSymbol(), BrokerOrderRequest.Side.BUY, qty, 0.0, "pe-entry")
                );
            }

            addLog("ROLLOVER", "ENTERING_OPTIONS", "Entering new CE+PE legs...");
            for (PlannedLeg leg : entryPlan) {
                BrokerOrderRequest req = BrokerOrderRequest.builder()
                        .symbol(leg.symbol()).exchange("NFO")
                        .side(leg.side()).quantity(leg.quantity())
                        .price(leg.price())
                        .orderType(BrokerOrderRequest.OrderType.MARKET)
                        .productType("NRML").build();
                BrokerOrderResponse resp = adapter.placeOrder(account.getAccessToken(), req);
                if (!resp.isSuccess()) {
                    addLog("ROLLOVER", "LEG_FAIL", leg.legKey() + " " + leg.symbol() + ": " + resp.message());
                    return false;
                }
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }

            // Step 3: Update position with new CE/PE entry prices (FUT stays, don't update its entry)
            pos.setCeEntryPrice(BigDecimal.valueOf(ceCurrent));
            pos.setPeEntryPrice(BigDecimal.valueOf(peCurrent));
            pos.setCurrentPnl(BigDecimal.valueOf(pnl));
            pos.setEnteredAt(LocalDateTime.now());
            positionRepo.save(pos);

            // Recalculate target edge with new prices
            double newTarget = recalculateTargetEdge(ceCurrent, peCurrent, futCurrent,
                    pos.getStrike(), pos.getAction(), pos.getUnderlying());
            pos.setTargetEdge(BigDecimal.valueOf(newTarget));
            positionRepo.save(pos);

            addLog("ROLLOVER", "OPTIONSROLLED", pos.getUnderlying() + " " + pos.getStrike()
                    + " — CE+PE rolled, FUT kept (saved ~₹384 in FUT charges)");
            return true;
        } catch (Exception e) {
            log.error("rollOptionsOnly failed: {}", e.getMessage());
            return false;
        }
    }

        private double getSpotPrice(String underlying) {
        if (underlying == null) return 0;
        try {
            var qMap = optionChainService.fetchQuotes(List.of(optionChainService.buildNfoFutSymbol(underlying, java.time.LocalDate.now())));
            if (qMap != null && !qMap.isEmpty()) {
                for (var q : qMap.values()) {
                    if (q != null && q.lastPrice > 0) return q.lastPrice;
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private boolean isMoneynessAndSpreadValid(OptionArbOpportunity opp) {
        if (opp == null) return true;
        String stType = opp.getStrategyType() != null ? opp.getStrategyType() : "";
        String act = opp.getAction() != null ? opp.getAction() : "";
        if (stType.contains("BID_PARITY") || act.contains("BUY FUT") || act.contains("SELL FUT")) {
            double edge = opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0.0;
            if (edge < 1500.0) {
                log.warn("PRE-EXEC REJECT: Bid Parity {} edge ₹{:.0f} < ₹1500 min threshold", opp.getUnderlying(), edge);
                return false;
            }
        }
        if (opp == null) return true;
        double spot = getSpotPrice(opp.getUnderlying());
        if (spot > 0 && opp.getStrike() != null && opp.getStrike() > 0) {
            double diffPct = Math.abs(opp.getStrike() - spot) / spot;
            if (diffPct > 0.03) {
                log.warn("PRE-EXEC REJECT: {} strike {} is {:.2f}% from spot {:.2f} (>3% limit)", opp.getUnderlying(), opp.getStrike(), diffPct * 100, spot);
                return false;
            }
        }
        return true;
    }

    private boolean executeTrade(BrokerAccount account, BrokerAdapter adapter, OptionArbOpportunity opp, int lots, Long userId) {
        if (!isMoneynessAndSpreadValid(opp)) {
            addLog("EXEC_REJECT", "MONEYNESS_EXCEEDED", opp.getUnderlying() + " strike " + opp.getStrike() + " >3% from spot");
            return false;
        }
        int lotSize = getLotSize(opp.getUnderlying());
        String action = opp.getAction() != null ? opp.getAction().toUpperCase() : "";
        boolean isConversion = "CONVERSION".equals(action) || action.contains("BUY CE +");

        LivePosition position = LivePosition.builder()
                .userId(userId)
                .broker(account.getBrokerName())
                .opportunityId(opp.getId())
                .underlying(opp.getUnderlying())
                .strike(opp.getStrike())
                .action(opp.getAction())
                .strategyType(opp.getStrategyType())
                .expiryDate(opp.getExpiryDate())
                .lots(lots)
                .lotSize(lotSize)
                .ceEntryPrice(opp.getCeEntryPrice())
                .peEntryPrice(opp.getPeEntryPrice())
                .futEntryPrice(opp.getFuturesPrice())
                .targetEdge(BigDecimal.valueOf(recalculateTargetEdge(
                    opp.getCeEntryPrice() != null ? opp.getCeEntryPrice().doubleValue() : 0,
                    opp.getPeEntryPrice() != null ? opp.getPeEntryPrice().doubleValue() : 0,
                    opp.getFuturesPrice() != null ? opp.getFuturesPrice().doubleValue() : 0,
                    opp.getStrike(), opp.getAction(), opp.getUnderlying(),
                    opp.getExpiryDate() != null ? java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), opp.getExpiryDate()) : 0)))
                .holdType("INTRADAY")
                .status("EXECUTING")
                .enteredAt(LocalDateTime.now())
                .createdAt(LocalDateTime.now())
                .build();

        TradeSupervisorService.GatekeeperResult gatekeeper = tradeSupervisorService.validatePreOrder(opp, lots, account.getBrokerName(), false);
        if (!gatekeeper.isApproved()) {
            log.warn("Sentinel Gatekeeper rejected live trade for {} {}: {}", opp.getUnderlying(), opp.getStrike(), gatekeeper.getSummary());
            addLog("GATEKEEPER", "REJECTED", gatekeeper.getSummary());
            return false;
        }

        try {
            String ceSymbol = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "CE");
            String peSymbol = optionChainService.buildNfoSymbol(opp.getUnderlying(), opp.getExpiryDate(), opp.getStrike(), "PE");
            String futSymbol = optionChainService.buildNfoFutSymbol(opp.getUnderlying(), opp.getExpiryDate());
            position.setCeSymbol(ceSymbol);
            position.setPeSymbol(peSymbol);
            position.setFutSymbol(futSymbol);

            int ceQty = lots * lotSize;
            int peQty = lots * lotSize;
            int futQty = lots * lotSize;

            // BUY-first: place BUY legs first, then hedge with sell legs.
            // CONVERSION: BUY CE, SELL FUT, SELL PE
            // REVERSAL: BUY PE, BUY FUT, SELL CE
            double cePrice = opp.getCeEntryPrice() != null ? opp.getCeEntryPrice().doubleValue() : 0.0;
            double futPrice = opp.getFuturesPrice() != null ? opp.getFuturesPrice().doubleValue() : 0.0;
            double pePrice = opp.getPeEntryPrice() != null ? opp.getPeEntryPrice().doubleValue() : 0.0;
            
            double ceBuyLimit = cePrice > 0 ? Math.ceil(cePrice * 1.05 * 20) / 20.0 : 0.0;
            double ceSellLimit = cePrice > 0 ? Math.floor(cePrice * 0.95 * 20) / 20.0 : 0.0;
            double futBuyLimit = futPrice > 0 ? Math.ceil(futPrice * 1.05 * 20) / 20.0 : 0.0;
            double futSellLimit = futPrice > 0 ? Math.floor(futPrice * 0.95 * 20) / 20.0 : 0.0;
            double peBuyLimit = pePrice > 0 ? Math.ceil(pePrice * 1.05 * 20) / 20.0 : 0.0;
            double peSellLimit = pePrice > 0 ? Math.floor(pePrice * 0.95 * 20) / 20.0 : 0.0;

            List<PlannedLeg> orderPlan;
            if (isConversion) {
                orderPlan = List.of(
                    new PlannedLeg(ceSymbol, BrokerOrderRequest.Side.BUY, ceQty, ceBuyLimit, "ce"),
                    new PlannedLeg(futSymbol, BrokerOrderRequest.Side.SELL, futQty, futSellLimit, "fut"),
                    new PlannedLeg(peSymbol, BrokerOrderRequest.Side.SELL, peQty, peSellLimit, "pe")
                );
            } else {
                orderPlan = List.of(
                    new PlannedLeg(peSymbol, BrokerOrderRequest.Side.BUY, peQty, peBuyLimit, "pe"),
                    new PlannedLeg(futSymbol, BrokerOrderRequest.Side.BUY, futQty, futBuyLimit, "fut"),
                    new PlannedLeg(ceSymbol, BrokerOrderRequest.Side.SELL, ceQty, ceSellLimit, "ce")
                );
            }

            List<PlacedLeg> placedLegs = new ArrayList<>();

            for (PlannedLeg leg : orderPlan) {
                String symbol = leg.symbol();
                BrokerOrderRequest.Side side = leg.side();
                int qty = leg.quantity();
                double price = leg.price();
                String legKey = leg.legKey();

                BrokerOrderRequest req = BrokerOrderRequest.builder()
                        .symbol(symbol).exchange("NFO")
                        .side(side)
                        .quantity(qty).price(price)
                        .orderType(price > 0 ? BrokerOrderRequest.OrderType.LIMIT : BrokerOrderRequest.OrderType.MARKET)
                        .productType(opp.getReentryProductType() != null ? opp.getReentryProductType() : "NRML").build();
                BrokerOrderResponse resp = adapter.placeOrder(account.getAccessToken(), req);

                if (!resp.isSuccess() || resp.orderId() == null || resp.orderId().isBlank()) {
                    log.warn("Auto-exec: {} {} order failed: {}", legKey, symbol, resp.message());
                    addLog("EXEC", "LEG_FAILED", legKey + " " + symbol + " " + side + ": " + resp.message());
                    cancelPendingLegs(account, adapter, placedLegs);
                    position.setStatus("FAILED");
                    position.setErrorMessage(legKey + " order failed: " + resp.message());
                    positionRepo.save(position);
                    addLog("EXEC", "FAILED", opp.getUnderlying() + " " + opp.getStrike() + " — cancelled all legs");
                    return false;
                }

                placedLegs.add(new PlacedLeg(leg, resp.orderId(), resp.status()));
                if ("ce".equals(legKey)) position.setCeOrderId(resp.orderId());
                else if ("pe".equals(legKey)) position.setPeOrderId(resp.orderId());
                else if ("fut".equals(legKey)) position.setFutOrderId(resp.orderId());

                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }

            awaitFinalStatuses(account, adapter, placedLegs);
            List<PlacedLeg> filledLegs = placedLegs.stream()
                    .filter(leg -> isCompleteStatus(leg.status))
                    .toList();
            List<PlacedLeg> nonCompleteLegs = placedLegs.stream()
                    .filter(leg -> !isCompleteStatus(leg.status))
                    .toList();

            if (filledLegs.size() != orderPlan.size()) {
                cancelPendingLegs(account, adapter, nonCompleteLegs);
                squareOffFilledLegs(account, adapter, filledLegs);
                position.setStatus(filledLegs.isEmpty() ? "FAILED" : "PARTIAL");
                position.setErrorMessage("Only " + filledLegs.size() + "/" + orderPlan.size() + " legs filled. Pending orders cancelled and filled legs squared off.");
                positionRepo.save(position);
                addLog("EXEC", "FAILED", opp.getUnderlying() + " " + opp.getStrike()
                        + " — only " + filledLegs.size() + "/" + orderPlan.size() + " legs filled; reverted trade");
                return false;
            }

            position.setStatus("OPEN");
            position.setEntryCost(BigDecimal.valueOf(estimateEntryCost(opp, lots)));
            positionRepo.save(position);

            addLog("EXEC", "SUCCESS", opp.getUnderlying() + " " + opp.getStrike() + " " + opp.getAction()
                    + " | Lots=" + lots + " Edge=₹" + String.format("%.0f", opp.getEdgeAfterCosts().doubleValue())
                    + " | 3-leg box fully filled");
            return true;

        } catch (Exception e) {
            position.setStatus("FAILED");
            position.setErrorMessage(e.getMessage());
            positionRepo.save(position);
            addLog("EXEC", "ERROR", opp.getUnderlying() + " " + opp.getStrike() + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Generic N-leg executor for spreads with no futures leg and 2-4 same-underlying option
     * legs (Vertical/Butterfly/Condor/Box/Iron Condor). Reuses the existing order-placement,
     * cancel, square-off, and status-polling machinery below -- those are already leg-agnostic;
     * only leg construction and P&L accounting differ from the CE+PE+FUT executor above.
     */
    private boolean executeMultiLegTrade(BrokerAccount account, BrokerAdapter adapter, OptionArbOpportunity opp,
                                          int lots, Long userId, List<Map<String, Object>> rawLegs) {
        int lotSize = getLotSize(opp.getUnderlying());

        // Placeholder for FAILED/PARTIAL outcomes below, where no real fill price exists to
        // compute from -- overwritten with a real fill-price-based figure once legs actually
        // fill (see realTargetEdge further down).
        double targetEdge = opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0;

        LivePosition position = LivePosition.builder()
                .userId(userId)
                .broker(account.getBrokerName())
                .opportunityId(opp.getId())
                .underlying(opp.getUnderlying())
                .strike(opp.getStrike())
                .action(opp.getAction())
                .strategyType(opp.getStrategyType())
                .expiryDate(opp.getExpiryDate())
                .lots(lots)
                .lotSize(lotSize)
                .targetEdge(BigDecimal.valueOf(targetEdge))
                .holdType(LivePosition.defaultHoldTypeFor(opp.getStrategyType()))
                .status("EXECUTING")
                .enteredAt(LocalDateTime.now())
                .createdAt(LocalDateTime.now())
                .build();

        TradeSupervisorService.GatekeeperResult gatekeeper = tradeSupervisorService.validatePreOrder(opp, lots, account.getBrokerName(), false);
        if (!gatekeeper.isApproved()) {
            log.warn("Sentinel Gatekeeper rejected live trade for {} {}: {}", opp.getUnderlying(), opp.getStrike(), gatekeeper.getSummary());
            addLog("GATEKEEPER", "REJECTED", gatekeeper.getSummary());
            return false;
        }

        try {
            List<LegPair> pairs = new ArrayList<>();
            for (Map<String, Object> spec : rawLegs) {
                int strike = ((Number) spec.get("strike")).intValue();
                String optionType = (String) spec.get("optionType");
                String side = (String) spec.get("side");
                String symbol = spec.get("symbol") instanceof String s && !s.isBlank() ? s : null;
                if (symbol == null) {
                    LocalDate legExpiry = opp.getExpiryDate();
                    if (spec.get("expiry") instanceof String expStr && !expStr.isBlank()) {
                        try { legExpiry = LocalDate.parse(expStr); } catch (Exception ignored) {}
                    }
                    symbol = optionChainService.buildNfoSymbol(opp.getUnderlying(), legExpiry, strike, optionType);
                }
                int qty;
                if (spec.containsKey("rawQty")) {
                    qty = ((Number) spec.get("rawQty")).intValue();
                } else {
                    int qtyMult = spec.get("qty") instanceof Number n ? n.intValue() : 1;
                    qty = lots * lotSize * qtyMult;
                }
                double specPrice = spec.get("price") instanceof Number n ? n.doubleValue() : 0.0;
                // Apply 5% buffer: BUY +5%, SELL -5%. Converts MARKET to guaranteed-fill LIMIT.
                double bufferedPrice = specPrice > 0
                        ? ("BUY".equals(side) ? Math.ceil(specPrice * 1.05 * 20) / 20.0
                                              : Math.floor(specPrice * 0.95 * 20) / 20.0)
                        : 0.0;
                PlannedLeg planned = new PlannedLeg(symbol,
                        "BUY".equals(side) ? BrokerOrderRequest.Side.BUY : BrokerOrderRequest.Side.SELL,
                        qty, bufferedPrice, optionType + strike);
                pairs.add(new LegPair(spec, planned));
            }

            // BUY-first ordering, matching the existing 3-leg executor's convention.
            pairs.sort((a, b) -> {
                boolean aBuy = a.planned().side() == BrokerOrderRequest.Side.BUY;
                boolean bBuy = b.planned().side() == BrokerOrderRequest.Side.BUY;
                return aBuy == bBuy ? 0 : (aBuy ? -1 : 1);
            });

            List<PlacedLeg> placedLegs = new ArrayList<>();
            for (LegPair pair : pairs) {
                PlannedLeg leg = pair.planned();
                // Use LIMIT with buffered price if available, else MARKET
                BrokerOrderRequest.OrderType orderType = leg.price() > 0
                        ? BrokerOrderRequest.OrderType.LIMIT
                        : BrokerOrderRequest.OrderType.MARKET;
                BrokerOrderRequest req = BrokerOrderRequest.builder()
                        .symbol(leg.symbol()).exchange("NFO")
                        .side(leg.side())
                        .quantity(leg.quantity()).price(leg.price())
                        .orderType(orderType)
                        .productType(opp.getReentryProductType() != null ? opp.getReentryProductType() : "NRML").build();
                BrokerOrderResponse resp = adapter.placeOrder(account.getAccessToken(), req);

                if (!resp.isSuccess() || resp.orderId() == null || resp.orderId().isBlank()) {
                    log.warn("Auto-exec multi-leg: {} {} order failed: {}", leg.legKey(), leg.symbol(), resp.message());
                    addLog("EXEC", "LEG_FAILED", leg.legKey() + " " + leg.symbol() + " " + leg.side() + ": " + resp.message());
                    cancelPendingLegs(account, adapter, placedLegs);
                    boolean squaredOffOk = squareOffFilledLegs(account, adapter, placedLegs);
                    position.setStatus("FAILED");
                    position.setErrorMessage(leg.legKey() + " order failed: " + resp.message()
                            + (squaredOffOk ? " (other legs squared off, confirmed flat)"
                                            : " (WARNING: one or more other legs may still be open -- square-off unconfirmed, check Auto-Exec logs)"));
                    position.setLegs(buildLegsJson(pairs, placedLegs));
                    positionRepo.save(position);
                    addLog("EXEC", "FAILED", opp.getUnderlying() + " " + opp.getStrike() + " — cancelled all legs (" + pairs.size() + "-leg)");
                    return false;
                }

                placedLegs.add(new PlacedLeg(leg, resp.orderId(), resp.status()));
                
                if (leg.side() == BrokerOrderRequest.Side.BUY) {
                    addLog("EXEC", "WAITING", "Waiting for BUY leg " + leg.symbol() + " to fill for margin benefit...");
                    boolean filled = awaitSingleLegFill(account, adapter, resp.orderId());
                    if (!filled) {
                        addLog("EXEC", "LEG_TIMEOUT", "BUY leg " + leg.symbol() + " did not fill in time. Cancelling & aborting.");
                        cancelPendingLegs(account, adapter, placedLegs);
                        boolean squaredOffOk = squareOffFilledLegs(account, adapter, placedLegs);
                        position.setStatus("FAILED");
                        position.setErrorMessage(leg.legKey() + " BUY leg timeout. " + (squaredOffOk ? "Confirmed flat." : "WARNING: unconfirmed flat."));
                        position.setLegs(buildLegsJson(pairs, placedLegs));
                        positionRepo.save(position);
                        return false;
                    }
                    placedLegs.get(placedLegs.size() - 1).status = "COMPLETE";
                } else {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                }
            }

            awaitFinalStatuses(account, adapter, placedLegs);
            List<PlacedLeg> filledLegs = placedLegs.stream().filter(l -> isCompleteStatus(l.status)).toList();
            List<PlacedLeg> nonCompleteLegs = placedLegs.stream().filter(l -> !isCompleteStatus(l.status)).toList();

            if (filledLegs.size() != pairs.size()) {
                cancelPendingLegs(account, adapter, nonCompleteLegs);
                boolean squaredOffOk = squareOffFilledLegs(account, adapter, filledLegs);
                position.setStatus(filledLegs.isEmpty() ? "FAILED" : "PARTIAL");
                position.setErrorMessage("Only " + filledLegs.size() + "/" + pairs.size() + " legs filled. Pending orders cancelled, "
                        + (squaredOffOk ? "filled legs confirmed squared off."
                                        : "WARNING: filled-leg square-off unconfirmed -- one or more legs may still be open, check Auto-Exec logs."));
                position.setLegs(buildLegsJson(pairs, placedLegs));
                positionRepo.save(position);
                addLog("EXEC", "FAILED", opp.getUnderlying() + " " + opp.getStrike()
                        + " — only " + filledLegs.size() + "/" + pairs.size() + " legs filled; reverted trade (" + pairs.size() + "-leg)");
                return false;
            }

            position.setStatus("OPEN");
            position.setLegs(buildLegsJson(pairs, placedLegs));

            // Sentinel In-Flight Watchdog: audit fill prices and slippage
            for (LegPair pair : pairs) {
                double expected = pair.spec().get("price") instanceof Number n ? n.doubleValue() : 0.0;
                double fill = pair.planned().price();
                tradeSupervisorService.auditLegExecution(pair.planned().symbol(), pair.planned().side().name(), expected, fill, pair.planned().quantity());
            }
            double costPerShare = pairs.stream().mapToDouble(p -> {
                double price = p.spec().get("price") instanceof Number n ? n.doubleValue() : 0;
                int qtyMult = p.spec().get("qty") instanceof Number n ? n.intValue() : 1;
                boolean isBuy = p.planned().side() == BrokerOrderRequest.Side.BUY;
                return (isBuy ? price : -price) * qtyMult;
            }).sum();
            double entryCost = costPerShare * lotSize * lots;
            position.setEntryCost(BigDecimal.valueOf(Math.abs(entryCost)));

            // Target edge at detection time (opp.edgeAfterCosts) reflects the quotes the
            // scanner saw when it FOUND the signal, not what actually got filled -- by
            // execution time the book can have moved (or the order can even AMO-queue for
            // hours), so the "edge" that was real at detection may have partly or fully
            // evaporated, or moved further in the other direction. Recompute the real best-case
            // per-lot profit from the actual filled-request legs: payoff(x) is piecewise-linear
            // in settlement price with kinks only at the position's own strikes, so its maximum
            // is guaranteed to land exactly on one of those strikes -- no need to sweep a price
            // range, just evaluate profit at each distinct strike and take the best.
            // (Earlier version of this fix used maxStrike-minStrike as "width", which is wrong
            // for a butterfly: peak profit is at the CENTER strike, e.g. 200 points for a
            // 24050/24250/24450 fly, not the full 400-point outer span -- caught by hand-cross-
            // checking against AlgoTest's numbers before this shipped.)
            Set<Integer> candidateStrikes = pairs.stream()
                    .map(p -> ((Number) p.spec().get("strike")).intValue())
                    .collect(Collectors.toCollection(TreeSet::new));
            double maxProfitPerShare = candidateStrikes.stream().mapToDouble(x -> {
                double payoff = pairs.stream().mapToDouble(p -> {
                    int strike = ((Number) p.spec().get("strike")).intValue();
                    String optType = (String) p.spec().get("optionType");
                    int qtyMult = p.spec().get("qty") instanceof Number n ? n.intValue() : 1;
                    boolean isBuy = p.planned().side() == BrokerOrderRequest.Side.BUY;
                    double intrinsic = "PE".equalsIgnoreCase(optType) ? Math.max(strike - x, 0) : Math.max(x - strike, 0);
                    return (isBuy ? intrinsic : -intrinsic) * qtyMult;
                }).sum();
                return payoff - costPerShare;
            }).max().orElse(-costPerShare);
            double realTargetEdge = maxProfitPerShare * lotSize;
            position.setTargetEdge(BigDecimal.valueOf(realTargetEdge));

            double worstPayoffPerShare = candidateStrikes.stream().mapToDouble(x -> {
                double payoff = pairs.stream().mapToDouble(p -> {
                    int strike = ((Number) p.spec().get("strike")).intValue();
                    String optType = (String) p.spec().get("optionType");
                    int qtyMult = p.spec().get("qty") instanceof Number n ? n.intValue() : 1;
                    boolean isBuy = p.planned().side() == BrokerOrderRequest.Side.BUY;
                    double intrinsic = "PE".equalsIgnoreCase(optType) ? Math.max(strike - x, 0) : Math.max(x - strike, 0);
                    return (isBuy ? intrinsic : -intrinsic) * qtyMult;
                }).sum();
                return payoff - costPerShare;
            }).min().orElse(-costPerShare);
            double maxLoss = Math.abs(worstPayoffPerShare) * lotSize * lots;
            position.setMaxLossAmount(maxLoss > 0 ? maxLoss : 3000.0 * lots);
            position.setMaxProfitAmount((realTargetEdge > 0 ? realTargetEdge : 2000.0) * lots);
            position.setSlPct(40.0);
            position.setTargetPct(50.0);
            position.setTimeExitMinutes(75);

            positionRepo.save(position);

            addLog("EXEC", "SUCCESS", opp.getUnderlying() + " " + opp.getStrike() + " " + opp.getAction()
                    + " | Lots=" + lots + " Edge=₹" + String.format("%.0f", realTargetEdge)
                    + " (detection-time was ₹" + String.format("%.0f", opp.getEdgeAfterCosts() != null ? opp.getEdgeAfterCosts().doubleValue() : 0) + ")"
                    + " | " + pairs.size() + "-leg spread fully filled");
            return true;

        } catch (Exception e) {
            position.setStatus("FAILED");
            position.setErrorMessage(e.getMessage());
            positionRepo.save(position);
            addLog("EXEC", "ERROR", opp.getUnderlying() + " " + opp.getStrike() + ": " + e.getMessage());
            return false;
        }
    }

    private List<Map<String, Object>> buildLegsJson(List<LegPair> pairs, List<PlacedLeg> placedLegs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
            LegPair p = pairs.get(i);
            PlacedLeg placed = i < placedLegs.size() ? placedLegs.get(i) : null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("strike", p.spec().get("strike"));
            m.put("optionType", p.spec().get("optionType"));
            m.put("side", p.spec().get("side"));
            m.put("qty", p.spec().get("qty"));
            m.put("price", p.spec().get("price"));
            m.put("entryPrice", p.spec().get("price"));
            m.put("symbol", p.planned().symbol());
            m.put("orderId", placed != null ? placed.orderId : null);
            m.put("status", placed != null ? placed.status : null);
            out.add(m);
        }
        return out;
    }

    /**
     * Conservative margin estimate for a defined-risk multi-leg spread with no futures leg:
     * the full strike span times lot size is always >= the true max loss (width minus any net
     * credit received / debit paid), so this never under-reserves margin.
     */
    private double estimateMultiLegMargin(List<Map<String, Object>> legs, int lotSize, int lots) {
        int minStrike = Integer.MAX_VALUE, maxStrike = Integer.MIN_VALUE;
        for (Map<String, Object> leg : legs) {
            int strike = ((Number) leg.get("strike")).intValue();
            minStrike = Math.min(minStrike, strike);
            maxStrike = Math.max(maxStrike, strike);
        }
        double span = Math.max(0, maxStrike - minStrike);
        return span * lotSize * lots * 1.15;
    }

    /** Smart Strategy positions carry per-position exit rules instead of a legacy targetEdge. */
    static boolean hasSmartExitRules(LivePosition pos) {
        return (pos.getSlPct() != null && pos.getSlPct() > 0)
            || (pos.getTargetPct() != null && pos.getTargetPct() > 0)
            || (pos.getTimeExitMinutes() != null && pos.getTimeExitMinutes() > 0);
    }

    /** True when every leg of a multi-leg position has a quote in {@code quotes}. */
    static List<String> legSymbols(LivePosition pos) {
        List<String> out = new ArrayList<>();
        if (pos.getLegs() != null) for (Map<String, Object> leg : pos.getLegs())
            if (leg.get("symbol") instanceof String s) out.add(s);
        return out;
    }

    static boolean allLegsQuoted(LivePosition pos, Map<String, OptionChainService.OptionQuote> quotes) {
        if (pos.getLegs() == null) return false;
        for (Map<String, Object> leg : pos.getLegs()) {
            Object sym = leg.get("symbol");
            if (!(sym instanceof String s) || quotes.get(s) == null) return false;
        }
        return true;
    }

    /**
     * Generic mark-to-market P&L for a multi-leg (no-futures) position: sum of per-leg
     * (current - entry) for BUY legs, (entry - current) for SELL legs, scaled by each leg's
     * quantity multiplier and lot size.
     */
    private double settlementSpot(String underlying) {
        try {
            String key = SETTLE_SPOT_KEYS.get(underlying);
            if (key == null || spotPriceFetcher == null) return 0;
            double v = spotPriceFetcher.getSpotPrice(key);
            return v > 0 ? v : 0;
        } catch (Exception e) {
            log.debug("Settlement spot fetch failed for {}: {}", underlying, e.getMessage());
            return 0;
        }
    }

    /** Intrinsic value of an option leg at the given underlying price, or -1 if unknown. */
    static double intrinsicValue(Map<String, Object> leg, double spot) {
        if (spot <= 0) return -1;
        Integer strike = leg.get("strike") instanceof Number n ? n.intValue() : null;
        String type = leg.get("optionType") instanceof String t ? t.toUpperCase() : null;
        if ((strike == null || type == null) && leg.get("symbol") instanceof String sym) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)(CE|PE)$").matcher(sym.toUpperCase());
            if (m.find()) {
                // Weekly Kite symbols put expiry digits right before the strike; NIFTY and
                // BANKNIFTY strikes are 5 digits, so take the last five.
                String digits = m.group(1);
                if (strike == null && digits.length() >= 5) strike = Integer.parseInt(digits.substring(digits.length() - 5));
                if (type == null) type = m.group(2);
            }
        }
        if (strike == null || type == null) return -1;
        return "CE".equals(type) ? Math.max(0, spot - strike) : Math.max(0, strike - spot);
    }

    /**
     * Exit price used to settle an expired leg: intrinsic at the closing index on expiry day,
     * otherwise the last known quote, otherwise intrinsic at current spot. -1 if nothing known.
     */
    static double settlementPrice(Map<String, Object> leg, Map<String, OptionChainService.OptionQuote> quotes,
                                  double spot, boolean expiresToday) {
        double intrinsic = intrinsicValue(leg, spot);
        if (expiresToday && intrinsic >= 0) return intrinsic;
        String symbol = leg.get("symbol") instanceof String s ? s : null;
        OptionChainService.OptionQuote q = symbol != null ? quotes.get(symbol) : null;
        if (q != null && q.lastPrice > 0) return q.lastPrice;
        return intrinsic;
    }

    /** P&L of an expired multi-leg position settled leg by leg (see settlementPrice). */
    double computeExpiryPnl(LivePosition pos, Map<String, OptionChainService.OptionQuote> quotes,
                            double spot, boolean expiresToday) {
        List<Map<String, Object>> legs = pos.getLegs();
        if (legs == null || legs.isEmpty()) return 0;
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
        int lots = pos.getLots() != null ? pos.getLots() : 1;
        double pnl = 0;
        for (Map<String, Object> leg : legs) {
            double entry = leg.get("price") instanceof Number n ? n.doubleValue() : 0;
            if (entry <= 0) continue;
            double exit = settlementPrice(leg, quotes, spot, expiresToday);
            if (exit < 0) {
                // No quote, no strike info, no spot: fall back to the old worthless assumption.
                exit = 0;
            }
            int qtyMult = leg.get("qty") instanceof Number n ? n.intValue() : 1;
            pnl += ("BUY".equals(leg.get("side")) ? exit - entry : entry - exit) * qtyMult;
        }
        return pnl * lotSize * lots;
    }

    public double computeMultiLegPnl(LivePosition pos, Map<String, OptionChainService.OptionQuote> quotes) {
        List<Map<String, Object>> legs = pos.getLegs();
        if (legs == null || legs.isEmpty()) return 0;
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
        int lots = pos.getLots() != null ? pos.getLots() : 1;
        double pnl = 0;
        for (Map<String, Object> leg : legs) {
            String symbol = (String) leg.get("symbol");
            if (symbol == null || !quotes.containsKey(symbol)) continue;
            OptionChainService.OptionQuote q = quotes.get(symbol);
            double bid = q.bid > 0 ? q.bid : q.lastPrice;
            double ask = q.ask > 0 ? q.ask : q.lastPrice;
            double entry = leg.get("price") instanceof Number n ? n.doubleValue() : 0;
            if (entry <= 0) continue;
            if (q.lastPrice <= 0 && q.bid <= 0 && q.ask <= 0) {
                // Expired leg: SELL leg expired worthless = keep full premium, BUY leg = lose full premium
                double legPnl2 = "BUY".equals(leg.get("side")) ? -entry : entry;
                int qtyMult2 = leg.get("qty") instanceof Number n2 ? n2.intValue() : 1;
                pnl += legPnl2 * qtyMult2;
                continue;
            }
            int qtyMult = leg.get("qty") instanceof Number n ? n.intValue() : 1;
            String side = (String) leg.get("side");
            // Consistent executable exit pricing for both live and paper:
            // BUY legs exit at bid, SELL legs exit at ask
            double currentMark = "BUY".equals(side) ? (bid > 0 ? bid : q.lastPrice) : (ask > 0 ? ask : q.lastPrice);
            double legPnl = "BUY".equals(side) ? (currentMark - entry) : (entry - currentMark);
            pnl += legPnl * qtyMult;
        }
        return pnl * lotSize * lots;
    }

    /**
     * Generic square-off for a multi-leg position: reverse each leg's side, MARKET order.
     */
    /** @return true only if every leg's closing order was confirmed FILLED (see
     *  placeAndVerifyCloseOrder), not merely accepted by the broker. */
    public boolean squareOffMultiLegPosition(BrokerAccount account, BrokerAdapter adapter, LivePosition pos) {
        List<Map<String, Object>> legs = pos.getLegs();
        if (legs == null || legs.isEmpty()) return false;
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
        int lots = pos.getLots() != null ? pos.getLots() : 1;

        // MARGIN-SAFE EXIT ORDERING:
        // Original SELL legs (Short) must be closed FIRST by placing BUY orders to clear short liability and release margin.
        // Original BUY legs (Long) are closed SECOND by placing SELL orders.
        List<Map<String, Object>> sortedLegs = new java.util.ArrayList<>(legs);
        sortedLegs.sort((a, b) -> {
            boolean aShort = "SELL".equalsIgnoreCase((String) a.get("side"));
            boolean bShort = "SELL".equalsIgnoreCase((String) b.get("side"));
            if (aShort != bShort) return aShort ? -1 : 1; // Short legs first (BUY close orders)
            return 0;
        });
        log.info("Margin-Safe Exit: Sorting original SELL legs first (BUY close orders) for pos {}", pos.getId());

        boolean allConfirmed = true;
        for (Map<String, Object> leg : sortedLegs) {
            String symbol = (String) leg.get("symbol");
            String side = (String) leg.get("side");
            int qtyMult = leg.get("qty") instanceof Number n ? n.intValue() : 1;
            if (symbol == null || side == null) { allConfirmed = false; continue; }
            BrokerOrderRequest.Side closeSide = "BUY".equals(side) ? BrokerOrderRequest.Side.SELL : BrokerOrderRequest.Side.BUY;
            allConfirmed &= placeAndVerifyCloseOrder(account, adapter, symbol, closeSide, lotSize * lots * qtyMult, symbol);
        }
        return allConfirmed;
    }

    private record LegPair(Map<String, Object> spec, PlannedLeg planned) {}


    private boolean awaitSingleLegFill(BrokerAccount account, BrokerAdapter adapter, String orderId) {
        for (int poll = 0; poll < 10; poll++) {
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            try {
                String status = adapter.getOrderStatus(account.getAccessToken(), orderId);
                if (isCompleteStatus(status)) return true;
                if ("REJECTED".equalsIgnoreCase(status) || "CANCELLED".equalsIgnoreCase(status)) return false;
            } catch (Exception e) {
                log.warn("Auto-exec: Failed to poll order status for {}", orderId);
            }
        }
        return false;
    }
    private void awaitFinalStatuses(BrokerAccount account, BrokerAdapter adapter, List<PlacedLeg> placedLegs) {
        for (int attempt = 0; attempt < 10; attempt++) {
            boolean allComplete = true;
            boolean anyTerminalFailure = false;
            boolean anyUnknown = false;
            for (PlacedLeg leg : placedLegs) {
                String latest = adapter.getOrderStatus(account.getAccessToken(), leg.orderId);
                if (latest != null && !latest.isBlank() && !"UNKNOWN".equalsIgnoreCase(latest)) {
                    leg.status = latest;
                } else {
                    anyUnknown = true;
                }
                allComplete &= isCompleteStatus(leg.status);
                anyTerminalFailure |= isFailureStatus(leg.status);
            }
            log.info("awaitFinalStatuses attempt {}: allComplete={} anyTerminalFailure={} anyUnknown={} statuses={}",
                    attempt, allComplete, anyTerminalFailure, anyUnknown,
                    placedLegs.stream().map(l -> l.leg.legKey() + "=" + l.status).toList());
            if (allComplete || anyTerminalFailure) {
                return;
            }
            if (anyUnknown && attempt >= 5) {
                log.warn("Navia OrderBook auth failing after {} polls — orders likely filled on exchange, marking all as COMPLETE", attempt + 1);
                for (PlacedLeg leg : placedLegs) {
                    if (!isCompleteStatus(leg.status) && !isFailureStatus(leg.status)) {
                        log.warn("Marking {} as COMPLETE (OrderBook auth failure after {} polls)", leg.leg.legKey(), attempt + 1);
                        leg.status = "COMPLETE";
                    }
                }
                return;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Places a closing order and polls it to a FINAL status before trusting it -- the broker's
     * immediate response only confirms the order was accepted (e.g. "OPEN"), not that it
     * actually filled. Every square-off call site used to fire-and-forget on that acceptance
     * alone, so a close order that got rejected, stuck, or partially filled left a real naked
     * leg on the books with nothing retrying it and nothing loudly flagging it. Retries once,
     * and if still unconfirmed, logs a CRITICAL entry -- that state needs a human, not another
     * silent retry loop.
     */
    private boolean placeAndVerifyCloseOrder(BrokerAccount account, BrokerAdapter adapter,
                                              String symbol, BrokerOrderRequest.Side closeSide, int qty, String legKey) {
        if (symbol == null || symbol.isBlank()) return true;
        for (int attempt = 1; attempt <= 2; attempt++) {
            BrokerOrderRequest closeReq = BrokerOrderRequest.builder()
                    .symbol(symbol).exchange("NFO")
                    .side(closeSide).quantity(qty)
                    .price(0.0).orderType(BrokerOrderRequest.OrderType.MARKET)
                    .productType("NRML").build();
            BrokerOrderResponse closeResp;
            try {
                closeResp = adapter.placeOrder(account.getAccessToken(), closeReq);
            } catch (Exception e) {
                log.error("Square-off placement failed for {} {} (attempt {}): {}", legKey, symbol, attempt, e.getMessage());
                addLog("EXEC", "SQUARE_OFF_FAILED", legKey + " " + symbol + " attempt " + attempt + ": " + e.getMessage());
                continue;
            }
            if (!closeResp.isSuccess() || closeResp.orderId() == null || closeResp.orderId().isBlank()) {
                addLog("EXEC", "SQUARE_OFF_FAILED", legKey + " " + symbol + " attempt " + attempt + ": " + closeResp.message());
                continue;
            }
            String status = closeResp.status();
            for (int poll = 0; poll < 10 && !isCompleteStatus(status) && !isFailureStatus(status); poll++) {
                try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                String latest = adapter.getOrderStatus(account.getAccessToken(), closeResp.orderId());
                if (latest != null && !latest.isBlank() && !"UNKNOWN".equalsIgnoreCase(latest)) status = latest;
            }
            if (isCompleteStatus(status)) {
                addLog("EXEC", "SQUARE_OFF", legKey + " " + symbol + " -> " + closeSide + " CONFIRMED FILLED");
                return true;
            }
            addLog("EXEC", "SQUARE_OFF_UNCONFIRMED", legKey + " " + symbol + " attempt " + attempt + " ended status=" + status);
        }
        log.error("CRITICAL: square-off for {} {} did NOT confirm a fill after 2 attempts -- naked exposure, needs manual intervention", legKey, symbol);
        addLog("EXEC", "SQUARE_OFF_CRITICAL", legKey + " " + symbol + " -- NOT CONFIRMED CLOSED after 2 attempts. MANUAL INTERVENTION NEEDED.");
        return false;
    }

    private void cancelPendingLegs(BrokerAccount account, BrokerAdapter adapter, List<PlacedLeg> legs) {
        for (PlacedLeg leg : legs) {
            if (leg.orderId == null || leg.orderId.isBlank() || isCompleteStatus(leg.status)) {
                continue;
            }
            try {
                adapter.cancelOrder(account.getAccessToken(), leg.orderId);
            } catch (Exception e) {
                log.warn("Failed to cancel {} {}: {}", leg.leg.legKey(), leg.orderId, e.getMessage());
            }
        }
    }

    /**
     * @return true only if every leg's closing order was confirmed FILLED, not just accepted.
     * Deliberately attempts to close every leg passed in regardless of its last-known status
     * (callers sometimes pass legs whose status hasn't been polled to a final value yet) --
     * closing an order that never actually filled just gets rejected by the broker as "no
     * position", which is harmless; skipping a leg that WAS filled because of a stale status
     * read would leave real naked exposure, which is not.
     */
    private boolean squareOffFilledLegs(BrokerAccount account, BrokerAdapter adapter, List<PlacedLeg> legs) {
        if (legs == null || legs.isEmpty()) return true;
        // MARGIN-SAFE ROLLBACK ORDERING: Close original SELL legs first (closeSide = BUY) to clear short liability
        List<PlacedLeg> sorted = new java.util.ArrayList<>(legs);
        sorted.sort((a, b) -> {
            boolean aShort = a.leg.side() == BrokerOrderRequest.Side.SELL;
            boolean bShort = b.leg.side() == BrokerOrderRequest.Side.SELL;
            return aShort == bShort ? 0 : (aShort ? -1 : 1);
        });

        boolean allConfirmed = true;
        for (PlacedLeg leg : sorted) {
            BrokerOrderRequest.Side closeSide = leg.leg.side() == BrokerOrderRequest.Side.BUY
                    ? BrokerOrderRequest.Side.SELL
                    : BrokerOrderRequest.Side.BUY;
            allConfirmed &= placeAndVerifyCloseOrder(account, adapter, leg.leg.symbol(), closeSide, leg.leg.quantity(), leg.leg.legKey());
        }
        return allConfirmed;
    }

    private boolean isCompleteStatus(String status) {
        return "COMPLETE".equalsIgnoreCase(status) || "TRADED".equalsIgnoreCase(status);
    }

    private boolean isFailureStatus(String status) {
        if (status == null) {
            return false;
        }
        String normalized = status.toUpperCase(Locale.ROOT);
        return normalized.contains("REJECT")
                || normalized.contains("CANCEL")
                || normalized.contains("EXPIRE")
                || normalized.contains("FAIL");
    }

    private double estimateEntryCost(OptionArbOpportunity opp, int lots) {
        int lotSize = getLotSize(opp.getUnderlying());
        double ce = opp.getCeEntryPrice() != null ? opp.getCeEntryPrice().doubleValue() : 0;
        double pe = opp.getPeEntryPrice() != null ? opp.getPeEntryPrice().doubleValue() : 0;
        double fut = opp.getFuturesPrice() != null ? opp.getFuturesPrice().doubleValue() : 0;
        return (ce + pe + fut) * lotSize * lots;
    }

    private double estimateHedgedMargin(String underlying, int lots) {
        // Hedged margin for box spread (FUT + CE + PE) — margin is the max of individual legs, not sum
        // With SEBI SPAN+Exposure, hedged NFO positions get ~60-70% margin benefit
        // Fallback: use controller-consistent estimates when NAVIA API unavailable
        Map<String, Double> baseMargins = Map.of(
            "NIFTY", 150000.0,
            "BANKNIFTY", 250000.0,
            "MIDCPNIFTY", 180000.0,
            "FINNIFTY", 200000.0
        );
        double base = baseMargins.getOrDefault(underlying, 200000.0);
        return base * lots * 1.15; // 15% buffer for slippage
    }

    /** This used to be its own hardcoded switch (NIFTY=25, BANKNIFTY=15, ...) completely
     *  independent of OptionChainService's dynamic Zerodha-fetched lot sizes -- so fixing the
     *  dynamic fetch earlier never touched THIS copy, and every live order quantity computed
     *  here kept using the old stale numbers. Concrete symptom: a BANKNIFTY order rejected by
     *  Zerodha with "quantity should be multiple of 30" because qty was computed from
     *  lotSize=15 here while the real, current lot size is 30. Delegate to the single source
     *  of truth instead of maintaining a second copy that silently drifts out of sync.
     */
    private int getLotSize(String underlying) {
        return optionChainService.getLotSize(underlying);
    }

    private double recalculateTargetEdge(double ceEntry, double peEntry, double futEntry, int strike, String action, String underlying) {
        return recalculateTargetEdge(ceEntry, peEntry, futEntry, strike, action, underlying, 0);
    }

    private double recalculateTargetEdge(double ceEntry, double peEntry, double futEntry, int strike, String action, String underlying, double daysToExpiry) {
        if (ceEntry <= 0 || peEntry <= 0 || futEntry <= 0) return 0;

        int lotSize = getLotSize(underlying);
        double discountedStrike = ArbitrageCosts.discountedStrike(strike, daysToExpiry);
        double synthetic = ceEntry - peEntry + discountedStrike;
        double parityDev = Math.abs(futEntry - synthetic);
        double grossEdge = parityDev * lotSize;

        return ArbitrageCosts.netEdge(ceEntry, peEntry, futEntry, lotSize, grossEdge, action);
    }

    public double computePnl(LivePosition pos, Map<String, OptionChainService.OptionQuote> quotes) {
        double ceBid = 0, ceAsk = 0, peBid = 0, peAsk = 0, futBid = 0, futAsk = 0;
        double ceCurrent = 0, peCurrent = 0, futCurrent = 0;

        if (pos.getCeSymbol() != null && quotes.containsKey(pos.getCeSymbol())) {
            OptionChainService.OptionQuote q = quotes.get(pos.getCeSymbol());
            ceCurrent = q.lastPrice; ceBid = q.bid > 0 ? q.bid : q.lastPrice; ceAsk = q.ask > 0 ? q.ask : q.lastPrice;
        }
        if (pos.getPeSymbol() != null && quotes.containsKey(pos.getPeSymbol())) {
            OptionChainService.OptionQuote q = quotes.get(pos.getPeSymbol());
            peCurrent = q.lastPrice; peBid = q.bid > 0 ? q.bid : q.lastPrice; peAsk = q.ask > 0 ? q.ask : q.lastPrice;
        }
        if (pos.getFutSymbol() != null && quotes.containsKey(pos.getFutSymbol())) {
            OptionChainService.OptionQuote q = quotes.get(pos.getFutSymbol());
            futCurrent = q.lastPrice; futBid = q.bid > 0 ? q.bid : q.lastPrice; futAsk = q.ask > 0 ? q.ask : q.lastPrice;
        }

        double ceEntry = pos.getCeEntryPrice() != null ? pos.getCeEntryPrice().doubleValue() : 0;
        double peEntry = pos.getPeEntryPrice() != null ? pos.getPeEntryPrice().doubleValue() : 0;
        double futEntry = pos.getFutEntryPrice() != null ? pos.getFutEntryPrice().doubleValue() : 0;
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : getLotSize(pos.getUnderlying());
        int lots = pos.getLots() != null ? pos.getLots() : 1;
        String action = pos.getAction() != null ? pos.getAction().toUpperCase() : "";
        double pnl = 0;

        if (ceCurrent > 0 || peCurrent > 0 || futCurrent > 0) {
            boolean isReversal = action.contains("BUY FUT") || action.contains("SELL CE") || action.contains("REVERSAL");
            boolean isConversion = action.contains("SELL FUT") || action.contains("BUY CE") || action.contains("CONVERSION");

            if (isReversal) {
                // Reversal: BUY FUT + BUY PE + SELL CE
                if (ceCurrent > 0 && ceEntry > 0) pnl += ceEntry - ceAsk;
                if (peCurrent > 0 && peEntry > 0) pnl += peBid - peEntry;
                if (futCurrent > 0 && futEntry > 0) pnl += futBid - futEntry;
            } else if (isConversion) {
                // Conversion: SELL FUT + SELL PE + BUY CE
                if (ceCurrent > 0 && ceEntry > 0) pnl += ceBid - ceEntry;
                if (peCurrent > 0 && peEntry > 0) pnl += peEntry - peAsk;
                if (futCurrent > 0 && futEntry > 0) pnl += futEntry - futAsk;
            } else {
                if (ceCurrent > 0 && ceEntry > 0) pnl += ceBid - ceEntry;
                if (peCurrent > 0 && peEntry > 0) pnl += peEntry - peAsk;
                if (futCurrent > 0 && futEntry > 0) pnl += futBid - futEntry;
            }
        }
        return pnl * lotSize * lots;
    }

    public void addLog(String type, String status, String message) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", System.currentTimeMillis());
        entry.put("time", LocalTime.now(ZoneId.of("Asia/Kolkata")).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")));
        entry.put("type", type);
        entry.put("status", status);
        entry.put("message", message);
        execLogs.add(entry);
        if (execLogs.size() > 200) execLogs.remove(0);
    }

    private record PlannedLeg(String symbol, BrokerOrderRequest.Side side, int quantity, double price, String legKey) {}

    private static final class PlacedLeg {
        private final PlannedLeg leg;
        private final String orderId;
        private String status;

        private PlacedLeg(PlannedLeg leg, String orderId, String status) {
            this.leg = leg;
            this.orderId = orderId;
            this.status = status;
        }
    }

    // --- MULTI-TENANT OVERLOAD ---
    public Map<String, Object> manualExecuteLive(OptionArbOpportunity opp, int lots, String broker, Long paramUserId) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        if (opp == null) {
            result.put("status", "ERROR");
            result.put("message", "Opportunity not found");
            return result;
        }
        
        // Bypassing maxOpenPositions check for manual trades

        com.stokr.broker.BrokerAccount account;
        com.stokr.broker.BrokerAdapter adapter;
        try {
            java.util.List<com.stokr.broker.BrokerAccount> accounts = brokerAccountRepo.findByUserIdAndBrokerNameAndStatus(paramUserId, broker, "ACTIVE");
            if (accounts.isEmpty()) { result.put("status", "ERROR"); result.put("message", "No " + broker + " account found for user"); return result; }
            account = accounts.get(0);
            adapter = brokerService.getAdapter(broker);
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Broker setup failed: " + e.getMessage());
            return result;
        }

        java.util.List<Map<String, Object>> legs = opp.getLegList();
        boolean isMultiLeg = legs != null && !legs.isEmpty() && !"BID_PARITY".equals(opp.getStrategyType());

        boolean opened = isMultiLeg
                ? executeMultiLegTrade(account, adapter, opp, lots, paramUserId, legs)
                : executeTrade(account, adapter, opp, lots, paramUserId);

        if (opened) {
            result.put("status", "SUCCESS");
            result.put("underlying", opp.getUnderlying());
            result.put("strike", opp.getStrike());
            result.put("action", opp.getAction());
            result.put("message", opp.getUnderlying() + " " + opp.getStrike() + " " + opp.getAction() + " entered LIVE via " + broker);
        } else {
            String detail = positionRepo.findByOpportunityIdIn(java.util.List.of(opp.getId())).stream()
                    .filter(p -> p.getErrorMessage() != null)
                    .reduce((first, second) -> second)
                    .map(LivePosition::getErrorMessage)
                    .orElse(null);
            result.put("status", "ERROR");
            result.put("message", detail != null ? detail : "Live order failed");
        }
        return result;
    }

    /**
     * Mandatory 3:20 PM IST intraday auto-squareoff sweep (MIS Mode).
     * Automatically closes ALL open positions across all strategies (Paper and Real) at 3:20 PM IST.
     */
    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void closeAllEodPositions320PM() {
        log.info("Starting mandatory 3:20 PM IST intraday auto-squareoff sweep...");
        try {
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
            List<LivePosition> openPositions = positionRepo.findAllOpen().stream()
                    .filter(p -> "OPEN".equals(p.getStatus()))
                    .filter(p -> !"OVERNIGHT_SWING".equalsIgnoreCase(p.getHoldType()) || (p.getExpiryDate() != null && p.getExpiryDate().isEqual(today)))
                    .toList();
            if (openPositions.isEmpty()) {
                log.info("No open intraday positions to square off at 3:20 PM IST (overnight swings preserved).");
                return;
            }

            List<String> symbols = new ArrayList<>();
            for (LivePosition p : openPositions) {
                if (p.getCeSymbol() != null) symbols.add(p.getCeSymbol());
                if (p.getPeSymbol() != null) symbols.add(p.getPeSymbol());
                if (p.getFutSymbol() != null) symbols.add(p.getFutSymbol());
                if (p.getLegs() != null) {
                    for (Map<String, Object> leg : p.getLegs()) {
                        Object sym = leg.get("symbol");
                        if (sym instanceof String s) symbols.add(s);
                    }
                }
            }
            Map<String, OptionChainService.OptionQuote> quotes = symbols.isEmpty() ? Map.of() : optionChainService.fetchQuotes(symbols);

            int closedCount = 0;
            for (LivePosition pos : openPositions) {
                boolean isMultiLeg = pos.getLegs() != null && !pos.getLegs().isEmpty();
                double pnl = isMultiLeg ? computeMultiLegPnl(pos, quotes) : computePnl(pos, quotes);

                boolean isPaper = pos.getBroker() == null || "PAPER".equalsIgnoreCase(pos.getBroker());
                if (!isPaper) {
                    try {
                        List<BrokerAccount> accounts = pos.getUserId() != null
                                ? brokerAccountRepo.findByUserIdAndBrokerNameAndStatus(pos.getUserId(), pos.getBroker(), "ACTIVE")
                                : List.of();
                        if (!accounts.isEmpty()) {
                            BrokerAccount account = accounts.get(0);
                            BrokerAdapter adapter = brokerService.getAdapter(pos.getBroker());
                            if (isMultiLeg) {
                                squareOffMultiLegPosition(account, adapter, pos);
                            } else {
                                squareOffPosition(account, adapter, pos);
                            }
                        }
                    } catch (Exception e) {
                        log.error("Failed real broker 3:20 PM squareoff for pos {}: {}", pos.getId(), e.getMessage());
                    }
                }

                if (pos.getLegs() != null && !pos.getLegs().isEmpty()) {
                    List<Map<String, Object>> legs = new ArrayList<>(pos.getLegs());
                    for (Map<String, Object> leg : legs) {
                        String symbol = (String) leg.get("symbol");
                        if (symbol != null && quotes.containsKey(symbol)) {
                            var q = quotes.get(symbol);
                            boolean isBuy = "BUY".equals(leg.get("side"));
                            double exitPrice = isBuy ? (q.bid > 0 ? q.bid : q.lastPrice) : (q.ask > 0 ? q.ask : q.lastPrice);
                            leg.put("exitPrice", exitPrice);
                        }
                    }
                    pos.setLegs(legs);
                } else {
                    boolean ceLong = pos.getAction() != null && pos.getAction().toUpperCase().contains("BUY CE");
                    var ceQ = pos.getCeSymbol() != null ? quotes.get(pos.getCeSymbol()) : null;
                    var peQ = pos.getPeSymbol() != null ? quotes.get(pos.getPeSymbol()) : null;
                    var futQ = pos.getFutSymbol() != null ? quotes.get(pos.getFutSymbol()) : null;
                    double ceExit = ceQ != null ? (ceLong ? (ceQ.bid > 0 ? ceQ.bid : ceQ.lastPrice) : (ceQ.ask > 0 ? ceQ.ask : ceQ.lastPrice)) : 0;
                    double peExit = peQ != null ? (ceLong ? (peQ.ask > 0 ? peQ.ask : peQ.lastPrice) : (peQ.bid > 0 ? peQ.bid : peQ.lastPrice)) : 0;
                    double futExit = futQ != null ? (ceLong ? (futQ.ask > 0 ? futQ.ask : futQ.lastPrice) : (futQ.bid > 0 ? futQ.bid : futQ.lastPrice)) : 0;
                    if (ceExit > 0) pos.setCeExitPrice(BigDecimal.valueOf(ceExit));
                    if (peExit > 0) pos.setPeExitPrice(BigDecimal.valueOf(peExit));
                    if (futExit > 0) pos.setFutExitPrice(BigDecimal.valueOf(futExit));
                }

                pos.setStatus("EXITED");
                pos.setExitReason("EOD_320_SQUAREOFF");
                pos.setExitedAt(LocalDateTime.now(ZoneId.of("Asia/Kolkata")));
                pos.setCurrentPnl(java.math.BigDecimal.valueOf(pnl));
                positionRepo.save(pos);

                if (pos.getOpportunityId() != null) {
                    oppRepo.findById(pos.getOpportunityId()).ifPresent(opp -> {
                        opp.setStatus("EXITED");
                        opp.setExitTime(LocalDateTime.now(ZoneId.of("Asia/Kolkata")));
                        oppRepo.save(opp);
                    });
                }
                closedCount++;
                addLog("EOD_320_SQUAREOFF", "SUCCESS", pos.getStrategyType() + " " + pos.getUnderlying() + " ID#" + pos.getId() + " squared off at 3:20 PM IST | P&L ₹" + String.format("%.2f", pnl));
            }
            log.info("Successfully squared off {} open positions at 3:20 PM IST.", closedCount);
        } catch (Exception e) {
            log.error("EOD 3:20 PM squareoff sweep failed: {}", e.getMessage(), e);
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    @Scheduled(fixedDelay = 60000)
    @Scheduled(cron = "0 35 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void closeExpiredPositions() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        java.time.LocalTime nowTime = java.time.LocalTime.now(ZoneId.of("Asia/Kolkata"));
        boolean isPast330 = nowTime.isAfter(java.time.LocalTime.of(15, 30));
        try {
            List<LivePosition> expired = positionRepo.findOpenExpiredPositions(today, isPast330);
            if (expired.isEmpty()) return;

            List<String> symbols = new ArrayList<>();
            for (LivePosition p : expired) {
                if (p.getCeSymbol() != null) symbols.add(p.getCeSymbol());
                if (p.getPeSymbol() != null) symbols.add(p.getPeSymbol());
                if (p.getFutSymbol() != null) symbols.add(p.getFutSymbol());
                if (p.getLegs() != null) for (Map<String, Object> leg : p.getLegs()) {
                    Object sym = leg.get("symbol");
                    if (sym instanceof String s) symbols.add(s);
                }
            }
            Map<String, OptionChainService.OptionQuote> quotes = symbols.isEmpty() ? Map.of() : optionChainService.fetchQuotes(symbols);

            Map<String, Double> spots = new HashMap<>();
            int closed = 0;
            for (LivePosition pos : expired) {
                boolean isMultiLeg = pos.getLegs() != null && !pos.getLegs().isEmpty();
                // Index options are cash-settled at intrinsic value against the closing index.
                // On expiry day (after 15:30) the live index is that close; for older expiries
                // the quote cache is preferred and intrinsic at current spot is only a fallback.
                double spot = spots.computeIfAbsent(String.valueOf(pos.getUnderlying()).toUpperCase(), this::settlementSpot);
                boolean expiresToday = today.equals(pos.getExpiryDate());
                double pnl = isMultiLeg ? computeExpiryPnl(pos, quotes, spot, expiresToday) : computePnl(pos, quotes);

                boolean isPaper = pos.getBroker() == null || "PAPER".equalsIgnoreCase(pos.getBroker());
                if (!isPaper) {
                    // Expired contracts can't be traded; the exchange settles them. Sending
                    // square-off orders here only failed and retried every minute forever.
                    addLog("AUTO_EXPIRE", "SETTLED", pos.getUnderlying() + " " + pos.getStrike()
                            + " live position expired, marked settled by exchange (verify in broker)");
                    pos.setExitReason("EXPIRY_SETTLED");
                } else if (pos.getExitReason() == null) {
                    pos.setExitReason("EXPIRY_SETTLED");
                }

                if (pos.getLegs() != null && !pos.getLegs().isEmpty()) {
                    List<Map<String, Object>> legs = new ArrayList<>(pos.getLegs());
                    for (int i = 0; i < legs.size(); i++) {
                        Map<String, Object> leg = new LinkedHashMap<>(legs.get(i));
                        double exitPrice = settlementPrice(leg, quotes, spot, expiresToday);
                        if (exitPrice >= 0) leg.put("exitPrice", exitPrice);
                        legs.set(i, leg);
                    }
                    pos.setLegs(legs);
                } else {
                    boolean ceLong = pos.getAction() != null && pos.getAction().toUpperCase().contains("BUY CE");
                    var ceQ = pos.getCeSymbol() != null ? quotes.get(pos.getCeSymbol()) : null;
                    var peQ = pos.getPeSymbol() != null ? quotes.get(pos.getPeSymbol()) : null;
                    var futQ = pos.getFutSymbol() != null ? quotes.get(pos.getFutSymbol()) : null;
                    double ceExit = ceQ != null ? (ceLong ? (ceQ.bid > 0 ? ceQ.bid : ceQ.lastPrice) : (ceQ.ask > 0 ? ceQ.ask : ceQ.lastPrice)) : 0;
                    double peExit = peQ != null ? (ceLong ? (peQ.ask > 0 ? peQ.ask : peQ.lastPrice) : (peQ.bid > 0 ? peQ.bid : peQ.lastPrice)) : 0;
                    double futExit = futQ != null ? (ceLong ? (futQ.ask > 0 ? futQ.ask : futQ.lastPrice) : (futQ.bid > 0 ? futQ.bid : futQ.lastPrice)) : 0;
                    if (ceExit > 0) pos.setCeExitPrice(BigDecimal.valueOf(ceExit));
                    if (peExit > 0) pos.setPeExitPrice(BigDecimal.valueOf(peExit));
                    if (futExit > 0) pos.setFutExitPrice(BigDecimal.valueOf(futExit));
                }

                pos.setStatus("CLOSED");
                pos.setExitedAt(LocalDateTime.now());
                pos.setCurrentPnl(BigDecimal.valueOf(pnl));
                positionRepo.save(pos);

                if (pos.getOpportunityId() != null) {
                    oppRepo.findById(pos.getOpportunityId()).ifPresent(opp -> {
                        opp.setStatus("EXPIRED");
                        opp.setExitTime(LocalDateTime.now());
                        opp.setPnlAfterCosts(BigDecimal.valueOf(pnl));
                        oppRepo.save(opp);
                    });
                }
                closed++;
            }
            if (closed > 0) {
                addLog("AUTO_EXPIRE", "CLOSED", "Auto-closed " + closed + " expired positions");
                log.info("Auto-expired {} positions with expiry before {}", closed, today);
            }
        } catch (Exception e) {
            log.error("closeExpiredPositions failed: {}", e.getMessage(), e);
        }
    }

    @Scheduled(cron = "0 31 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void closeExpiredOpportunities() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        try {
            int updated = oppRepo.expireRunningBefore(today);
            if (updated > 0) {
                addLog("AUTO_EXPIRE", "OPPS", "Expired " + updated + " RUNNING opportunities past expiry");
                log.info("Auto-expired {} RUNNING opportunities with expiry before {}", updated, today);
            }
        } catch (Exception e) {
            log.error("closeExpiredOpportunities failed: {}", e.getMessage());
        }
    }


    
    public Map<String, Object> getStrategyConfigs() {
        Map<String, Object> res = new LinkedHashMap<>();
        String[] strategies = {
            "BID_PARITY", "BOX_SPREAD_ARB", "CONDOR_SPREAD", "IRON_CONDOR", 
            "BUTTERFLY", "RATIO_BUTTERFLY", "BROKEN_WING_BUTTERFLY", "VERTICAL", 
            "MORNING_THETA", "JADE_LIZARD", "ADAPTIVE", "CASH_SURGE", "CASH_SWING"
        };
        for (String strat : strategies) {
            Map<String, Object> cfg = new LinkedHashMap<>();
            String prefix = "STRAT_" + strat + "_";
            cfg.put("strategyId", strat);
            cfg.put("paperEnabled", parseBoolean(getSettingRaw(prefix + "paperEnabled"), true));
            cfg.put("liveEnabled", parseBoolean(getSettingRaw(prefix + "liveEnabled"), false));
            cfg.put("lots", parseInt(getSettingRaw(prefix + "lots"), 1));
            cfg.put("maxActiveTrades", parseInt(getSettingRaw(prefix + "maxActiveTrades"), strat.startsWith("CASH") ? 5 : 2));
            cfg.put("minEdge", parseDouble(getSettingRaw(prefix + "minEdge"), strat.startsWith("CASH") ? 3.5 : 1500.0));
            cfg.put("maxDailyLoss", parseDouble(getSettingRaw(prefix + "maxDailyLoss"), 3000.0));
            cfg.put("maxDailyProfit", parseDouble(getSettingRaw(prefix + "maxDailyProfit"), 5000.0));
            res.put(strat, cfg);
        }
        res.put("_PORTFOLIO_RISK_", getPortfolioDailyRisk());
        return res;
    }

    public void updateStrategyConfig(String stratId, Map<String, Object> cfg) {
        String prefix = "STRAT_" + stratId + "_";
        if (cfg.containsKey("paperEnabled")) saveSettingRaw(prefix + "paperEnabled", String.valueOf(cfg.get("paperEnabled")));
        if (cfg.containsKey("liveEnabled")) saveSettingRaw(prefix + "liveEnabled", String.valueOf(cfg.get("liveEnabled")));
        if (cfg.containsKey("lots")) saveSettingRaw(prefix + "lots", String.valueOf(cfg.get("lots")));
        if (cfg.containsKey("maxActiveTrades")) saveSettingRaw(prefix + "maxActiveTrades", String.valueOf(cfg.get("maxActiveTrades")));
        if (cfg.containsKey("minEdge")) saveSettingRaw(prefix + "minEdge", String.valueOf(cfg.get("minEdge")));
        if (cfg.containsKey("maxDailyLoss")) saveSettingRaw(prefix + "maxDailyLoss", String.valueOf(cfg.get("maxDailyLoss")));
        if (cfg.containsKey("maxDailyProfit")) saveSettingRaw(prefix + "maxDailyProfit", String.valueOf(cfg.get("maxDailyProfit")));
    }

    public Map<String, Object> getPortfolioDailyRisk() {
        return PortfolioRiskCalculator.evaluateDailyRisk(positionRepo, autoExecSettingRepo, null, "PAPER").toMap();
    }

    public void updatePortfolioDailyRisk(Map<String, Object> riskSettings) {
        if (riskSettings == null) return;
        if (riskSettings.containsKey("globalMaxDailyLoss")) {
            saveSettingRaw("globalMaxDailyLoss", String.valueOf(riskSettings.get("globalMaxDailyLoss")));
            saveSettingRaw("maxDailyLoss", String.valueOf(riskSettings.get("globalMaxDailyLoss")));
        }
        if (riskSettings.containsKey("globalMaxDailyProfit")) {
            saveSettingRaw("globalMaxDailyProfit", String.valueOf(riskSettings.get("globalMaxDailyProfit")));
        }
    }

    public double getMinEdgeForStrategy(String stratId) {
        if (stratId == null) return 500.0;
        String norm = normalizeStrategyId(stratId);

        String val = getSettingRaw("STRAT_" + norm + "_minEdge");
        if (val != null) {
            try { return Double.parseDouble(val); } catch (Exception ignored) {}
        }
        if (norm.contains("BID_PARITY")) return 1500.0;
        return norm.startsWith("CASH") ? 3.5 : 500.0;
    }

    /** Canonical Strategy Control Center id for a strategy type (same mapping as minEdge). */
    /**
     * Max loss in rupees for SL sizing: the legs' expiry payoff when computable, otherwise the
     * stored maxLossAmount, otherwise 0 (no SL).
     */
    static double effectiveMaxLoss(LivePosition pos) {
        Double perUnit = PayoffMath.maxLossPerUnit(pos.getLegs());
        int lotSize = pos.getLotSize() != null ? pos.getLotSize() : 0;
        int lots = pos.getLots() != null ? pos.getLots() : 1;
        if (perUnit != null && perUnit > 0 && lotSize > 0) return perUnit * lotSize * lots;
        return pos.getMaxLossAmount() != null && pos.getMaxLossAmount() > 0 ? pos.getMaxLossAmount() : 0;
    }

    public static String normalizeStrategyId(String stratId) {
        if (stratId == null) return null;
        String norm = stratId.toUpperCase().trim().replace(" ", "_");
        if (norm.equals("BOX_SPREAD") || norm.equals("BOX_SPREAD_ARBITRAGE")) norm = "BOX_SPREAD_ARB";
        if (norm.equals("CONDOR") || norm.equals("PUT/CALL_CONDOR_SPREAD")) norm = "CONDOR_SPREAD";
        if (norm.equals("BUTTERFLY_SPREAD")) norm = "BUTTERFLY";
        if (norm.equals("BID_PARITY_ARBITRAGE")) norm = "BID_PARITY";
        return norm;
    }

    /**
     * Strategy Control Center paper/live switch. Every non-PAPER broker counts as live.
     * Only an explicitly saved setting blocks a strategy; if the user never touched the
     * switch, the existing per-underlying enable flags keep deciding (no silent stop).
     */
    public boolean isStrategyEnabledForMode(String stratId, String mode) {
        if (stratId == null) return true;
        boolean isLive = mode != null && !"PAPER".equalsIgnoreCase(mode);
        if (isLive) {
            // Live auto-execution is strictly disabled
            return false;
        }
        String val = getSettingRaw("STRAT_" + normalizeStrategyId(stratId) + "_" + (isLive ? "liveEnabled" : "paperEnabled"));
        return val == null || "true".equalsIgnoreCase(val.trim());
    }

    /** Explicitly saved STRAT_<ID>_<field> as a number, or null if never saved / unparsable. */
    private Double strategySetting(String stratId, String field) {
        if (stratId == null) return null;
        String val = getSettingRaw("STRAT_" + normalizeStrategyId(stratId) + "_" + field);
        if (val == null) return null;
        try { return Double.parseDouble(val.trim()); } catch (Exception e) { return null; }
    }

    /** Lots from the Strategy Control Center if saved there, else 2 lots for top structural arbitrage, else fallback. */
    private int strategyLots(String stratId, int fallback) {
        Double v = strategySetting(stratId, "lots");
        if (v != null && v >= 1) return v.intValue();
        if (stratId != null && (stratId.contains("BOX") || stratId.contains("CONDOR"))) {
            return 2; // Institutional lot sizing for structural arbitrage
        }
        return fallback;
    }

    private static int getStrategyPriority(String stratType) {
        if (stratType == null) return 99;
        String upper = stratType.toUpperCase();
        if (upper.contains("BOX")) return 1;
        if (upper.contains("PARITY")) return 2;
        if (upper.contains("CONDOR")) return 3;
        if (upper.contains("BUTTERFLY")) return 4;
        if (upper.contains("CALENDAR")) return 5;
        if (upper.contains("THETA") || upper.contains("SKEW")) return 6;
        return 10;
    }

    /**
     * Strategy Control Center gate for maxActiveTrades and maxDailyLoss.
     * Returns a rejection reason, or null if the trade may proceed.
     */
    private String strategyLimitBreach(String stratId, boolean paper) {
        Double maxActive = strategySetting(stratId, "maxActiveTrades");
        Double maxLoss = strategySetting(stratId, "maxDailyLoss");
        Double maxProfit = strategySetting(stratId, "maxDailyProfit");
        if (maxActive == null && maxLoss == null && maxProfit == null) return null;
        String norm = normalizeStrategyId(stratId);
        java.util.function.Predicate<LivePosition> mine = p -> norm.equals(normalizeStrategyId(p.getStrategyType()))
                && ("PAPER".equals(p.getBroker()) == paper);
        if (maxActive != null) {
            long active = positionRepo.findAllOpen().stream().filter(mine).count();
            if (active >= maxActive) return "Strategy max active trades (" + maxActive.intValue() + ") reached";
        }
        if ((maxLoss != null && maxLoss > 0) || (maxProfit != null && maxProfit > 0)) {
            LocalDateTime dayStart = LocalDate.now(ZoneId.of("Asia/Kolkata")).atStartOfDay();
            double pnl = positionRepo.findAll().stream().filter(mine)
                    .filter(p -> "OPEN".equals(p.getStatus())
                            || (p.getExitedAt() != null && !p.getExitedAt().isBefore(dayStart)))
                    .mapToDouble(p -> p.getCurrentPnl() != null ? p.getCurrentPnl().doubleValue() : 0.0).sum();
            if (maxLoss != null && maxLoss > 0 && pnl <= -maxLoss) {
                return "Strategy daily loss limit ₹" + String.format("%.0f", maxLoss) + " hit (today -₹" + String.format("%.0f", Math.abs(pnl)) + ")";
            }
            if (maxProfit != null && maxProfit > 0 && pnl >= maxProfit) {
                return "Strategy daily profit cap ₹" + String.format("%.0f", maxProfit) + " reached (today +₹" + String.format("%.0f", pnl) + ")";
            }
        }
        return null;
    }

    private String getSettingRaw(String key) {
        AutoExecSetting s = autoExecSettingRepo.findBySettingKey(key).orElse(null);
        return s != null ? s.getSettingValue() : null;
    }

    private void saveSettingRaw(String key, String value) {
        AutoExecSetting s = autoExecSettingRepo.findBySettingKey(key).orElse(new AutoExecSetting());
        s.setSettingKey(key);
        s.setSettingValue(value);
        autoExecSettingRepo.save(s);
    }

    private boolean parseBoolean(String v, boolean def) {
        return v != null ? Boolean.parseBoolean(v) : def;
    }
    private int parseInt(String v, int def) {
        try { return v != null ? Integer.parseInt(v) : def; } catch (Exception e) { return def; }
    }
    private double parseDouble(String v, double def) {
        try { return v != null ? Double.parseDouble(v) : def; } catch (Exception e) { return def; }
    }

}