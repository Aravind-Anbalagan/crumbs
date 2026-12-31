package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.smartstream.models.Depth;
import com.angelbroking.smartapi.smartstream.models.ExchangeType;
import com.angelbroking.smartapi.smartstream.models.LTP;
import com.angelbroking.smartapi.smartstream.models.Quote;
import com.angelbroking.smartapi.smartstream.models.SmartStreamError;
import com.angelbroking.smartapi.smartstream.models.SmartStreamSubsMode;
import com.angelbroking.smartapi.smartstream.models.SnapQuote;
import com.angelbroking.smartapi.smartstream.models.TokenID;
import com.angelbroking.smartapi.smartstream.ticker.SmartStreamListener;
import com.angelbroking.smartapi.smartstream.ticker.SmartStreamTicker;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.entity.Nifty;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.NiftyRepo;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.utility.ConditionalLogger;

import jakarta.annotation.PreDestroy;

@Service
public class AngelWebSocketService {

    private static final Logger baseLogger = LoggerFactory.getLogger(AngelWebSocketService.class);
    private final ConditionalLogger logger = new ConditionalLogger(baseLogger);

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime EQUITY_OPEN  = LocalTime.of(9, 15);
    private static final LocalTime EQUITY_CLOSE = LocalTime.of(15, 31);
    private static final LocalTime MCX_OPEN     = LocalTime.of(9, 0);
    private static final LocalTime MCX_CLOSE    = LocalTime.of(23, 56);

    private volatile SmartStreamTicker smartStreamTicker;
    private SmartStreamListener listener;

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicInteger retryCount = new AtomicInteger(0);

    // Live LTP store: "MCX_FO_467013" -> price
    private final Map<String, BigDecimal> latestLtpMap = new ConcurrentHashMap<>();

    // Store ExchangeType + token together so reconnect works for multi-part names like MCX_FO
    // Key: "MCX_FO_467013"  Value: TokenID(MCX_FO, "467013")
    private final Map<String, TokenID> subscribedTokens = new ConcurrentHashMap<>();

    // Track last tick time per key — for staleness detection
    private final Map<String, Long> lastTickTime = new ConcurrentHashMap<>();

    @Autowired
    private AngelOne angelOne;

    @Autowired
    StrategyRepo strategyRepo;

    @Autowired
    @Lazy
    private SseService sseService;

    private final String clientCode = "R705672";

    @Autowired
    private NiftyRepo niftyRepo;

