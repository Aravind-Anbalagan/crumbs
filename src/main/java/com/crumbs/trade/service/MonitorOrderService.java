package com.crumbs.trade.service;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.angelbroking.smartapi.smartstream.models.ExchangeType;
import com.angelbroking.smartapi.utils.Constants;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.Token;
import com.crumbs.trade.entity.Orders;
import com.crumbs.trade.entity.RiskConfiguration;
import com.crumbs.trade.repo.OrderRepository;
import com.crumbs.trade.repo.RiskConfigurationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorOrderService {

    private static final String STATUS_CLOSED = "CLOSED";
    private static final String PHASE_EXIT = "EXIT";
    private static final String PHASE_EXIT_IN_PROGRESS = "EXIT_IN_PROGRESS";
    private static final String PHASE_ENTRY = "ENTRY";
    private static final String SMART_RISK_ACTIVE = "Y";
    private static final String PAPER_ORDER_ID_MARKER = "1";
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final long PEAK_DB_PERSIST_INTERVAL_MS = 15_000;

    private final OrderRepository ordersRepository;
    private final RiskConfigurationRepository riskConfigRepository;
    private final AngelOneService angelOneService;
    private final AngelWebSocketService webSocketService;
    private final AngelOne angelOne;
    private final TelegramService telegramService;

    private final Map<Long, BigDecimal> liveUiCachePnL = new ConcurrentHashMap<>();
    private final Map<Long, BigDecimal> liveUiCacheLtp = new ConcurrentHashMap<>();
    private final Map<Long, BigDecimal> liveUiCachePeakProfit = new ConcurrentHashMap<>();
    private final Map<Long, BigDecimal> liveUiCachePeakLoss = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastPeakDbPersistTime = new ConcurrentHashMap<>();

    private final Map<String, BigDecimal> highWaterMarks = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> activeTrailingFloors = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> lastPnlSnapshot = new ConcurrentHashMap<>();
    private final Map<String, Integer> panicStreak = new ConcurrentHashMap<>();
    private final Map<Long, BigDecimal> reconciledEntryPriceCache = new ConcurrentHashMap<>();
    private final Map<String, Integer> trailingFloorHoldCounter = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> pendingTrailingFloors = new ConcurrentHashMap<>();

    // Debounce state to prevent spamming Angel One API rate limits
    private volatile JSONArray cachedTradeBook = null;
    private volatile long lastTradeBookFetchTime = 0;

    /**
     * Legs whose exit order outcome could not be determined (timeout AND order-book check failed).
     * They are skipped by closeGroup until the app restarts, so an exit that may already be live
     * is never sent a second time. Check the Angel One order book manually for these legs.
     */
    private final Set<Long> exitStatusUnknownLegs = ConcurrentHashMap.newKeySet();

    public Map<Long, BigDecimal> getLivePnLForUI() {
        return liveUiCachePnL;
    }

    public Map<Long, BigDecimal> getLiveLtpForUI() {
        return liveUiCacheLtp;
    }

    public Map<Long, BigDecimal> getLivePeakProfitForUI() {
        return liveUiCachePeakProfit;
    }

    public Map<Long, BigDecimal> getLivePeakLossForUI() {
        return liveUiCachePeakLoss;
    }

    /**
     * Public method to force an immediate exit (e.g., EOD Square-Off or Trend Exit)
     * Bypasses risk limit checks and directly liquidates via the core API engine.
     */
    public boolean forceExit(List<Orders> groupLegs, String strategyKey, String exitReason) {
        if (groupLegs == null || groupLegs.isEmpty()) {
            return false;
        }
        RiskConfiguration config = riskConfigRepository.findById(strategyKey).orElse(null);

        BigDecimal groupPnL = BigDecimal.ZERO;
        SmartConnect backupConnection = null;

        for (Orders leg : groupLegs) {
            // If the cache is empty (fast-loop triggered exit), force fetch the live price
            if (!liveUiCachePnL.containsKey(leg.getId()) && leg.getAskPrice() != null) {
                try {
                    ExchangeType exType = mapExchangeToType(leg.getExchange());
                    BigDecimal ltp = null;

                    if (exType != null) {
                        ltp = webSocketService.getLatestLTP(exType, leg.getToken());
                    }

                    // ✅ FALLBACK FIX: Crucial for Paper Trades to secure accurate pricing if websocket misses it
                    if (ltp == null || ltp.compareTo(BigDecimal.ZERO) <= 0) {
                        if (backupConnection == null) {
                            try { backupConnection = angelOne.signIn(); } catch (Exception ignored) {}
                        }
                        if (backupConnection != null) {
                            ltp = angelOneService.getcurrentPrice(backupConnection, leg.getExchange(), leg.getSymbol(), leg.getToken());
                        }
                    }

                    if (ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0) {
                        boolean isShort = isShortPosition(leg, config);
                        BigDecimal pointsDiff = isShort
                                ? leg.getAskPrice().subtract(ltp)
                                : ltp.subtract(leg.getAskPrice());
                        BigDecimal fastLegPnL = pointsDiff.multiply(BigDecimal.valueOf(getEffectiveQuantity(leg)));
                        liveUiCacheLtp.put(leg.getId(), ltp);
                        liveUiCachePnL.put(leg.getId(), fastLegPnL);
                        updateLegPeakMtm(leg, fastLegPnL);
                    }
                } catch (Exception e) {
                    log.error("⚠️ Failed to instantly fetch LTP for fast-exit paper trade: {}", e.getMessage());
                }
            }
            groupPnL = groupPnL.add(liveUiCachePnL.getOrDefault(leg.getId(), BigDecimal.ZERO));
        }

        // closeGroup automatically handles broker sign-in if connection is null, calculates PnL math, and saves
        return closeGroup(groupLegs, strategyKey, exitReason, groupPnL, backupConnection, config);
    }

    /**
     * Safely fetches the Trade Book with a 2-second debounce to protect API limits.
     * Parses raw JSON to eliminate SDK casting discrepancies across versions.
     */
    private JSONArray getTradeBookDebounced(SmartConnect connection) {
        long now = System.currentTimeMillis();
        if (now - lastTradeBookFetchTime > 2000) {
            synchronized (this) {
                if (System.currentTimeMillis() - lastTradeBookFetchTime > 2000) {
                    try {
                        JSONObject response = connection.getTrades();
                        if (response != null && response.optBoolean("status", false)) {
                            JSONArray data = response.optJSONArray("data");
                            cachedTradeBook = data != null ? data : new JSONArray();
                            lastTradeBookFetchTime = System.currentTimeMillis();
                        }
                    } catch (Exception e) {
                        log.error("❌ Failed to fetch Trade Book: {}", e.getMessage());
                    }
                }
            }
        }
        return cachedTradeBook;
    }

    public boolean evaluateAndClose(List<Orders> groupLegs, String strategyKey, SmartConnect connection) {
        if (groupLegs == null || groupLegs.isEmpty()) {
            return false;
        }

        RiskConfiguration config = riskConfigRepository.findById(strategyKey).orElse(null);

        boolean hasLiveLeg = groupLegs.stream().anyMatch(this::isLiveTrade);
        SmartConnect activeConnection = connection;
        if (hasLiveLeg && activeConnection == null) {
            try {
                activeConnection = angelOne.signIn();
            } catch (Exception e) {
                log.error("❌ [MONITOR] Broker auth failed for {}: {}", strategyKey, e.getMessage());
            }
        }

        BigDecimal combinedGroupPnL = BigDecimal.ZERO;
        boolean allLegsPriced = true;

        for (Orders leg : groupLegs) {
            BigDecimal legPnL = null;
            boolean legPriced = false;
            try {
                BigDecimal currentLtp = BigDecimal.ZERO;
                ExchangeType exchangeType = mapExchangeToType(leg.getExchange());

                if (leg.getToken() == null || leg.getToken().isBlank()) {
                    log.error("❌ [MONITOR] Leg {} has NO TOKEN — cannot price.", leg.getId());
                } else if (exchangeType != null) {
                    webSocketService.subscribe(exchangeType, leg.getToken());
                    currentLtp = webSocketService.getLatestLTP(exchangeType, leg.getToken());
                }

                if (currentLtp == null || currentLtp.compareTo(BigDecimal.ZERO) == 0) {
                    if (activeConnection == null) {
                        try { activeConnection = angelOne.signIn(); } catch (Exception ignored) {}
                    }
                    if (activeConnection != null) {
                        currentLtp = angelOneService.getcurrentPrice(activeConnection, leg.getExchange(), leg.getSymbol(), leg.getToken());
                    }
                }

                // Resolves the true unblended broker execution price from TradeBook
                BigDecimal entryPrice = isLiveTrade(leg)
                        ? resolveLiveEntryPrice(leg, activeConnection)
                        : leg.getAskPrice();

                if (currentLtp != null && currentLtp.compareTo(BigDecimal.ZERO) > 0
                        && entryPrice != null && entryPrice.compareTo(BigDecimal.ZERO) > 0) {
                    boolean isShort = isShortPosition(leg, config);
                    liveUiCacheLtp.put(leg.getId(), currentLtp);

                    // DYNAMIC PNL MATHEMATICS FOR BUYERS AND SELLERS
                    BigDecimal pointsDiff = isShort
                            ? entryPrice.subtract(currentLtp)   // SHORT PNL: Entry - Current
                            : currentLtp.subtract(entryPrice);  // LONG PNL: Current - Entry
                    legPnL = pointsDiff.multiply(BigDecimal.valueOf(getEffectiveQuantity(leg)));
                    legPriced = true;

                    // ✅ Only update peaks when LTP and Entry Price are genuinely valid
                    updateLegPeakMtm(leg, legPnL);
                } else {
                    allLegsPriced = false;
                }
            } catch (Exception e) {
                log.error("❌ [MONITOR] PnL calc failed for {}: {}", leg.getSymbol(), e.getMessage());
                allLegsPriced = false;
            }

            if (legPriced && legPnL != null) {
                liveUiCachePnL.put(leg.getId(), legPnL);
                combinedGroupPnL = combinedGroupPnL.add(legPnL);
            } else {
                // Keep last known valid PnL so a single missed tick does not zero out UI or skew portfolio peaks
                combinedGroupPnL = combinedGroupPnL.add(liveUiCachePnL.getOrDefault(leg.getId(), BigDecimal.ZERO));
            }
        }

        // MASTER TOGGLE: IF FLAG IS 'N', TURN OFF ALL RISK FUNCTIONS
        if (config == null || !SMART_RISK_ACTIVE.equalsIgnoreCase(config.getSmartRiskFlag())) {
            return false;
        }

        Orders primaryLeg = groupLegs.get(0);
        BigDecimal totalQuantity = groupLegs.stream()
                .map(this::getEffectiveQuantity).map(BigDecimal::valueOf)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal maxLossThreshold = config.getMaxLossLimit();
        BigDecimal targetProfitThreshold = config.getTargetProfit();

        if (maxLossThreshold == null && primaryLeg.getSl() != null && primaryLeg.getSl().compareTo(BigDecimal.ZERO) > 0) {
            maxLossThreshold = primaryLeg.getSl().multiply(totalQuantity).negate();
        }
        if (targetProfitThreshold == null && primaryLeg.getTarget() != null && primaryLeg.getTarget().compareTo(BigDecimal.ZERO) > 0) {
            targetProfitThreshold = primaryLeg.getTarget().multiply(totalQuantity);
        }

        if (maxLossThreshold != null) {
            BigDecimal absoluteMaxLoss = maxLossThreshold.abs().negate();
            if (combinedGroupPnL.compareTo(absoluteMaxLoss) <= 0) {
                return closeGroup(groupLegs, strategyKey, "HARD_MAX_LOSS_BREACHED", combinedGroupPnL, activeConnection, config);
            }
        }

        if (targetProfitThreshold != null && targetProfitThreshold.compareTo(BigDecimal.ZERO) > 0) {
            if (combinedGroupPnL.compareTo(targetProfitThreshold) >= 0) {
                return closeGroup(groupLegs, strategyKey, "FIXED_TARGET_PROFIT_HIT", combinedGroupPnL, activeConnection, config);
            }
        }

        BigDecimal velocityDrop = config.getVelocityPanicDrop();
        if (velocityDrop != null && velocityDrop.compareTo(BigDecimal.ZERO) > 0) {
            if (!allLegsPriced) {
                log.debug("⚠️ [MONITOR] {} | Skipping velocity check this tick.", strategyKey);
            } else {
                BigDecimal lastPnl = lastPnlSnapshot.get(strategyKey);
                if (lastPnl != null) {
                    BigDecimal drop = lastPnl.subtract(combinedGroupPnL);
                    if (drop.compareTo(velocityDrop) >= 0) {
                        int streak = panicStreak.merge(strategyKey, 1, Integer::sum);
                        if (streak >= 2) {
                            panicStreak.remove(strategyKey);
                            lastPnlSnapshot.remove(strategyKey);
                            return closeGroup(groupLegs, strategyKey, "VELOCITY_PANIC_DROP_BREACHED", combinedGroupPnL, activeConnection, config);
                        }
                    } else {
                        panicStreak.remove(strategyKey);
                    }
                }
                lastPnlSnapshot.put(strategyKey, combinedGroupPnL);
            }
        }

        BigDecimal peakPnL = highWaterMarks.get(strategyKey);
        if (peakPnL == null) {
            peakPnL = config.getCurrentPeakPnl() != null ? config.getCurrentPeakPnl() : combinedGroupPnL;
            highWaterMarks.put(strategyKey, peakPnL);
        }

        if (combinedGroupPnL.compareTo(peakPnL) > 0) {
            peakPnL = combinedGroupPnL;
            highWaterMarks.put(strategyKey, peakPnL);
            config.setCurrentPeakPnl(peakPnL);
            riskConfigRepository.save(config);
        }

        if (targetProfitThreshold != null && config.getMilestonePercent() != null && config.getBreakevenFloor() != null) {
            BigDecimal milestoneActivation = targetProfitThreshold.multiply(config.getMilestonePercent());
            if (peakPnL.compareTo(milestoneActivation) >= 0) {
                if (combinedGroupPnL.compareTo(config.getBreakevenFloor()) <= 0) {
                    return closeGroup(groupLegs, strategyKey, "MILESTONE_PROFIT_PROTECTION_TRIGGERED", combinedGroupPnL, activeConnection, config);
                }
            }
        }

        BigDecimal activation = config.getTrailingActivation();
        BigDecimal drawdownPct = config.getTrailingDrawdownPct();

        if (activation != null && drawdownPct != null && peakPnL.compareTo(activation) >= 0) {
            BigDecimal allowedDrop = peakPnL.multiply(drawdownPct);
            BigDecimal calculatedDynamicFloor = peakPnL.subtract(allowedDrop);

            BigDecimal existingFloor = activeTrailingFloors.get(strategyKey);
            if (existingFloor == null && config.getCurrentTrailingFloor() != null) {
                existingFloor = config.getCurrentTrailingFloor();
                activeTrailingFloors.put(strategyKey, existingFloor);
            }

            // Check if the newly calculated floor is higher than our safely locked-in floor
            if (existingFloor == null || calculatedDynamicFloor.compareTo(existingFloor) > 0) {
                BigDecimal pending = pendingTrailingFloors.get(strategyKey);

                // If the pending floor is basically the same (within ₹5 to account for micro LTP jitter)
                if (pending != null && calculatedDynamicFloor.subtract(pending).abs().intValue() < 5) {
                    int holdCount = trailingFloorHoldCounter.merge(strategyKey, 1, Integer::sum);

                    if (holdCount >= 3) {
                        activeTrailingFloors.put(strategyKey, calculatedDynamicFloor);
                        config.setCurrentTrailingFloor(calculatedDynamicFloor);
                        riskConfigRepository.save(config);

                        trailingFloorHoldCounter.remove(strategyKey);
                        pendingTrailingFloors.remove(strategyKey);
                        log.info("🔒 [TRAILING STOP] Floor raised and locked at {} for {}", calculatedDynamicFloor, strategyKey);
                    }
                } else {
                    // New higher peak detected, start the 3-tick countdown
                    pendingTrailingFloors.put(strategyKey, calculatedDynamicFloor);
                    trailingFloorHoldCounter.put(strategyKey, 1);
                }
            } else {
                // Price dropped before locking in the new high, reset the counter
                trailingFloorHoldCounter.remove(strategyKey);
                pendingTrailingFloors.remove(strategyKey);
            }

            // Evaluate the breach against the safely locked-in floor ONLY
            BigDecimal lockedFloor = activeTrailingFloors.get(strategyKey);
            if (lockedFloor != null && combinedGroupPnL.compareTo(lockedFloor) <= 0) {
                return closeGroup(groupLegs, strategyKey, "RUBBER_BAND_MAX_DRAWDOWN_BREACHED", combinedGroupPnL, activeConnection, config);
            }
        }

        return false;
    }

    /**
     * Fetch TRUE execution price matching the exact orderID from the TRADE BOOK.
     * Automatically handles partial fills by calculating weighted average fill price.
     */
    private BigDecimal resolveLiveEntryPrice(Orders leg, SmartConnect connection) {
        BigDecimal cached = reconciledEntryPriceCache.get(leg.getId());
        if (cached != null) return cached;

        BigDecimal dbAskPrice = leg.getAskPrice();
        BigDecimal resolvedPrice = dbAskPrice != null ? dbAskPrice : BigDecimal.ZERO;

        if (connection == null || leg.getOrderid() == null) return resolvedPrice;

        try {
            JSONArray trades = getTradeBookDebounced(connection);
            if (trades != null && trades.length() > 0) {
                BigDecimal totalValue = BigDecimal.ZERO;
                int totalQty = 0;

                for (int i = 0; i < trades.length(); i++) {
                    JSONObject trade = trades.getJSONObject(i);
                    String tOrderId = trade.optString("orderid", trade.optString("order_id"));

                    if (leg.getOrderid().equals(tOrderId)) {
                        String priceStr = trade.optString("fillprice", trade.optString("average_price", trade.optString("averageprice", "0")));
                        String qtyStr = trade.optString("fillsize", trade.optString("quantity", "0"));

                        BigDecimal fillPrice = new BigDecimal(priceStr);
                        int fillQty = Integer.parseInt(qtyStr);

                        totalValue = totalValue.add(fillPrice.multiply(BigDecimal.valueOf(fillQty)));
                        totalQty += fillQty;
                    }
                }

                if (totalQty > 0) {
                    BigDecimal brokerPrice = totalValue.divide(BigDecimal.valueOf(totalQty), 2, RoundingMode.HALF_UP);

                    if (dbAskPrice == null || brokerPrice.compareTo(dbAskPrice) != 0) {
                        log.info("✅ [PNL-SYNC] Leg {} | DB AskPrice: {} -> Real Broker Fill (TradeBook): {}",
                                leg.getSymbol(), dbAskPrice, brokerPrice);
                        correctAskPriceInDb(leg, brokerPrice);
                    }
                    resolvedPrice = brokerPrice;
                    reconciledEntryPriceCache.put(leg.getId(), resolvedPrice);
                }
            }
        } catch (Exception e) {
            log.error("❌ [MONITOR] Could not reconcile entry price for leg {}: {}", leg.getId(), e.getMessage());
        }

        return resolvedPrice;
    }

    @Transactional
    public void correctAskPriceInDb(Orders leg, BigDecimal brokerPrice) {
        leg.setAskPrice(brokerPrice);
        ordersRepository.save(leg);
    }

    private boolean closeGroup(List<Orders> group, String strategyKey, String exitReason,
                               BigDecimal closurePnL, SmartConnect backupConnection, RiskConfiguration config) {

        log.warn("====================================================");
        log.warn("🛑 [MONITOR] STRATEGY LIQUIDATED: {}", strategyKey);
        log.warn("🛑 Reason     : {}", exitReason);
        log.warn("====================================================");

        SmartConnect connection = backupConnection;
        try {
            if (connection == null) connection = angelOne.signIn();
        } catch (Exception e) {
            log.error("❌ [MONITOR] Broker auth failed during close: {}", e.getMessage());
        }

        Map<Long, String> exitOrderIds = new HashMap<>();

        for (Orders leg : group) {
            // ✅ NEW: never send a second exit for a leg whose first exit outcome is unknown
            if (exitStatusUnknownLegs.contains(leg.getId())) {
                log.warn("⏭️ [MONITOR] Skipping {} — earlier exit order status UNKNOWN. Verify in Angel One order book.",
                        leg.getSymbol());
                continue;
            }

            leg.setTradePhase(PHASE_EXIT_IN_PROGRESS);
            ordersRepository.saveAndFlush(leg);

            boolean isLiveTrade = isLiveTrade(leg);
            boolean orderPlaced = !isLiveTrade;

            if (isLiveTrade && connection != null) {
                Token exitToken = new Token();
                exitToken.setSymbol(leg.getSymbol());
                exitToken.setToken(leg.getToken());
                exitToken.setExch_seg(leg.getExchange());
                // ✅ USES ACTUAL ORDER QUANTITY AS IS
                exitToken.setQuantity(leg.getQuantity());
                exitToken.setOrderType(Constants.ORDER_TYPE_MARKET);
                exitToken.setProductType(Constants.PRODUCT_CARRYFORWARD);
                exitToken.setVariety(Constants.VARIETY_NORMAL);

                boolean isShort = isShortPosition(leg, config);
                // DYNAMIC REVERSE EXECUTION: Short -> BUY, Long -> SELL
                exitToken.setTransactionType(isShort ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL);

                int attempt = 0;
                long backoff = 500;
                while (attempt < 3 && !orderPlaced) {
                    try {
                        Token response = angelOneService.placeOrder(connection, exitToken);
                        if (response != null && response.getOrderId() != null) {
                            log.info("   -> ✅ [MONITOR] Live leg exited | {} | OrderID: {}", leg.getSymbol(), response.getOrderId());
                            orderPlaced = true;
                            exitOrderIds.put(leg.getId(), response.getOrderId());
                        } else {
                            throw new SmartAPIException("Empty Order ID");
                        }
                    } catch (Exception | SmartAPIException e) {
                        // ✅ NEW: outcome unknown -> do NOT retry (could create a duplicate exit)
                        if (e instanceof AngelOneService.OrderStatusUnknownException) {
                            exitStatusUnknownLegs.add(leg.getId());
                            log.error("🚨 [MONITOR] Exit order status UNKNOWN for {} — NOT retrying. Check Angel One order book. {}",
                                    leg.getSymbol(), e.getMessage());
                            try {
                                telegramService.sendMessage("🚨 Exit order status UNKNOWN for " + leg.getSymbol()
                                        + ". Not retried. Check the Angel One order book NOW.");
                            } catch (Exception ignored) {}
                            break;
                        }
                        attempt++;
                        if (attempt >= 3) break;
                        try { Thread.sleep(backoff); backoff *= 2; } catch (InterruptedException ie) { break; }
                    }
                }
            }

            if (!orderPlaced) {
                leg.setTradePhase(PHASE_ENTRY);
                ordersRepository.saveAndFlush(leg);
                continue;
            }

            // Fallback Mathematical Exit (Used only if real broker sync fails or Paper Trade)
            BigDecimal finalLegPnL = liveUiCachePnL.getOrDefault(leg.getId(), BigDecimal.ZERO);
            BigDecimal calculatedExitPrice = leg.getAskPrice() != null ? leg.getAskPrice() : BigDecimal.ZERO;
            if (leg.getAskPrice() != null && leg.getQuantity() > 0) {
                // ✅ UPDATED: Uses effective quantity (10 instead of 100) for PnL per unit calculation
                BigDecimal qty = BigDecimal.valueOf(getEffectiveQuantity(leg));
                BigDecimal pnlPerUnit = finalLegPnL.divide(qty, 4, RoundingMode.HALF_UP);

                // MATHEMATICAL FALLBACK PERFECTED FOR BUYERS/SELLERS
                calculatedExitPrice = isShortPosition(leg, config)
                        ? leg.getAskPrice().subtract(pnlPerUnit) // Short: Entry - Profit = Lower Exit Price
                        : leg.getAskPrice().add(pnlPerUnit);     // Long: Entry + Profit = Higher Exit Price

                calculatedExitPrice = calculatedExitPrice.setScale(2, RoundingMode.HALF_UP);
            }

            BigDecimal cachedPeakProfit = liveUiCachePeakProfit.getOrDefault(leg.getId(), BigDecimal.ZERO);
            BigDecimal entityPeakProfit = leg.getPeakProfit() != null ? leg.getPeakProfit() : BigDecimal.ZERO;
            BigDecimal finalPeakProfit = cachedPeakProfit.max(entityPeakProfit)
                    .max(finalLegPnL)
                    .max(BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);

            BigDecimal cachedPeakLoss = liveUiCachePeakLoss.getOrDefault(leg.getId(), BigDecimal.ZERO);
            BigDecimal entityPeakLoss = leg.getPeakLoss() != null ? leg.getPeakLoss() : BigDecimal.ZERO;
            BigDecimal finalPeakLoss = cachedPeakLoss.min(entityPeakLoss)
                    .min(finalLegPnL)
                    .min(BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);

            leg.setActive(0);
            leg.setStatus(STATUS_CLOSED);
            leg.setTradePhase(PHASE_EXIT);
            leg.setClosedOn(LocalDateTime.now(MARKET_ZONE));
            leg.setExitReason(exitReason);
            leg.setPl(finalLegPnL);
            leg.setExitPrice(calculatedExitPrice);
            leg.setPeakProfit(finalPeakProfit);
            leg.setPeakLoss(finalPeakLoss);
        }

        // ---- POST-EXIT REAL BROKER RECONCILIATION VIA TRADE BOOK ----
        if (!exitOrderIds.isEmpty() && connection != null) {
            try {
                log.info("⏳ Waiting 1.5s for broker to fill exit market orders...");
                Thread.sleep(1500);

                lastTradeBookFetchTime = 0; // Force refresh
                JSONArray trades = getTradeBookDebounced(connection);

                if (trades != null && trades.length() > 0) {
                    for (Orders leg : group) {
                        String eOrderId = exitOrderIds.get(leg.getId());
                        if (eOrderId != null) {
                            BigDecimal totalExitValue = BigDecimal.ZERO;
                            int totalExitQty = 0;

                            for (int i = 0; i < trades.length(); i++) {
                                JSONObject trade = trades.getJSONObject(i);
                                String tOrderId = trade.optString("orderid", trade.optString("order_id"));

                                if (eOrderId.equals(tOrderId)) {
                                    String priceStr = trade.optString("fillprice", trade.optString("average_price", trade.optString("averageprice", "0")));
                                    String qtyStr = trade.optString("fillsize", trade.optString("quantity", "0"));

                                    BigDecimal fillPrice = new BigDecimal(priceStr);
                                    int fillQty = Integer.parseInt(qtyStr);

                                    totalExitValue = totalExitValue.add(fillPrice.multiply(BigDecimal.valueOf(fillQty)));
                                    totalExitQty += fillQty;
                                }
                            }

                            if (totalExitQty > 0) {
                                BigDecimal brokerExit = totalExitValue.divide(BigDecimal.valueOf(totalExitQty), 2, RoundingMode.HALF_UP);
                                leg.setExitPrice(brokerExit);

                                if (leg.getAskPrice() != null) {
                                    boolean isShort = isShortPosition(leg, config);

                                    BigDecimal realPointsDiff = isShort
                                            ? leg.getAskPrice().subtract(brokerExit)
                                            : brokerExit.subtract(leg.getAskPrice());

                                    // ✅ UPDATED: Uses effective quantity (10) for PnL calculation instead of actual quantity (100)
                                    BigDecimal realPnL = realPointsDiff.multiply(BigDecimal.valueOf(getEffectiveQuantity(leg)));

                                    leg.setPl(realPnL);
                                    BigDecimal existingPeakProfit = leg.getPeakProfit() != null ? leg.getPeakProfit() : BigDecimal.ZERO;
                                    BigDecimal existingPeakLoss = leg.getPeakLoss() != null ? leg.getPeakLoss() : BigDecimal.ZERO;
                                    leg.setPeakProfit(existingPeakProfit.max(realPnL).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP));
                                    leg.setPeakLoss(existingPeakLoss.min(realPnL).min(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP));

                                    log.info("🎯 [REAL-EXIT] Leg {} synced to broker exit: {} | True PnL: {}",
                                            leg.getSymbol(), brokerExit, realPnL);
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.error("❌ Failed real exit reconciliation: {}", e.getMessage());
            }
        }

        // FINAL DB SAVE AND TELEGRAM
        int closedCount = 0;
        BigDecimal totalRupeePnL = BigDecimal.ZERO;

        for (Orders leg : group) {
            if (STATUS_CLOSED.equals(leg.getStatus())) {
                ordersRepository.save(leg);

                // Clear live UI caches ONLY AFTER CLOSED status & final PnL/Peaks are persisted to DB
                liveUiCachePnL.remove(leg.getId());
                liveUiCacheLtp.remove(leg.getId());
                liveUiCachePeakProfit.remove(leg.getId());
                liveUiCachePeakLoss.remove(leg.getId());
                lastPeakDbPersistTime.remove(leg.getId());
                reconciledEntryPriceCache.remove(leg.getId());

                totalRupeePnL = totalRupeePnL.add(leg.getPl() != null ? leg.getPl() : BigDecimal.ZERO);
                closedCount++;

                // ✅ Auto-unsubscribe from WebSocket to prevent hitting the 1,000 token cap
                try {
                    ExchangeType exType = mapExchangeToType(leg.getExchange());
                    if (exType != null && leg.getToken() != null && !leg.getToken().isBlank()) {
                        webSocketService.unsubscribe(exType, leg.getToken());
                        log.info("🧹 Unsubscribed {} from WebSocket to free up connection pool.", leg.getSymbol());
                    }
                } catch (Exception e) {
                    log.warn("Failed to clean up websocket subscription for {}", leg.getSymbol());
                }
            }
        }

        highWaterMarks.remove(strategyKey);
        activeTrailingFloors.remove(strategyKey);
        lastPnlSnapshot.remove(strategyKey);
        panicStreak.remove(strategyKey);
        trailingFloorHoldCounter.remove(strategyKey);
        pendingTrailingFloors.remove(strategyKey);
        // Wipe the Risk Config in the database so the next trade starts fresh
        if (config != null) {
            config.setCurrentPeakPnl(null);
            config.setCurrentTrailingFloor(null);
            riskConfigRepository.save(config);
        }
        if (closedCount > 0) {
            String emoji = totalRupeePnL.signum() >= 0 ? "✅" : "❌";
            telegramService.sendMessage(String.format(
                    "%s **RISK EXIT [%s]**\nReason: %s\nPnL: **₹%.2f**\nLegs Closed: %d/%d",
                    emoji, strategyKey, exitReason, totalRupeePnL, closedCount, group.size()));
        }

        return closedCount > 0;
    }

    /**
     * Identifies paper trades so the engine safely skips live API executions.
     */
    private boolean isLiveTrade(Orders leg) {
        return leg.getOrderid() != null && !PAPER_ORDER_ID_MARKER.equals(leg.getOrderid());
    }

    /**
     * Safely identifies if an order is a Long (Buyer) or Short (Seller) position.
     * Prioritizes the Master Risk Configuration over everything else.
     */
    private boolean isShortPosition(Orders leg, RiskConfiguration config) {
        // Priority 1: The Master Risk Configuration is the absolute truth!
        if (config != null && config.getStrategyType() != null && !config.getStrategyType().isBlank()) {
            return "OPTION_SELL".equalsIgnoreCase(config.getStrategyType());
        }

        // Priority 2: Fallback to the strict database "type" written by the strategy engine
        if (leg.getType() != null && !leg.getType().isBlank()) {
            return "SELL".equalsIgnoreCase(leg.getType());
        }

        // Priority 3: Legacy catch-all
        if (leg.getSignal() != null && leg.getSignal().toUpperCase().contains("SHORT")) {
            return true;
        }

        return false; // Default to Long / Buyer
    }

    private ExchangeType mapExchangeToType(String exchange) {
        if (exchange == null) return null;
        switch (exchange.toUpperCase().trim()) {
            case "NFO": return ExchangeType.NSE_FO;
            case "MCX": return ExchangeType.MCX_FO;
            case "NSE": return ExchangeType.NSE_CM;
            case "BSE": return ExchangeType.BSE_CM;
            case "BFO": return ExchangeType.BSE_FO;
            default: return null;
        }
    }

    /**
     * Resolves the effective quantity for instruments with lot size discrepancies.
     * Automatically scales GOLDM down from 100 to 10 (or proportionally).
     */
    private int getEffectiveQuantity(Orders leg) {
        if (leg.getSymbol() != null && leg.getSymbol().toUpperCase().contains("GOLDM")) {
            if (leg.getQuantity() == 100) {
                return 10;
            } else if (leg.getQuantity() > 0 && leg.getQuantity() % 10 == 0) {
                return leg.getQuantity() / 10; // Proportional handling
            }
        }
        return leg.getQuantity();
    }

    /**
     * Updates intraday Peak MTM Profit (>= 0) and Peak MTM Loss (<= 0) for a priced leg.
     * Reconciles in-memory cache with DB values so throttled writes never drop or overwrite extremes.
     */
    private void updateLegPeakMtm(Orders leg, BigDecimal legPnL) {
        if (leg == null || leg.getId() == null || legPnL == null) return;

        Long legId = leg.getId();
        BigDecimal scaledPnl = legPnL.setScale(2, RoundingMode.HALF_UP);

        BigDecimal rawDbProfit = leg.getPeakProfit();
        BigDecimal rawDbLoss = leg.getPeakLoss();

        BigDecimal dbPeakProfit = rawDbProfit != null ? rawDbProfit : BigDecimal.ZERO;
        BigDecimal dbPeakLoss = rawDbLoss != null ? rawDbLoss : BigDecimal.ZERO;

        BigDecimal candidateProfit = dbPeakProfit.max(scaledPnl).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal candidateLoss = dbPeakLoss.min(scaledPnl).min(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        BigDecimal syncedPeakProfit = liveUiCachePeakProfit.merge(legId, candidateProfit, BigDecimal::max);
        BigDecimal syncedPeakLoss = liveUiCachePeakLoss.merge(legId, candidateLoss, BigDecimal::min);

        // Always keep both extremes synchronized on the entity before any potential DB save
        leg.setPeakProfit(syncedPeakProfit);
        leg.setPeakLoss(syncedPeakLoss);

        boolean dbOutOfSync =
                (rawDbProfit == null && syncedPeakProfit.compareTo(BigDecimal.ZERO) > 0)
                        || (rawDbProfit != null && rawDbProfit.compareTo(syncedPeakProfit) != 0)
                        || (rawDbLoss == null && syncedPeakLoss.compareTo(BigDecimal.ZERO) < 0)
                        || (rawDbLoss != null && rawDbLoss.compareTo(syncedPeakLoss) != 0);

        if (dbOutOfSync) {
            long now = System.currentTimeMillis();
            long lastSaved = lastPeakDbPersistTime.getOrDefault(legId, 0L);
            if (now - lastSaved >= PEAK_DB_PERSIST_INTERVAL_MS) {
                lastPeakDbPersistTime.put(legId, now);
                try {
                    ordersRepository.save(leg);
                } catch (Exception e) {
                    log.debug("Deferred peak MTM save for leg {}: {}", legId, e.getMessage());
                }
            }
        }
    }
}