package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import com.crumbs.trade.entity.Nifty;
import com.crumbs.trade.repo.NiftyRepo;
import com.crumbs.trade.utility.ConditionalLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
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
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.StrategyRepo;

import jakarta.annotation.PreDestroy;

@Service
public class AngelWebSocketService {

    private static final Logger baseLogger = LoggerFactory.getLogger(AngelWebSocketService.class);
    private final ConditionalLogger logger = new ConditionalLogger(baseLogger);

    private SmartStreamTicker smartStreamTicker;
    private SmartStreamListener listener;

    // Live LTP store: "MCX_FO_467013" → price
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
    private org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!isTradingDay()) {
            logger.info("Today is weekend. Skipping Angel WebSocket startup.");
            return;
        }
        CompletableFuture.runAsync(this::startWebSocket);
    }

    public void startWebSocket() {
        try {
            logger.info("🚀 Container booted successfully! Starting Angel WebSocket in background...");

            SmartConnect smartConnect = angelOne.getSmartConnect();
            String feedToken = angelOne.getFeedToken();
            logger.info("FeedToken available: {}", feedToken != null);

            listener = new SmartStreamListener() {

                @Override
                public void onConnected() {
                    logger.info("SmartStream CONNECTED successfully");

                    // 1. Resubscribe any tokens that were added to the map before the socket fully opened,
                    // or recovered from a sudden disconnect/reconnect.
                    if (!subscribedTokens.isEmpty()) {
                        Set<TokenID> tokenSet = new HashSet<>(subscribedTokens.values());
                        smartStreamTicker.subscribe(SmartStreamSubsMode.LTP, tokenSet);
                        logger.info("Pushed {} existing subscriptions to WebSocket", tokenSet.size());
                    }

                    // 2. Add defaults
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
                    logger.warn("SmartStream DISCONNECTED");
                    reconnect();
                }

                @Override
                public void onError(SmartStreamError error) {
                    logger.error("SmartStream ERROR | {}", error);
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

            taskScheduler.schedule(() -> {
                logger.info("Running initial safety subscription check...");
                subscribeDefaultInstruments();
            }, java.time.Instant.now().plusSeconds(2));

        } catch (Exception e) {
            logger.error("Error starting WebSocket — retrying in 30s: {}", e.getMessage());
            taskScheduler.schedule(
                    () -> CompletableFuture.runAsync(this::startWebSocket),
                    java.time.Instant.now().plusSeconds(30)
            );
        }
    }

    // Normalize token — strips prefix like "abc-467013" → "467013"
    private String normalizeToken(String rawToken) {
        if (rawToken == null) return "";
        if (rawToken.contains("-")) {
            rawToken = rawToken.substring(rawToken.indexOf("-") + 1);
        }
        return rawToken.trim();
    }

    // Subscribe dynamically
    public synchronized void subscribe(ExchangeType exchangeType, String token) {
        String normalizedToken = normalizeToken(token);
        String key = exchangeType.name() + "_" + normalizedToken;

        TokenID tokenId = new TokenID(exchangeType, normalizedToken);
        Set<TokenID> tokenSet = new HashSet<>();
        tokenSet.add(tokenId);

        // Track the token BEFORE sending the command
        subscribedTokens.put(key, tokenId);

        // 🛡️ Always send the command to the WebSocket so the broker knows
        if (smartStreamTicker != null) {
            smartStreamTicker.subscribe(SmartStreamSubsMode.LTP, tokenSet);
            logger.debug("Sent subscription command for {}", key);
        } else {
            logger.warn("Skipping WebSocket subscription for {} — smartStreamTicker is null (Weekend/Holiday)", key);
        }
    }

    public synchronized void unsubscribeAll() {
        try {
            if (smartStreamTicker == null) {
                logger.warn("WebSocket not initialized — cannot unsubscribe");
                return;
            }

            if (subscribedTokens.isEmpty()) {
                logger.info("No subscribed tokens to unsubscribe");
                return;
            }

            Set<TokenID> tokenSet = new HashSet<>(subscribedTokens.values());

            smartStreamTicker.unsubscribe(SmartStreamSubsMode.LTP, tokenSet);

            logger.info("Unsubscribed all tokens | Count: {}", tokenSet.size());

            subscribedTokens.clear();
            latestLtpMap.clear();
            lastTickTime.clear();

        } catch (Exception e) {
            logger.error("Failed to unsubscribe all tokens", e);
        }
    }

    // LTP Getter
    public BigDecimal getLatestLTP(ExchangeType exchangeType, String token) {
        String normalizedToken = normalizeToken(token);
        String key = exchangeType.name() + "_" + normalizedToken;

        BigDecimal price = latestLtpMap.get(key);
        if (price == null) {
            logger.warn("LTP not available yet | {} | Triggering auto-subscribe...", key);

            // Auto-subscribe if it's missing so the next cycle will have it
            subscribe(exchangeType, token);

            return BigDecimal.ZERO;
        }

        return price;
    }

    // Get instrument SSE key
    public String getInstrumentKey(ExchangeType exchangeType, String token) {
        return exchangeType.name() + "_" + normalizeToken(token);
    }

    // Staleness detector — runs every 60s
    @Scheduled(fixedRate = 60000)
    public void checkTickFreshness() {
        if (subscribedTokens.isEmpty() || smartStreamTicker == null) return;

        long now = System.currentTimeMillis();
        for (Map.Entry<String, TokenID> entry : subscribedTokens.entrySet()) {
            String key  = entry.getKey();
            Long   last = lastTickTime.get(key);

            if (last == null || (now - last) > 60000) {
                logger.warn("No tick for {} in 60s — resubscribing...", key);
                try {
                    Set<TokenID> tokenSet = new HashSet<>();
                    tokenSet.add(entry.getValue());
                    if (smartStreamTicker != null) {
                        smartStreamTicker.subscribe(SmartStreamSubsMode.LTP, tokenSet);
                    }
                } catch (Exception e) {
                    logger.error("Resubscribe failed for {} | {}", key, e.getMessage());
                }
            } else {
                logger.debug("Tick freshness OK | {} | last tick {}ms ago", key, now - last);
            }
        }
    }

    // Reconnect on disconnect
    private int retryCount = 0;

    private void reconnect() {
        try {
            retryCount++;
            long waitTime = Math.min((long) Math.pow(3, retryCount) * 1000, 60000);
            logger.warn("Rate limited. Retrying in {}ms (Attempt {})", waitTime, retryCount);

            Thread.sleep(waitTime);

            angelOne.forceReLogin();
            String feedToken = angelOne.getFeedToken();

            smartStreamTicker = new SmartStreamTicker(clientCode, feedToken, listener);
            smartStreamTicker.connect();

            retryCount = 0;
            logger.info("Reconnected successfully");

            Thread.sleep(2000);
        } catch (Exception e) {
            logger.error("Reconnect failed", e);
        }
    }

    @PreDestroy
    public void close() {
        if (smartStreamTicker != null) {
            smartStreamTicker.disconnect();
            logger.info("WebSocket disconnected");
        }
    }

    // Subscribe default instruments from DB on connect
    private void subscribeDefaultInstruments() {
        try {
            Strategy nifty = strategyRepo.findByName("NIFTY");
            if (nifty != null) {
                subscribe(ExchangeType.NSE_FO, nifty.getToken());
            }

            Strategy crude = strategyRepo.findByName("CRUDEOIL");
            if (crude != null) {
                subscribe(ExchangeType.MCX_FO, crude.getToken());
            }

            Strategy nifty_index = strategyRepo.findByName("NIFTY_INDEX");
            if (nifty_index != null) {
                subscribe(ExchangeType.NSE_CM, nifty_index.getToken());
            }

            Strategy sensex = strategyRepo.findByName("BANKNIFTY");
            if (sensex != null) {
                subscribe(ExchangeType.NSE_CM, sensex.getToken());
            }

            Strategy sensex_index = strategyRepo.findByName("SENSEX_INDEX");
            if (sensex_index != null) {
                subscribe(ExchangeType.BSE_CM, sensex_index.getToken());
            }

            Strategy naturalgas = strategyRepo.findByName("GOLDM");
            if (naturalgas != null) {
                subscribe(ExchangeType.MCX_FO, naturalgas.getToken());
            }

            logger.info("Default instruments subscribed | Tokens in map: {}", subscribedTokens.keySet());
        } catch (Exception e) {
            logger.error("Default subscription failed", e);
        }
    }

    private boolean isTradingDay() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        DayOfWeek day = today.getDayOfWeek();
        return !(day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY);
    }

    public synchronized void unsubscribe(ExchangeType exchangeType, String token) {
        String normalizedToken = normalizeToken(token);
        String key = exchangeType.name() + "_" + normalizedToken;

        if (!subscribedTokens.containsKey(key)) return;

        TokenID tokenId = subscribedTokens.get(key);
        Set<TokenID> tokenSet = new HashSet<>();
        tokenSet.add(tokenId);

        if (smartStreamTicker != null) {
            smartStreamTicker.unsubscribe(SmartStreamSubsMode.LTP, tokenSet);
        }

        subscribedTokens.remove(key);
        latestLtpMap.remove(key);
        lastTickTime.remove(key);

        logger.info("Unsubscribed successfully | {}", key);
    }

    public synchronized void subscribeAllFnoStocks() {
        try {
            List<Nifty> fnoStocks = niftyRepo.findAll();
            Set<TokenID> tokenSet = new HashSet<>();

            for (com.crumbs.trade.entity.Nifty stock : fnoStocks) {
                String token = stock.getToken();
                if (token != null && !token.trim().isEmpty()) {
                    String normalizedToken = normalizeToken(token);
                    String key = ExchangeType.NSE_CM.name() + "_" + normalizedToken;

                    TokenID tokenId = new TokenID(ExchangeType.NSE_CM, normalizedToken);
                    tokenSet.add(tokenId);
                    subscribedTokens.put(key, tokenId);
                }
            }

            if (!tokenSet.isEmpty() && smartStreamTicker != null) {
                smartStreamTicker.subscribe(SmartStreamSubsMode.LTP, tokenSet);
                logger.info("✅ Bulk subscribed to {} F&O Stocks on NSE_CM", tokenSet.size());
            } else {
                logger.warn("Skipping bulk subscription: smartStreamTicker is null (Weekend/Holiday)");
            }
        } catch (Exception e) {
            logger.error("Failed to bulk subscribe F&O stocks", e);
        }
    }
}