    @Autowired
    private ThreadPoolTaskScheduler taskScheduler;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!isTradingDay()) {
            logger.info("Today is weekend. Skipping Angel WebSocket startup.");
            return;
        }
        CompletableFuture.runAsync(this::startWebSocket);
    }

    public synchronized void startWebSocket() {
        if (shuttingDown.get()) {
            return;
        }
        try {
            logger.info("🚀 Container booted successfully! Starting Angel WebSocket in background...");

            disconnectQuietly();

            SmartConnect smartConnect = angelOne.getSmartConnect();
            String feedToken = angelOne.getFeedToken();
            logger.info("FeedToken available: {} | SmartConnect available: {}",
                    feedToken != null, smartConnect != null);

            listener = new SmartStreamListener() {

                @Override
                public void onConnected() {
                    connected.set(true);
                    reconnecting.set(false);
                    retryCount.set(0);
                    baseLogger.info("✅ SmartStream CONNECTED successfully");

                    // 1. Push any tokens already registered before the socket opened or prior to disconnect
                    if (!subscribedTokens.isEmpty()) {
                        Set<TokenID> tokenSet = new HashSet<>(subscribedTokens.values());
                        sendSubscribe(tokenSet);
                        logger.info("Pushed {} existing subscriptions to WebSocket", tokenSet.size());
                    }

                    // 2. Ensure default instruments are subscribed
                    subscribeDefaultInstruments();
                }

                @Override
                public void onLTPArrival(LTP ltp) {
                    try {
                        String exchange = ltp.getExchangeType().name();
                        String token    = normalizeToken(ltp.getToken().getToken());
                        String key      = exchange + "_" + token;
                        long rawPrice   = ltp.getLastTradedPrice();

                        if (rawPrice == 0) {
                            logger.warn("Ignoring zero LTP tick | {}", key);
                            return;
                        }

                        BigDecimal price = BigDecimal.valueOf(rawPrice, 2);
                        latestLtpMap.put(key, price);
                        lastTickTime.put(key, System.currentTimeMillis());

                        Map<String, Object> payload = new HashMap<>();
                        payload.put("key",   key);
                        payload.put("price", price);
                        sseService.broadcast("ltp", payload);

                    } catch (Exception e) {
                        logger.error("Error processing tick", e);
                    }
                }

                @Override
                public void onDisconnected() {
                    connected.set(false);
                    baseLogger.warn("⚠️ SmartStream DISCONNECTED");
                    if (!shuttingDown.get()) {
                        scheduleReconnect();
                    }
                }

                @Override
                public void onError(SmartStreamError error) {
                    Throwable ex = (error != null) ? error.getException() : null;
                    if (ex != null) {
                        baseLogger.error("SmartStream ERROR | {}: {}", ex.getClass().getSimpleName(), ex.getMessage(), ex);
                    } else {
                        baseLogger.error("SmartStream ERROR | {}", error);
                    }
                }

                @Override public void onQuoteArrival(Quote quote) {}
                @Override public void onSnapQuoteArrival(SnapQuote snapQuote) {}
                @Override public void onDepthArrival(Depth depth) {}
                @Override public void onPong() { logger.debug("PONG received"); }
                @Override public SmartStreamError onErrorCustom() { return null; }
            };

            smartStreamTicker = new SmartStreamTicker(clientCode, feedToken, listener);
            smartStreamTicker.connect();
            logger.info("WebSocket connect() invoked");

        } catch (Exception e) {
            connected.set(false);
            baseLogger.error("Error starting WebSocket — retrying in 30s: {}", e.getMessage());
            taskScheduler.schedule(
                    () -> CompletableFuture.runAsync(this::startWebSocket),
                    Instant.now().plusSeconds(30)
            );
        }
    }

    // Normalize token — strips prefix like "abc-467013" -> "467013"
    private String normalizeToken(String rawToken) {
        if (rawToken == null) return "";
        if (rawToken.contains("-")) {
            rawToken = rawToken.substring(rawToken.indexOf("-") + 1);
        }
        return rawToken.trim();
    }

    private void sendSubscribe(Set<TokenID> tokenSet) {
        SmartStreamTicker ticker = this.smartStreamTicker;
        if (ticker == null || !connected.get() || tokenSet.isEmpty()) {
            return;
        }
        try {
            ticker.subscribe(SmartStreamSubsMode.LTP, tokenSet);
        } catch (Exception e) {
            baseLogger.error("Failed to send subscribe frame for {} tokens: {}", tokenSet.size(), e.getMessage());
        }
    }

    // Subscribe dynamically (idempotent — skips duplicate frames for already-subscribed tokens)
    public synchronized void subscribe(ExchangeType exchangeType, String token) {
        if (exchangeType == null || token == null || token.isBlank()) {
            return;
        }
        String normalizedToken = normalizeToken(token);
        if (normalizedToken.isEmpty()) {
            return;
        }

        String key = exchangeType.name() + "_" + normalizedToken;
        TokenID tokenId = new TokenID(exchangeType, normalizedToken);

        boolean alreadyTracked = subscribedTokens.putIfAbsent(key, tokenId) != null;
        if (alreadyTracked) {
            return;
        }

        if (smartStreamTicker != null && connected.get()) {
            Set<TokenID> tokenSet = new HashSet<>();
            tokenSet.add(tokenId);
            sendSubscribe(tokenSet);
            logger.debug("Sent subscription command for {}", key);
        } else {
            logger.debug("Queued WebSocket subscription for {} (socket not connected yet)", key);
        }
    }

    public synchronized void unsubscribeAll() {
        try {
            if (subscribedTokens.isEmpty()) {
                logger.info("No subscribed tokens to unsubscribe");
                return;
            }

            Set<TokenID> tokenSet = new HashSet<>(subscribedTokens.values());
            if (smartStreamTicker != null && connected.get()) {
                smartStreamTicker.unsubscribe(SmartStreamSubsMode.LTP, tokenSet);
                logger.info("Unsubscribed all tokens | Count: {}", tokenSet.size());
            } else {
                logger.warn("WebSocket not connected — clearing local subscription state ({} tokens)", tokenSet.size());
            }

            subscribedTokens.clear();
            latestLtpMap.clear();
            lastTickTime.clear();

        } catch (Exception e) {
            logger.error("Failed to unsubscribe all tokens", e);
        }
    }

    // LTP Getter
    public BigDecimal getLatestLTP(ExchangeType exchangeType, String token) {
        if (exchangeType == null || token == null || token.isBlank()) {
            return BigDecimal.ZERO;
        }
        String normalizedToken = normalizeToken(token);
        String key = exchangeType.name() + "_" + normalizedToken;

        BigDecimal price = latestLtpMap.get(key);
        if (price == null) {
            // Only trigger subscribe once per token — avoids 1-second subscribe storms on illiquid strikes
            if (!subscribedTokens.containsKey(key)) {
                logger.debug("LTP not available yet | {} | Triggering auto-subscribe...", key);
                subscribe(exchangeType, normalizedToken);
            }
            return BigDecimal.ZERO;
        }

        return price;
    }

    // Get instrument SSE key
    public String getInstrumentKey(ExchangeType exchangeType, String token) {
        return exchangeType.name() + "_" + normalizeToken(token);
    }

    // Staleness detector — runs every 60s, only for currently open exchanges
    @Scheduled(fixedRate = 60000)
    public void checkTickFreshness() {
        if (!isTradingDay() || subscribedTokens.isEmpty() || smartStreamTicker == null || !connected.get()) {
            return;
        }

        long now = System.currentTimeMillis();
        LocalTime nowIst = LocalTime.now(IST);
        Set<TokenID> staleTokens = new HashSet<>();

        for (Map.Entry<String, TokenID> entry : subscribedTokens.entrySet()) {
            TokenID tokenId = entry.getValue();
            if (!isExchangeOpen(tokenId.getExchangeType(), nowIst)) {
                continue;
            }

            String key = entry.getKey();
            Long last = lastTickTime.get(key);
            if (last == null || (now - last) > 60_000L) {
                staleTokens.add(tokenId);
            }
        }

        if (!staleTokens.isEmpty()) {
            logger.debug("Resubscribing {} stale active-market tokens...", staleTokens.size());
            sendSubscribe(staleTokens);
        }
    }

    private boolean isExchangeOpen(ExchangeType exchangeType, LocalTime nowIst) {
        if (exchangeType == null) return false;
        if (exchangeType == ExchangeType.MCX_FO) {
            return !nowIst.isBefore(MCX_OPEN) && !nowIst.isAfter(MCX_CLOSE);
        }
        return !nowIst.isBefore(EQUITY_OPEN) && !nowIst.isAfter(EQUITY_CLOSE);
    }

    // Async reconnect with exponential backoff — never blocks WebSocket callback thread
    private void scheduleReconnect() {
        if (shuttingDown.get() || !isTradingDay()) {
            return;
        }
        if (!reconnecting.compareAndSet(false, true)) {
            return;
        }

        int attempt = retryCount.incrementAndGet();
        long waitMs = Math.min((long) Math.pow(3, Math.min(attempt, 4)) * 1000L, 60_000L);
        baseLogger.warn("Scheduling SmartStream reconnect in {} ms (attempt {})", waitMs, attempt);

        taskScheduler.schedule(this::performReconnect, Instant.now().plusMillis(waitMs));
    }

    private synchronized void performReconnect() {
        if (shuttingDown.get() || connected.get()) {
            reconnecting.set(false);
            return;
        }

        try {
            disconnectQuietly();

            angelOne.forceReLogin();
            String feedToken = angelOne.getFeedToken();

            smartStreamTicker = new SmartStreamTicker(clientCode, feedToken, listener);
            smartStreamTicker.connect();
            baseLogger.info("SmartStream reconnect connect() invoked");
        } catch (Exception e) {
            connected.set(false);
            reconnecting.set(false);
            baseLogger.error("SmartStream reconnect attempt failed: {}", e.getMessage());
            scheduleReconnect();
        }
    }

    private void disconnectQuietly() {
        SmartStreamTicker existing = this.smartStreamTicker;
        this.smartStreamTicker = null;
        connected.set(false);
        if (existing != null) {
            try {
                existing.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    @PreDestroy
    public void close() {
        shuttingDown.set(true);
        disconnectQuietly();
        logger.info("WebSocket disconnected");
    }

    // Subscribe default instruments from DB on connect
    private void subscribeDefaultInstruments() {
        try {
            Strategy nifty = strategyRepo.findByName("NIFTY");
            if (nifty != null && nifty.getToken() != null) {
                subscribe(ExchangeType.NSE_FO, nifty.getToken());
            }

            Strategy crude = strategyRepo.findByName("CRUDEOIL");
            if (crude != null && crude.getToken() != null) {
                subscribe(ExchangeType.MCX_FO, crude.getToken());
            }

            Strategy niftyIndex = strategyRepo.findByName("NIFTY_INDEX");
            if (niftyIndex != null && niftyIndex.getToken() != null) {
                subscribe(ExchangeType.NSE_CM, niftyIndex.getToken());
            }

            Strategy bankNifty = strategyRepo.findByName("BANKNIFTY");
            if (bankNifty != null && bankNifty.getToken() != null) {
                subscribe(ExchangeType.NSE_CM, bankNifty.getToken());
            }

            Strategy sensexIndex = strategyRepo.findByName("SENSEX_INDEX");
            if (sensexIndex != null && sensexIndex.getToken() != null) {
                subscribe(ExchangeType.BSE_CM, sensexIndex.getToken());
            }

            Strategy goldm = strategyRepo.findByName("GOLDM");
            if (goldm != null && goldm.getToken() != null) {
                subscribe(ExchangeType.MCX_FO, goldm.getToken());
            }

            logger.info("Default instruments subscribed | Tokens in map: {}", subscribedTokens.keySet());
        } catch (Exception e) {
            logger.error("Default subscription failed", e);
        }
    }

    private boolean isTradingDay() {
        LocalDate today = LocalDate.now(IST);
        DayOfWeek day = today.getDayOfWeek();
        return !(day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY);
    }

    public synchronized void unsubscribe(ExchangeType exchangeType, String token) {
        if (exchangeType == null || token == null || token.isBlank()) {
            return;
        }
        String normalizedToken = normalizeToken(token);
        String key = exchangeType.name() + "_" + normalizedToken;

        TokenID tokenId = subscribedTokens.remove(key);
        latestLtpMap.remove(key);
        lastTickTime.remove(key);

        if (tokenId == null) return;

        if (smartStreamTicker != null && connected.get()) {
            Set<TokenID> tokenSet = new HashSet<>();
            tokenSet.add(tokenId);
            try {
                smartStreamTicker.unsubscribe(SmartStreamSubsMode.LTP, tokenSet);
            } catch (Exception e) {
                logger.warn("Failed to unsubscribe {} cleanly: {}", key, e.getMessage());
            }
        }

        logger.info("Unsubscribed successfully | {}", key);
    }

    public synchronized void subscribeAllFnoStocks() {
        try {
            List<Nifty> fnoStocks = niftyRepo.findAll();
            Set<TokenID> newTokens = new HashSet<>();

            for (Nifty stock : fnoStocks) {
                String token = stock.getToken();
                if (token != null && !token.trim().isEmpty()) {
                    String normalizedToken = normalizeToken(token);
                    String key = ExchangeType.NSE_CM.name() + "_" + normalizedToken;
                    TokenID tokenId = new TokenID(ExchangeType.NSE_CM, normalizedToken);
                    if (subscribedTokens.putIfAbsent(key, tokenId) == null) {
                        newTokens.add(tokenId);
                    }
                }
            }

            if (!newTokens.isEmpty() && smartStreamTicker != null && connected.get()) {
                sendSubscribe(newTokens);
                logger.info("✅ Bulk subscribed to {} F&O Stocks on NSE_CM", newTokens.size());
            } else if (!newTokens.isEmpty()) {
                logger.warn("Queued {} F&O Stocks (WebSocket not connected yet)", newTokens.size());
            }
        } catch (Exception e) {
            logger.error("Failed to bulk subscribe F&O stocks", e);
        }
    }
}
